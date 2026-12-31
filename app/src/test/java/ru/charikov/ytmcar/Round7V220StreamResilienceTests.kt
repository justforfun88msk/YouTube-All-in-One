package ru.charikov.ytmcar

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import ru.charikov.ytmcar.video.YtVideoClient
import ru.charikov.ytmcar.vless.VpnLogBuffer
import ru.charikov.ytmcar.ytm.CookieAuthManager
import ru.charikov.ytmcar.ytm.StreamClient
import ru.charikov.ytmcar.ytm.StreamRetryHelper
import ru.charikov.ytmcar.ytm.TvJsDecipherer
import ru.charikov.ytmcar.ytm.YtmClient
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * v2.20 regression tests for stream resilience behind flagged/anti-bot VPN IPs
 * (e.g. AmneziaWG CONNECT 502, TVHTML5 sts=0 / UNPLAYABLE, LOGIN_REQUIRED on anonymous clients,
 * cookie-backed SAPISIDHASH fallback, and Video VpnLogBuffer diagnostics).
 */
class Round7V220StreamResilienceTests {

    private fun bodyOf(req: Request): String {
        val b = req.body ?: return ""
        val buf = Buffer()
        b.writeTo(buf)
        return buf.readUtf8()
    }

    private fun resp(req: Request, code: Int, body: String, type: String = "application/json"): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("mock")
            .body(body.toResponseBody(type.toMediaType()))
            .build()

    private fun stubTvPlayerJs(sts: Int = 20802): String =
        "/* " + "x".repeat(51_000) + " */ var cfg={signatureTimestamp:$sts}; function decFn(a,b,c){a.set(\"alr\",\"yes\");c&&(a.set(b,c));return a;}"

    private fun generationOf(d: TvJsDecipherer): Long {
        val f = TvJsDecipherer::class.java.getDeclaredField("generation")
        f.isAccessible = true
        return (f.get(d) as AtomicLong).get()
    }

    // ---------- 1. Transient Proxy Error Detection & Retry Helper ----------

    @Test
    fun transientProxyErrorClassification() {
        assertTrue(StreamRetryHelper.isTransientProxyError(IOException("Unexpected response code for CONNECT: 502")))
        assertTrue(StreamRetryHelper.isTransientProxyError(IOException("Unexpected response code for CONNECT: 503")))
        assertTrue(StreamRetryHelper.isTransientProxyError(IOException("Unexpected response code for CONNECT: 504")))
        assertTrue(StreamRetryHelper.isTransientProxyError(IOException("Transient HTTP 502")))
        assertTrue(StreamRetryHelper.isTransientProxyError(SocketTimeoutException("timeout")))
        assertTrue(StreamRetryHelper.isTransientProxyError(ConnectException("Failed to connect")))
        assertTrue(StreamRetryHelper.isTransientProxyError(EOFException("unexpected EOF")))
        assertTrue(StreamRetryHelper.isTransientProxyError(IOException("Connection reset")))
        assertTrue(StreamRetryHelper.isTransientProxyError(RuntimeException("wrapped", IOException("Unexpected response code for CONNECT: 502"))))

        assertFalse(StreamRetryHelper.isTransientProxyError(IllegalArgumentException("bad input")))
        assertFalse(StreamRetryHelper.isTransientProxyError(IOException("HTTP 403 Forbidden")))
        assertFalse(StreamRetryHelper.isTransientProxyError(SecurityException("denied")))
    }

    @Test
    fun executeWithTransientRetryRecoversAfterConnect502() = runBlocking {
        val attempts = AtomicInteger(0)
        val delays = mutableListOf<Long>()
        val result = StreamRetryHelper.executeWithTransientRetry(
            maxRetries = 2,
            backoffMs = longArrayOf(250L, 600L),
            delayFn = { delays.add(it) }
        ) { attempt ->
            attempts.incrementAndGet()
            if (attempt == 0) {
                throw IOException("Unexpected response code for CONNECT: 502")
            }
            "recovered"
        }
        assertEquals("recovered", result)
        assertEquals(2, attempts.get())
        assertEquals(listOf(250L), delays)
    }

