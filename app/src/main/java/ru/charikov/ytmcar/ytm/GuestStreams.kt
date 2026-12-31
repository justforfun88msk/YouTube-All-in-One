package ru.charikov.ytmcar.ytm

import kotlinx.coroutines.CancellationException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** InnerTube client definitions and deep stream probing used only in guest (logged-out) mode. */
object GuestStreams {
    data class Client(
        val name: String,
        val id: Int,
        val version: String,
        val userAgent: String,
        val extra: Map<String, Any> = emptyMap(),
        val usesPoToken: Boolean = false,
        val needsDecipher: Boolean = false,
        val embedded: Boolean = false
    )

    const val MWEB_USER_AGENT = "Mozilla/5.0 (iPad; CPU OS 16_7_10 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.6 Mobile/15E148 Safari/604.1,gzip(gfe)"

    val CLIENTS: Map<String, Client> = listOf(
        Client("VISIONOS", 101, "1.02", YtmClient.VISIONOS_USER_AGENT, mapOf(
            "deviceMake" to "Apple", "deviceModel" to "RealityDevice17,1", "osName" to "visionOS", "osVersion" to "26.5.23O471")),
        Client("ANDROID_VR", 28, "1.65.10", YtmClient.ANDROID_VR_USER_AGENT, mapOf(
            "deviceMake" to "Oculus", "deviceModel" to "Quest 3", "androidSdkVersion" to 32, "osName" to "Android", "osVersion" to "12L")),
        Client("IOS", 5, "20.10.4", YtmClient.IOS_USER_AGENT, mapOf(
            "deviceMake" to "Apple", "deviceModel" to "iPhone16,2", "osName" to "iPhone", "osVersion" to "18.3.2.22D82"), usesPoToken = true),
        Client("TVHTML5_SIMPLY", 75, "1.0", YtmClient.TV_SAMSUNG_USER_AGENT, usesPoToken = true, needsDecipher = true),
        Client("TVHTML5_SIMPLY_EMBEDDED_PLAYER", 85, "2.0", YtmClient.TV_SAMSUNG_USER_AGENT, needsDecipher = true, embedded = true),
        Client("MWEB", 2, "2.20261201.01.00", MWEB_USER_AGENT, usesPoToken = true, needsDecipher = true),
        Client("WEB", 1, "2.20261201.01.00", YtmClient.WEB_USER_AGENT, usesPoToken = true, needsDecipher = true),
        Client("TVHTML5", 7, "5.20260707", YtmClient.TV_SAMSUNG_USER_AGENT, usesPoToken = true, needsDecipher = true)
    ).associateBy { it.name }

    /**
     * Guest fallback order. VISIONOS leads because it often serves full-length streams and HLS
     * without any JS. TVHTML5_SIMPLY follows: its adaptive streams are accepted by googlevideo
     * when the visitorData-bound PO token is appended. The remaining clients follow.
     */
    val ORDER = listOf("VISIONOS", "TVHTML5_SIMPLY", "ANDROID_VR", "IOS", "MWEB", "TVHTML5_SIMPLY_EMBEDDED_PLAYER", "WEB", "TVHTML5")

    fun order(lastWorking: String?, excluded: Set<String>, hasDecipherer: Boolean): List<String> {
        val ex = excluded.map { YtmClient.baseClientName(it) }.toSet()
        val list = ORDER.filter { it !in ex && (hasDecipherer || CLIENTS[it]?.needsDecipher == false) }.toMutableList()
        if (lastWorking != null && list.remove(lastWorking)) list.add(0, lastWorking)
        return list
    }

    /**
     * Recovery order: other clients first, then the previously failed ones with a fresh URL/token.
     */
    fun recoveryOrder(lastWorking: String?, excluded: Set<String>, hasDecipherer: Boolean): List<String> {
        val primary = order(lastWorking, excluded, hasDecipherer)
        if (excluded.isEmpty()) return primary
        val failed = order(null, emptySet(), hasDecipherer).filter { it !in primary }
        return primary.take(2) + failed + primary.drop(2)
    }

