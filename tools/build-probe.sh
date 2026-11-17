#!/usr/bin/env bash
# Cross-compile probe/ (qmsak, wraps M-Lab msak) for Android arm64 and drop it
# into the APK's jniLibs. msak's congestion-control code uses cgo, so this
# needs the Android NDK (Android Studio → SDK Manager → SDK Tools → NDK).
#
#   tools/build-probe.sh            # auto-detects NDK under ~/Library/Android/sdk/ndk
#   ANDROID_NDK_HOME=/path/to/ndk tools/build-probe.sh
set -euo pipefail
REPO=$(cd "$(dirname "$0")/.." && pwd)
API=34

NDK=${ANDROID_NDK_HOME:-}
if [ -z "$NDK" ]; then
  for base in "$HOME/Library/Android/sdk/ndk" "$HOME/Android/Sdk/ndk" "${ANDROID_HOME:-/nonexistent}/ndk"; do
    [ -d "$base" ] && NDK=$(ls -d "$base"/* 2>/dev/null | sort -V | tail -1) && break
  done
fi
[ -n "$NDK" ] && [ -d "$NDK" ] || { echo "Android NDK not found; set ANDROID_NDK_HOME"; exit 1; }

case "$(uname -s)" in
  Darwin) HOST=darwin-x86_64 ;;   # NDK ships universal binaries under this name on Apple silicon too
  Linux)  HOST=linux-x86_64 ;;
  *) echo "unsupported host"; exit 1 ;;
esac
CC="$NDK/toolchains/llvm/prebuilt/$HOST/bin/aarch64-linux-android${API}-clang"
[ -x "$CC" ] || { echo "compiler not found: $CC"; exit 1; }

OUT="$REPO/android/app/src/main/jniLibs/arm64-v8a/libqmsak.so"
mkdir -p "$(dirname "$OUT")"
cd "$REPO/probe"
CGO_ENABLED=1 GOOS=android GOARCH=arm64 CC="$CC" \
  go build -trimpath -ldflags="-s -w" -o "$OUT" .
echo "Built $OUT ($(du -h "$OUT" | cut -f1))"
file "$OUT" 2>/dev/null || true
