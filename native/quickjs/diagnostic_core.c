#include "diagnostic_core.h"
#include "quickjs.h"
#include <stdbool.h>
#include <stdint.h>
#include <string.h>
#include <time.h>

enum { CHECK_LANGUAGE = 1, CHECK_JSON = 2, CHECK_MEMORY = 4,
       CHECK_TIMEOUT = 8, CHECK_NO_HOST_APIS = 16 };
static const size_t MEMORY_LIMIT = 8 * 1024 * 1024;
static const size_t STACK_LIMIT = 256 * 1024;

typedef struct {
    int64_t deadline_ns;
    bool interrupted;
} Guard;

static int64_t monotonic_ns(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return -1;
    return (int64_t)ts.tv_sec * INT64_C(1000000000) + ts.tv_nsec;
}
static int interrupt_cb(JSRuntime *rt, void *opaque) {
    (void)rt;
    Guard *guard = (Guard *)opaque;
    const int64_t now = monotonic_ns();
    if (now < 0 || now >= guard->deadline_ns) {
        guard->interrupted = true;
        return 1;
    }
    return 0;
}

/* Private helper. All callers below supply compile-time constants in this TU. */
static bool probe(const char *script, int time_ms, bool expect_exception, bool expect_interrupt) {
    JSRuntime *rt = JS_NewRuntime();
    if (!rt) return false;
    JS_SetMemoryLimit(rt, MEMORY_LIMIT);
    JS_SetMaxStackSize(rt, STACK_LIMIT);
    JSContext *ctx = JS_NewContext(rt);
    if (!ctx) { JS_FreeRuntime(rt); return false; }
    const int64_t now = monotonic_ns();
    if (now < 0) { JS_FreeContext(ctx); JS_FreeRuntime(rt); return false; }
    Guard guard = { .deadline_ns = now + (int64_t)time_ms * INT64_C(1000000), .interrupted = false };
    JS_SetInterruptHandler(rt, interrupt_cb, &guard);
    JSValue result = JS_Eval(ctx, script, strlen(script), "local-diagnostic.js", JS_EVAL_TYPE_GLOBAL);
    bool okay;
    if (JS_IsException(result)) {
        JSValue exc = JS_GetException(ctx);
        okay = expect_exception && guard.interrupted == expect_interrupt;
        if (okay && !expect_interrupt) {
            // The memory probe must fail specifically with the pinned engine's OOM error.
            // A syntax error or other exception is not evidence that the limit worked.
            JSValue message = JS_GetPropertyStr(ctx, exc, "message");
            const char *text = JS_IsException(message) ? NULL : JS_ToCString(ctx, message);
            okay = text != NULL && strcmp(text, "out of memory") == 0;
            if (text) JS_FreeCString(ctx, text);
            JS_FreeValue(ctx, message);
            if (JS_HasException(ctx)) {
                JSValue nested = JS_GetException(ctx);
                JS_FreeValue(ctx, nested);
            }
        }
        JS_FreeValue(ctx, exc);
    } else {
        okay = !expect_exception && !guard.interrupted && JS_IsBool(result) && JS_ToBool(ctx, result) == 1;
    }
    JS_FreeValue(ctx, result);
    JS_SetInterruptHandler(rt, NULL, NULL);
    JS_FreeContext(ctx);
    JS_FreeRuntime(rt);
    return okay;
}

int quickjs_diagnostic_check(void) {
    int result = 0;
    if (probe("const a = {x: 41}; const b = [1,2,3].map(x => x * 2); "
              "a?.x + 1 === 42 && b[2] === 6 && (null ?? 7) === 7;", 1000, false, false))
        result |= CHECK_LANGUAGE;
    if (probe("JSON.parse(JSON.stringify({version: 1, active: true})).active === true;",
              1000, false, false))
        result |= CHECK_JSON;
    if (probe("new ArrayBuffer(1024).byteLength === 1024;", 1000, false, false) &&
        probe("new ArrayBuffer(16 * 1024 * 1024);", 1000, true, false))
        result |= CHECK_MEMORY;
    if (probe("for (;;) {}", 100, true, true))
        result |= CHECK_TIMEOUT;
    if (probe("typeof fetch === 'undefined' && typeof XMLHttpRequest === 'undefined' && "
              "typeof document === 'undefined' && typeof std === 'undefined' && typeof os === 'undefined' && "
              "typeof require === 'undefined';", 1000, false, false))
        result |= CHECK_NO_HOST_APIS;
    return result;
}
