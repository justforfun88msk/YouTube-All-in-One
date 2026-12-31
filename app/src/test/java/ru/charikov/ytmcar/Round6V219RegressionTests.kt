package ru.charikov.ytmcar

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import ru.charikov.ytmcar.media.AudioFocusPolicy
import ru.charikov.ytmcar.media.PlaybackMode
import ru.charikov.ytmcar.media.PlaybackModeCoordinator
import ru.charikov.ytmcar.vless.NetworkDebouncePolicy
import ru.charikov.ytmcar.vless.SystemVpnService
import ru.charikov.ytmcar.vless.VlessParser
import ru.charikov.ytmcar.vless.WifiConfigServer
import ru.charikov.ytmcar.ytm.CookieAuthManager
import ru.charikov.ytmcar.ytm.YtmClient
import ru.charikov.ytmcar.ytm.YtmTrack
import java.io.File
import java.net.Socket
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger

/**
 * v2.19 regression tests covering full liked-library pagination (1,356+ tracks)
 * and all 13 high-impact code review findings (#05, #06, #07, #09, #10, #11, #12,
 * #13, #15, #19, #21, #23, #24, #25).
 */
class Round6V219RegressionTests {

    private fun src(rel: String): String {
        val candidates = listOf(
            File("src/main/java/ru/charikov/ytmcar/$rel"),
            File("app/src/main/java/ru/charikov/ytmcar/$rel")
        )
        return candidates.first { it.exists() }.readText(Charsets.UTF_8)
    }

    // ---------- A: Full YouTube Music Library Pagination (1,356+ tracks) ----------

    @Test
    fun a_likedLibraryDefaultsAllowFullPagination() {
        assertTrue(YtmClient.defaultLibraryTargetCount("FEmusic_liked_videos") >= 5000)
        assertTrue(YtmClient.defaultLibraryMaxPages("FEmusic_liked_videos") >= 40)
        // Non-liked browse tabs stay conservatively bounded.
        assertEquals(200, YtmClient.defaultLibraryTargetCount("FEmusic_history"))
        assertEquals(6, YtmClient.defaultLibraryMaxPages("FEmusic_history"))
    }

    @Test
    fun a_paginateUniqueLoadsAll1356TracksAcross7PagesAndDeduplicates() = runBlocking {
        fun makeBatch(start: Int, count: Int): List<YtmTrack> =
            (start until start + count).map { i -> YtmTrack("vid_$i", "Song $i", "Artist", "", 180, "") }

        val pages = mapOf(
            "c2" to (makeBatch(200, 200) to "c3"),
            "c3" to (makeBatch(400, 200) to "c4"),
            "c4" to (makeBatch(600, 200) to "c5"),
            "c5" to (makeBatch(800, 200) to "c6"),
            "c6" to (makeBatch(1000, 200) to "c7"),
            // Include 4 duplicates from earlier pages + 156 unique tracks
            "c7" to ((makeBatch(0, 4) + makeBatch(1200, 156)) to null)
        )
        val result = YtmClient.paginateUnique(
            firstBatch = makeBatch(0, 200),
            firstContinuation = "c2",
            targetCount = YtmClient.LIKED_LIBRARY_TARGET_COUNT,
            maxPages = YtmClient.LIKED_LIBRARY_MAX_PAGES,
            idSelector = { it.videoId },
            fetchNextPage = { cont -> pages[cont] }
        )
        assertEquals(1356, result.size)
        assertEquals("vid_0", result.first().videoId)
        assertEquals("vid_1355", result.last().videoId)
        assertEquals(1356, result.map { it.videoId }.toSet().size)
    }

    @Test
    fun a_paginateUniqueStopsOnRepeatedContinuationTokenAndEmptyPage() = runBlocking {
        var calls = 0
        val cyclic = YtmClient.paginateUnique(
            firstBatch = listOf(YtmTrack("a1", "A1", "Art", "", 100, "")),
            firstContinuation = "loop_tok",
            targetCount = 5000,
            maxPages = 40,
            idSelector = { it.videoId },
            fetchNextPage = { cont ->
                calls++
                // Server echoes back the exact same continuation token!
                listOf(YtmTrack("a${calls + 1}", "A", "Art", "", 100, "")) to cont
            }
        )
        assertEquals(1, calls)
        assertEquals(2, cyclic.size)

        var emptyCalls = 0
        val emptyStop = YtmClient.paginateUnique(
            firstBatch = listOf(YtmTrack("b1", "B1", "Art", "", 100, "")),
            firstContinuation = "p2",
            targetCount = 5000,
            maxPages = 40,
            idSelector = { it.videoId },
            fetchNextPage = {
                emptyCalls++
                emptyList<YtmTrack>() to "p3"
            }
        )
        // v2.21 (#23): a single empty page with a new continuation no longer stops pagination;
        // here the server keeps echoing "p3", so the cycle guard stops after the 2nd empty page.
        assertEquals(2, emptyCalls)
        assertEquals(1, emptyStop.size)
    }

