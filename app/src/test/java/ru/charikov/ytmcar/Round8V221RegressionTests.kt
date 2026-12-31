package ru.charikov.ytmcar

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import ru.charikov.ytmcar.player.LibraryCachePolicy
import ru.charikov.ytmcar.player.MusicSourceMode
import ru.charikov.ytmcar.player.QueueOrigin
import ru.charikov.ytmcar.player.SessionQueueRestorePolicy
import ru.charikov.ytmcar.player.SessionRestoreCodec
import ru.charikov.ytmcar.video.ResolvedVideoStream
import ru.charikov.ytmcar.video.YtVideoClient
import ru.charikov.ytmcar.ytm.YtmClient
import ru.charikov.ytmcar.ytm.YtmTrack
import java.io.File
import java.net.SocketTimeoutException

/**
 * v2.21 regression tests: #23 partial library pagination, #24 queue origin restore,
 * #08 manual VPN OFF mid-connect, #10 mediaId-checked position save, #11 manual pause clears
 * recovery, #16 background library takeover guard, #18 onTick playerMatches guard,
 * #25 CancellationException rethrow + accurate probe error, #26 quality switch on poster,
 * #27 RecyclerView in the library tab.
 */
class Round8V221RegressionTests {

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
    private fun batch(start: Int, count: Int) = (start until start + count).map { track(it) }

    // ---------- #23 ----------

    @Test
    fun n23_failedContinuationPageMarksResultPartial() = runBlocking {
        val r = YtmClient.paginateUniqueDetailed(
            firstBatch = batch(0, 200),
            firstContinuation = "c2",
            targetCount = 5000,
            maxPages = 40,
            idSelector = { it.videoId },
            fetchNextPage = { cont -> if (cont == "c2") batch(200, 200) to "c3" else null }
        )
        assertEquals(400, r.items.size)
        assertFalse("mid-pagination failure must be reported as partial", r.complete)
    }

    @Test
    fun n23_fullPaginationIsComplete() = runBlocking {
        val pages = mapOf(
            "c2" to (batch(200, 200) to "c3"),
            "c3" to (batch(400, 200) to null)
        )
        val r = YtmClient.paginateUniqueDetailed(
            batch(0, 200), "c2", 5000, 40, { it.videoId }, { pages[it] }
        )
        assertEquals(600, r.items.size)
        assertTrue(r.complete)
    }

    @Test
    fun n23_singleEmptyOrDuplicatePageWithNewContinuationDoesNotStop() = runBlocking {
        val pages = mapOf(
            "c2" to (emptyList<YtmTrack>() to "c3"),
            "c3" to (batch(0, 50) to "c4"),
            "c4" to (batch(200, 100) to null)
        )
        val r = YtmClient.paginateUniqueDetailed(
            batch(0, 200), "c2", 5000, 40, { it.videoId }, { pages[it] }
        )
        assertEquals(300, r.items.size)
        assertTrue(r.complete)
    }

    @Test
    fun n23_consecutiveEmptyPagesCapStopsAndMarksPartial() = runBlocking {
        var calls = 0
        val r = YtmClient.paginateUniqueDetailed(
            batch(0, 10), "e0", 5000, 40, { it.videoId }, {
                calls++
                emptyList<YtmTrack>() to ("e" + calls)
            }
        )
        assertEquals(YtmClient.MAX_CONSECUTIVE_EMPTY_PAGES, calls)
        assertFalse(r.complete)
    }

    @Test
    fun n23_pageCapWithRemainingContinuationIsPartial() = runBlocking {
        var calls = 0
        val r = YtmClient.paginateUniqueDetailed(
            batch(0, 10), "p1", 5000, 3, { it.videoId }, { c ->
                calls++
                batch(10 * calls, 10) to (c + "x")
            }
        )
        assertEquals(2, calls)
        assertFalse(r.complete)
    }

    @Test
    fun n23_partialFetchNeverShrinksCachedLikes() {
        val existing = batch(0, 1356)
        val partial = batch(0, 400)
        val merged = LibraryCachePolicy.mergeLikedCache(existing, partial, complete = false) { it.videoId }
        assertEquals(1356, merged.size)
        assertEquals(1356, merged.map { it.videoId }.toSet().size)
        val merged2 = LibraryCachePolicy.mergeLikedCache(batch(1000, 10), batch(0, 20), complete = false) { it.videoId }
        assertEquals(30, merged2.size)
        val replaced = LibraryCachePolicy.mergeLikedCache(existing, batch(0, 1355), complete = true) { it.videoId }
        assertEquals(1355, replaced.size)
        assertEquals(1356, LibraryCachePolicy.mergeLikedCache(existing, emptyList(), false) { it.videoId }.size)
    }

