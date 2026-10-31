#!/usr/bin/env bash
# Qt's network stack (catalog, lyrics, covers, the stream check) needs OpenSSL 3 as *shared* libraries inside the APK;
# Android has none Qt can use. KDAB publishes prebuilt, 16 KB-aligned ones. Copies them to android-deps/openssl/<abi>/.
# (build-deps.sh builds a separate static OpenSSL, which only FFmpeg links.)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
REF="${ANDROID_OPENSSL_REF:-b71f1470962019bd89534a2919f5925f93bc5779}"   # pinned: review before bumping
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
git clone -q https://github.com/KDAB/android_openssl.git "$tmp/k"
git -C "$tmp/k" checkout -q "$REF"
for abi in arm64-v8a armeabi-v7a x86_64; do
  mkdir -p "$ROOT/android-deps/openssl/$abi"
  cp "$tmp/k/ssl_3/$abi/libssl_3.so" "$tmp/k/ssl_3/$abi/libcrypto_3.so" "$ROOT/android-deps/openssl/$abi/"
done
echo "ok: $ROOT/android-deps/openssl"