    // ---------- #05: CookieAuthManager #HttpOnly_ & strict domain matching ----------

    @Test
    fun f05_cookieAuthManagerParsesHttpOnlyAndRejectsSpoofedDomains() {
        val raw = """
            # Netscape HTTP Cookie File
            # Regular comment line
            #HttpOnly_.youtube.com	TRUE	/	TRUE	1999999999	__Secure-3PSID	http_only_sid
            .music.youtube.com	TRUE	/	TRUE	1999999999	SAPISID	sapi_123
            google.com	FALSE	/	TRUE	1999999999	HSID	hsid_456
            evil-youtube.com	TRUE	/	TRUE	1999999999	EVIL1	bad1
            youtube.com.attacker.ru	TRUE	/	TRUE	1999999999	EVIL2	bad2
            notgoogle.com	TRUE	/	TRUE	1999999999	EVIL3	bad3
        """.trimIndent()

        val norm = CookieAuthManager.normalizeCookies(raw)
        assertTrue("Must keep #HttpOnly_ cookie", norm.contains("__Secure-3PSID=http_only_sid"))
        assertTrue("Must keep subdomain youtube.com cookie", norm.contains("SAPISID=sapi_123"))
        assertTrue("Must keep exact google.com cookie", norm.contains("HSID=hsid_456"))
        assertFalse("Must reject evil-youtube.com", norm.contains("EVIL1"))
        assertFalse("Must reject youtube.com.attacker.ru", norm.contains("EVIL2"))
        assertFalse("Must reject notgoogle.com", norm.contains("EVIL3"))

        assertTrue(CookieAuthManager.isAllowedCookieDomain(".youtube.com"))
        assertTrue(CookieAuthManager.isAllowedCookieDomain("music.youtube.com"))
        assertTrue(CookieAuthManager.isAllowedCookieDomain("google.com"))
        assertFalse(CookieAuthManager.isAllowedCookieDomain("evil-youtube.com"))
        assertFalse(CookieAuthManager.isAllowedCookieDomain("youtube.com.evil.org"))
    }

    // ---------- #06 & #07: WifiConfigServer truncated POST & QR dialog generation ----------

    @Test
    fun f07_wifiConfigServerRejectsTruncatedPostBody() {
        val received = AtomicInteger(0)
        val server = WifiConfigServer(
            port = 0,
            onVlessReceived = { received.incrementAndGet() },
            onCookiesReceived = { received.incrementAndGet() }
        )
        assertTrue(server.start())
        try {
            val port = server.boundPort()
            val token = server.sessionToken
            val partialBody = "t=" + URLEncoder.encode(token, "UTF-8") + "&vless=vless%3A%2F%2Ftrunc"
            val declaredLen = partialBody.toByteArray(Charsets.UTF_8).size + 50

            Socket("127.0.0.1", port).use { sock ->
                sock.soTimeout = 3000
                val out = sock.getOutputStream()
                val req = "POST /vless HTTP/1.1\r\n" +
                    "Host: 127.0.0.1\r\n" +
                    "Content-Length: $declaredLen\r\n" +
                    "\r\n" +
                    partialBody
                out.write(req.toByteArray(Charsets.UTF_8))
                out.flush()
                sock.shutdownOutput() // EOF before declared Content-Length
                val resp = sock.getInputStream().readBytes().toString(Charsets.UTF_8)
                assertTrue("Expected 400 Bad Request on truncated body, got: $resp", resp.contains("400 Bad Request"))
            }
            assertEquals("Truncated POST must never deliver config", 0, received.get())
        } finally {
            server.stop()
        }
    }

    @Test
    fun f06_mainActivityWifiQrDialogTracksServerGeneration() {
        val main = src("MainActivity.kt")
        assertTrue(main.contains("private var wifiServerGen: Long = 0L"))
        assertTrue(main.contains("stopWifiConfigServer(expectedServer = server)"))
        assertTrue(main.contains("wifiServerGen == gen && wifiServer != null"))
    }

