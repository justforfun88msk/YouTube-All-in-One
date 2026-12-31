#include <jni.h>
#include "diagnostic_core.h"

JNIEXPORT jint JNICALL Java_ru_charikov_ytmcar_ui_QuickJsDiagnostics_nativeCheck(
    JNIEnv *env, jclass type) {
    (void)env;
    (void)type;
    return (jint)quickjs_diagnostic_check();
}
