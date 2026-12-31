package ru.charikov.ytmcar.ytm

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/**
 * Fetches YouTube TV's player JS (tv-player-ias.js), extracts signatureTimestamp (sts),
 * and deciphers signatureCipher (both s -> sig and n -> transformed n) using Android's
 * built-in Chromium V8 WebView (0 KB APK overhead) or an injectable JS evaluator for tests.
 * Mirrors ytm-alice's player program caching + forgetPlayer() invalidation on HTTP 403.
 */
class TvJsDecipherer(
    private val context: Context?,
    private val httpClientProvider: () -> OkHttpClient,
    private val externalEvaluator: (suspend (patchedJs: String, rawUrl: String, sp: String, s: String) -> String?)? = null
) {
    private data class PlayerProgram(
        val sts: Int,
        val patchedJs: String,
        val generation: Long
    )

    private val mutex = Mutex()
    private val generation = AtomicLong(0L)

    @Volatile
    private var cachedProgram: PlayerProgram? = null

    private var webView: WebView? = null
    private var webViewLoadedJs: String? = null
    private var webViewLoadedGen: Long = -1L
    // Main-thread owned. A renderer crash disables this instance; no automatic recovery loop.
    private var webViewRendererGone = false
    private var pendingWebViewAbort: (() -> Unit)? = null

    fun invalidate() {
        generation.incrementAndGet()
        cachedProgram = null
    }

    fun close() {
        invalidate()
        val destroyAction = Runnable {
            webViewRendererGone = true
            pendingWebViewAbort?.invoke()
            pendingWebViewAbort = null
            try {
                webView?.let { wv ->
                    wv.stopLoading()
                    wv.removeAllViews()
                    wv.destroy()
                }
            } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;}
            webView = null
            webViewLoadedJs = null
            webViewLoadedGen = -1L
        }
        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                destroyAction.run()
            } else {
                Handler(Looper.getMainLooper()).post(destroyAction)
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            // Unit-test JVM environment without Android Main Looper
            webView = null
            webViewLoadedJs = null
            webViewLoadedGen = -1L
        }
    }

    suspend fun getSignatureTimestamp(): Int = mutex.withLock {
        val gen = generation.get()
        val existing = cachedProgram
        if (existing != null && existing.generation == gen && existing.sts > 0) {
            return existing.sts
        }
        val loaded = loadPlayerProgramLocked(gen)
        loaded?.sts ?: 0
    }

    /**
     * Fetches a valid signatureTimestamp (> 0). If the first load fails (returns 0),
     * invalidates any stale state and retries loading once so TVHTML5 never sends sts = 0.
     */
    suspend fun getSignatureTimestampOrRetry(): Int {
        val first = getSignatureTimestamp()
        if (first > 0) return first
        invalidate()
        return getSignatureTimestamp()
    }

    suspend fun decipher(rawUrl: String, sp: String, s: String): String? = mutex.withLock {
        val gen = generation.get()
        val existing = cachedProgram
        val program = if (existing != null && existing.generation == gen) {
            existing
        } else {
            loadPlayerProgramLocked(gen)
        } ?: return null

        if (externalEvaluator != null) {
            return externalEvaluator.invoke(program.patchedJs, rawUrl, sp, s)
        }
        val ctx = context ?: return null
        return evalInWebView(ctx, program, rawUrl, sp, s)
    }

    private suspend fun loadPlayerProgramLocked(expectedGen: Long): PlayerProgram? = withContext(Dispatchers.IO) {
        try {
            val client = httpClientProvider()
            val htmlReq = Request.Builder()
                .url("https://www.youtube.com/tv")
                .header("User-Agent", YtmClient.TV_SAMSUNG_USER_AGENT)
                .build()
            val tvHtml = StreamRetryHelper.executeWithTransientRetry(maxRetries = 2) {
                client.newCall(htmlReq).execute().use { r ->
                    if (r.code == 502 || r.code == 503 || r.code == 504) {
                        throw IOException("Transient HTTP " + r.code)
                    }
                    if (!r.isSuccessful) return@executeWithTransientRetry ""
                    r.body?.string().orEmpty()
                }
            }
            if (tvHtml.isEmpty()) return@withContext null

            val jsRel = Regex(""""jsUrl"\s*:\s*"([^"]+)"""").find(tvHtml)?.groupValues?.getOrNull(1)
                ?: Regex("""src="(/s/player/[^"]+\.js)"""").find(tvHtml)?.groupValues?.getOrNull(1)
                ?: return@withContext null
            val jsUrl = if (jsRel.startsWith("http")) jsRel else "https://www.youtube.com$jsRel"

            val jsReq = Request.Builder()
                .url(jsUrl)
                .header("User-Agent", YtmClient.TV_SAMSUNG_USER_AGENT)
                .build()
            val baseJs = StreamRetryHelper.executeWithTransientRetry(maxRetries = 2) {
                client.newCall(jsReq).execute().use { r ->
                    if (r.code == 502 || r.code == 503 || r.code == 504) {
                        throw IOException("Transient HTTP " + r.code)
                    }
                    if (!r.isSuccessful) return@executeWithTransientRetry ""
                    r.body?.string().orEmpty()
                }
            }
            if (baseJs.length < 50_000) return@withContext null

            val sts = Regex("""(?:signatureTimestamp|sts)\s*:\s*(\d{5,})""").find(baseJs)
                ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 20802
            val fnMatch = Regex("""function\s+([a-zA-Z0-9_$]+)\(a,b,c\)\{[^}]{0,140}\.set\("alr","yes"\);c&&\(""")
                .find(baseJs) ?: return@withContext null
            val fnName = fnMatch.groupValues[1]
            val insertAt = fnMatch.range.first

            val hook = """
window.__decipher = function(u,sp,s){
  var r = $fnName(u,sp,s);
  for (var k in r) {
    try {
      if (typeof r[k] === 'function' && r[k].length === 0) {
        var v = r[k]();
        if (typeof v === 'string' && v.indexOf('https://') === 0) {
          return v.replace(/&alr=yes/g, '');
        }
      }
    } catch(e) {}
  }
  return String(r).replace(/&alr=yes/g, '');
};
"""
            val patched = baseJs.substring(0, insertAt) + hook + baseJs.substring(insertAt)
            val prog = PlayerProgram(sts = sts, patchedJs = patched, generation = expectedGen)
            if (generation.get() == expectedGen) {
                cachedProgram = prog
            }
            prog
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (generation.get() == expectedGen) {
                cachedProgram = null
            }
            null
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun evalInWebView(
        ctx: Context,
        program: PlayerProgram,
        rawUrl: String,
        sp: String,
        s: String
    ): String? = withContext(Dispatchers.Main) {
        try {
            if (webViewRendererGone) return@withContext null
            val wv = webView ?: WebView(ctx.applicationContext).also {
                it.settings.javaScriptEnabled = true
                it.settings.domStorageEnabled = false
                it.settings.databaseEnabled = false
                it.settings.cacheMode = WebSettings.LOAD_NO_CACHE
                it.settings.userAgentString = YtmClient.TV_SAMSUNG_USER_AGENT
                it.clearCache(true)
                webView = it
            }
            if (webViewLoadedJs !== program.patchedJs || webViewLoadedGen != program.generation) {
                val ready = CompletableDeferred<Boolean>()
                pendingWebViewAbort = { ready.complete(false) }
                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (!ready.isCompleted) ready.complete(true)
                    }
                    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                        // Android 8+: acknowledge the crashed renderer so it does not kill the app.
                        // Fail closed; do not retry access using another renderer or engine.
                        if (webView === view) {
                            webViewRendererGone = true
                            webView = null
                            webViewLoadedJs = null
                            webViewLoadedGen = -1L
                            pendingWebViewAbort?.invoke()
                            pendingWebViewAbort = null
                        }
                        try { view.destroy() } catch (_: RuntimeException) {}
                        android.util.Log.w("TvJsDecipherer", "WebView renderer unavailable")
                        return true
                    }
                }
                wv.loadDataWithBaseURL(
                    "https://www.youtube.com/tv",
                    "<!doctype html><html><head><script>window._yt_player={};</script></head><body></body></html>",
                    "text/html",
                    "UTF-8",
                    null
                )
                if (!withTimeout(8_000) { ready.await() } || webViewRendererGone) return@withContext null
                val initDone = CompletableDeferred<Boolean>()
                pendingWebViewAbort = { initDone.complete(false) }
                wv.evaluateJavascript("(function(){ " + program.patchedJs + "; return typeof window.__decipher; }).call(window);") { res ->
                    if (!initDone.isCompleted) initDone.complete(res?.contains("function") == true)
                }
                val ok = withTimeout(12_000) { initDone.await() }
                if (!ok || webViewRendererGone) return@withContext null
                webViewLoadedJs = program.patchedJs
                webViewLoadedGen = program.generation
                wv.clearCache(true)
            }

            val callJs = "window.__decipher(" +
                JSONObject.quote(rawUrl) + "," +
                JSONObject.quote(sp.ifBlank { "sig" }) + "," +
                JSONObject.quote(s) + ");"
            val result = CompletableDeferred<String?>()
            pendingWebViewAbort = { result.complete(null) }
            wv.evaluateJavascript(callJs) { raw ->
                if (!result.isCompleted) {
                    var decoded: String? = null
                    try {
                        if (raw != null && raw != "null") {
                            val obj = JSONObject("{\"v\":" + raw + "}")
                            val sVal = obj.optString("v")
                            if (sVal.isNotBlank()) decoded = sVal
                        }
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        decoded = null
                    }
                    result.complete(decoded)
                }
            }
            val value = withTimeout(5_000) { result.await() }
            if (webViewRendererGone) null else value
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            // #29: a local WebView timeout is a client failure, not cancellation of the caller.
            android.util.Log.w("TvJsDecipherer", "WebView decipher timeout: " + (e.message ?: "timeout"))
            null
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            null
        } finally {
            pendingWebViewAbort = null
        }
    }
}
