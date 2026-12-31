package ru.charikov.ytmcar.ytm

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Guest proof-of-origin tokens bound to one anonymous [visitorData] session. */
data class GuestPoToken(
    val visitorData: String,
    /** Token bound to the videoId, sent in the /player request. */
    val playerPoToken: String,
    /** Token bound to visitorData, appended to googlevideo URLs. */
    val streamingPoToken: String
)

/** A loaded BotGuard session able to mint tokens for identifiers. */
interface PoTokenMinter {
    suspend fun mint(identifier: String): String
    fun close()
}

/**
 * Guest PO Token provider. Runs YouTube's BotGuard challenge in a hidden WebView,
 * caches the resulting session in memory and mints tokens bound to visitorData.
 * Every failure degrades to null so playback continues without a token.
 */
class PoTokenProvider(
    private val context: Context?,
    private val httpClientProvider: () -> OkHttpClient,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val minterFactory: (suspend () -> PoTokenMinter)? = null,
    private val visitorFetcher: (suspend () -> String?)? = null
) {
    private class Session(
        val visitorData: String,
        val minter: PoTokenMinter,
        val streamingToken: String,
        val expiresAtMs: Long,
        val generation: Long
    ) {
        val perVideo = object : LinkedHashMap<String, String>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 32
        }
    }

    private val mutex = Mutex()
    private val sessionLock = Any()
    private val visitorMutex = Mutex()
    private val generation = AtomicLong(0L)

    @Volatile private var session: Session? = null
    @Volatile private var visitor: Pair<String, Long>? = null
    @Volatile private var failedUntilMs: Long = 0L
    @Volatile private var closed = false

    /** Anonymous visitorData for guest InnerTube requests (cheap, no WebView). */
    suspend fun visitorData(): String? {
        visitor?.let { (v, at) -> if (clock() - at < TTL_MS) return v }
        return visitorMutex.withLock {
            visitor?.let { (v, at) -> if (clock() - at < TTL_MS) return@withLock v }
            val fetched = try {
                withTimeoutOrNull(VISITOR_TIMEOUT_MS) {
                    if (visitorFetcher != null) visitorFetcher.invoke() else withContext(Dispatchers.IO) { fetchVisitorData() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            fetched?.takeIf { it.isNotBlank() }?.also { visitor = it to clock() }
        }
    }

    /** Returns cached or freshly minted tokens for [videoId], or null when BotGuard is unavailable. */
    suspend fun get(videoId: String): GuestPoToken? {
        if (closed) return null
        if (context == null && minterFactory == null) return null
        if (clock() < failedUntilMs) return null
        return mutex.withLock {
            if (closed || clock() < failedUntilMs) return@withLock null
            val gen = generation.get()
            val result = try {
                withTimeoutOrNull(timeoutMs) { obtainLocked(videoId, gen) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log("PO token failed: " + e.javaClass.simpleName + ": " + e.message.orEmpty().take(120))
                null
            }
            if (result == null && generation.get() == gen && !closed) {
                dropSession()
                failedUntilMs = clock() + FAILURE_COOLDOWN_MS
                log("PO token unavailable; continuing without it")
            }
            result
        }
    }

    private suspend fun obtainLocked(videoId: String, gen: Long): GuestPoToken? {
        var s = session
        if (s != null && (s.generation != gen || clock() >= s.expiresAtMs)) {
            dropSession()
            s = null
        }
        if (s == null) {
            val vd = visitorData() ?: return null
            val minter = minterFactory?.invoke() ?: createWebViewMinter() ?: return null
            val streaming = try {
                minter.mint(vd)
            } catch (e: Throwable) {
                minter.close()
                throw e
            }
            if (streaming.isBlank() || generation.get() != gen || closed) {
                minter.close()
                return null
            }
            val ttl = (minter as? WebViewMinter)?.ttlMs ?: TTL_MS
            s = Session(vd, minter, streaming, clock() + ttl, gen)
            synchronized(sessionLock) {
                if (generation.get() != gen || closed) {
                    minter.close()
                    return null
                }
                session = s
            }
            log("PO token session minted")
        }
        val player = s.perVideo[videoId] ?: s.minter.mint(videoId).also { if (it.isNotBlank()) s.perVideo[videoId] = it }
        if (player.isBlank() || generation.get() != gen) return null
        return GuestPoToken(s.visitorData, player, s.streamingToken)
    }

    /** Drops the cached session (e.g. after a mid-stream 403) so the next [get] mints a new one. */
    fun invalidate() {
        val old = synchronized(sessionLock) {
            generation.incrementAndGet()
            failedUntilMs = 0L
            visitor = null
            session.also { session = null }
        }
        old?.minter?.close()
    }

    fun close() {
        closed = true
        invalidate()
    }

    private fun dropSession() {
        val old = synchronized(sessionLock) { session.also { session = null } }
        old?.minter?.close()
    }

    private fun http(): OkHttpClient = httpClientProvider().newBuilder()
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    private fun fetchVisitorData(): String? {
        val body = JSONObject().put("context", JSONObject().put("client", JSONObject()
            .put("clientName", "WEB").put("clientVersion", "2.20261201.01.00").put("hl", "ru").put("gl", "US")))
        val req = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("User-Agent", YtmClient.WEB_USER_AGENT)
            .header("Origin", "https://www.youtube.com")
            .header("X-YouTube-Client-Name", "1")
            .header("X-YouTube-Client-Version", "2.20261201.01.00")
            .build()
        http().newCall(req).execute().use { r ->
            if (!r.isSuccessful) return null
            return JSONObject(r.body?.string().orEmpty()).optJSONObject("responseContext")?.optString("visitorData")?.takeIf { it.isNotBlank() }
        }
    }

    @Volatile private var botGuardUa: String = YtmClient.WEB_USER_AGENT

    private suspend fun waa(method: String, payload: JSONArray): String = withContext(Dispatchers.IO) {
        check(BOTGUARD_API_KEY.isNotBlank()) { "Media API key unavailable" }
        val req = Request.Builder()
            .url("https://www.youtube.com/api/jnn/v1/$method")
            .post(payload.toString().toRequestBody("application/json+protobuf".toMediaType()))
            .header("User-Agent", botGuardUa)
            .header("Accept", "application/json")
            .header("x-goog-api-key", BOTGUARD_API_KEY)
            .header("x-user-agent", "grpc-web-javascript/0.1")
            .build()
        http().newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IllegalStateException("$method HTTP " + r.code)
            r.body?.string().orEmpty()
        }
    }

    private suspend fun createWebViewMinter(): PoTokenMinter? {
        val ctx = context?.applicationContext ?: return null
        // BotGuard rejects a snapshot whose JavaScript environment contradicts its User-Agent,
        // so the WebView keeps its native UA and the WAA calls use the same one.
        botGuardUa = withContext(Dispatchers.Main) { WebSettings.getDefaultUserAgent(ctx) }.ifBlank { YtmClient.WEB_USER_AGENT }
        val challenge = parseChallenge(waa("Create", JSONArray().put(REQUEST_KEY)))
        val interpreter = challenge.interpreterJs ?: challenge.interpreterUrl?.let { u ->
            withContext(Dispatchers.IO) {
                val url = if (u.startsWith("//")) "https:$u" else u
                http().newCall(Request.Builder().url(url).header("User-Agent", YtmClient.WEB_USER_AGENT).build()).execute().use { r ->
                    if (!r.isSuccessful) throw IllegalStateException("interpreter HTTP " + r.code)
                    r.body?.string().orEmpty()
                }
            }
        } ?: throw IllegalStateException("no BotGuard interpreter")
        val wv = WebViewMinter(ctx)
        try {
            val snapshot = wv.start(interpreter, challenge.program, challenge.globalName)
            val (integrity, ttlSec) = parseIntegrityToken(waa("GenerateIT", JSONArray().put(REQUEST_KEY).put(snapshot)))
            wv.ttlMs = if (ttlSec > 0) minOf(TTL_MS, ttlSec * 1000L) else TTL_MS
            wv.setIntegrity(integrity)
            return wv
        } catch (e: Throwable) {
            wv.close()
            throw e
        }
    }

    private class WebViewMinter(private val ctx: Context) : PoTokenMinter {
        private var webView: WebView? = null
        @Volatile private var destroyed = false
        @Volatile var ttlMs: Long = TTL_MS

        @SuppressLint("SetJavaScriptEnabled")
        suspend fun start(interpreter: String, program: String, globalName: String): String = withContext(Dispatchers.Main) {
            val wv = WebView(ctx)
            webView = wv
            if (destroyed) {
                destroyNow()
                throw IllegalStateException("closed")
            }
            wv.settings.javaScriptEnabled = true
            wv.settings.domStorageEnabled = false
            wv.settings.cacheMode = WebSettings.LOAD_NO_CACHE
            wv.settings.blockNetworkLoads = true
            val ready = CompletableDeferred<Unit>()
            wv.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    if (!ready.isCompleted) ready.complete(Unit)
                }
            }
            wv.loadDataWithBaseURL("https://www.youtube.com/", BOTGUARD_HTML, "text/html", "UTF-8", null)
            ready.await()
            eval("(function(){ try { window.__bgStart(" + JSONObject.quote(interpreter) + "," +
                JSONObject.quote(program) + "," + JSONObject.quote(globalName) + "); return 'ok'; } catch (e) { return 'err:' + e; } })();")
                .let { if (it != "ok") throw IllegalStateException(it.take(120)) }
            while (true) {
                val st = eval("window.__bgState || ''")
                if (st.startsWith("ok:")) return@withContext st.substring(3)
                if (st.startsWith("err:")) throw IllegalStateException(st.take(120))
                delay(100L)
            }
            @Suppress("UNREACHABLE_CODE") ""
        }

        suspend fun setIntegrity(bytes: ByteArray) = withContext(Dispatchers.Main) {
            eval("window.__bgIt = " + toJsUint8(bytes) + "; 'ok';")
            Unit
        }

        override suspend fun mint(identifier: String): String = withContext(Dispatchers.Main) {
            val out = eval("(function(){ try { return Array.prototype.join.call(window.__bgMint(" +
                toJsUint8(identifier.toByteArray(Charsets.UTF_8)) + "), ','); } catch (e) { return 'err:' + e; } })();")
            if (out.isBlank() || out.startsWith("err:")) throw IllegalStateException(out.take(120).ifBlank { "empty token" })
            encodeToken(out)
        }

        private suspend fun eval(js: String): String {
            val wv = webView ?: throw IllegalStateException("WebView closed")
            val d = CompletableDeferred<String>()
            wv.evaluateJavascript(js) { raw ->
                val v = try {
                    if (raw == null || raw == "null") "" else JSONObject("{\"v\":$raw}").optString("v")
                } catch (_: Exception) { "" }
                if (!d.isCompleted) d.complete(v)
            }
            return d.await()
        }

        override fun close() {
            destroyed = true
            if (Looper.myLooper() == Looper.getMainLooper()) destroyNow()
            else Handler(Looper.getMainLooper()).post { destroyNow() }
        }

        private fun destroyNow() {
            val wv = webView ?: return
            webView = null
            try {
                wv.stopLoading()
                wv.webViewClient = WebViewClient()
                wv.loadUrl("about:blank")
                wv.removeAllViews()
                wv.destroy()
            } catch (_: Exception) {}
        }
    }

    data class Challenge(val interpreterJs: String?, val interpreterUrl: String?, val program: String, val globalName: String)

    companion object {
        const val TTL_MS: Long = 6L * 60L * 60L * 1000L
        const val DEFAULT_TIMEOUT_MS: Long = 14_000L
        const val VISITOR_TIMEOUT_MS: Long = 5_000L
        const val FAILURE_COOLDOWN_MS: Long = 5L * 60L * 1000L
        // Public BotGuard web API identifiers used by the YouTube web player.
        private val BOTGUARD_API_KEY = ru.charikov.ytmcar.BuildConfig.MEDIA_API_KEY
        private const val REQUEST_KEY = "O43z0dpjhgX20SCx4KAo"

        private fun log(msg: String) {
            try { Log.i("PoTokenProvider", msg) } catch (_: Throwable) {}
        }

        fun decodeBase64(s: String): ByteArray {
            val norm = s.trim().replace('-', '+').replace('_', '/').replace('.', '=')
            val padded = norm + "=".repeat((4 - norm.length % 4) % 4)
            return Base64.getDecoder().decode(padded)
        }

        fun parseChallenge(raw: String): Challenge {
            val outer = JSONArray(raw)
            val data = if (outer.length() > 1 && outer.opt(1) is String) {
                val bytes = decodeBase64(outer.getString(1))
                JSONArray(String(ByteArray(bytes.size) { (bytes[it] + 97).toByte() }, Charsets.UTF_8))
            } else outer.getJSONArray(0)
            fun firstString(a: JSONArray?): String? {
                if (a == null) return null
                for (i in 0 until a.length()) (a.opt(i) as? String)?.takeIf { it.isNotBlank() }?.let { return it }
                return null
            }
            return Challenge(firstString(data.optJSONArray(1)), firstString(data.optJSONArray(2)), data.getString(4), data.getString(5))
        }

        fun parseIntegrityToken(raw: String): Pair<ByteArray, Long> {
            val a = JSONArray(raw)
            val token = (a.opt(0) as? String)?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("no integrity token (WebView rejected by BotGuard)")
            return decodeBase64(token) to a.optLong(1, 0L)
        }

        fun toJsUint8(bytes: ByteArray): String =
            "new Uint8Array([" + bytes.joinToString(",") { (it.toInt() and 0xFF).toString() } + "])"

        fun encodeToken(csv: String): String {
            val bytes = csv.split(",").map { it.trim().toInt().also { b -> require(b in 0..255) }.toByte() }.toByteArray()
            return Base64.getEncoder().encodeToString(bytes).replace('+', '-').replace('/', '_')
        }

        /** Appends (or replaces) the pot= query parameter on a googlevideo stream URL. */
        fun appendPot(url: String, poToken: String?): String {
            if (poToken.isNullOrBlank() || url.isBlank()) return url
            if (!url.contains("googlevideo.com") || HlsSupport.isHlsUrl(url)) return url
            val cleaned = url.replace(Regex("([?&])pot=[^&]*&?"), "$1").trimEnd('&', '?')
            val sep = if (cleaned.contains('?')) "&" else "?"
            return cleaned + sep + "pot=" + URLEncoder.encode(poToken, "UTF-8")
        }

        /** Adds visitorData and serviceIntegrityDimensions.poToken to a guest /player payload. */
        fun applyToPlayerPayload(payload: JSONObject, visitorData: String?, poToken: String?) {
            if (!visitorData.isNullOrBlank()) {
                payload.optJSONObject("context")?.optJSONObject("client")?.put("visitorData", visitorData)
            }
            if (!poToken.isNullOrBlank()) {
                payload.put("serviceIntegrityDimensions", JSONObject().put("poToken", poToken))
            }
        }

        private const val BOTGUARD_HTML = """<!doctype html><html><head><script>
window.__bgState = '';
window.__bgStart = function (interp, program, name) {
  new Function(interp)();
  var vm = window[name];
  if (!vm || !vm.a) throw new Error('BotGuard VM missing');
  var snap = null;
  var signal = [];
  window.__bgSignal = signal;
  vm.a(program, function (asyncSnap) { snap = asyncSnap; }, true, undefined, function () {}, [[], []]);
  var tries = 0;
  var timer = setInterval(function () {
    if (snap) {
      clearInterval(timer);
      try {
        snap(function (resp) { window.__bgState = 'ok:' + resp; }, [undefined, undefined, signal, undefined]);
      } catch (e) { window.__bgState = 'err:' + e; }
    } else if (++tries > 200) {
      clearInterval(timer);
      window.__bgState = 'err:snapshot timeout';
    }
  }, 25);
};
window.__bgMint = function (id) {
  var getMinter = window.__bgSignal[0];
  if (!getMinter) throw new Error('no minter');
  var mint = getMinter(window.__bgIt);
  if (typeof mint !== 'function') throw new Error('bad minter');
  var out = mint(id);
  if (!(out instanceof Uint8Array)) throw new Error('bad token');
  return out;
};
</script></head><body></body></html>"""
    }
}