    /** VISIONOS is cheap and its failures are often transient, so it gets one immediate retry. */
    fun attempts(order: List<String>): List<String> =
        order.flatMap { if (it == "VISIONOS") listOf(it, it) else listOf(it) }

    fun payload(c: Client, videoId: String, visitorData: String?, poToken: String?, sts: Int): JSONObject {
        val client = JSONObject().put("clientName", c.name).put("clientVersion", c.version).put("hl", "ru").put("gl", "US")
        for ((k, v) in c.extra) client.put(k, v)
        if (c.needsDecipher) client.put("userAgent", c.userAgent)
        val ctx = JSONObject().put("client", client)
        if (c.embedded) ctx.put("thirdParty", JSONObject().put("embedUrl", "https://www.youtube.com/"))
        val p = JSONObject().put("videoId", videoId).put("contentCheckOk", true).put("racyCheckOk", true).put("context", ctx)
        if (c.needsDecipher && sts > 0) {
            p.put("playbackContext", JSONObject().put("contentPlaybackContext",
                JSONObject().put("signatureTimestamp", sts).put("html5Preference", "HTML5_PREF_WANTS")))
        }
        PoTokenProvider.applyToPlayerPayload(p, visitorData, if (c.usesPoToken) poToken else null)
        return p
    }

    fun request(c: Client, payload: JSONObject, visitorData: String?): Request {
        val b = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("User-Agent", c.userAgent)
            .header("Origin", "https://www.youtube.com")
            .header("X-YouTube-Client-Name", c.id.toString())
            .header("X-YouTube-Client-Version", c.version)
        if (!visitorData.isNullOrBlank()) b.header("X-Goog-Visitor-Id", visitorData)
        return b.build()
    }

    data class Fetched(val root: JSONObject?, val error: String?, val pot: String?)

    suspend fun fetch(
        http: OkHttpClient,
        name: String,
        videoId: String,
        provider: PoTokenProvider?,
        decipherer: TvJsDecipherer?
    ): Fetched {
        val c = CLIENTS[name] ?: return Fetched(null, "$name unknown", null)
        val sts = if (c.needsDecipher) {
            val s = decipherer?.getSignatureTimestamp() ?: 0
            if (s <= 0) return Fetched(null, "$name player JS unavailable", null)
            s
        } else 0
        val token = if (c.usesPoToken) provider?.get(videoId) else null
        val visitor = token?.visitorData ?: provider?.visitorData()
        val req = request(c, payload(c, videoId, visitor, token?.playerPoToken, sts), visitor)
        suspend fun once(): Pair<Int, String> = StreamRetryHelper.executeWithTransientRetry(maxRetries = 1) {
            http.newCall(req).execute().use { r ->
                if (r.code == 502 || r.code == 503 || r.code == 504) throw java.io.IOException("Transient HTTP " + r.code + " ($name)")
                r.code to r.body?.string().orEmpty()
            }
        }
        val (code, body) = once()
        if (code !in 200..299) return Fetched(null, "$name HTTP $code", null)
        var root = JSONObject(body)
        // The PO-token client is the most reliable guest path; one retry covers a flaky bot check.
        if (name == "TVHTML5_SIMPLY" && root.optJSONObject("streamingData") == null &&
            root.optJSONObject("playabilityStatus")?.optString("status") in setOf("UNPLAYABLE", "LOGIN_REQUIRED")) {
            val (c2, b2) = once()
            if (c2 in 200..299) root = JSONObject(b2)
        }
        return Fetched(root, null, token?.streamingPoToken)
    }

