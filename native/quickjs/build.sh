#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
ROOT="$PWD"
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to the Android NDK r27d or compatible}"
TOOL="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
echo 'b376e839b322978313d929fd20663b11ba58b75df5a46c126dd19ea2fa70ad2a  quickjs-2026-06-04.tar.xz' | sha256sum -c
tar -xJf quickjs-2026-06-04.tar.xz -C "$TMP"
Q="$TMP/quickjs-2026-06-04"
COMMON=(-std=gnu11 -O2 -fwrapv -D_GNU_SOURCE '-DCONFIG_VERSION="2026-06-04"' -I"$Q" -I"$ROOT" "$ROOT/diagnostic_core.c" "$Q/quickjs.c" "$Q/dtoa.c" "$Q/libregexp.c" "$Q/libunicode.c" "$Q/cutils.c")
DEST="$ROOT/../../app/src/main/jniLibs"
for pair in 'arm64-v8a:aarch64-linux-android26-clang' 'armeabi-v7a:armv7a-linux-androideabi26-clang' 'x86_64:x86_64-linux-android26-clang'; do
  ABI="${pair%%:*}"; CC="${pair##*:}"
  mkdir -p "$DEST/$ABI"
  "$TOOL/$CC" "${COMMON[@]}" "$ROOT/jni_bridge.c" -shared -fPIC -fvisibility=hidden -Wl,--no-undefined,-z,max-page-size=16384 -Wl,--gc-sections -lm -latomic -o "$DEST/$ABI/libquickjs_diag.so"
  "$TOOL/llvm-strip" --strip-unneeded "$DEST/$ABI/libquickjs_diag.so"
done
