#!/usr/bin/env bash
# Install the signed Android APK on a connected device.
set -euo pipefail

repo_root="$(cd "$(dirname "$0")/../.." && pwd)"
sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}"
adb="$sdk/platform-tools/adb"
apk="${1:-${LUMEN_ANDROID_APK:-$repo_root/build-android/android-build/build/outputs/apk/release/lumen-release.apk}}"

if [[ ! -x "$adb" ]]; then
  echo "adb not found at $adb (set ANDROID_SDK_ROOT if the SDK is elsewhere)." >&2
  exit 2
fi
if [[ ! -f "$apk" ]]; then
  echo "APK not found: $apk" >&2
  echo "Build it first with ./build.sh [abi], or pass an APK path." >&2
  exit 2
fi

devices="$($adb devices | awk 'NR > 1 && $2 == "device" { print $1 }')"
device_count="$(printf '%s\n' "$devices" | awk 'NF { count++ } END { print count+0 }')"
if [[ "$device_count" -eq 0 ]]; then
  echo "No authorized Android device found. Connect a device with USB debugging enabled." >&2
  $adb devices -l >&2
  exit 1
fi
if [[ "$device_count" -gt 1 && -z "${ANDROID_SERIAL:-}" ]]; then
  echo "Multiple Android devices found; set ANDROID_SERIAL to the target device serial." >&2
  $adb devices -l >&2
  exit 2
fi

echo "Installing $apk"
if output="$("$adb" install -r "$apk" 2>&1)"; then
  printf '%s\n' "$output"
else
  printf '%s\n' "$output" >&2
  if [[ "$output" == *INSTALL_FAILED_UPDATE_INCOMPATIBLE* ]]; then
    echo "The installed app was signed with a different key. Uninstall it to switch signing keys (this erases app data), then run this script again." >&2
    echo "  $adb uninstall org.qtproject.example.lumen" >&2
  fi
  exit 1
fi