    @Test
    fun n23_activityUsesDetailedFetchAndMergePolicy() {
        val main = src("MainActivity.kt")
        assertFalse(main.contains("ytm.getLibrary(\"FEmusic_liked_videos\").getOrNull()"))
        assertTrue(main.contains("ytm.getLibraryDetailed(\"FEmusic_liked_videos\")"))
        assertTrue(main.contains("LibraryCachePolicy.mergeLikedCache"))
        val load = section(main, "private fun loadLibraryAndPlay(", "private fun refreshFullLikedLibraryQuietly(")
        assertTrue(load.contains("applyLikedLibraryFetch(fetch)"))
        assertFalse(load.contains("prefs.likedTracks = list"))
    }

    // ---------- #24 ----------

    @Test
    fun n24_searchHistoryPlaylistQueuesAreNotReplacedByLiked() {
        val liked = (0 until 1000).map { "vid_" + it }
        val searchSnap = listOf("vid_500", "s1", "s2")
        for (o in listOf(QueueOrigin.SEARCH, QueueOrigin.HISTORY, QueueOrigin.PLAYLIST)) {
            assertFalse(SessionQueueRestorePolicy.shouldHydrateFullLikedLibrary(MusicSourceMode.LIBRARY, o, searchSnap, liked))
        }
        assertTrue(SessionQueueRestorePolicy.shouldHydrateFullLikedLibrary(MusicSourceMode.LIBRARY, QueueOrigin.LIBRARY, liked.take(60), liked))
        assertFalse(SessionQueueRestorePolicy.shouldHydrateFullLikedLibrary(MusicSourceMode.TRACK_WAVE, QueueOrigin.LIBRARY, liked.take(60), liked))
    }

    @Test
    fun n24_legacySnapshotMigrationIsSafe() {
        val liked = (0 until 1000).map { "vid_" + it }
        assertTrue(SessionQueueRestorePolicy.shouldHydrateFullLikedLibrary(MusicSourceMode.LIBRARY, null, liked.subList(15, 75), liked))
        assertFalse(SessionQueueRestorePolicy.shouldHydrateFullLikedLibrary(MusicSourceMode.LIBRARY, null, listOf("vid_500", "x", "y"), liked))
        val shuffled = liked.subList(0, 60).reversed()
        assertFalse(SessionQueueRestorePolicy.shouldHydrateFullLikedLibrary(MusicSourceMode.LIBRARY, null, shuffled, liked))
    }

    @Test
    fun n24_originSurvivesSessionCodecRoundTrip() {
        val snap = SessionRestoreCodec.build(
            mode = MusicSourceMode.LIBRARY,
            queue = listOf(track(1), track(2)),
            currentIndex = 0,
            positionMs = 1000L,
            savedLibraryQueue = emptyList(),
            savedLibraryIndex = 0,
            nowMs = 1L,
            queueOrigin = QueueOrigin.SEARCH
        )
        val decoded = SessionRestoreCodec.decode(SessionRestoreCodec.encode(snap))!!
        assertEquals(QueueOrigin.SEARCH, decoded.queueOrigin)
        val legacy = SessionRestoreCodec.encode(snap).replace(",\"queueOrigin\":\"SEARCH\"", "")
        assertNull(SessionRestoreCodec.decode(legacy)!!.queueOrigin)
    }

    @Test
    fun n24_playTrackAtKeepsOriginAndSelectionSitesSetIt() {
        val main = src("MainActivity.kt")
        val play = section(main, "private fun playTrackAt(index: Int", "val cachedCandidates = streamPrefetchCache.get")
        assertTrue(play.contains("playlistReturn.resetToLibrary()"))
        assertFalse("playTrackAt must not reset queue origin to LIBRARY", play.contains("queueOrigin = ru.charikov.ytmcar.player.QueueOrigin.LIBRARY"))
        assertTrue(main.contains("queueOrigin = ru.charikov.ytmcar.player.QueueOrigin.SEARCH"))
        assertTrue(main.contains("\"История\" -> ru.charikov.ytmcar.player.QueueOrigin.HISTORY"))
        assertTrue(main.contains("\"Плейлисты\" -> ru.charikov.ytmcar.player.QueueOrigin.PLAYLIST"))
        val restore = section(main, "private fun restorePlaybackSession()", "private fun currentMusicPositionForSave(")
        assertTrue(restore.contains("SessionQueueRestorePolicy.shouldHydrateFullLikedLibrary"))
        assertTrue(restore.contains("if (hydrateLiked)"))
    }

    // ---------- #08 ----------

