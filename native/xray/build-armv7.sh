#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to the Android NDK r27d or compatible}"
ROOT="$PWD"
mkdir -p "$ROOT/../../app/src/main/jniLibs/arm64-v8a" "$ROOT/../../app/src/main/jniLibs/armeabi-v7a"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
unzip -q xray-core-676eaf6-src.zip -d "$TMP"
cd "$TMP/github.com/xtls/xray-core@v1.260327.1-0.20261109052709-676eaf66f8f0"
GOOS=android GOARCH=arm GOARM=7 CGO_ENABLED=1 CC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/armv7a-linux-androideabi26-clang" go build -trimpath -buildvcs=false -ldflags="-X github.com/xtls/xray-core/core.build=676eaf6 -s -w -checklinkname=0 -extldflags=-Wl,-z,max-page-size=16384" -o "$ROOT/../../app/src/main/jniLibs/armeabi-v7a/libxray.so" ./main
