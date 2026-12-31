#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to the Android NDK r27d or compatible}"
TOOL="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
DEST=../../app/src/main/jniLibs
mkdir -p "$DEST/arm64-v8a" "$DEST/armeabi-v7a"
GOOS=android GOARCH=arm64 CGO_ENABLED=1 CC="$TOOL/aarch64-linux-android26-clang" go build -trimpath -buildvcs=false -ldflags="-s -w -extldflags=-Wl,-z,max-page-size=16384" -o "$DEST/arm64-v8a/libawg.so" .
GOOS=android GOARCH=arm GOARM=7 CGO_ENABLED=1 CC="$TOOL/armv7a-linux-androideabi26-clang" go build -trimpath -buildvcs=false -ldflags="-s -w -extldflags=-Wl,-z,max-page-size=16384" -o "$DEST/armeabi-v7a/libawg.so" .