    /** Resolves a format's URL, applying the player JS signature/n transform when needed. */
    suspend fun formatUrl(f: JSONObject, decipherer: TvJsDecipherer?): String {
        val direct = f.optString("url")
        if (direct.isNotBlank()) return if (decipherer != null) decipherer.decipher(direct, "", "") ?: direct else direct
        val cipher = f.optString("signatureCipher").ifBlank { f.optString("cipher") }
        if (cipher.isBlank() || decipherer == null) return ""
        val q = cipher.split("&").associate { kv ->
            val i = kv.indexOf('=')
            if (i > 0) kv.substring(0, i) to java.net.URLDecoder.decode(kv.substring(i + 1), "UTF-8") else kv to ""
        }
        val raw = q["url"] ?: return ""
        val s = q["s"] ?: return ""
        return decipherer.decipher(raw, q["sp"]?.ifBlank { "sig" } ?: "sig", s).orEmpty()
    }

    /** Muxed progressive format (itag 18), which YouTube often serves to guests without a PO token. */
    fun muxedFormat(sd: JSONObject): JSONObject? {
        val a = sd.optJSONArray("formats") ?: return null
        for (i in 0 until a.length()) {
            val f = a.optJSONObject(i) ?: continue
            if (f.optString("mimeType").startsWith("video/mp4") &&
                (f.optString("url").isNotBlank() || f.optString("signatureCipher").isNotBlank())) return f
        }
        return null
    }

    fun isMuxedUrl(url: String): Boolean = url.contains("mime=video%2Fmp4") || url.contains("mime=video/mp4")

    fun contentLengthOf(url: String, known: Long = -1L): Long {
        if (known > 0L) return known
        return Regex("[?&]clen=(\\d+)").find(url)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
    }

    /**
     * Byte ranges checked for a guest stream. YouTube often serves the first ~0.5-1 MB of an
     * anonymous stream and rejects everything after it, so a range near the end is required.
     */
    fun probeRanges(length: Long): List<LongRange> {
        val first = 0L..(if (length > 0) minOf(length, 65_536L) - 1 else 65_535L)
        if (length <= 65_536L) return listOf(first)
        val start = maxOf(65_536L, length - 65_536L)
        return listOf(first, start..(length - 1))
    }

    /** Null when every probe range is served; otherwise the failure reason. */
    fun deepProbe(http: OkHttpClient, url: String, ua: String, knownLength: Long = -1L): String? {
        var length = contentLengthOf(url, knownLength)
        val (err, total) = range(http, url, ua, probeRanges(length).first())
        if (err != null) return err
        if (length <= 0L) length = total
        val ranges = probeRanges(length)
        for (r in ranges.drop(1)) {
            range(http, url, ua, r).first?.let { return it }
        }
        return null
    }

    private fun range(http: OkHttpClient, url: String, ua: String, r: LongRange): Pair<String?, Long> {
        val first = rangeOnce(http, url, ua, r)
        // A single 403 can be transient on rotating-egress networks; confirm before rejecting.
        return if (first.first == "Поток вернул HTTP 403" && (url.contains("&pot=") || isMuxedUrl(url))) rangeOnce(http, url, ua, r) else first
    }

    private fun rangeOnce(http: OkHttpClient, url: String, ua: String, r: LongRange): Pair<String?, Long> = try {
        val req = Request.Builder().url(url)
            .header("User-Agent", ua)
            .header("Accept-Encoding", "identity")
            .header("Range", "bytes=" + r.first + "-" + r.last)
            .build()
        http.newCall(req).execute().use { resp ->
            if (resp.code != 200 && resp.code != 206) return ("Поток вернул HTTP " + resp.code) to -1L
            val n = resp.body?.byteStream()?.read(ByteArray(4096)) ?: 0
            if (n <= 0) return ("Поток вернул пустой ответ (HTTP " + resp.code + ")") to -1L
            null to ru.charikov.ytmcar.media.ChunkedRangeHelper.parseTotalLengthFromContentRange(resp.header("Content-Range"))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        (e.javaClass.simpleName + ": " + (e.message ?: "сетевая ошибка")).take(90) to -1L
    }

    fun log(msg: String) {
        try { android.util.Log.i("GuestStream", msg) } catch (_: Throwable) {}
    }
}