    @Test
    fun n08_manualStopWorksDuringConnect() {
        val main = src("MainActivity.kt")
        val stop = section(main, "private fun stopVless() {", "// ==================== CAR AUDIO")
        assertFalse("stopVless must not bail out while transitioning", stop.contains("if (isVpnTransitioning) return"))
        assertTrue(stop.contains("vpnIntentGeneration.incrementAndGet()"))
        assertTrue(stop.contains("connectJob.cancel()"))
        assertTrue(stop.contains("prefs.vpnWasEnabled = false"))
        assertTrue(stop.contains("recoveryJob?.cancel()"))
        assertTrue(stop.contains("stopSystemVpnTunnel()"))
        assertTrue(stop.contains("XrayManager.stop()"))
        val start = section(main, "private suspend fun startVlessProfileLocked(", "private suspend fun startAndProbeProfile(")
        assertTrue(start.contains("if (intentGen != vpnIntentGeneration.get()) return false"))
        assertTrue(start.contains("prefs.vpnWasEnabled = false"))
        assertTrue(main.contains("val connectingNow = isVpnTransitioning"))
        assertTrue(main.contains("if (connectingNow || runningMatchesProtocol) {"))
    }

    // ---------- #10 ----------

    @Test
    fun n10_positionSaveChecksMediaIdAndTrackBoundFallback() {
        val main = src("MainActivity.kt")
        val fn = section(main, "private fun currentMusicPositionForSave(", "private fun savePlaybackSession()")
        assertTrue(fn.contains("ctrl?.currentMediaItem?.mediaId == expectedTrackId"))
        assertTrue(fn.contains("lastValidMusicTrackId == expectedTrackId"))
        assertTrue(fn.contains("pendingMusicResume.videoId == expectedTrackId"))
        assertTrue(fn.contains("private var lastValidMusicTrackId") || main.contains("private var lastValidMusicTrackId"))
        val play = section(main, "private fun playTrackAt(index: Int", "val track = queueManager.selectIndex(index) ?: return")
        assertTrue("outgoing position saved before switching queue", play.contains("currentMusicPositionForSave(outgoingTrack.videoId)"))
    }

    // ---------- #11 ----------

    @Test
    fun n11_manualPauseClearsRecoveryAndBlocksAutoResume() {
        val main = src("MainActivity.kt")
        val toggle = section(main, "private fun togglePlayPause() {", "private fun playNextTrack(")
        val pauseBranch = section(toggle, "if (shouldShowPauseNow()) {", "ctrl.pause()")
        assertTrue(pauseBranch.contains("musicNeedsRecovery = false"))
        assertTrue(pauseBranch.contains("userPausedMusic = true"))
        val rec = section(main, "private fun recoverStalledPlaybackIfNeeded() {", "PlaybackMode.VIDEO -> {")
        assertTrue(rec.contains("if (userPausedMusic) {"))
        assertTrue(main.contains("reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST"))
        assertTrue("steering pause during a switch is recorded unless it is the internal pause", main.contains("ignoreInternalPauseIntent"))
    }

    // ---------- #16 ----------

    @Test
    fun n16_backgroundLibraryChecksGenerationAndProtectsPausedIndexZeroQueue() {
        val main = src("MainActivity.kt")
        val load = section(main, "private fun loadLibraryAndPlay(", "private fun refreshFullLikedLibraryQuietly(")
        assertTrue(load.contains("authGenAtStart != authSessionGeneration.get()"))
        assertTrue(load.indexOf("authGenAtStart != authSessionGeneration.get()") < load.indexOf("applyLikedLibraryFetch(fetch)"))
        assertTrue(load.contains("(!startedEmpty && queueManager.isNotEmpty)"))
        assertFalse(load.contains("queueManager.currentIndex > 0"))
        val quiet = section(main, "private fun refreshFullLikedLibraryQuietly()", "private fun loadLibraryTab(")
        assertTrue(quiet.contains("libraryRefreshGeneration.incrementAndGet()"))
        assertTrue(quiet.contains("refreshGen != libraryRefreshGeneration.get()"))
        assertTrue(quiet.contains("authGenAtStart != authSessionGeneration.get()"))
        val takeover = section(main, "private fun hasUserTakenOverPlayback(", "private fun applyLikedLibraryFetch(")
        assertTrue(takeover.contains("userPausedMusic"))
    }

    // ---------- #18 ----------

    @Test
    fun n18_onTickSavesOnlyWhenPlayerMatches() {
        val v = src("video/VideoTabController.kt")
        val tick = section(v, "fun onTick(", "val showPause = PlayerUiRules.shouldShowPauseIcon(")
        val save = section(tick, "Persist resume position every 5 seconds", "progressStore.save(vid.videoId, clamped, durMs)")
        assertTrue(save.contains("playerMatchesForSave"))
        assertTrue(tick.contains("val playerMatchesForSave = playerMatches && activeVideo?.videoId == vid.videoId"))
    }

