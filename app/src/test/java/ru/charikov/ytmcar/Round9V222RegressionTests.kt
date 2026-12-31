package ru.charikov.ytmcar

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import ru.charikov.ytmcar.player.MusicSourceMode
import ru.charikov.ytmcar.player.QueueOrigin
import ru.charikov.ytmcar.player.SessionQueueRestorePolicy
import ru.charikov.ytmcar.player.SessionRestoreCodec
import ru.charikov.ytmcar.video.ResolvedVideoStream
import ru.charikov.ytmcar.video.YtVideoClient
import ru.charikov.ytmcar.ytm.YtmTrack
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * v2.22 regression tests for review items #29, #11, #24, #26, #27, #30 and #31.
 */
class Round9V222RegressionTests {

    private fun src(rel: String): String {
        val candidates = listOf(
            File("src/main/java/ru/charikov/ytmcar/" + rel),
            File("app/src/main/java/ru/charikov/ytmcar/" + rel)
        )
        return candidates.first { it.exists() }.readText(Charsets.UTF_8)
    }

    private fun section(text: String, startMarker: String, endMarker: String): String {
        val a = text.indexOf(startMarker)
        assertTrue("missing " + startMarker, a >= 0)
        val b = text.indexOf(endMarker, a + startMarker.length)
        assertTrue("missing " + endMarker, b > a)
        return text.substring(a, b)
    }

    private fun track(i: Int) = YtmTrack("vid_" + i, "Song " + i, "Artist", "", 180, "")

    // ---------- #29 ----------

    private suspend fun localTimeout(): Nothing {
        withTimeout(1) { delay(10_000) }
        error("unreachable")
    }

    /** Mirrors evalInWebView: local timeout returns null, external cancellation is rethrown. */
    private suspend fun decipherCatch(block: suspend () -> String?): String? {
        return try {
            block()
        } catch (e: TimeoutCancellationException) {
            null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            null
        }
    }

    @Test
    fun n29_localTimeoutIsTimeoutCancellationAndReturnsNull() = runBlocking {
        var timeout: TimeoutCancellationException? = null
        try {
            localTimeout()
        } catch (e: TimeoutCancellationException) {
            timeout = e
        }
        assertNotNull(timeout)
        assertTrue(timeout is CancellationException)
        assertNull(decipherCatch { localTimeout() })
    }

    @Test
    fun n29_externalCancellationIsStillRethrown() = runBlocking {
        try {
            decipherCatch { throw CancellationException("parent cancelled") }
            fail("external CancellationException must propagate")
        } catch (e: TimeoutCancellationException) {
            fail("external cancellation must not be treated as a local timeout")
        } catch (e: CancellationException) {
            assertEquals("parent cancelled", e.message)
        }
    }

    @Test
    fun n29_deciphererCatchesTimeoutBeforeRethrowingCancellation() {
        val d = src("ytm/TvJsDecipherer.kt")
        val start = d.indexOf("private suspend fun evalInWebView(")
        assertTrue(start >= 0)
        val eval = d.substring(start)
        val timeoutCatch = eval.indexOf("catch (e: kotlinx.coroutines.TimeoutCancellationException)")
        val genericCatch = eval.indexOf("catch (e: Exception)", timeoutCatch)
        assertTrue(timeoutCatch >= 0)
        assertTrue(genericCatch > timeoutCatch)
        val timeoutBlock = eval.substring(timeoutCatch, genericCatch)
        assertTrue(timeoutBlock.contains("null"))
        assertFalse(timeoutBlock.contains("throw e"))
        assertTrue(eval.substring(genericCatch).contains("if (e is kotlinx.coroutines.CancellationException) throw e"))
    }

    @Test
    fun n29_clientsTreatLocalTimeoutAsClientFailure() {
        for (f in listOf("ytm/YtmClient.kt", "video/YtVideoClient.kt")) {
            val text = src(f)
            val timeoutCatch = text.indexOf("catch (e: kotlinx.coroutines.TimeoutCancellationException)")
            assertTrue(f, timeoutCatch >= 0)
            val after = text.substring(timeoutCatch, timeoutCatch + 700)
            val generic = after.indexOf("catch (e: Exception)")
            assertTrue(f, generic > 0)
            assertFalse(f, after.substring(0, generic).contains("throw e"))
            assertTrue(f, after.substring(generic).contains("CancellationException) throw e"))
        }
    }

