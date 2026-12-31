#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
ROOT="$PWD"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
echo 'b376e839b322978313d929fd20663b11ba58b75df5a46c126dd19ea2fa70ad2a  quickjs-2026-06-04.tar.xz' | sha256sum -c
tar -xJf quickjs-2026-06-04.tar.xz -C "$TMP"
Q="$TMP/quickjs-2026-06-04"
cc -std=gnu11 -O2 -fwrapv -D_GNU_SOURCE '-DCONFIG_VERSION="2026-06-04"' -I"$Q" -I"$ROOT" "$ROOT/host_test.c" "$ROOT/diagnostic_core.c" "$Q/quickjs.c" "$Q/dtoa.c" "$Q/libregexp.c" "$Q/libunicode.c" "$Q/cutils.c" -lm -lpthread -o "$TMP/host_check"
"$TMP/host_check"