    // ---------- #09: VlessParser malformed JSON does not crash ----------

    @Test
    fun f09_vlessParserHandlesMalformedJsonGracefully() {
        assertTrue(VlessParser.parsePayload("{").isEmpty())
        assertTrue(VlessParser.parsePayload("{broken json").isEmpty())
        assertTrue(VlessParser.parsePayload("{\"outbounds\": [").isEmpty())
        assertTrue(VlessParser.parsePayload("[").isEmpty())
    }

    // ---------- #10: MainActivity onUnexpectedExit generation guard ----------

    @Test
    fun f10_mainActivityOnUnexpectedExitChecksEngineGeneration() {
        val main = src("MainActivity.kt")
        assertTrue(main.contains("val exitGen = XrayManager.currentEngineGeneration()"))
        assertTrue(main.contains("if (XrayManager.isRunning || XrayManager.currentEngineGeneration() != exitGen) return@runOnUiThread"))
    }

    // ---------- #11: SystemVpnService tunnelStartId reset & ACTION_STOP ----------

    @Test
    fun f11_systemVpnServiceResolvesStopStartIdForActionStopAndExit() {
        // Explicit ACTION_STOP (startId=2) after ACTION_START (startId=1) must use latestStartId=2
        assertEquals(2, SystemVpnService.resolveStopStartId(expectedGeneration = null, tunnelStartId = 1, latestStartId = 2))
        // Unexpected exit of old tunnel (startId=1) while newer ACTION_START (startId=2) queued keeps tunnelStartId=1
        assertEquals(1, SystemVpnService.resolveStopStartId(expectedGeneration = 4L, tunnelStartId = 1, latestStartId = 2))
        // Unexpected exit when no newer start arrived uses tunnelStartId=1
        assertEquals(1, SystemVpnService.resolveStopStartId(expectedGeneration = 4L, tunnelStartId = 1, latestStartId = 1))

        val svc = src("vless/SystemVpnService.kt")
        assertTrue("stopTunnel must reset tunnelStartId = 0", svc.contains("tunnelStartId = 0"))
    }

    // ---------- #12: stopVless cancels recoveryJob & prevents 250ms re-enable ----------

    @Test
    fun f12_stopVlessCancelsRecoveryJobAndReChecksVpnWasEnabled() {
        val main = src("MainActivity.kt")
        val stopIdx = main.indexOf("private fun stopVless()")
        assertTrue(stopIdx >= 0)
        val stopBody = main.substring(stopIdx, (stopIdx + 600).coerceAtMost(main.length))
        assertTrue("stopVless must cancel recoveryJob", stopBody.contains("recoveryJob?.cancel()"))
        assertTrue("stopVless must clear prefs.vpnWasEnabled", stopBody.contains("prefs.vpnWasEnabled = false"))

        val recIdx = main.indexOf("private fun handleNetworkRecovered(")
        assertTrue(recIdx >= 0)
        val recBody = main.substring(recIdx, (recIdx + 1500).coerceAtMost(main.length))
        assertTrue("handleNetworkRecovered must re-check prefs.vpnWasEnabled after delay", recBody.contains("if (!prefs.vpnWasEnabled) return@launch"))
    }

    // ---------- #13 & #25: NetworkDebouncePolicy dedup & registerDefaultNetworkCallback ----------

    @Test
    fun f13_duplicateOnCapabilitiesChangedDoesNotShiftSettleWindow() {
        val policy = NetworkDebouncePolicy(settleWindowMs = 1_800L)
        // Initial network established
        assertFalse(policy.onNetworkAvailable("Wi-Fi#1", 1_000L))
        // Network drops
        policy.onNetworkLost(2_000L)
        // Network returns at t=3_000 -> schedules fireRunnable for t=4_800
        assertTrue(policy.onNetworkAvailable("Wi-Fi#1", 3_000L))
        // Duplicate onCapabilitiesChanged for the SAME network at t=4_000
        assertFalse(policy.onNetworkAvailable("Wi-Fi#1", 4_000L))
        // At t=4_800 (3_000 + 1_800), recovery MUST fire (previously returned null because lastEventMs shifted to 4_000!)
        val reason = policy.consumeIfSettled(4_800L)
        assertNotNull("Duplicate capabilities event must not suppress recovery", reason)
        assertTrue(reason!!.contains("Wi-Fi#1"))
    }