    @Test
    fun executeWithTransientRetryStopsImmediatelyOnNonTransientError() = runBlocking {
        val attempts = AtomicInteger(0)
        val delays = mutableListOf<Long>()
        try {
            StreamRetryHelper.executeWithTransientRetry(
                maxRetries = 2,
                backoffMs = longArrayOf(250L, 600L),
                delayFn = { delays.add(it) }
            ) {
                attempts.incrementAndGet()
                throw IllegalStateException("permanent failure")
            }
            fail("Expected IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("permanent failure", e.message)
        }
        assertEquals(1, attempts.get())
        assertTrue(delays.isEmpty())
    }

    @Test
    fun executeWithTransientRetryRespectsMaxRetries() = runBlocking {
        val attempts = AtomicInteger(0)
        val delays = mutableListOf<Long>()
        try {
            StreamRetryHelper.executeWithTransientRetry(
                maxRetries = 2,
                backoffMs = longArrayOf(100L, 200L),
                delayFn = { delays.add(it) }
            ) {
                attempts.incrementAndGet()
                throw IOException("Unexpected response code for CONNECT: 502")
            }
            fail("Expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("502"))
        }
        assertEquals(3, attempts.get()) // 1 initial + 2 retries
        assertEquals(listOf(100L, 200L), delays)
    }

    // ---------- 2. TvJsDecipherer & TVHTML5 sts=0 Guard ----------

    @Test
    fun tvJsDeciphererRetriesOnConnect502AndRecoversSts() = runBlocking {
        val tvHtmlHits = AtomicInteger(0)
        val jsHits = AtomicInteger(0)
        val mock = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                when {
                    url == "https://www.youtube.com/tv" -> {
                        if (tvHtmlHits.incrementAndGet() == 1) {
                            throw IOException("Unexpected response code for CONNECT: 502")
                        }
                        resp(req, 200, """{"jsUrl":"/s/player/abc/tv-player-ias.js"}""", "text/html")
                    }
                    url.contains("tv-player-ias.js") -> {
                        if (jsHits.incrementAndGet() == 1) {
                            throw IOException("Unexpected response code for CONNECT: 502")
                        }
                        resp(req, 200, stubTvPlayerJs(20815), "application/javascript")
                    }
                    else -> resp(req, 404, "not found", "text/plain")
                }
            }
            .build()

        val dec = TvJsDecipherer(context = null, httpClientProvider = { mock })
        val sts = dec.getSignatureTimestampOrRetry()
        assertEquals(20815, sts)
        assertEquals(2, tvHtmlHits.get())
        assertEquals(2, jsHits.get())
    }

    @Test
    fun tvHtml5NeverSendsStsZeroInMusicOrVideo() = runBlocking {
        val tvPlayerCalls = AtomicInteger(0)
        val tvHtmlCalls = AtomicInteger(0)
        val mock = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                when {
                    url == "https://www.youtube.com/tv" -> {
                        tvHtmlCalls.incrementAndGet()
                        resp(req, 404, "unavailable", "text/html")
                    }
                    url.contains("/youtubei/v1/player") -> {
                        val body = bodyOf(req)
                        if (body.contains("TVHTML5")) {
                            tvPlayerCalls.incrementAndGet()
                        }
                        resp(req, 200, """{"playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"bot"}}""")
                    }
                    else -> resp(req, 404, "nope", "text/plain")
                }
            }
            .build()

        val dec = TvJsDecipherer(context = null, httpClientProvider = { mock })
        val ytm = YtmClient(
            cookieProvider = { "" },
            oauthTokenProvider = { "tok" },
            decipherer = dec,
            httpClientOverride = { mock }
        )
        val musicRes = ytm.resolveStreamCandidates("abcdefghijk")
        assertTrue(musicRes.isFailure)
        assertEquals("TVHTML5 must never send player request with sts=0", 0, tvPlayerCalls.get())
        assertTrue("TvJsDecipherer should have retried loading /tv", tvHtmlCalls.get() >= 2)
        assertTrue(musicRes.exceptionOrNull()?.message.orEmpty().contains("sts=0"))

        val videoClient = YtVideoClient(
            httpClientProvider = { mock },
            oauthTokenProvider = { "tok" },
            decipherer = dec
        )
        val videoRes = videoClient.resolveVideoStreams("abcdefghijk")
        assertTrue(videoRes.isFailure)
        assertEquals("Video TVHTML5 must never send player request with sts=0", 0, tvPlayerCalls.get())
        assertTrue(videoRes.exceptionOrNull()?.message.orEmpty().contains("sts=0"))
    }

