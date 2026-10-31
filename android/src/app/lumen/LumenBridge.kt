package app.lumen

import android.content.ComponentName
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The seam between Lumen's C++ player (the real audio engine, in this same process) and the Android media
 * session. C++ pushes the player state in with [pushState]; Android's commands (notification buttons, lock
 * screen, Bluetooth, Android Auto) go back out through the native* functions, which src/AndroidMedia.cpp
 * registers when the app starts.
 */
object LumenBridge {
    private const val TAG = "LumenBridge"

    const val CMD_PLAY = 0
    const val CMD_PAUSE = 1
    const val CMD_NEXT = 2
    const val CMD_PREVIOUS = 3
    const val CMD_SEEK = 4            // arg = position in ms
    const val CMD_TOGGLE_SHUFFLE = 5
    const val CMD_SET_REPEAT = 6      // arg = Lumen mode: 0 off, 1 all, 2 one
    const val CMD_DUCK = 7            // arg = 1 play quieter (navigation prompt), 0 back to normal

    class State(
        val hasTrack: Boolean = false,
        val id: String = "",
        val title: String = "",
        val artist: String = "",
        val album: String = "",
        val durationMs: Long = 0,
        val positionMs: Long = 0,
        val playing: Boolean = false,
        val hasPrev: Boolean = false,
        val hasNext: Boolean = false,
        val cover: String = "",       // a file name in the cover cache, or an http(s) address
        val shuffle: Boolean = false,
        val repeat: Int = 0,          // Lumen: 0 off, 1 all, 2 one
        val buffering: Boolean = false, // looking up / opening a stream: nothing to hear yet
    )

    @Volatile var state = State()
        private set
    @Volatile var nativeReady = false
        private set
    @Volatile var appContext: Context? = null

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private var controller: MediaController? = null
    private var connecting = false

    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }

    /** Address of a cover for MediaMetadata.artworkUri: our provider for cached files, the address itself for online art. */
    fun artworkUri(context: Context, cover: String): Uri? = when {
        cover.isBlank() -> null
        cover.startsWith("http://") || cover.startsWith("https://") -> Uri.parse(cover)
        else -> Uri.parse("content://${context.packageName}.covers/$cover")
    }

    // ---- called by C++ (Qt thread) --------------------------------------------------------------

    @JvmStatic
    fun onNativeReady() {
        nativeReady = true
    }

    @JvmStatic
    fun pushState(
        hasTrack: Boolean, id: String, title: String, artist: String, album: String,
        durationMs: Long, positionMs: Long, playing: Boolean, hasPrev: Boolean, hasNext: Boolean,
        cover: String, shuffle: Boolean, repeat: Int, buffering: Boolean,
    ) {
        state = State(hasTrack, id, title, artist, album, durationMs, positionMs, playing, hasPrev, hasNext, cover, shuffle, repeat, buffering)
        main.post {
            if (hasTrack) connectService()
            syncPlaybackResources()
            for (l in listeners) l()
        }
    }

    // ---- keeping playback alive and polite --------------------------------------------------------
    // The audio itself is made by C++ (miniaudio), so nothing Android-side knows about it unless we say so:
    //  * audio focus: a call or a navigation prompt in the car must pause / lower Lumen, and Lumen must not talk over them
    //  * a partial wake lock + Wi-Fi lock: the decoder and the network stream are ordinary threads; without these the
    //    CPU and radio sleep with the screen off and the music stutters or stops
    private var focusRequest: AudioFocusRequest? = null
    private var pausedByFocus = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                send(CMD_DUCK, 0)
                if (pausedByFocus) { pausedByFocus = false; send(CMD_PLAY, 0) }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> send(CMD_DUCK, 1)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> { if (state.playing) { pausedByFocus = true; send(CMD_PAUSE, 0) } }
            AudioManager.AUDIOFOCUS_LOSS -> { pausedByFocus = false; focusRequest = null; send(CMD_DUCK, 0); if (state.playing) send(CMD_PAUSE, 0) }
        }
    }

    private fun send(cmd: Int, arg: Long) { native { nativeCommand(cmd, arg) } }

    private fun syncPlaybackResources() {
        val ctx = appContext ?: return
        val wanted = state.hasTrack && state.playing
        if (wanted) {
            if (focusRequest == null) {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setOnAudioFocusChangeListener(focusListener, main)
                    .setWillPauseWhenDucked(false)
                    .build()
                if (am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) focusRequest = req
                else { send(CMD_PAUSE, 0); return }          // someone else (a call) owns the audio right now
            }
            if (wakeLock?.isHeld != true) {
                val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lumen:playback").apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) }
                @Suppress("DEPRECATION")
                val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "lumen:playback").apply { setReferenceCounted(false); acquire() }
            }
        } else {
            if (!pausedByFocus) {
                focusRequest?.let { (ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager).abandonAudioFocusRequest(it) }
                focusRequest = null
            }
            if (wakeLock?.isHeld == true) wakeLock?.release()
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
    }

    // Binding a controller to the service is the documented way to keep it alive and let Media3 promote it to a
    // foreground service (notification, lock screen, car) while audio plays in the background.
    private fun connectService() {
        val ctx = appContext ?: return
        if (controller != null || connecting) return
        connecting = true
        try {
            val token = SessionToken(ctx, ComponentName(ctx, PlaybackService::class.java))
            val future = MediaController.Builder(ctx, token).buildAsync()
            future.addListener({
                connecting = false
                try { controller = future.get() } catch (e: Exception) { Log.w(TAG, "media session not available: ${e.message}") }
            }, ctx.mainExecutor)
        } catch (e: Exception) {
            connecting = false
            Log.w(TAG, "could not connect to the media service: ${e.message}")
        }
    }

    // ---- implemented in C++ (src/AndroidMedia.cpp) ----------------------------------------------

    @JvmStatic external fun nativeCommand(cmd: Int, arg: Long)
    @JvmStatic external fun nativePlayId(id: String)
    @JvmStatic external fun nativeBrowse(parentId: String, page: Int, pageSize: Int): String
    @JvmStatic external fun nativeSearch(query: String): String

    /** Runs a native call and turns "the C++ side isn't loaded" (service started without the app) into null. */
    inline fun <T> native(block: () -> T): T? =
        if (!nativeReady) null else try { block() } catch (e: UnsatisfiedLinkError) { null }
}