    @Test
    fun f25_networkRecoveryManagerUsesRegisterDefaultNetworkCallback() {
        val nrm = src("vless/NetworkRecoveryManager.kt")
        assertTrue(nrm.contains("cm.registerDefaultNetworkCallback(callback)"))
        assertFalse("Must not use registerNetworkCallback for standby networks", nrm.contains("cm.registerNetworkCallback("))
    }

    // ---------- #15: Music recovery position trackId / mediaId guards ----------

    @Test
    fun f15_musicRecoveryGuardsMediaIdAndClearsOnTrackChange() {
        val main = src("MainActivity.kt")
        assertTrue(main.contains("private var musicRecoveryTrackId: String? = null"))
        assertTrue(main.contains("val mediaId = ctrl.currentMediaItem?.mediaId"))
        assertTrue(main.contains("if (mediaId.isNullOrBlank() || mediaId != track.videoId) return"))
        assertTrue(main.contains("if (musicRecoveryTrackId != track.videoId)"))
    }

    // ---------- #19: Audio focus abandoned on pause/stop ----------

    @Test
    fun f19_audioFocusPolicyAbandonsOnManualPauseButNotTransientFocusPause() {
        assertTrue(AudioFocusPolicy.shouldAbandonFocusOnPause(playWhenReady = false, isTransientFocusPause = false))
        assertFalse(AudioFocusPolicy.shouldAbandonFocusOnPause(playWhenReady = false, isTransientFocusPause = true))
        assertFalse(AudioFocusPolicy.shouldAbandonFocusOnPause(playWhenReady = true, isTransientFocusPause = false))

        val pb = src("media/PlaybackService.kt")
        assertTrue(pb.contains("audioCtrl.onPlayWhenReadyChanged(playWhenReady)"))
        assertTrue(pb.contains("audioCtrl.onPlaybackStateChanged(playbackState)"))
        assertTrue(pb.contains("carAudioInstance?.abandonFocus()"))
    }

    // ---------- #21: Background library load does not clobber user playback ----------

    @Test
    fun f21_backgroundLibraryLoadChecksUserTakeover() {
        val main = src("MainActivity.kt")
        assertTrue(main.contains("private fun hasUserTakenOverPlayback(startReqId: Long): Boolean"))
        val loadIdx = main.indexOf("private fun loadLibraryAndPlay(")
        val loadBody = main.substring(loadIdx, (loadIdx + 1200).coerceAtMost(main.length))
        assertTrue(loadBody.contains("hasUserTakenOverPlayback(startReqId)"))
    }

    // ---------- #23 & #24: Video progress isolation on music tracks & V1->V2 switch ----------

    @Test
    fun f23_playbackModeCoordinatorDoesNotCancelVideoOnMusicToMusicSwitch() {
        PlaybackModeCoordinator.resetForTests()
        var cancelVideoCount = 0
        PlaybackModeCoordinator.onCancelVideo = { cancelVideoCount++ }

        PlaybackModeCoordinator.beginMusicSession("song_1")
        assertEquals(1, cancelVideoCount)
        PlaybackModeCoordinator.beginMusicSession("song_2")
        assertEquals("Music->Music must not invoke onCancelVideo", 1, cancelVideoCount)
        PlaybackModeCoordinator.beginMusicSession("song_3")
        assertEquals("Music->Music must not invoke onCancelVideo", 1, cancelVideoCount)

        PlaybackModeCoordinator.beginVideoSession("vid_1")
        PlaybackModeCoordinator.beginMusicSession("song_4")
        assertEquals("Video->Music must invoke onCancelVideo", 2, cancelVideoCount)
        PlaybackModeCoordinator.resetForTests()
    }

    @Test
    fun f23_f24_videoTabControllerVerifiesMediaIdAndSavesV1BeforeSwitchingToV2() {
        val vtc = src("video/VideoTabController.kt")
        assertTrue(vtc.contains("val playerMatchesVideo = p != null && p.currentMediaItem?.mediaId == vid.videoId"))
        val openIdx = vtc.indexOf("private fun openVideo(")
        val openBody = vtc.substring(openIdx, (openIdx + 1000).coerceAtMost(vtc.length))
        val savePos = openBody.indexOf("saveCurrentProgressNow(force = true)")
        val setActivePos = openBody.indexOf("activeVideo = video")
        assertTrue("openVideo must save V1 progress", savePos >= 0)
        assertTrue("openVideo must save V1 progress BEFORE assigning activeVideo = video", setActivePos < 0 || savePos < setActivePos)
    }
}