    // ---------- 3. TVHTML5 gl="US", visitorData & UNPLAYABLE Invalidate + Retry ----------

    @Test
    fun musicTvHtml5UsesGlUsAndInvalidatesAndRetriesOnceOnUnplayable() = runBlocking {
        val tvAttempt = AtomicInteger(0)
        val refreshCount = AtomicInteger(0)
        val seenVisitorOnRetry = mutableListOf<String>()
        val seenGl = mutableListOf<String>()
        val seenAuth = mutableListOf<String>()

        val mock = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                when {
                    url == "https://www.youtube.com/tv" ->
                        resp(req, 200, """{"jsUrl":"/s/player/v1/tv-player-ias.js"}""", "text/html")
                    url.contains("tv-player-ias.js") ->
                        resp(req, 200, stubTvPlayerJs(20820), "application/javascript")
                    url.contains("/youtubei/v1/player") -> {
                        val body = JSONObject(bodyOf(req))
                        val clientObj = body.getJSONObject("context").getJSONObject("client")
                        val clientName = clientObj.getString("clientName")
                        if (clientName == "TVHTML5") {
                            seenGl.add(clientObj.optString("gl"))
                            seenAuth.add(req.header("Authorization").orEmpty())
                            val vd = clientObj.optString("visitorData")
                            if (vd.isNotEmpty()) seenVisitorOnRetry.add(vd)
                            val n = tvAttempt.incrementAndGet()
                            if (n == 1) {
                                resp(
                                    req,
                                    200,
                                    """{"responseContext":{"visitorData":"VISITOR_123"},"playabilityStatus":{"status":"UNPLAYABLE","reason":"Необходимо перезагрузить страницу."}}"""
                                )
                            } else {
                                resp(
                                    req,
                                    200,
                                    """{"playabilityStatus":{"status":"OK"},"streamingData":{"adaptiveFormats":[{"itag":251,"url":"https://media.test/audio251","mimeType":"audio/webm; codecs=\"opus\"","bitrate":140000,"contentLength":"1000000"}]}}"""
                                )
                            }
                        } else {
                            resp(req, 200, """{"playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"bot"}}""")
                        }
                    }
                    url == "https://media.test/audio251" -> resp(req, 200, "audio-bytes", "audio/webm")
                    else -> resp(req, 404, "nope", "text/plain")
                }
            }
            .build()

        val dec = TvJsDecipherer(
            context = null,
            httpClientProvider = { mock },
            externalEvaluator = { _, rawUrl, _, _ -> rawUrl }
        )
        val ytm = YtmClient(
            cookieProvider = { "" },
            oauthTokenProvider = { "initial-token" },
            tokenRefresher = {
                if (refreshCount.incrementAndGet() >= 2) "refreshed-token" else "initial-token"
            },
            decipherer = dec,
            httpClientOverride = { mock }
        )

