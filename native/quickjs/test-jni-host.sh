#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
ROOT="$PWD"
: "${JAVA_HOME:?Set JAVA_HOME to a Linux JDK installation}"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
echo 'b376e839b322978313d929fd20663b11ba58b75df5a46c126dd19ea2fa70ad2a  quickjs-2026-06-04.tar.xz' | sha256sum -c
tar -xJf quickjs-2026-06-04.tar.xz -C "$TMP"
Q="$TMP/quickjs-2026-06-04"
cc -std=gnu11 -O2 -fPIC -shared -fwrapv -D_GNU_SOURCE '-DCONFIG_VERSION="2026-06-04"' -I"$Q" -I"$ROOT" -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" "$ROOT/jni_bridge.c" "$ROOT/diagnostic_core.c" "$Q/quickjs.c" "$Q/dtoa.c" "$Q/libregexp.c" "$Q/libunicode.c" "$Q/cutils.c" -lm -pthread -o "$TMP/libquickjs_diag.so"
"$JAVA_HOME/bin/javac" -d "$TMP" ../../app/src/main/java/ru/charikov/ytmcar/ui/QuickJsDiagnostics.java
cat > "$TMP/TestDiag.java" <<'JAVA'
import ru.charikov.ytmcar.ui.QuickJsDiagnostics;
public final class TestDiag {
    public static void main(String[] args) {
        String result = QuickJsDiagnostics.runOfflineCheck();
        System.out.println(result);
        if (args[0].equals("available") && !result.contains("5/5"))
            throw new IllegalStateException(result);
        if (args[0].equals("missing") && !result.contains("недоступен"))
            throw new IllegalStateException(result);
    }
}
JAVA
"$JAVA_HOME/bin/javac" -cp "$TMP" -d "$TMP" "$TMP/TestDiag.java"
"$JAVA_HOME/bin/java" -Djava.library.path="$TMP" -cp "$TMP" TestDiag available
"$JAVA_HOME/bin/java" -Djava.library.path="$TMP/missing" -cp "$TMP" TestDiag missing