    // ---------- #25 ----------

    @Test
    fun n25_cancellationIsRethrownEverywhere() {
        val catchRe = Regex("catch\\s*\\([^)]*:\\s*Exception\\)")
        for (f in listOf("ytm/YtmClient.kt", "video/YtVideoClient.kt", "ytm/TvJsDecipherer.kt")) {
            val lines = src(f).split("\n")
            var seen = 0
            for (i in lines.indices) {
                val l = lines[i]
                if (catchRe.containsMatchIn(l)) {
                    seen++
                    val window = l + "\n" + (lines.getOrNull(i + 1) ?: "")
                    assertTrue(f + ":" + (i + 1) + " swallows cancellation: " + l, window.contains("CancellationException) throw e"))
                }
            }
            assertTrue(f, seen > 0)
        }
    }

    @Test
    fun n25_cancellationPropagatesFromPaginationFetch() = runBlocking {
        try {
            YtmClient.paginateUniqueDetailed(
                batch(0, 5), "c2", 5000, 40, { it.videoId },
                { throw CancellationException("cancelled") }
            )
            fail("CancellationException must propagate")
        } catch (e: CancellationException) {
            assertEquals("cancelled", e.message)
        }
    }

    private fun probeClient(code: Int, throwTimeout: Boolean = false): YtVideoClient {
        val ok = OkHttpClient.Builder().addInterceptor { chain ->
            if (throwTimeout) throw SocketTimeoutException("timeout")
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("mock")
                .body(ByteArray(32) { 1 }.toResponseBody("video/mp4".toMediaType()))
                .build()
        }.build()
        return YtVideoClient(httpClientProvider = { ok }, oauthTokenProvider = { "" })
    }

    @Test
    fun n25_probeReportsActualFailureReason() {
        val s = ResolvedVideoStream("720p", 720, "https://example.test/a", null, "UA", "VISIONOS")
        assertNull(probeClient(200).probeStreamFailureReason(s))
        assertEquals("Поток вернул HTTP 403", probeClient(403).probeStreamFailureReason(s))
        assertNull(probeClient(206).probeStreamFailureReason(s))
        assertEquals("Поток вернул HTTP 503", probeClient(503).probeStreamFailureReason(s))
        val timeout = probeClient(200, throwTimeout = true).probeStreamFailureReason(s)!!
        assertTrue(timeout, timeout.startsWith("SocketTimeoutException"))
        assertFalse(timeout.contains("403"))
        val v = src("video/YtVideoClient.kt")
        assertFalse(v.contains("\"Поток вернул 403 (\" + chosen.clientName"))
        assertTrue(v.contains("probeStreamFailureReason(chosen)"))
    }

    // ---------- #26 ----------

    @Test
    fun n26_qualitySwitchOnPosterUsesVideoProgressAndMarksOwnership() {
        val v = src("video/VideoTabController.kt")
        val q = section(v, "private fun showQualityPickerDialog()", "private fun saveCurrentProgressNow(")
        assertTrue(q.contains("val videoOwnsPlayerNow = PlaybackModeCoordinator.activeMode == PlaybackMode.VIDEO &&"))
        assertTrue(q.contains("player?.currentMediaItem?.mediaId == vid.videoId"))
        assertTrue(q.contains("progressStore.get(vid.videoId)?.positionMs"))
        assertTrue(q.contains("videoSessionOwnsPlayer = true"))
        val notOwned = section(q, "} else {", "val chosenStream")
        assertTrue(notOwned.contains("wasPlaying = false"))
        assertFalse(notOwned.contains("player?.currentPosition"))
    }

    // ---------- #27 ----------

    @Test
    fun n27_libraryUsesRecyclerView() {
        val main = src("MainActivity.kt")
        val lib = section(main, "private fun buildLibraryView(): View {", "// ==================== 4. QUEUE TAB")
        assertFalse(lib.contains("list.forEachIndexed"))
        assertTrue(lib.contains("libraryRecyclerView(list)"))
        assertTrue(main.contains("LinearLayoutManager(this@MainActivity)"))
        assertTrue(main.contains("setHasStableIds(true)"))
        for (tab in listOf("Понравившиеся", "Плейлисты", "История", "Новинки")) assertTrue(lib.contains(tab))
        val nr = section(main, "private fun buildNewReleasesLibraryBlock()", "// ==================== PLAYBACK & ACTIONS")
        assertFalse(nr.contains("list.forEachIndexed"))
    }
}