        val genBefore = generationOf(dec)
        val res = ytm.resolveStreamCandidates("abcdefghijk")
        assertTrue("TVHTML5 retry after UNPLAYABLE should succeed", res.isSuccess)
        assertEquals(2, tvAttempt.get())
        assertTrue("decipherer.invalidate() must be triggered on UNPLAYABLE", generationOf(dec) > genBefore)
        assertEquals(listOf("US", "US"), seenGl)
        assertEquals(listOf("VISITOR_123"), seenVisitorOnRetry)
        assertEquals("Bearer refreshed-token", seenAuth.last())
        assertEquals(StreamClient.TVHTML5, ytm.lastWorkingClient)
    }

    @Test
    fun videoTvHtml5InvalidatesAndRetriesOnceOnUnplayableWithoutInfiniteLoop() = runBlocking {
        val tvAttempt = AtomicInteger(0)
        val embeddedAttempt = AtomicInteger(0)
        val seenGl = mutableListOf<String>()

        val mock = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                when {
                    url == "https://www.youtube.com/tv" ->
                        resp(req, 200, """{"jsUrl":"/s/player/v2/tv-player-ias.js"}""", "text/html")
                    url.contains("tv-player-ias.js") ->
                        resp(req, 200, stubTvPlayerJs(20821), "application/javascript")
                    url.contains("/youtubei/v1/player") -> {
                        val body = JSONObject(bodyOf(req))
                        val clientObj = body.getJSONObject("context").getJSONObject("client")
                        val clientName = clientObj.getString("clientName")
                        when (clientName) {
                            "TVHTML5" -> {
                                seenGl.add(clientObj.optString("gl"))
                                tvAttempt.incrementAndGet()
                                resp(
                                    req,
                                    200,
                                    """{"responseContext":{"visitorData":"VID_VISITOR"},"playabilityStatus":{"status":"UNPLAYABLE","reason":"Please reload the page"}}"""
                                )
                            }
                            "TVHTML5_SIMPLY_EMBEDDED_PLAYER" -> {
                                embeddedAttempt.incrementAndGet()
                                resp(
                                    req,
                                    200,
                                    """{"playabilityStatus":{"status":"OK"},"streamingData":{"formats":[{"itag":22,"url":"https://media.test/emb720.mp4","mimeType":"video/mp4; codecs=\"avc1.64001F, mp4a.40.2\"","height":720,"qualityLabel":"720p"}]}}"""
                                )
                            }
                            else -> resp(req, 200, """{"playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"bot"}}""")
                        }
                    }
                    url == "https://media.test/emb720.mp4" -> resp(req, 200, "video-bytes", "video/mp4")
                    else -> resp(req, 404, "nope", "text/plain")
                }
            }
            .build()

        val dec = TvJsDecipherer(
            context = null,
            httpClientProvider = { mock },
            externalEvaluator = { _, rawUrl, _, _ -> rawUrl }
        )
        val videoClient = YtVideoClient(
            httpClientProvider = { mock },
            oauthTokenProvider = { "tok" },
            decipherer = dec
        )

        val genBefore = generationOf(dec)
        val res = videoClient.resolveVideoStreams("abcdefghijk")
        assertTrue("TVHTML5_SIMPLY_EMBEDDED_PLAYER fallback should succeed", res.isSuccess)
        assertEquals("TVHTML5 must be tried exactly twice (initial + 1 retry), never infinite-loop", 2, tvAttempt.get())
        assertEquals(1, embeddedAttempt.get())
        assertTrue(generationOf(dec) > genBefore)
        assertEquals(listOf("US", "US"), seenGl)
    }

    // ---------- 4. Authenticated Fallback Ordering & Cookie SAPISIDHASH Headers ----------

    @Test
    fun authenticatedFallbackOrderingWithCookiesAndWithoutOAuth() {
        val musicWithCookiesOnly = YtmClient.orderedStreamClients(
            lastWorking = null,
            hasTvAuth = false,
            hasCookies = true
        )
        assertEquals(
            listOf(
                StreamClient.VISIONOS,
                StreamClient.TVHTML5,
                StreamClient.ANDROID_VR,
                StreamClient.IOS,
                StreamClient.WEB_COOKIES
            ),
            musicWithCookiesOnly
        )

        val videoWithCookiesOnly = YtVideoClient.orderedVideoClients(
            hasTvAuth = false,
            hasCookies = true
        )
        assertEquals(
            listOf("VISIONOS", "TVHTML5", "ANDROID_VR", "IOS", "WEB_COOKIES"),
            videoWithCookiesOnly
        )

        val videoWithOAuthOnly = YtVideoClient.orderedVideoClients(
            hasTvAuth = true,
            hasCookies = false
        )
        assertEquals(
            listOf("VISIONOS", "TVHTML5", "ANDROID_VR", "IOS"),
            videoWithOAuthOnly
        )
    }

    @Test
    fun cookieAuthHeadersAttachSapisidHashAndOrigin() {
        val raw = "SAPISID=test_sapisid_value; SID=test_sid"
        val ytHeaders = CookieAuthManager.buildCookieAuthHeaders(
            rawCookies = raw,
            origin = CookieAuthManager.YOUTUBE_ORIGIN,
            timestampSec = 1700000000L
        )
        assertEquals("SAPISID=test_sapisid_value; SID=test_sid", ytHeaders["Cookie"])
        assertEquals("https://www.youtube.com", ytHeaders["Origin"])
        assertEquals("https://www.youtube.com", ytHeaders["X-Origin"])
        val auth = ytHeaders["Authorization"].orEmpty()
        assertTrue("Expected SAPISIDHASH header, got: $auth", auth.startsWith("SAPISIDHASH 1700000000_"))
        assertTrue(auth.matches(Regex("^SAPISIDHASH 1700000000_[0-9a-f]{40}$")))

        val musicHeaders = CookieAuthManager.buildCookieAuthHeaders(
            rawCookies = raw,
            origin = CookieAuthManager.MUSIC_ORIGIN,
            timestampSec = 1700000000L
        )
        assertNotEquals(
            "SAPISIDHASH must differ between youtube.com and music.youtube.com origins",
            ytHeaders["Authorization"],
            musicHeaders["Authorization"]
        )
    }

    @Test
    fun cookieAuthenticatedFallbackSucceedsWhenAnonymousClientsReturnLoginRequired() = runBlocking {
        val seenMusicCookieAuth = mutableListOf<Map<String, String>>()
        val seenVideoCookieAuth = mutableListOf<Map<String, String>>()
        val mock = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                when {
                    url.contains("/youtubei/v1/player") -> {
                        val body = JSONObject(bodyOf(req))
                        val clientName = body.getJSONObject("context").getJSONObject("client").getString("clientName")
                        when (clientName) {
                            "WEB_REMIX" -> {
                                seenMusicCookieAuth.add(
                                    mapOf(
                                        "Cookie" to req.header("Cookie").orEmpty(),
                                        "Authorization" to req.header("Authorization").orEmpty(),
                                        "Origin" to req.header("Origin").orEmpty(),
                                        "X-Origin" to req.header("X-Origin").orEmpty()
                                    )
                                )
                                resp(
                                    req,
                                    200,
                                    """{"playabilityStatus":{"status":"OK"},"streamingData":{"adaptiveFormats":[{"itag":251,"url":"https://media.test/cookie_audio","mimeType":"audio/webm; codecs=\"opus\"","bitrate":130000,"contentLength":"500000"}]}}"""
                                )
                            }
                            "WEB" -> {
                                seenVideoCookieAuth.add(
                                    mapOf(
                                        "Cookie" to req.header("Cookie").orEmpty(),
                                        "Authorization" to req.header("Authorization").orEmpty(),
                                        "Origin" to req.header("Origin").orEmpty(),
                                        "X-Origin" to req.header("X-Origin").orEmpty()
                                    )
                                )
                                resp(
                                    req,
                                    200,
                                    """{"playabilityStatus":{"status":"OK"},"streamingData":{"formats":[{"itag":18,"url":"https://media.test/cookie_video.mp4","mimeType":"video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"","height":360,"qualityLabel":"360p"}]}}"""
                                )
                            }
                            else -> resp(req, 200, """{"playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"Войдите в аккаунт, чтобы подтвердить, что вы не бот"}}""")
                        }
                    }
                    url == "https://media.test/cookie_audio" -> resp(req, 200, "audio", "audio/webm")
                    url == "https://media.test/cookie_video.mp4" -> resp(req, 200, "video", "video/mp4")
                    else -> resp(req, 404, "nope", "text/plain")
                }
            }
            .build()

        val testCookies = "SAPISID=my_sapisid_123; SID=my_sid_456"

        val ytm = YtmClient(
            cookieProvider = { testCookies },
            oauthTokenProvider = { "" },
            decipherer = null,
            httpClientOverride = { mock }
        )
        ytm.lastWorkingClient = StreamClient.VISIONOS // previously sticky, now failing with LOGIN_REQUIRED
        val musicRes = ytm.resolveStreamCandidates("abcdefghijk")
        assertTrue("WEB_COOKIES fallback must succeed for music", musicRes.isSuccess)
        assertEquals(StreamClient.WEB_COOKIES, ytm.lastWorkingClient)
        assertEquals(1, seenMusicCookieAuth.size)
        assertTrue(seenMusicCookieAuth[0]["Cookie"]!!.contains("SAPISID=my_sapisid_123"))
        assertTrue(seenMusicCookieAuth[0]["Authorization"]!!.startsWith("SAPISIDHASH "))
        assertEquals("https://music.youtube.com", seenMusicCookieAuth[0]["Origin"])
        assertEquals("https://music.youtube.com", seenMusicCookieAuth[0]["X-Origin"])

        val videoClient = YtVideoClient(
            httpClientProvider = { mock },
            oauthTokenProvider = { "" },
            decipherer = null,
            cookieProvider = { testCookies }
        )
        val videoRes = videoClient.resolveVideoStreams("abcdefghijk")
        assertTrue("WEB_COOKIES fallback must succeed for video", videoRes.isSuccess)
        assertEquals(1, seenVideoCookieAuth.size)
        assertTrue(seenVideoCookieAuth[0]["Cookie"]!!.contains("SAPISID=my_sapisid_123"))
        assertTrue(seenVideoCookieAuth[0]["Authorization"]!!.startsWith("SAPISIDHASH "))
        assertEquals("https://www.youtube.com", seenVideoCookieAuth[0]["Origin"])
        assertEquals("https://www.youtube.com", seenVideoCookieAuth[0]["X-Origin"])
    }

    // ---------- 5. Video Stream Failure Logging to VpnLogBuffer ----------

    @Test
    fun videoResolveLogsClientErrorsToVpnLogBuffer() = runBlocking {
        VpnLogBuffer.clear()
        val mock = OkHttpClient.Builder()
            .addInterceptor { chain ->
                resp(
                    chain.request(),
                    200,
                    """{"playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"Confirm not a bot"}}"""
                )
            }
            .build()

        val videoClient = YtVideoClient(
            httpClientProvider = { mock },
            oauthTokenProvider = { "" },
            decipherer = null
        )
        val res = videoClient.resolveVideoStreams("abcdefghijk")
        assertTrue(res.isFailure)
        val logs = VpnLogBuffer.asText()
        assertTrue("Expected Video stream fail [VISIONOS] in VpnLogBuffer, got:\n$logs", logs.contains("Video stream fail [VISIONOS]: LOGIN_REQUIRED"))
        assertTrue("Expected Video stream fail [ANDROID_VR] in VpnLogBuffer", logs.contains("Video stream fail [ANDROID_VR]: LOGIN_REQUIRED"))
        assertTrue("Expected Video stream fail [IOS] in VpnLogBuffer", logs.contains("Video stream fail [IOS]: LOGIN_REQUIRED"))
    }
}
