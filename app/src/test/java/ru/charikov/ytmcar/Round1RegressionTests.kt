package ru.charikov.ytmcar

import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Timeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.charikov.ytmcar.media.ChunkedRangeStreamReader
import ru.charikov.ytmcar.player.ModeSwitcherRules
import ru.charikov.ytmcar.player.MusicSourceMode
import ru.charikov.ytmcar.player.PlaylistReturnState
import ru.charikov.ytmcar.video.ResolvedVideoStream
import ru.charikov.ytmcar.video.YtVideoClient
import ru.charikov.ytmcar.vless.WifiConfigServer
import ru.charikov.ytmcar.vless.XrayManager
import ru.charikov.ytmcar.ytm.DeviceAuthManager
import ru.charikov.ytmcar.ytm.YtmTrack
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class Round1RegressionTests {

    private fun fakeCallFactory(handler: (Request) -> Response): Call.Factory =
        Call.Factory { request ->
            object : Call {
                override fun request(): Request = request
                override fun execute(): Response = handler(request)
                override fun enqueue(responseCallback: Callback) {
                    throw UnsupportedOperationException()
                }
                override fun cancel() {}
                override fun isExecuted(): Boolean = false
                override fun isCanceled(): Boolean = false
                override fun timeout(): Timeout = Timeout.NONE
                override fun clone(): Call = this
            }
        }

    // F1: WifiConfigServer requires per-session token on GET/POST and decodes exact UTF-8 byte Content-Length
    @Test
    fun f1_wifiConfigServerEnforcesTokenAndReadsExactUtf8Bytes() {
        val received = AtomicReference<String?>(null)
        val server = WifiConfigServer(
            port = 0,
            onVlessReceived = { received.set(it) },
            onCookiesReceived = {}
        )
        assertTrue("Server should start on ephemeral port", server.start())
        try {
            val port = server.boundPort()
            val token = server.sessionToken
            assertTrue("Session token should be >= 16 hex chars", token.length >= 16)
            assertTrue("Local URL must embed token", server.getLocalUrl().contains("?t=" + token))

            // 1. GET without token -> 403
            val getNoTok = (URL("http://127.0.0.1:$port/").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
            }
            assertEquals(403, getNoTok.responseCode)
            getNoTok.disconnect()

            // 2. GET with valid token -> 200 and contains hidden token field
            val getOk = (URL("http://127.0.0.1:$port/?t=$token").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
            }
            assertEquals(200, getOk.responseCode)
            val html = getOk.inputStream.bufferedReader(Charsets.UTF_8).readText()
            assertTrue(html.contains("name='t' value='$token'"))
            getOk.disconnect()

            // 3. POST without token -> 403 and callback NOT invoked
            val postNoTok = (URL("http://127.0.0.1:$port/vless").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                val body = "vless=vless://abc".toByteArray(Charsets.UTF_8)
                setFixedLengthStreamingMode(body.size)
                outputStream.use { it.write(body) }
            }
            assertEquals(403, postNoTok.responseCode)
            postNoTok.disconnect()
            assertEquals(null, received.get())

            // 4. POST with wrong token -> 403
            val postWrongTok = (URL("http://127.0.0.1:$port/vless").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                val body = "t=wrongtoken&vless=vless://abc".toByteArray(Charsets.UTF_8)
                setFixedLengthStreamingMode(body.size)
                outputStream.use { it.write(body) }
            }
            assertEquals(403, postWrongTok.responseCode)
            postWrongTok.disconnect()
            assertEquals(null, received.get())

            // 5. POST with valid token and multi-byte UTF-8 Cyrillic payload -> 200 and exact string delivered
            val payload = "vless://uuid@host:443#Тест-Кириллица-Ёлка"
            val formStr = "t=" + URLEncoder.encode(token, "UTF-8") +
                "&vless=" + URLEncoder.encode(payload, "UTF-8")
            val bodyBytes = formStr.toByteArray(Charsets.UTF_8)
            val postOk = (URL("http://127.0.0.1:$port/vless").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setFixedLengthStreamingMode(bodyBytes.size)
                outputStream.use { it.write(bodyBytes) }
            }
            assertEquals(200, postOk.responseCode)
            postOk.disconnect()
            assertEquals(payload, received.get())
        } finally {
            server.stop()
        }
    }

    // F3: XrayManager removes active VPN config files on stop/cleanup
    @Test
    fun f3_xrayManagerDeletesActiveConfigFilesOnCleanup() {
        val dir = Files.createTempDirectory("xray-cleanup-test").toFile()
        try {
            val awg = File(dir, "awg_active.conf").apply { writeText("PrivateKey = SECRET") }
            val xray = File(dir, "xray_active.json").apply { writeText("""{"id":"secret"}""") }
            assertTrue(awg.exists())
            assertTrue(xray.exists())

            XrayManager.cleanupActiveConfigFiles(dir)

            assertFalse("awg_active.conf must be deleted", awg.exists())
            assertFalse("xray_active.json must be deleted", xray.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    // F4: YtVideoClient.probeStreamPlayable requires plain GET 200 (never falsely accepts range-only 206)
    @Test
    fun f4_videoProbeRequiresPlainGet200AndRejectsRangeOnly206() {
        val seenRanges = mutableListOf<String?>()
        val mockOkHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                seenRanges.add(req.header("Range"))
                val code = when {
                    req.url.toString().contains("plain200") -> 200
                    req.url.toString().contains("range206") -> 206
                    else -> 403
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("Mock")
                    .body(ByteArray(32) { 1 }.toResponseBody("video/mp4".toMediaType()))
                    .build()
            }
            .build()

        val client = YtVideoClient(
            httpClientProvider = { mockOkHttp },
            oauthTokenProvider = { "" }
        )

        val stream200 = ResolvedVideoStream("720p", 720, "https://example.test/plain200", null, "UA", "VISIONOS")
        val stream206 = ResolvedVideoStream("720p", 720, "https://example.test/range206", null, "UA", "IOS")
        val stream403 = ResolvedVideoStream("720p", 720, "https://example.test/denied403", null, "UA", "IOS")

        assertTrue("Plain GET 200 must pass", client.probeStreamPlayable(stream200))
        assertTrue("HTTP 206 from a bounded Range probe must pass", client.probeStreamPlayable(stream206))
        assertFalse("HTTP 403 must NOT pass plain GET probe", client.probeStreamPlayable(stream403))
        assertTrue("Probe must send bounded Range bytes=0-4095", seenRanges.isNotEmpty() && seenRanges.all { it == "bytes=0-4095" })
    }

    // F6a: HTTP 200 when currentPos > 0 sets totalLength = cl (never currentPos + cl) and skips first currentPos bytes
    @Test
    fun f6_chunkedRangeHandlesHttp200AtNonZeroPosition() {
        val fullPayload = ByteArray(100) { i -> i.toByte() }
        val calls = AtomicInteger(0)
        val factory = fakeCallFactory { req ->
            calls.incrementAndGet()
            // Server ignores Range and returns full entity with HTTP 200 and Content-Length = 100
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Length", fullPayload.size.toString())
                .body(fullPayload.toResponseBody("audio/mp4".toMediaType()))
                .build()
        }

        val reader = ChunkedRangeStreamReader(factory, chunkSizeBytes = 32L)
        try {
            val remainingLen = reader.open("https://example.test/audio", position = 40L)
            assertEquals("Remaining length must be totalLength - currentPos (60), not 100", 60L, remainingLen)

            val out = mutableListOf<Byte>()
            val buf = ByteArray(16)
            while (true) {
                val n = reader.read(buf, 0, buf.size)
                if (n == -1) break
                for (i in 0 until n) out.add(buf[i])
            }
            assertEquals(60, out.size)
            assertArrayEquals(fullPayload.copyOfRange(40, 100), out.toByteArray())
            assertEquals("Should finish after single HTTP 200 response without over-reading", 1, calls.get())
        } finally {
            reader.close()
        }
    }

    // F6b: Empty HTTP 206 response with unknown totalLength terminates cleanly at EOF instead of looping infinitely
    @Test
    fun f6_chunkedRangeStopsOnEmpty206WithUnknownTotalLength() {
        val calls = AtomicInteger(0)
        val factory = fakeCallFactory { req ->
            val n = calls.incrementAndGet()
            if (n > 5) throw IOException("Infinite loop detected!")
            val bodyBytes = if (n == 1) byteArrayOf(10, 20, 30) else ByteArray(0)
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(206)
                .message("Partial Content")
                // Deliberately omit Content-Range so totalLength remains -1L
                .body(bodyBytes.toResponseBody("audio/mp4".toMediaType()))
                .build()
        }

        val reader = ChunkedRangeStreamReader(factory, chunkSizeBytes = 16L)
        try {
            val len = reader.open("https://example.test/empty206", position = 0L)
            assertEquals(-1L, len)

            val out = mutableListOf<Byte>()
            val buf = ByteArray(16)
            while (true) {
                val r = reader.read(buf, 0, buf.size)
                if (r == -1) break
                for (i in 0 until r) out.add(buf[i])
            }
            assertArrayEquals(byteArrayOf(10, 20, 30), out.toByteArray())
            assertEquals("Should stop after second (empty) chunk", 2, calls.get())
        } finally {
            reader.close()
        }
    }

    // F7: Play after cold-start restore preserves TRACK_WAVE and NEW_RELEASES modes
    @Test
    fun f7_playAfterColdStartPreservesGeneratedModes() {
        val state = PlaylistReturnState()
        val lib = listOf(YtmTrack("lib1", "Own Song", "Artist", "", 200))

        state.restoreSession(MusicSourceMode.TRACK_WAVE, lib, 0)
        assertTrue(
            "TRACK_WAVE must pass keepWave=true on Play",
            ModeSwitcherRules.shouldKeepGeneratedModeOnPlay(state.mode)
        )

        state.restoreSession(MusicSourceMode.NEW_RELEASES, lib, 0)
        assertTrue(
            "NEW_RELEASES must pass keepWave=true on Play",
            ModeSwitcherRules.shouldKeepGeneratedModeOnPlay(state.mode)
        )

        state.restoreSession(MusicSourceMode.LIBRARY, emptyList(), 0)
        assertFalse(
            "LIBRARY should pass keepWave=false on Play",
            ModeSwitcherRules.shouldKeepGeneratedModeOnPlay(state.mode)
        )
    }

    // F9: Autoradio in NEW_RELEASES applies NewReleasesContentFilter (drops India/Asia/Latin tracks)
    @Test
    fun f9_autoradioInNewReleasesFiltersIndiaAsiaLatinTracks() {
        val mixed = listOf(
            YtmTrack("en1", "Midnight City", "M83", "Album", 243),
            YtmTrack("ru1", "Ночной город", "Кино", "Альбом", 210),
            YtmTrack("in1", "Tera Yaar Hoon Main", "Arijit Singh", "T-Series", 250),
            YtmTrack("lat1", "Ella Baila Sola", "Peso Pluma", "Corridos Tumbados", 180),
            YtmTrack("kr1", "Supernova", "aespa", "K-Pop", 190)
        )

        val newRelFiltered = ModeSwitcherRules.filterAutoradioForMode(MusicSourceMode.NEW_RELEASES, mixed)
        assertEquals(listOf("en1", "ru1"), newRelFiltered.map { it.videoId })

        val libFiltered = ModeSwitcherRules.filterAutoradioForMode(MusicSourceMode.LIBRARY, mixed)
        assertTrue("LIBRARY must never append external autoradio tracks", libFiltered.isEmpty())
    }

}
