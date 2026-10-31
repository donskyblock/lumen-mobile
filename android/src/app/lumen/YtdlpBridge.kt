package app.lumen

import android.content.Context
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.thread
import kotlin.concurrent.write

/**
 * Runs one yt-dlp command for the C++ side (src/YtdlpRunner.cpp, class AndroidRunner) and answers with
 * {"ok":bool,"out":string,"err":string}. yt-dlp, Python 3.12 and QuickJS come from youtubedl-android 0.18.1
 * (the library adds `--js-runtimes quickjs:<libqjs.so>` itself). This file is the only place that talks to it.
 *
 * What it takes care of, because the library does not:
 *  - the library ships yt-dlp 2025.11.12, which no longer works against YouTube. The first run therefore updates
 *    BEFORE the first command (a few MB), later runs refresh in the background every few hours, and a failure that
 *    looks like "YouTube changed" triggers one forced update + retry;
 *  - the library's updater deletes the yt-dlp folder before copying the new file; commands take a read lock and
 *    the update a write lock, so a command can never see a half-installed yt-dlp;
 *  - the library passes --no-cache-dir unless a cache dir is given, which throws away solved challenges and the
 *    downloaded solver scripts on every call. We give it one;
 *  - `--remote-components ejs:github` lets yt-dlp fetch its JS challenge solver once if the installed build lacks it;
 *  - yt-dlp's whole stderr used to end up in the error shown to the user; only the last ERROR line is returned now.
 */
object YtdlpBridge {
    private const val TAG = "LumenYtdlp"
    private const val PREFS = "lumen_ytdlp"
    private const val REFRESH_EVERY_MS = 6L * 60 * 60 * 1000
    private const val FORCED_UPDATE_MIN_GAP_MS = 20L * 60 * 1000

    private val lock = ReentrantReadWriteLock()       // read: running yt-dlp, write: installing a new one
    private val initLock = Any()
    @Volatile private var ready = false
    @Volatile private var initError: String? = null
    @Volatile private var lastUpdateAttempt = 0L

    // Interactive work (resolving what to play) may use three processes; background work (recommendations) one.
    private val foreground = Semaphore(3, true)
    private val background = Semaphore(1, true)

    // Errors that mean "YouTube changed, a newer yt-dlp probably fixes it".
    private val STALE_HINTS = listOf(
        "unable to extract", "nsig", "n challenge", "signature", "player response", "http error 403",
        "requested format is not available", "unable to download video data", "challenge solver", "sign in to confirm",
    )

    /** Called when the app starts so the first song does not pay for extracting Python and updating yt-dlp. */
    @JvmStatic
    fun warmUp(context: Context) {
        val app = context.applicationContext
        thread(name = "ytdlp-warmup", isDaemon = true) { ensureInit(app) }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun ensureInit(context: Context) {
        if (ready) return
        synchronized(initLock) {
            if (ready) return
            try {
                YoutubeDL.getInstance().init(context)
                ready = true
            } catch (e: Exception) {
                initError = "yt-dlp could not start: ${e.message}"
                Log.e(TAG, "init failed", e)
                return
            }
            val last = prefs(context).getLong("lastUpdate", 0L)
            if (last == 0L) {
                updateNow(context)                      // bundled yt-dlp is too old to work: wait for the new one
            } else if (System.currentTimeMillis() - last > REFRESH_EVERY_MS) {
                thread(name = "ytdlp-update", isDaemon = true) { updateNow(context) }
            }
        }
    }

    private fun updateNow(context: Context): Boolean = lock.write {
        lastUpdateAttempt = System.currentTimeMillis()
        try {
            // Nightly carries YouTube fixes days before a stable release does.
            val status = YoutubeDL.getInstance().updateYoutubeDL(context, YoutubeDL.UpdateChannel.NIGHTLY)
            Log.i(TAG, "yt-dlp update: $status")
            prefs(context).edit().putLong("lastUpdate", System.currentTimeMillis()).apply()
            true
        } catch (e: Exception) {
            Log.w(TAG, "yt-dlp update failed: ${e.message}")
            false
        }
    }

    /** The message worth showing: the last ERROR line, else the last non-blank line. */
    private fun shortError(message: String?): String {
        val lines = message.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }
        val error = lines.lastOrNull { it.startsWith("ERROR:") } ?: lines.lastOrNull() ?: return "yt-dlp failed"
        return error.removePrefix("ERROR:").trim().replace(Regex("^\\[[^]]+]\\s*[\\w-]{6,}:\\s*"), "").take(300)
    }

    private class Failure(val message: String, val timedOut: Boolean)

    private fun execute(context: Context, args: Array<String>, timeoutSec: Int): Pair<String?, Failure?> {
        val request = YoutubeDLRequest(emptyList<String>())
        val cache = File(context.cacheDir, "yt-dlp").apply { mkdirs() }
        request.addOption("--cache-dir", cache.absolutePath)
        request.addOption("--remote-components", "ejs:github")
        request.addCommands(args.toList())                   // exactly what C++ built, in that order

        val processId = UUID.randomUUID().toString()
        val timedOut = AtomicBoolean(false)
        val watchdog = thread(name = "ytdlp-timeout", isDaemon = true) {
            try {
                Thread.sleep(timeoutSec.coerceAtLeast(1) * 1000L)
                timedOut.set(true)
                YoutubeDL.getInstance().destroyProcessById(processId)
            } catch (_: InterruptedException) { /* finished in time */ }
        }
        return try {
            val response = lock.read { YoutubeDL.getInstance().execute(request, processId, false, null) }
            response.out to null
        } catch (e: Exception) {
            val stderr = (e as? com.yausername.youtubedl_android.YoutubeDLException)?.message ?: e.message
            Log.w(TAG, "yt-dlp failed: ${stderr?.takeLast(600)}")
            null to Failure(if (timedOut.get()) "yt-dlp timed out" else shortError(stderr), timedOut.get())
        } finally {
            watchdog.interrupt()
        }
    }

    @JvmStatic
    fun run(context: Context, args: Array<String>, timeoutSec: Int, isBackground: Boolean): String {
        val app = context.applicationContext
        ensureInit(app)
        if (!ready) return reply(false, "", initError ?: "yt-dlp is not available")

        val gate = if (isBackground) background else foreground
        // Waiting for a free slot must not eat the whole timeout.
        if (!gate.tryAcquire(timeoutSec.coerceAtLeast(1) * 1000L / 2, TimeUnit.MILLISECONDS)) return reply(false, "", "yt-dlp is busy")
        try {
            var (out, failure) = execute(app, args, timeoutSec)
            if (failure != null && !failure.timedOut && !isBackground &&
                STALE_HINTS.any { failure.message.contains(it, ignoreCase = true) } &&
                System.currentTimeMillis() - lastUpdateAttempt > FORCED_UPDATE_MIN_GAP_MS
            ) {
                // Probably YouTube changed since the last update: get the newest yt-dlp and try once more.
                if (updateNow(app)) { val again = execute(app, args, timeoutSec); out = again.first; failure = again.second }
            }
            return if (failure == null) reply(true, out.orEmpty(), "") else reply(false, "", failure.message)
        } finally {
            gate.release()
        }
    }

    private fun reply(ok: Boolean, out: String, err: String): String =
        JSONObject().put("ok", ok).put("out", out).put("err", err).toString()
}