    @Test
    fun n29_cancelledActivePlayJobClearsLoadingFlags() {
        val main = src("MainActivity.kt")
        val play = section(main, "playJob = lifecycleScope.launch {", "private fun maybeFetchAutoradioAsync(")
        assertTrue(play.contains("try {"))
        assertTrue(play.contains("finally {"))
        val fin = play.substring(play.indexOf("finally {"))
        assertTrue(fin.contains("playJob === thisPlayJob"))
        assertTrue(fin.contains("isLoadingStream = false"))
        assertTrue(fin.contains("isSwitchingTrack = false"))
        assertTrue(fin.contains("!isActive"))
    }

    // ---------- #11 ----------

    @Test
    fun n11_playerErrorDoesNotResumeAfterManualPause() {
        val main = src("MainActivity.kt")
        val err = section(main, "override fun onPlayerError(error: PlaybackException)", "override fun onPlaybackStateChanged(")
        val guard = err.indexOf("if (userPausedMusic)")
        val prepare = err.indexOf("prepareAndPlayCandidate(")
        assertTrue(guard >= 0)
        assertTrue(prepare > guard)
        val guardBlock = err.substring(guard, prepare)
        assertTrue(guardBlock.contains("return"))
        assertTrue(guardBlock.contains("isLoadingStream = false"))
        assertTrue(guardBlock.contains("musicNeedsRecovery = false"))
    }

    @Test
    fun n11_steeringPauseDuringSwitchIsRecorded() {
        val main = src("MainActivity.kt")
        val listener = section(main, "override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int)", "override fun onPlayerError(")
        assertFalse(listener.contains("&& !isSwitchingTrack"))
        assertTrue(listener.contains("ignoreInternalPauseIntent"))
        assertTrue(listener.contains("userPausedMusic = true"))
        assertTrue(listener.contains("musicNeedsRecovery = false"))
        val play = section(main, "private fun playTrackAt(index: Int", "private fun maybeFetchAutoradioAsync(")
        assertTrue(play.contains("ignoreInternalPauseIntent = true"))
    }

    @Test
    fun n11_delayedPlayAfterVpnRechecksManualPause() {
        val main = src("MainActivity.kt")
        val toggle = section(main, "private fun togglePlayPause() {", "private fun playNextTrack(")
        val delayed = section(toggle, "ensureVpnReadyIfNeeded {", "ctrl.play()")
        assertTrue(delayed.contains("if (userPausedMusic) return@ensureVpnReadyIfNeeded"))
    }

    @Test
    fun n11_prepareAndPlayHonorsManualPause() {
        val main = src("MainActivity.kt")
        val prep = section(main, "private fun prepareAndPlayCandidate(", "private fun findHttpResponseCode(")
        val guard = prep.indexOf("if (userPausedMusic)")
        val start = prep.indexOf("PlaybackService.playMusicStream(")
        assertTrue(guard >= 0)
        assertTrue(start > guard)
        assertTrue(prep.substring(guard, start).contains("return"))
    }

    // ---------- #24 ----------

    @Test
    fun n24_legacyUnknownOriginIsNotHydratedAsLibrary() {
        val liked = (0 until 1000).map { "vid_" + it }
        val searchSnap = listOf("vid_500", "s1", "s2")
        assertFalse(
            SessionQueueRestorePolicy.shouldHydrateFullLikedLibrary(
                MusicSourceMode.LIBRARY, QueueOrigin.UNKNOWN, searchSnap, liked
            )
        )
        assertFalse(
            SessionQueueRestorePolicy.shouldHydrateFullLikedLibrary(
                MusicSourceMode.LIBRARY, QueueOrigin.UNKNOWN, liked.subList(15, 75), liked
            )
        )
        assertTrue(
            SessionQueueRestorePolicy.shouldHydrateFullLikedLibrary(
                MusicSourceMode.LIBRARY, null, liked.subList(15, 75), liked
            )
        )
    }

