package ru.charikov.ytmcar

import android.app.Service
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.charikov.ytmcar.video.YtVideoClient
import ru.charikov.ytmcar.vless.SystemVpnService
import ru.charikov.ytmcar.ytm.TvJsDecipherer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class Round2RegressionTests {

    // ---------- R2-F1: SystemVpnService TUN blackhole ----------

    @Test
    fun r2f1_shouldStartTunnelOnlyForExplicitStartWhileXrayRunning() {
        assertTrue(SystemVpnService.shouldStartTunnel(SystemVpnService.ACTION_START, true))
        // OS sticky restart delivers a null intent -> never open TUN
        assertFalse(SystemVpnService.shouldStartTunnel(null, true))
        assertFalse(SystemVpnService.shouldStartTunnel(null, false))
        // Explicit stop
        assertFalse(SystemVpnService.shouldStartTunnel(SystemVpnService.ACTION_STOP, true))
        // Xray dead -> never open a TUN pointing at dead 127.0.0.1:10808
        assertFalse(SystemVpnService.shouldStartTunnel(SystemVpnService.ACTION_START, false))
        // Unknown action
        assertFalse(SystemVpnService.shouldStartTunnel("something.else", true))
    }

    @Test
    fun r2f1_serviceIsNeverStickyAndGuardsOnStartCommand() {
        val candidates = listOf(
            "src/main/java/ru/charikov/ytmcar/vless/SystemVpnService.kt",
            "app/src/main/java/ru/charikov/ytmcar/vless/SystemVpnService.kt"
        )
        val src = candidates.map { java.io.File(it) }.first { it.exists() }.readText()
        val code = src.lines().filterNot { it.trim().startsWith("//") || it.trim().startsWith("*") }.joinToString("\n")
        assertFalse("SystemVpnService must not return START_STICKY", Regex("return START_STICKY\\b").containsMatchIn(code))
        assertTrue(code.contains("if (!shouldStartTunnel(intent?.action, XrayManager.isRunning))"))
    }

    @Test
    fun r2f1_failedStartOrProbeStopsActiveSystemTunnel() {
        assertTrue(SystemVpnService.shouldStopTunnelOnXrayFailure(true))
        assertFalse(SystemVpnService.shouldStopTunnelOnXrayFailure(false))
    }

    // ---------- R2-F2: stale TvJsDecipherer in Video mode ----------

    private fun generationOf(d: TvJsDecipherer): Long {
        val f = TvJsDecipherer::class.java.getDeclaredField("generation")
        f.isAccessible = true
        return (f.get(d) as AtomicLong).get()
    }

    private fun bodyOf(req: okhttp3.Request): String {
        val b = req.body ?: return ""
        val buf = Buffer()
        b.writeTo(buf)
        return buf.readUtf8()
    }

    private fun resp(req: okhttp3.Request, code: Int, body: String, type: String = "application/json") =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("mock")
            .body(body.toResponseBody(type.toMediaType()))
            .build()

    @Test
    fun r2f2_tvHtml5Probe403InvalidatesTvDeciphererInVideoResolve() {
        val tvPlayerJson = """
            {"playabilityStatus":{"status":"OK"},
             "streamingData":{"formats":[
               {"itag":18,"url":"https://media.test/tv403video","mimeType":"video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"","height":360,"qualityLabel":"360p"}
             ]}}
        """.trimIndent()
        val tvPlayerHits = AtomicInteger()
        val mock = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.toString()
                when {
                    url.contains("/youtubei/v1/player") -> {
                        val body = bodyOf(req)
                        if (body.contains("TVHTML5")) {
                            tvPlayerHits.incrementAndGet()
                            resp(req, 200, tvPlayerJson)
                        } else {
                            resp(req, 500, "{}")
                        }
                    }
                    url == "https://www.youtube.com/tv" -> resp(req, 200, """{"jsUrl":"/s/player/test/tv-player-ias.js"}""", "text/html")
                    url.contains("/s/player/test/tv-player-ias.js") -> {
                        val stubJs = "/* " + "x".repeat(51_000) + " */ var cfg={signatureTimestamp:20802}; function decFn(a,b,c){a.set(\"alr\",\"yes\");c&&(a.set(b,c));return a;}"
                        resp(req, 200, stubJs, "application/javascript")
                    }
                    url.contains("tv403video") -> resp(req, 403, "denied", "video/mp4")
                    else -> resp(req, 404, "nope", "text/plain")
                }
            }
            .build()

        val dec = TvJsDecipherer(context = null, httpClientProvider = { mock })
        val client = YtVideoClient(
            httpClientProvider = { mock },
            oauthTokenProvider = { "token" },
            decipherer = dec
        )
        val before = generationOf(dec)
        val res = runBlocking { client.resolveVideoStreams("abcdefghijk") }
        assertTrue("All clients fail in this mock", res.isFailure)
        assertTrue("TVHTML5 must have been attempted", tvPlayerHits.get() >= 1)
        assertTrue(
            "TvJsDecipherer.invalidate() must be called after TVHTML5 probe 403",
            generationOf(dec) > before
        )
    }

    @Test
    fun r2f2_nonTvFailureDoesNotInvalidateTvDecipherer() {
        val mock = OkHttpClient.Builder()
            .addInterceptor { chain -> resp(chain.request(), 500, "{}") }
            .build()
        val dec = TvJsDecipherer(context = null, httpClientProvider = { mock })
        val client = YtVideoClient(
            httpClientProvider = { mock },
            oauthTokenProvider = { "" }, // no token -> TVHTML5 skipped
            decipherer = dec
        )
        val before = generationOf(dec)
        val res = runBlocking { client.resolveVideoStreams("abcdefghijk") }
        assertTrue(res.isFailure)
        assertEquals(before, generationOf(dec))
    }

    @Test
    fun r2f2_playbackErrorDecisionMatchesMusicMode() {
        val c = YtVideoClient(httpClientProvider = { OkHttpClient() }, oauthTokenProvider = { "" })
        for (code in listOf(401, 403, 410)) {
            assertTrue(c.shouldInvalidateTvDeciphererOnPlaybackError("TVHTML5", code))
        }
        assertFalse(c.shouldInvalidateTvDeciphererOnPlaybackError("TVHTML5", 500))
        assertFalse(c.shouldInvalidateTvDeciphererOnPlaybackError("TVHTML5", null))
        assertFalse(c.shouldInvalidateTvDeciphererOnPlaybackError("VISIONOS", 403))
        assertFalse(c.shouldInvalidateTvDeciphererOnPlaybackError(null, 403))

        val dec = TvJsDecipherer(context = null, httpClientProvider = { OkHttpClient() })
        val c2 = YtVideoClient(httpClientProvider = { OkHttpClient() }, oauthTokenProvider = { "" }, decipherer = dec)
        val before = generationOf(dec)
        c2.invalidateTvDecipherer()
        assertEquals(before + 1, generationOf(dec))
    }
}
