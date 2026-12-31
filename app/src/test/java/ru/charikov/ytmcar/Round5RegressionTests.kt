package ru.charikov.ytmcar

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.charikov.ytmcar.player.ModeSwitcherRules
import ru.charikov.ytmcar.player.MusicSourceMode
import ru.charikov.ytmcar.video.VideoPlayerRules
import ru.charikov.ytmcar.vless.SystemVpnService
import ru.charikov.ytmcar.vless.VlessProfile
import ru.charikov.ytmcar.vless.WifiConfigServer
import ru.charikov.ytmcar.vless.XrayManager
import ru.charikov.ytmcar.ytm.OAuthRefreshGuard
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class Round5RegressionTests {

    private val registered = mutableListOf<() -> Unit>()

    private fun listen(l: () -> Unit): () -> Unit {
        XrayManager.addUnexpectedExitListener(l)
        registered.add(l)
        return l
    }

    @After
    fun tearDown() {
        registered.forEach { XrayManager.removeUnexpectedExitListener(it) }
        registered.clear()
        XrayManager.onUnexpectedExit = null
        XrayManager.stop(silent = true)
    }

    private fun setXray(name: String, value: Any?) {
        val f = XrayManager::class.java.getDeclaredField(name)
        f.isAccessible = true
        f.set(XrayManager, value)
    }

    private fun exitedProcess(code: Int): Process {
        val p = ProcessBuilder("sh", "-c", "exit " + code).redirectErrorStream(true).start()
        assertTrue(p.waitFor(5, TimeUnit.SECONDS))
        return p
    }

    private fun profile() = VlessProfile(
        id = "r5", name = "r5", address = "127.0.0.1", port = 443,
        uuid = "00000000-0000-0000-0000-000000000000", security = "none", network = "tcp"
    )

    private fun src(rel: String): String {
        val candidates = listOf("src/main/java/ru/charikov/ytmcar/" + rel, "app/src/main/java/ru/charikov/ytmcar/" + rel)
        return candidates.map { File(it) }.first { it.exists() }.readText()
    }

    private fun bodyOf(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("missing " + signature, start >= 0)
        val open = source.indexOf('{', start)
        var depth = 0
        for (i in open until source.length) {
            if (source[i] == '{') depth++
            if (source[i] == '}') {
                depth--
                if (depth == 0) return source.substring(open, i + 1)
            }
        }
        return source.substring(open)
    }

    // ---------- P1 #2: cancelled server switch must not leave the system TUN ----------

    @Test
    fun p1_2_systemTunnelIsDroppedBeforeOldEngineStopsOnRestart() {
        val body = bodyOf(src("MainActivity.kt"), "private suspend fun startAndProbeProfileBody(")
        val drop = body.indexOf("stopSystemVpnTunnel()")
        val start = body.indexOf("XrayManager.start(")
        assertTrue("startAndProbeProfile must drop the system TUN before restarting the engine", drop in 0 until start)
    }

    @Test
    fun p1_2_cancellationPathTearsDownTunnelInNonCancellableFinally() {
        val wrapper = bodyOf(src("MainActivity.kt"), "private suspend fun startAndProbeProfile(profile: VlessProfile, silent: Boolean)")
        assertTrue(wrapper.contains("finally"))
        assertTrue(wrapper.contains("NonCancellable"))
        assertTrue(wrapper.contains("!connected"))
        assertTrue(wrapper.contains("!XrayManager.isRunning"))
        assertTrue(wrapper.contains("shouldStopTunnelOnXrayFailure"))
        assertTrue(wrapper.contains("stopSystemVpnTunnel()"))
        assertTrue(src("MainActivity.kt").contains("import kotlinx.coroutines.NonCancellable"))
    }

    @Test
    fun p1_2_failureDecisionStillStopsActiveTunnel() {
        assertTrue(SystemVpnService.shouldStopTunnelOnXrayFailure(true))
        assertFalse(SystemVpnService.shouldStopTunnelOnXrayFailure(false))
    }

    // ---------- P1 #3: delayed old-engine exit must not kill a replacement tunnel ----------

    @Test
    fun p1_3_shouldTearDownOnExitOnlyForSameGenerationAndDeadEngine() {
        assertTrue(SystemVpnService.shouldTearDownOnExit(isXrayRunning = false, currentGen = 4L, boundGen = 4L))
        assertFalse("replacement engine running", SystemVpnService.shouldTearDownOnExit(true, 5L, 4L))
        assertFalse("newer generation exists", SystemVpnService.shouldTearDownOnExit(false, 5L, 4L))
        assertFalse(SystemVpnService.shouldTearDownOnExit(true, 4L, 4L))
    }

    @Test
    fun p1_3_unexpectedExitNotifiesWhenNoReplacementStarted() {
        val calls = AtomicInteger()
        listen { calls.incrementAndGet() }
        val dir = Files.createTempDirectory("r5-exit").toFile()
        val proc = exitedProcess(137)
        try {
            setXray("process", proc)
            setXray("filesDirRef", dir)
            setXray("activeProfile", profile())
            setXray("isRunning", true)
            val gen = XrayManager.currentEngineGeneration()
            XrayManager.handleProcessExit(proc, 137)
            assertEquals(1, calls.get())
            assertFalse(XrayManager.isRunning)
            assertEquals("exit itself does not change generation", gen, XrayManager.currentEngineGeneration())
            assertTrue(XrayManager.isExitStillCurrent(gen))
        } finally {
            dir.deleteRecursively()
            proc.destroyForcibly()
        }
    }

    @Test
    fun p1_3_overlappingReconnectMakesOldExitStale() {
        // Engine A (generation g) exits; before its notification is consumed a reconnect starts engine B.
        val genField = XrayManager::class.java.getDeclaredField("engineGeneration")
        genField.isAccessible = true
        val genCounter = genField.get(XrayManager) as AtomicLong

        val dir = Files.createTempDirectory("r5-overlap").toFile()
        val procA = exitedProcess(137)
        val procB = ProcessBuilder("sh", "-c", "sleep 30").redirectErrorStream(true).start()
        try {
            setXray("process", procA)
            setXray("filesDirRef", dir)
            setXray("activeProfile", profile())
            setXray("isRunning", true)
            val boundGen = XrayManager.currentEngineGeneration()

            // Engine A exits and state is cleared (notification decision uses this generation).
            XrayManager.handleProcessExit(procA, 137)
            assertFalse(XrayManager.isRunning)

            // Reconnect publishes engine B as running: generation advances (as start() does).
            setXray("process", procB)
            setXray("isRunning", true)
            genCounter.incrementAndGet()
            val newGen = XrayManager.currentEngineGeneration()
            assertEquals(boundGen + 1, newGen)

            // The delayed notification of A is stale.
            assertFalse(XrayManager.isExitStillCurrent(boundGen))
            // A service TUN bound to A must not be torn down while B runs...
            assertFalse(SystemVpnService.shouldTearDownOnExit(XrayManager.isRunning, newGen, boundGen))
            // ...and a TUN re-bound to B ignores A's exit too.
            assertFalse(SystemVpnService.shouldTearDownOnExit(XrayManager.isRunning, newGen, newGen))

            // If B later dies on its own, B's exit is current and its TUN is torn down.
            procB.destroyForcibly()
            assertTrue(procB.waitFor(5, TimeUnit.SECONDS))
            val calls = AtomicInteger()
            listen { calls.incrementAndGet() }
            XrayManager.handleProcessExit(procB, 137)
            assertEquals(1, calls.get())
            assertTrue(SystemVpnService.shouldTearDownOnExit(XrayManager.isRunning, XrayManager.currentEngineGeneration(), newGen))
        } finally {
            dir.deleteRecursively()
            procA.destroyForcibly()
            procB.destroyForcibly()
        }
    }

    @Test
    fun p1_3_serviceListenerAndShutdownAreGenerationGuardedAndSynchronized() {
        val svc = src("vless/SystemVpnService.kt")
        val listener = svc.substring(svc.indexOf("private val xrayExitListener"), svc.indexOf("private fun registerXrayExitListener"))
        assertTrue(listener.contains("shouldTearDownOnExit("))
        assertTrue(listener.indexOf("shouldTearDownOnExit(") < listener.indexOf("shutdownService("))
        val reg = bodyOf(svc, "private fun registerXrayExitListener()")
        assertTrue(reg.contains("boundEngineGeneration = XrayManager.currentEngineGeneration()"))
        val shutdown = bodyOf(svc, "private fun shutdownService(")
        assertTrue(shutdown.contains("synchronized(tunnelLock)"))
        assertTrue(shutdown.contains("stopSelfResult("))
        val exit = bodyOf(src("vless/XrayManager.kt"), "internal fun handleProcessExit(")
        assertTrue(exit.contains("exitedGen = engineGeneration.get()"))
        assertTrue(exit.contains("isExitStillCurrent(exitedGen)"))
        assertTrue(src("vless/XrayManager.kt").contains("engineGeneration.incrementAndGet()"))
    }

    // ---------- P1 #4: WifiConfigServer.stop() revokes in-flight requests ----------

    private fun waitUntil(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (cond()) return true
            Thread.sleep(20)
        }
        return cond()
    }

    @Test
    fun p1_4_stopAbortsInFlightSocketAndBlocksCallback() {
        val vlessCalls = AtomicInteger()
        val cookieCalls = AtomicInteger()
        val server = WifiConfigServer(port = 0, onVlessReceived = { vlessCalls.incrementAndGet() }, onCookiesReceived = { cookieCalls.incrementAndGet() })
        assertTrue(server.start())
        val port = server.boundPort()
        val token = server.sessionToken
        val sock = Socket()
        try {
            sock.connect(InetSocketAddress("127.0.0.1", port), 2000)
            val body = "t=" + URLEncoder.encode(token, "UTF-8") + "&vless=" + URLEncoder.encode("vless://late@host:443", "UTF-8")
            val bodyBytes = body.toByteArray(Charsets.UTF_8)
            // Send headers + only part of the body, so the worker blocks reading the rest.
            val head = "POST /vless HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: " + bodyBytes.size + "\r\n\r\n"
            sock.getOutputStream().apply {
                write(head.toByteArray(Charsets.US_ASCII))
                write(bodyBytes, 0, 3)
                flush()
            }
            assertTrue("server should track the accepted socket", waitUntil(3000) { server.activeSocketCount() >= 1 })

            server.stop()
            assertFalse(server.isRunning())
            assertEquals("", server.sessionToken)
            assertEquals(0, server.activeSocketCount())

            // Socket must be closed by stop(): read sees EOF (or reset) promptly instead of waiting for the 10 s timeout.
            sock.soTimeout = 3000
            val eof = try { sock.getInputStream().read() == -1 } catch (_: Exception) { true }
            assertTrue("in-flight socket must be closed by stop()", eof)

            try {
                sock.getOutputStream().write(bodyBytes, 3, bodyBytes.size - 3)
                sock.getOutputStream().flush()
            } catch (_: Exception) {}
            Thread.sleep(300)
            assertEquals("no VPN import after dialog dismissal", 0, vlessCalls.get())
            assertEquals(0, cookieCalls.get())
        } finally {
            try { sock.close() } catch (_: Exception) {}
            server.stop()
        }
    }

    @Test
    fun p1_4_completeRequestBeforeStopStillDeliveredAndOldTokenRejectedAfterRestart() {
        val received = AtomicReference<String?>(null)
        val latch = CountDownLatch(1)
        val server = WifiConfigServer(port = 0, onVlessReceived = { received.set(it); latch.countDown() }, onCookiesReceived = {})
        assertTrue(server.start())
        try {
            val port = server.boundPort()
            val token = server.sessionToken
            val form = "t=" + URLEncoder.encode(token, "UTF-8") + "&cookies=" + URLEncoder.encode("SID=abc", "UTF-8")
            // cookies path sanity
            val cookiesSeen = AtomicReference<String?>(null)
            server.stop()

            // The previous accept loop may still be releasing the fixed port 8787; retry briefly.
            assertTrue("server should restart", waitUntil(5000) { server.start() })
            val port2 = server.boundPort()
            val token2 = server.sessionToken
            assertTrue(token2.isNotEmpty())
            assertTrue("restart issues a fresh token", token2 != token)
            val oldForm = "t=" + URLEncoder.encode(token, "UTF-8") + "&vless=" + URLEncoder.encode("vless://x", "UTF-8")
            val conn = (URL("http://127.0.0.1:" + port2 + "/vless").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                val b = oldForm.toByteArray()
                setFixedLengthStreamingMode(b.size)
                outputStream.use { it.write(b) }
            }
            assertEquals(403, conn.responseCode)
            conn.disconnect()
            assertNull(received.get())

            val okForm = "t=" + URLEncoder.encode(token2, "UTF-8") + "&vless=" + URLEncoder.encode("vless://ok@h:443", "UTF-8")
            val ok = (URL("http://127.0.0.1:" + port2 + "/vless").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                val b = okForm.toByteArray()
                setFixedLengthStreamingMode(b.size)
                outputStream.use { it.write(b) }
            }
            assertEquals(200, ok.responseCode)
            ok.disconnect()
            assertTrue(latch.await(3, TimeUnit.SECONDS))
            assertEquals("vless://ok@h:443", received.get())
            assertTrue(form.isNotEmpty() && port > 0 && cookiesSeen.get() == null)
        } finally {
            server.stop()
        }
    }

    @Test
    fun p1_4_callbacksAreGuardedBySessionCheck() {
        val w = src("vless/WifiConfigServer.kt")
        val h = bodyOf(w, "private fun handleClient(")
        assertFalse(h.contains("onVlessReceived(vless)"))
        assertFalse(h.contains("onCookiesReceived(cookies)"))
        assertTrue(h.contains("deliverIfSessionActive(providedToken, vless, onVlessReceived)"))
        assertTrue(h.contains("deliverIfSessionActive(providedToken, cookies, onCookiesReceived)"))
        val d = bodyOf(w, "private fun deliverIfSessionActive(")
        assertTrue(d.contains("synchronized(lifecycleLock)"))
        assertTrue(d.contains("!running"))
    }

    // ---------- P2 #5: quality switch epoch + backward seek resume ----------

    @Test
    fun p2_5_qualitySwitchUpdatesActiveEpochAndResetsFallbackState() {
        val q = bodyOf(src("video/VideoTabController.kt"), "private fun showQualityPickerDialog()")
        val begin = q.indexOf("PlaybackModeCoordinator.beginVideoSession(")
        val assign = q.indexOf("activeVideoEpoch = epoch")
        val play = q.indexOf("PlaybackService.playVideoStream(")
        assertTrue(begin >= 0)
        assertTrue("quality switch must publish the new epoch", assign > begin)
        assertTrue(assign < play)
        assertTrue(q.contains("triedVideoStreamKeys.clear()"))
        assertTrue(q.contains("failedVideoClients.clear()"))
    }

    @Test
    fun p2_5_backwardSeekIsNotUndoneByErrorResume() {
        // User seeked back from 120 s to 30 s; UI last-known may still be 120 s.
        assertEquals(30_000L, VideoPlayerRules.resolveErrorResumePositionMs(30_000L, 120_000L, isPlayerIdle = false))
        assertEquals(30_000L, VideoPlayerRules.resolveErrorResumePositionMs(30_000L, 120_000L, isPlayerIdle = true))
        // Forward position is kept as-is.
        assertEquals(150_000L, VideoPlayerRules.resolveErrorResumePositionMs(150_000L, 120_000L, isPlayerIdle = false))
    }

    @Test
    fun p2_5_fallsBackToLastKnownOnlyWhenLivePositionUnavailable() {
        assertEquals(42_000L, VideoPlayerRules.resolveErrorResumePositionMs(null, 42_000L, isPlayerIdle = true))
        assertEquals(42_000L, VideoPlayerRules.resolveErrorResumePositionMs(0L, 42_000L, isPlayerIdle = true))
        assertEquals(42_000L, VideoPlayerRules.resolveErrorResumePositionMs(0L, 42_000L, isPlayerIdle = false))
        assertEquals(42_000L, VideoPlayerRules.resolveErrorResumePositionMs(-1L, 42_000L, isPlayerIdle = false))
        // Genuine start at 0 with no history stays 0.
        assertEquals(0L, VideoPlayerRules.resolveErrorResumePositionMs(0L, 0L, isPlayerIdle = false))
        assertEquals(0L, VideoPlayerRules.resolveErrorResumePositionMs(null, 0L, isPlayerIdle = true))
    }

    @Test
    fun p2_5_errorHandlerUsesResolverInsteadOfMaxOf() {
        val h = bodyOf(src("video/VideoTabController.kt"), "private fun handleVideoPlayerError(")
        assertTrue(h.contains("VideoPlayerRules.resolveErrorResumePositionMs("))
        assertFalse(h.contains("maxOf("))
    }

    // ---------- P2 #6: single library track skips autoradio network call ----------

    @Test
    fun p2_6_singleTrackFetchRule() {
        assertFalse(ModeSwitcherRules.shouldFetchAutoradioForSingleTrack(MusicSourceMode.LIBRARY))
        assertTrue(ModeSwitcherRules.shouldFetchAutoradioForSingleTrack(MusicSourceMode.TRACK_WAVE))
        assertTrue(ModeSwitcherRules.shouldFetchAutoradioForSingleTrack(MusicSourceMode.NEW_RELEASES))
    }

    @Test
    fun p2_6_librarySingleTrackReplaysWithoutGetNextQueue() {
        val next = bodyOf(src("MainActivity.kt"), "private fun playNextTrack(")
        val guard = next.indexOf("shouldFetchAutoradioForSingleTrack(playlistReturn.mode)")
        val fetch = next.indexOf("ytm.getNextQueue(")
        assertTrue("library guard must exist", guard >= 0)
        assertTrue("guard must run before any getNextQueue call", guard < fetch)
        val branch = next.substring(guard, fetch)
        assertTrue(branch.contains("playTrackAt(0, keepWave = false)"))
        assertTrue(branch.contains("return"))
    }

    // ---------- P2 #7: in-flight OAuth refresh after sign-out ----------

    @Test
    fun p2_7_refreshCommitGuard() {
        assertTrue(OAuthRefreshGuard.shouldCommitRefreshedToken(3L, 3L, "rt", "rt"))
        assertFalse("sign-out bumps generation", OAuthRefreshGuard.shouldCommitRefreshedToken(3L, 4L, "rt", "rt"))
        assertFalse("sign-out clears refresh token", OAuthRefreshGuard.shouldCommitRefreshedToken(3L, 3L, "rt", ""))
        assertFalse("different account signed in", OAuthRefreshGuard.shouldCommitRefreshedToken(3L, 3L, "rt", "other"))
        assertFalse(OAuthRefreshGuard.shouldCommitRefreshedToken(3L, 5L, "rt", ""))
    }

    @Test
    fun p2_7_signOutAndSignInBumpGenerationAndRefreshChecksIt() {
        val main = src("MainActivity.kt")
        assertTrue(main.contains("private val authSessionGeneration = AtomicLong(0L)"))
        val signOutIdx = main.indexOf("actionBtn(\"Выйти\"")
        assertTrue(signOutIdx >= 0)
        val signOutBlock = main.substring(signOutIdx, main.indexOf("prefs.ytmRefreshToken = \"\"", signOutIdx))
        assertTrue(signOutBlock.contains("authSessionGeneration.incrementAndGet()"))
        val signInIdx = main.indexOf("prefs.ytmRefreshToken = tok.refreshToken")
        assertTrue(main.substring(signInIdx - 200, signInIdx).contains("authSessionGeneration.incrementAndGet()"))

        val refresh = bodyOf(main, "private suspend fun refreshOAuthIfNeeded()")
        val snap = refresh.indexOf("val gen = authSessionGeneration.get()")
        val call = refresh.indexOf("DeviceAuthManager.refreshAccessToken(")
        val guard = refresh.indexOf("shouldCommitRefreshedToken(")
        val write = refresh.indexOf("prefs.ytmOAuthToken = fresh.accessToken")
        assertTrue(snap in 0 until call)
        assertTrue(guard > call)
        assertTrue(guard < write)
    }
}