    @Test
    fun n24_legacySnapshotMigrationDoesNotForceLibrary() {
        val main = src("MainActivity.kt")
        val restore = section(main, "private fun restorePlaybackSession()", "private fun currentMusicPositionForSave(")
        assertTrue(restore.contains("if (hydrateLiked) ru.charikov.ytmcar.player.QueueOrigin.LIBRARY"))
        assertTrue(restore.contains("QueueOrigin.UNKNOWN"))
        assertFalse(
            "legacy snapshot must not be blindly marked LIBRARY",
            restore.contains("else -> ru.charikov.ytmcar.player.QueueOrigin.LIBRARY")
        )
        assertTrue(restore.contains("snap.queueOriginBeforeGenerated"))
        assertFalse(restore.contains("queueOriginBeforeGenerated = ru.charikov.ytmcar.player.QueueOrigin.LIBRARY"))
    }

    @Test
    fun n24_queueOriginBeforeGeneratedRoundTrip() {
        val snap = SessionRestoreCodec.build(
            mode = MusicSourceMode.TRACK_WAVE,
            queue = listOf(track(1), track(2)),
            currentIndex = 0,
            positionMs = 500L,
            savedLibraryQueue = listOf(track(8), track(9)),
            savedLibraryIndex = 0,
            nowMs = 2L,
            queueOrigin = QueueOrigin.WAVE,
            queueOriginBeforeGenerated = QueueOrigin.SEARCH
        )
        val decoded = SessionRestoreCodec.decode(SessionRestoreCodec.encode(snap))!!
        assertEquals(QueueOrigin.WAVE, decoded.queueOrigin)
        assertEquals(QueueOrigin.SEARCH, decoded.queueOriginBeforeGenerated)

        val unknown = SessionRestoreCodec.build(
            mode = MusicSourceMode.LIBRARY,
            queue = listOf(track(3)),
            currentIndex = 0,
            positionMs = 0L,
            savedLibraryQueue = emptyList(),
            savedLibraryIndex = 0,
            nowMs = 3L,
            queueOrigin = QueueOrigin.UNKNOWN
        )
        assertEquals(QueueOrigin.UNKNOWN, SessionRestoreCodec.decode(SessionRestoreCodec.encode(unknown))!!.queueOrigin)

        val legacyObj = org.json.JSONObject(SessionRestoreCodec.encode(snap))
        legacyObj.remove("queueOrigin")
        legacyObj.remove("queueOriginBeforeGenerated")
        val legacy = legacyObj.toString()
        val legacyDecoded = SessionRestoreCodec.decode(legacy)!!
        assertNull(legacyDecoded.queueOrigin)
        assertNull(legacyDecoded.queueOriginBeforeGenerated)
    }

    @Test
    fun n24_autostartSearchFallbackMarksSearch() {
        val main = src("MainActivity.kt")
        val marker = "ytm.search(\"synthwave night drive\", \"Треки\")"
        val a = main.indexOf(marker)
        assertTrue(a >= 0)
        val block = main.substring(a, a + 700)
        assertTrue(block.contains("queueManager.setQueueAndSelect(found, 0)"))
        assertTrue(block.contains("queueOrigin = ru.charikov.ytmcar.player.QueueOrigin.SEARCH"))
        val save = section(main, "private fun savePlaybackSession()", "private fun maybePeriodicSessionSave(")
        assertTrue(save.contains("queueOriginBeforeGenerated = queueOriginBeforeGenerated"))
    }

    // ---------- #26 ----------

    @Test
    fun n26_qualitySwitchInMusicModeDoesNotBeginVideoSession() {
        val v = src("video/VideoTabController.kt")
        val q = section(v, "private fun showQualityPickerDialog()", "private fun saveCurrentProgressNow(")
        val guard = q.indexOf("if (PlaybackModeCoordinator.activeMode != PlaybackMode.VIDEO)")
        val begin = q.indexOf("PlaybackModeCoordinator.beginVideoSession")
        val play = q.indexOf("PlaybackService.playVideoStream(")
        assertTrue(guard >= 0)
        assertTrue(begin > guard)
        assertTrue(play > guard)
        val posterBranch = q.substring(guard, begin)
        assertTrue(posterBranch.contains("prefs.videoQuality = picked") || q.indexOf("prefs.videoQuality = picked") < guard)
        assertTrue(posterBranch.contains("activeStream = chosenStream"))
        assertTrue(posterBranch.contains("playerQualityPill?.text"))
        assertTrue(posterBranch.contains("return@setItems"))
        assertFalse(posterBranch.contains("beginVideoSession"))
        assertFalse(posterBranch.contains("playVideoStream"))
    }

