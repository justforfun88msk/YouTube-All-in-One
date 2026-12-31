package ru.charikov.ytmcar.ui;

/** On-demand offline compatibility check. No JS source, URL, credentials or media inputs. */
public final class QuickJsDiagnostics {
    private QuickJsDiagnostics() {}
    public static final int ALL_CHECKS = 31;
    private static volatile boolean loaded;
    private static synchronized void loadLibrary() {
        if (!loaded) {
            System.loadLibrary("quickjs_diag");
            loaded = true;
        }
    }
    private static native int nativeCheck();
    /** Call on a worker thread. A broken or missing native library is a diagnostic failure. */
    public static String runOfflineCheck() {
        try {
            loadLibrary();
            int flags = nativeCheck();
            if (flags == ALL_CHECKS) return "QuickJS 2026-06-04: 5/5 проверок пройдено";
            return "QuickJS: " + Integer.bitCount(flags & ALL_CHECKS) + "/5 проверок пройдено";
        } catch (LinkageError | RuntimeException e) {
            return "QuickJS недоступен на устройстве (" + e.getClass().getSimpleName() + ")";
        }
    }
}