    // ---------- #27 ----------

    @Test
    fun n27_queueTabUsesRecyclerView() {
        val main = src("MainActivity.kt")
        val queue = section(main, "private fun buildQueueView(): View {", "// ==================== 5. SETTINGS TAB")
        assertFalse(queue.contains("queueManager.tracks.forEachIndexed"))
        assertFalse(queue.contains("ScrollView("))
        assertTrue(queue.contains("RecyclerView(this)"))
        assertTrue(queue.contains("LinearLayoutManager(this@MainActivity)"))
        assertTrue(queue.contains("QueueTrackAdapter"))
        assertTrue(main.contains("setHasStableIds(true)"))
        assertTrue(queue.contains("Авторадио"))
        assertTrue(queue.contains("playTrackAt(idx, keepWave = playlistReturn.mode != MusicSourceMode.LIBRARY)"))
        assertTrue(queue.contains("queueScrollState"))
        assertTrue(queue.contains("idx == curIdx") || main.contains("position == currentIndex"))
    }

    // ---------- #30 ----------

    @Test
    fun n30_libraryScrollSavedUnderOwningTab() {
        val main = src("MainActivity.kt")
        val remember = section(main, "private fun rememberLibraryScroll()", "// #27: virtualized")
        assertTrue(remember.contains("libraryScrollOwnerTab"))
        assertTrue(remember.contains("libraryScrollByTab[owner]"))
        assertFalse(remember.contains("libraryScrollTab = libraryTab"))

        val chips = section(main, "chipRow.addView(chipBtn(t, t == libraryTab)", "root.addView(chipRow)")
        val saveAt = chips.indexOf("rememberLibraryScroll()")
        val mutateAt = chips.indexOf("libraryTab = t")
        assertTrue(saveAt >= 0 && mutateAt > saveAt)
        assertFalse(chips.contains("libraryScrollState = null"))

        val create = section(main, "private fun libraryRecyclerView(", "private fun buildLibraryView()")
        assertTrue(create.contains("libraryScrollOwnerTab = libraryTab"))
        assertTrue(create.contains("libraryScrollByTab[libraryTab]"))
    }

    // ---------- #31 ----------

    @Test
    fun n31_failedProbeIsNotRepeatedForDiagnostics() {
        val calls = AtomicInteger(0)
        val ok = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(503)
                .message("mock")
                .body(ByteArray(8) { 1 }.toResponseBody("video/mp4".toMediaType()))
                .build()
        }.build()
        val client = YtVideoClient(httpClientProvider = { ok }, oauthTokenProvider = { "" })
        val stream = ResolvedVideoStream("720p", 720, "https://example.test/a", null, "UA", "VISIONOS")
        val reason = client.probeStreamFailureReason(stream)
        assertEquals("Поток вернул HTTP 503", reason)
        assertEquals(1, calls.get())

        val v = src("video/YtVideoClient.kt")
        val resolve = section(v, "val chosen = VideoPlayerRules.selectStreamForQuality(streams, preferredQuality)", "if (isTvHtml5Client(chosen.clientName)")
        assertEquals(1, Regex("probeStreamFailureReason\\(chosen\\)").findAll(resolve).count())
        assertFalse(resolve.contains("probeStreamPlayable("))
        assertTrue(resolve.contains("val chosenProbeFailure = probeStreamFailureReason(chosen)"))
        assertTrue(resolve.contains("chosenProbeFailure == null"))
        assertTrue(v.contains("val probeErr = chosenProbeFailure + \" (\" + chosen.clientName + \")\""))
    }
}

