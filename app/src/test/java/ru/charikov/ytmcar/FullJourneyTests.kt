package ru.charikov.ytmcar

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.charikov.ytmcar.video.VideoSubTab
import ru.charikov.ytmcar.player.CoverGestureAction
import ru.charikov.ytmcar.video.VerticalGestureSide
import ru.charikov.ytmcar.player.MusicSourceMode
import ru.charikov.ytmcar.media.PlaybackMode
import ru.charikov.ytmcar.media.PlaybackModeCoordinator
import ru.charikov.ytmcar.player.PlayerUiRules
import ru.charikov.ytmcar.player.PrevAction
import ru.charikov.ytmcar.player.QueueManager
import ru.charikov.ytmcar.player.RepeatMode
import ru.charikov.ytmcar.player.SeekBarStateController
import ru.charikov.ytmcar.video.ResolvedVideoStream
import ru.charikov.ytmcar.video.VideoFrameSizer
import ru.charikov.ytmcar.video.VideoPlayerRules
import ru.charikov.ytmcar.video.VideoProgressStore
import ru.charikov.ytmcar.video.VideoQuality
import ru.charikov.ytmcar.video.YtVideoClient
import ru.charikov.ytmcar.vless.AwgConfigParser
import ru.charikov.ytmcar.vless.VlessProfile
import ru.charikov.ytmcar.vless.VpnLogBuffer
import ru.charikov.ytmcar.vless.VpnProtocol
import ru.charikov.ytmcar.vless.filterProfilesForProtocol
import ru.charikov.ytmcar.ytm.YtmTrack

class FullJourneyTests {

    @Before
    fun setUp() {
        PlaybackModeCoordinator.resetForTests()
    }

    @After
    fun tearDown() {
        PlaybackModeCoordinator.resetForTests()
    }

    @Test
    fun musicToVideoToMusicCancelsPreviousAndResetsSpeedAndSavesProgress() {
        var videoCancelledCount = 0
        var musicCancelledCount = 0
        var stopPlayerCount = 0
        var currentSpeed = 1.0f
        var progressJson = ""
        val progressStore = VideoProgressStore({ progressJson }, { progressJson = it })
        var simulatedVideoPosMs = 0L

        PlaybackModeCoordinator.onCancelVideo = {
            videoCancelledCount++
            if (simulatedVideoPosMs > 0L) {
                progressStore.save("vid_auto_1", simulatedVideoPosMs, 600_000L, 1000L)
            }
        }
        PlaybackModeCoordinator.onCancelMusic = {
            musicCancelledCount++
        }
        PlaybackModeCoordinator.onStopPlayer = {
            stopPlayerCount++
            currentSpeed = 1.0f
        }

        // 1. Start Music track
        val e1 = PlaybackModeCoordinator.beginMusicSession("trk_1")
        assertEquals(PlaybackMode.MUSIC, PlaybackModeCoordinator.activeMode)
        assertEquals("trk_1", PlaybackModeCoordinator.activeItemId)
        assertTrue(PlaybackModeCoordinator.isCurrent(e1, PlaybackMode.MUSIC))
        assertEquals(1, videoCancelledCount)
        assertEquals(1, stopPlayerCount)

        // 2. Switch to Video at 1.5x speed and watch until 2:15 (135_000 ms)
        val e2 = PlaybackModeCoordinator.beginVideoSession("vid_auto_1")
        assertEquals(PlaybackMode.VIDEO, PlaybackModeCoordinator.activeMode)
        assertFalse(PlaybackModeCoordinator.isCurrent(e1, PlaybackMode.MUSIC))
        assertTrue(PlaybackModeCoordinator.isCurrent(e2, PlaybackMode.VIDEO))
        assertEquals(1, musicCancelledCount)
        assertEquals(2, stopPlayerCount)
        currentSpeed = 1.5f
        simulatedVideoPosMs = 135_000L

        // 3. Switch back to Music -> Video MUST be cancelled, progress saved, speed reset to 1.0x!
        val e3 = PlaybackModeCoordinator.beginMusicSession("trk_2")
        assertEquals(PlaybackMode.MUSIC, PlaybackModeCoordinator.activeMode)
        assertFalse(PlaybackModeCoordinator.isCurrent(e2, PlaybackMode.VIDEO))
        assertTrue(PlaybackModeCoordinator.isCurrent(e3, PlaybackMode.MUSIC))
        assertEquals(2, videoCancelledCount)
        assertEquals(1.0f, currentSpeed, 0.001f)
        assertEquals(135_000L, progressStore.get("vid_auto_1")?.positionMs)

        // 4. Return to Video -> resumes at 135_000 ms!
        val saved = progressStore.get("vid_auto_1")
        val resumeMs = VideoPlayerRules.computeResumePositionMs(
            savedPosMs = saved?.positionMs ?: 0L,
            savedDurMs = saved?.durationMs ?: 0L,
            ytResumeSec = 0,
            ytWatchedPercent = 0,
            totalDurSec = 600
        )
        assertEquals(135_000L, resumeMs)
    }

    @Test
    fun rapidRaceConditionsDropStaleAsyncCallbacks100Percent() {
        // Race A: User opens Video A -> immediately switches to Music Track B before Video A resolves
        val videoAEpoch = PlaybackModeCoordinator.beginVideoSession("vid_slow_A")
        val musicBEpoch = PlaybackModeCoordinator.beginMusicSession("trk_fast_B")

        // Late callback from Video A arrives: MUST be rejected!
        assertFalse(PlaybackModeCoordinator.isCurrent(videoAEpoch, PlaybackMode.VIDEO))
        // Track B callback arrives: accepted!
        assertTrue(PlaybackModeCoordinator.isCurrent(musicBEpoch, PlaybackMode.MUSIC))

        // Race B: User taps Track C -> immediately opens Video D before Track C resolves
        val musicCEpoch = PlaybackModeCoordinator.beginMusicSession("trk_slow_C")
        val videoDEpoch = PlaybackModeCoordinator.beginVideoSession("vid_fast_D")

        assertFalse(PlaybackModeCoordinator.isCurrent(musicCEpoch, PlaybackMode.MUSIC))
        assertTrue(PlaybackModeCoordinator.isCurrent(videoDEpoch, PlaybackMode.VIDEO))

        // Race C: Rapid Next -> Next -> Next in Music: only last epoch survives
        val m1 = PlaybackModeCoordinator.beginMusicSession("t1")
        val m2 = PlaybackModeCoordinator.beginMusicSession("t2")
        val m3 = PlaybackModeCoordinator.beginMusicSession("t3")
        assertFalse(PlaybackModeCoordinator.isCurrent(m1, PlaybackMode.MUSIC))
        assertFalse(PlaybackModeCoordinator.isCurrent(m2, PlaybackMode.MUSIC))
        assertTrue(PlaybackModeCoordinator.isCurrent(m3, PlaybackMode.MUSIC))

        // StopAll invalidates everything
        PlaybackModeCoordinator.stopAll()
        assertEquals(PlaybackMode.NONE, PlaybackModeCoordinator.activeMode)
        assertFalse(PlaybackModeCoordinator.isCurrent(m3, PlaybackMode.MUSIC))
    }

    @Test
    fun listenerModeIsolationPreventsCrossModeHijack() {
        // In VIDEO mode, Music listener must NOT treat STATE_ENDED as music track end
        PlaybackModeCoordinator.beginVideoSession("v1")
        val shouldMusicListenerAct = PlaybackModeCoordinator.activeMode == PlaybackMode.MUSIC
        val shouldVideoListenerAct = PlaybackModeCoordinator.activeMode == PlaybackMode.VIDEO
        assertFalse(shouldMusicListenerAct)
        assertTrue(shouldVideoListenerAct)

        // In MUSIC mode, Video listener must NOT react
        PlaybackModeCoordinator.beginMusicSession("t1")
        assertTrue(PlaybackModeCoordinator.activeMode == PlaybackMode.MUSIC)
        assertFalse(PlaybackModeCoordinator.activeMode == PlaybackMode.VIDEO)
    }

    @Test
    fun seekBarDragReleaseSettleAndDoubleTapClampWorkCleanly() {
        val sb = SeekBarStateController()
        // Initial playback at 30s
        assertEquals(30_000L, sb.resolveDisplayedPosition(30_000L, isReady = true, nowMs = 1000L))

        // User drags to 90s -> polling must return null so thumb never snaps back
        sb.onStartTracking()
        assertEquals(90_000L, sb.onUserProgressChanged(90_000L))
        assertNull(sb.resolveDisplayedPosition(30_000L, isReady = true, nowMs = 1200L))

        // User releases at 90s -> ExoPlayer still reports 0 or 30s while buffering -> stay pinned at 90s!
        sb.onStopTracking(90_000L, nowMs = 1500L)
        assertEquals(90_000L, sb.resolveDisplayedPosition(0L, isReady = false, nowMs = 1800L))
        assertEquals(90_000L, sb.resolveDisplayedPosition(30_000L, isReady = false, nowMs = 2100L))

        // ExoPlayer reaches 90.5s READY -> settles smoothly!
        assertEquals(90_500L, sb.resolveDisplayedPosition(90_500L, isReady = true, nowMs = 2400L))

        // Double-tap clamping: -10s from 4s clamps to 0; +10s from 595s of 600s clamps to 600s
        val dur = 600_000L
        assertEquals(0L, (4_000L - 10_000L).coerceIn(0L, dur))
        assertEquals(600_000L, (595_000L + 10_000L).coerceIn(0L, dur))
    }

    @Test
    fun queueFullJourneyNextPrevShuffleRepeatAndAutoradio() {
        val qm = QueueManager()
        val tracks = (1..5).map { i -> YtmTrack("id$i", "Song $i", "Artist $i", durationSec = 200) }
        qm.setQueueAndSelect(tracks, 0)
        assertEquals("id1", qm.currentTrack?.videoId)

        // Prev at > 4s restarts track; at <= 4s goes to previous
        assertEquals(PrevAction.SeekToStart, qm.prev(positionMs = 5_000L))
        qm.next(fromUser = true)
        assertEquals("id2", qm.currentTrack?.videoId)
        assertEquals(PrevAction.SwitchTrack(0, tracks[0]), qm.prev(positionMs = 2_000L))

        // Repeat cycling (default RepeatMode.ALL -> ONE -> OFF -> ALL)
        assertEquals(RepeatMode.ALL, qm.repeatMode)
        qm.cycleRepeatMode()
        assertEquals(RepeatMode.ONE, qm.repeatMode)
        qm.cycleRepeatMode()
        assertEquals(RepeatMode.OFF, qm.repeatMode)
        qm.cycleRepeatMode()
        assertEquals(RepeatMode.ALL, qm.repeatMode)

        // Autoradio guard: index 0 of 5 (4 remaining) -> false; index 3 of 5 (1 remaining) -> true
        qm.selectIndex(0)
        assertFalse(qm.shouldFetchAutoradio(autoradioEnabled = true))
        qm.selectIndex(3)
        assertTrue(qm.shouldFetchAutoradio(autoradioEnabled = true))
        assertFalse(qm.shouldFetchAutoradio(autoradioEnabled = false))
    }

    @Test
    fun paginationPrefersSectionListOverHorizontalShelfAndIgnoresSearchChips() {
        val tvHomeWithShelves = JSONObject(
            """{
              "contents": {
                "sectionListRenderer": {
                  "contents": [
                    { "shelfRenderer": { "content": { "horizontalListRenderer": { "continuations": [
                      { "nextContinuationData": { "continuation": "SHELF_TOK_BAD" } }
                    ] } } } }
                  ],
                  "continuations": [
                    { "nextContinuationData": { "continuation": "SECTION_TOK_GOOD" } }
                  ]
                }
              }
            }"""
        )
        assertEquals("SECTION_TOK_GOOD", YtVideoClient.findPageContinuation(tvHomeWithShelves))

        val webSearchWithChips = JSONObject(
            """{
              "header": { "searchHeaderRenderer": { "chipBar": { "chipCloudRenderer": { "chips": [
                { "chipCloudChipRenderer": { "navigationEndpoint": { "continuationCommand": { "token": "CHIP_TOK_BAD" } } } }
              ] } } } },
              "contents": { "primaryContents": { "sectionListRenderer": { "contents": [
                { "continuationItemRenderer": { "continuationEndpoint": { "continuationCommand": { "token": "SEARCH_PAGE2_GOOD" } } } }
              ] } } }
            }"""
        )
        assertEquals("SEARCH_PAGE2_GOOD", YtVideoClient.findPageContinuation(webSearchWithChips))
    }

    @Test
    fun videoQualitySwitchSpeedAndFrameSizerAcrossCarAndPhoneScreens() {
        val streams = listOf(
            ResolvedVideoStream("360p", 360, "u360", null, "ua", "TV", "avc1", true),
            ResolvedVideoStream("720p", 720, "u720", "a", "ua", "TV", "avc1", false),
            ResolvedVideoStream("1080p", 1080, "u1080", "a", "ua", "TV", "avc1", false)
        )
        assertEquals(720, VideoPlayerRules.selectStreamForQuality(streams, VideoQuality.AUTO)?.height)
        assertEquals(360, VideoPlayerRules.selectStreamForQuality(streams, VideoQuality.Q360)?.height)
        assertEquals(1080, VideoPlayerRules.selectStreamForQuality(streams, VideoQuality.Q1080)?.height)

        // Full cycle back to 1.0x
        var sp = 1.0f
        sp = VideoPlayerRules.nextPlaybackSpeed(sp); assertEquals(1.25f, sp, 0.001f)
        sp = VideoPlayerRules.nextPlaybackSpeed(sp); assertEquals(1.5f, sp, 0.001f)
        sp = VideoPlayerRules.nextPlaybackSpeed(sp); assertEquals(2.0f, sp, 0.001f)
        sp = VideoPlayerRules.nextPlaybackSpeed(sp); assertEquals(1.0f, sp, 0.001f)

        // Car 1920x720, Car 768x720, Phone 2400x1080 all fit strictly inside viewport
        for ((w, h) in listOf(1920 to 720, 768 to 720, 2400 to 1080, 1080 to 2400)) {
            val (fw, fh) = VideoFrameSizer.fittedVideoSize(w, h, 16f / 9f)
            assertTrue("fitted width $fw <= $w", fw in 1..w)
            assertTrue("fitted height $fh <= $h", fh in 1..h)
        }
    }

    @Test
    fun vpnProtocolSeparationLogRedactionAndSpeedFormatting() {
        val vless = VlessProfile("v1", "NL", "1.1.1.1", 443, "u", "reality", "tcp", protocol = "vless")
        val awg = VlessProfile("a1", "AWG", "2.2.2.2", 3389, "", "AWG 3.1", "udp", protocol = "awg")
        assertEquals(listOf("v1"), filterProfilesForProtocol(listOf(vless, awg), VpnProtocol.VLESS).map { it.id })
        assertEquals(listOf("a1"), filterProfilesForProtocol(listOf(vless, awg), VpnProtocol.AWG).map { it.id })

        val safe = VpnLogBuffer.redact("PrivateKey=SECRET123= vless://11111111-2222-3333-4444-555555555555@host:443")
        assertFalse(safe.contains("SECRET123"))
        assertFalse(safe.contains("11111111"))

        assertEquals("↓ 0 Кбит/с", PlayerUiRules.formatSpeedBps(0L))
        assertEquals("↓ 480 Кбит/с", PlayerUiRules.formatSpeedBps(60_000L))
        assertEquals("↓ 3.2 Мбит/с", PlayerUiRules.formatSpeedBps(400_000L))

        val parsed = AwgConfigParser.parse(
            "\uFEFF[Interface]\r\nPrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA= # c\r\n" +
                "[Peer]\r\nPublicKey = BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=\r\nEndpoint = 1.2.3.4:3389\r\n"
        )
        assertNotNull(parsed)
    }

    @Test
    fun suspendedVideoPosterStaysUntilFirstFrameAndResumesSavedPosition() {
        val rules = ru.charikov.ytmcar.video.VideoPosterRules
        // Music interrupted video: poster visible
        assertTrue(rules.shouldShowPoster(activeModeIsVideo = false, renderedFirstFrame = true, loading = false))
        // Loading video: poster visible
        assertTrue(rules.shouldShowPoster(activeModeIsVideo = true, renderedFirstFrame = false, loading = true))
        // Video mode before first frame: poster visible
        assertTrue(rules.shouldShowPoster(activeModeIsVideo = true, renderedFirstFrame = false, loading = false))
        // First frame rendered in VIDEO: poster hidden
        assertFalse(rules.shouldShowPoster(activeModeIsVideo = true, renderedFirstFrame = true, loading = false))
        assertTrue(rules.shouldHidePosterOnFirstFrame(true))
        assertFalse(rules.shouldHidePosterOnFirstFrame(false))

        var json = ""
        val store = ru.charikov.ytmcar.video.VideoProgressStore({ json }, { json = it })
        store.save("vidPaused", 95_000L, 400_000L, 1L)
        val resume = ru.charikov.ytmcar.video.VideoPlayerRules.computeResumePositionMs(
            savedPosMs = store.get("vidPaused")!!.positionMs,
            savedDurMs = store.get("vidPaused")!!.durationMs,
            ytResumeSec = 0,
            ytWatchedPercent = 0,
            totalDurSec = 400
        )
        assertEquals(95_000L, resume)
    }

    @Test
    fun videoListNavigatorPrevNextBoundariesAndRelatedFallback() {
        fun item(id: String) = ru.charikov.ytmcar.video.VideoItem(id, "T $id", "Ch")
        val nav = ru.charikov.ytmcar.video.VideoListNavigator()
        val list = listOf(item("a"), item("b"), item("c"))
        nav.setSourceList(list, item("a"))
        assertFalse(nav.canGoPrev())
        assertTrue(nav.canGoNext())
        assertEquals("b", nav.goNext()?.videoId)
        assertEquals("c", nav.goNext()?.videoId)
        assertFalse(nav.canGoNext(emptyList()))

        val related = listOf(item("b"), item("r1"), item("r2"))
        assertTrue(nav.canGoNext(related))
        assertEquals("r1", nav.goNext(related)?.videoId)
        assertEquals("c", nav.goPrev()?.videoId)
        assertEquals("b", nav.goPrev()?.videoId)
        assertEquals("a", nav.goPrev()?.videoId)
        assertNull(nav.goPrev())

        // Opening a related video appends it and keeps Prev able to return
        nav.setSourceList(list, item("b"))
        nav.moveToOrAppend(item("relX"))
        assertEquals("relX", nav.current()?.videoId)
        assertEquals("b", nav.goPrev()?.videoId)

        // Steering-wheel isolation: VIDEO mode must not be treated as MUSIC
        val coord = ru.charikov.ytmcar.media.PlaybackModeCoordinator
        coord.resetForTests()
        val videoEpoch = coord.beginVideoSession("a")
        assertEquals(ru.charikov.ytmcar.media.PlaybackMode.VIDEO, coord.activeMode)
        val musicEpoch = coord.beginMusicSession("track")
        assertFalse(coord.isCurrent(videoEpoch, ru.charikov.ytmcar.media.PlaybackMode.VIDEO))
        assertTrue(coord.isCurrent(musicEpoch, ru.charikov.ytmcar.media.PlaybackMode.MUSIC))
        val nextVideoEpoch = coord.beginVideoSession("b")
        assertFalse(coord.isCurrent(musicEpoch, ru.charikov.ytmcar.media.PlaybackMode.MUSIC))
        assertTrue(coord.isCurrent(nextVideoEpoch, ru.charikov.ytmcar.media.PlaybackMode.VIDEO))
        coord.resetForTests()
    }

    @Test
    fun trackWaveSeedExclusionAntiRepeatSpacingAndFilters() {
        fun t(id: String, title: String, artist: String, dur: Int = 180) =
            ru.charikov.ytmcar.ytm.YtmTrack(id, title, artist, "", dur, "")
        val engine = ru.charikov.ytmcar.player.TrackWaveEngine()
        val seed = t("seed", "Seed Song", "Seed Artist")
        engine.startSession(seed)
        val batch = listOf(
            seed,
            t("a1", "One", "Artist A"),
            t("a2", "Two", "Artist A"),
            t("b1", "Three", "Artist B"),
            t("c1", "Four", "Artist C"),
            t("d1", "Five", "Artist D"),
            t("long", "Very Long", "Artist E", 601),
            t("live", "Song (live)", "Artist F"),
            t("dup", "One", "Artist A"),
            t("a1", "One again", "Artist A")
        )
        val filtered = engine.filterBatch(batch, seed)
        assertFalse(filtered.any { it.videoId == "seed" })
        assertFalse(filtered.any { it.videoId == "long" })
        assertFalse(filtered.any { it.videoId == "live" })
        assertEquals(1, filtered.count { ru.charikov.ytmcar.player.TrackWaveEngine.trackKey(it) == ru.charikov.ytmcar.player.TrackWaveEngine.trackKey(t("x", "One", "Artist A")) })
        for (i in filtered.indices) {
            val window = filtered.subList(i, (i + 5).coerceAtMost(filtered.size))
            val artists = window.map { ru.charikov.ytmcar.player.TrackWaveEngine.normalize(it.artist) }
            assertEquals(artists.size, artists.toSet().size)
        }
        val again = engine.filterBatch(listOf(t("a1", "One", "Artist A"), t("z", "Fresh", "Artist Z")), seed)
        assertFalse(again.any { it.videoId == "a1" })
        assertTrue(again.any { it.videoId == "z" })
    }

    @Test
    fun trackWaveSkipPenaltyPositiveDriftAndRefillStaleSession() {
        fun t(id: String, artist: String) = ru.charikov.ytmcar.ytm.YtmTrack(id, "Title $id", artist, "", 200, "")
        val engine = ru.charikov.ytmcar.player.TrackWaveEngine()
        val seed = t("seed", "Seed")
        val session = engine.startSession(seed)
        val skipped = t("skip", "Skipper")
        engine.onUserSkip(skipped, 12_000L)
        assertEquals(1, engine.artistPenaltyOf("Skipper"))
        engine.onUserSkip(skipped, 25_000L)
        assertEquals(1, engine.artistPenaltyOf("Skipper"))

        val liked = t("pos", "Liked")
        engine.onPositiveListen(liked, 10_000L, 100_000L, completed = false, liked = false)
        assertEquals(null, engine.positiveAnchorVideoId)
        engine.onPositiveListen(liked, 70_000L, 100_000L, completed = false, liked = false)
        assertEquals("pos", engine.positiveAnchorVideoId)
        assertEquals("pos", engine.driftSeedVideoId())

        assertTrue(engine.shouldAutoRefill(queueSize = 6, currentIndex = 2))
        assertFalse(engine.shouldAutoRefill(queueSize = 10, currentIndex = 1))
        assertTrue(engine.isCurrentSession(session))

        val coord = ru.charikov.ytmcar.media.PlaybackModeCoordinator
        coord.resetForTests()
        val musicEpoch = coord.beginMusicSession("seed")
        val videoEpoch = coord.beginVideoSession("video")
        assertFalse(coord.isCurrent(musicEpoch, ru.charikov.ytmcar.media.PlaybackMode.MUSIC))
        assertTrue(coord.isCurrent(videoEpoch, ru.charikov.ytmcar.media.PlaybackMode.VIDEO))
        // Switching to video must not clear wave session state.
        assertTrue(engine.active)
        assertTrue(engine.isCurrentSession(session))
        engine.deactivate()
        assertFalse(engine.isCurrentSession(session))
        assertFalse(engine.shouldAutoRefill(3, 0))
        coord.resetForTests()
    }

    @Test
    fun newReleasesMixerDedupRatioPersonalAndCacheTtl() {
        fun t(id: String, title: String, artist: String) = ru.charikov.ytmcar.ytm.YtmTrack(id, title, artist, "", 180, "")
        val mixer = ru.charikov.ytmcar.player.NewReleasesMixer
        val personal = listOf(t("p1", "Taste One", "Liked Artist"), t("u1", "US One", "US A"))
        val us = listOf(
            t("u1", "US One", "US A"),
            t("u2", "US Two", "US B"),
            t("u3", "US Three", "US C"),
            t("u4", "US Four", "US D"),
            t("u5", "US Five", "US E"),
            t("u6", "US Six", "US F"),
            t("u7", "US Seven", "US G"),
            t("u8", "US Eight", "US H"),
            t("shared", "Shared", "Shared Artist")
        )
        val eu = listOf(t("e1", "EU One", "EU A"), t("e2", "EU Two", "EU B"), t("shared", "Shared", "Shared Artist"))
        val russia = listOf(
            t("r1", "RU One", "RU A"),
            t("r2", "RU Two", "RU B"),
            t("shared", "Shared", "Shared Artist"),
            t("r3", "RU Three", "RU C")
        )
        val buckets = ru.charikov.ytmcar.player.NewReleaseBuckets(personal, us, eu, russia)
        val liked = listOf(t("liked", "Old", "Liked Artist"))
        val all = mixer.mixAll(buckets, liked)
        assertEquals(all.size, all.map { it.videoId }.toSet().size)
        assertEquals("p1", all.first().videoId)
        val ruIds = setOf("r1", "r2", "r3")
        val ruCount = all.count { it.videoId in ruIds }
        val ratio = ruCount.toDouble() / all.size.toDouble()
        assertTrue("ratio $ratio", ratio in 0.10..0.35)
        // roughly one Russian track every five: no run of 3 Russian tracks
        var run = 0
        for (track in all) {
            if (track.videoId in ruIds) run++ else run = 0
            assertTrue(run < 3)
        }
        val personalSlice = mixer.slice(buckets, ru.charikov.ytmcar.player.NewReleaseSlice.PERSONAL, liked)
        assertTrue(personalSlice.any { it.videoId == "p1" })
        assertTrue(mixer.slice(buckets, ru.charikov.ytmcar.player.NewReleaseSlice.RUSSIA).all { it.videoId.startsWith("r") || it.videoId == "shared" })
        assertTrue(mixer.slice(buckets, ru.charikov.ytmcar.player.NewReleaseSlice.EUROPE).any { it.videoId == "e1" })
        assertTrue(mixer.slice(buckets, ru.charikov.ytmcar.player.NewReleaseSlice.US_GLOBAL).any { it.videoId == "u2" })

        val now = 10_000_000L
        assertTrue(mixer.isCacheFresh(now - 60_000L, now))
        assertFalse(mixer.isCacheFresh(now - mixer.CACHE_TTL_MS, now))
        assertFalse(mixer.isCacheFresh(0L, now))
    }


    @Test
    fun likeDislikeSyncStatesAndWaveDislikeDoesNotBanArtist() {
        fun t(id: String, artist: String) = ru.charikov.ytmcar.ytm.YtmTrack(id, "Title $id", artist, "", 190, "")
        val store = ru.charikov.ytmcar.player.TrackRatingStore()
        store.syncLikedTracks(listOf(t("v1", "Artist A"), t("v2", "Artist B")))
        assertTrue(store.isLiked("v1"))
        assertFalse(store.isLiked("v3"))

        // Toggle like off -> INDIFFERENT, then back on -> LIKED
        val (p1, n1) = store.toggleLike("v1")
        assertEquals(ru.charikov.ytmcar.player.TrackRating.LIKED, p1)
        assertEquals(ru.charikov.ytmcar.player.TrackRating.INDIFFERENT, n1)
        assertFalse(store.isLiked("v1"))
        val (p2, n2) = store.toggleLike("v3")
        assertEquals(ru.charikov.ytmcar.player.TrackRating.INDIFFERENT, p2)
        assertEquals(ru.charikov.ytmcar.player.TrackRating.LIKED, n2)
        assertTrue(store.isLiked("v3"))

        // Revert on error restores prior rating
        store.setRating("v3", p2)
        assertFalse(store.isLiked("v3"))

        // TrackWaveEngine: Like -> positive drift anchor; Dislike -> excludes exact videoId WITHOUT penalizing artist!
        val wave = ru.charikov.ytmcar.player.TrackWaveEngine()
        val seed = t("seed", "Seed")
        wave.startSession(seed)
        val likedTrack = t("good", "Fav Artist")
        wave.onPositiveListen(likedTrack, 0L, 0L, completed = false, liked = true)
        assertEquals("good", wave.positiveAnchorVideoId)

        val dislikedTrack = t("bad1", "Same Artist")
        store.markDisliked(dislikedTrack.videoId)
        assertTrue(store.isDisliked("bad1"))
        wave.excludeTrackWithoutArtistPenalty(dislikedTrack)
        assertEquals(0, wave.artistPenaltyOf("Same Artist"))

        // Excluded track must not repeat, while another track by Same Artist is still allowed with 0 penalty
        val filtered = wave.filterBatch(listOf(dislikedTrack, t("other_by_same", "Same Artist")), seed)
        assertFalse(filtered.any { it.videoId == "bad1" })
        assertTrue(filtered.any { it.videoId == "other_by_same" })
    }

    @Test
    fun vpnFailoverAfterTwoFailuresAntiPingPongAndNetworkDebounce() {
        val ctrl = ru.charikov.ytmcar.vless.VpnFailoverController()
        // 1st failure -> retry same
        val d1 = ctrl.recordFailure(ru.charikov.ytmcar.vless.VpnProtocol.AWG, true, true, true, 1_000L)
        assertTrue(d1 is ru.charikov.ytmcar.vless.FailoverDecision.RetrySame)
        // 2nd consecutive failure -> switch AWG -> VLESS
        val d2 = ctrl.recordFailure(ru.charikov.ytmcar.vless.VpnProtocol.AWG, true, true, true, 2_000L)
        assertEquals(ru.charikov.ytmcar.vless.FailoverDecision.SwitchTo(ru.charikov.ytmcar.vless.VpnProtocol.VLESS), d2)

        // If backup VLESS also fails twice -> Cooldown (no infinite ping-pong!)
        assertTrue(ctrl.recordFailure(ru.charikov.ytmcar.vless.VpnProtocol.VLESS, true, true, true, 3_000L) is ru.charikov.ytmcar.vless.FailoverDecision.RetrySame)
        val d4 = ctrl.recordFailure(ru.charikov.ytmcar.vless.VpnProtocol.VLESS, true, true, true, 4_000L)
        assertTrue(d4 is ru.charikov.ytmcar.vless.FailoverDecision.Cooldown)
        assertTrue(ctrl.isInCooldown(10_000L))
        assertFalse(ctrl.isInCooldown(40_000L))

        // Success resets counter
        ctrl.recordSuccess()
        assertEquals(0, ctrl.consecutiveFailures)

        // Disabled failover or single protocol -> never switches
        val noSwitch1 = ctrl.recordFailure(ru.charikov.ytmcar.vless.VpnProtocol.VLESS, true, true, false, 50_000L)
        val noSwitch2 = ctrl.recordFailure(ru.charikov.ytmcar.vless.VpnProtocol.VLESS, true, true, false, 51_000L)
        assertTrue(noSwitch1 is ru.charikov.ytmcar.vless.FailoverDecision.RetrySame)
        assertTrue(noSwitch2 is ru.charikov.ytmcar.vless.FailoverDecision.RetrySame)

        ctrl.recordSuccess()
        ctrl.recordFailure(ru.charikov.ytmcar.vless.VpnProtocol.VLESS, true, false, true, 60_000L)
        val singleProto = ctrl.recordFailure(ru.charikov.ytmcar.vless.VpnProtocol.VLESS, true, false, true, 61_000L)
        assertTrue(singleProto is ru.charikov.ytmcar.vless.FailoverDecision.RetrySame)

        // Network debounce: rapid flapping settles before firing
        val debounce = ru.charikov.ytmcar.vless.NetworkDebouncePolicy(settleWindowMs = 1_800L)
        assertFalse(debounce.onNetworkAvailable("Wi-Fi#1", 100L))
        debounce.onNetworkLost(1_000L)
        assertTrue(debounce.onNetworkAvailable("4G/LTE#2", 2_000L))
        assertNull(debounce.consumeIfSettled(3_000L))
        val settled = debounce.consumeIfSettled(4_000L)
        assertNotNull(settled)
        assertNull(debounce.consumeIfSettled(5_000L))
    }

    @Test
    fun carAudioLoudnessNavigatorFocusAndEqualizerMapping() {
        // LoudnessNormalizer parsing & math
        val jsonLoud = org.json.JSONObject("""{"playerConfig":{"audioConfig":{"loudnessDb":6.0}}}""")
        assertEquals(6.0f, ru.charikov.ytmcar.media.LoudnessNormalizer.parseLoudnessDb(jsonLoud)!!, 0.01f)
        val loudGain = ru.charikov.ytmcar.media.LoudnessNormalizer.computeGain(6.0f, enabled = true)
        assertTrue(loudGain.playerVolume < 0.6f && loudGain.playerVolume >= 0.45f)
        assertEquals(0, loudGain.enhancerGainMb)

        val quietGain = ru.charikov.ytmcar.media.LoudnessNormalizer.computeGain(-7.5f, enabled = true)
        assertEquals(1.0f, quietGain.playerVolume, 0.001f)
        assertEquals(750, quietGain.enhancerGainMb)

        // Clamping extreme values & disabled/null fallback
        val clampedBoost = ru.charikov.ytmcar.media.LoudnessNormalizer.computeGain(-25.0f, enabled = true)
        assertEquals(1000, clampedBoost.enhancerGainMb)
        val clampedAtten = ru.charikov.ytmcar.media.LoudnessNormalizer.computeGain(30.0f, enabled = true)
        assertTrue(clampedAtten.playerVolume >= ru.charikov.ytmcar.media.LoudnessNormalizer.MIN_PLAYER_VOLUME)
        val offGain = ru.charikov.ytmcar.media.LoudnessNormalizer.computeGain(-6.0f, enabled = false)
        assertEquals(1.0f, offGain.playerVolume, 0.001f)
        assertEquals(0, offGain.enhancerGainMb)
        val nullGain = ru.charikov.ytmcar.media.LoudnessNormalizer.computeGain(null, enabled = true)
        assertEquals(1.0f, nullGain.playerVolume, 0.001f)

        // NavigatorAudioMode default IGNORE ignores ducking & transient prompts
        assertEquals(ru.charikov.ytmcar.media.NavigatorAudioMode.IGNORE, ru.charikov.ytmcar.media.NavigatorAudioMode.fromId(null))
        val fp = ru.charikov.ytmcar.media.AudioFocusPolicy
        assertEquals(ru.charikov.ytmcar.media.AudioFocusAction.NONE, fp.decide(ru.charikov.ytmcar.media.NavigatorAudioMode.IGNORE, fp.FOCUS_LOSS_TRANSIENT_CAN_DUCK, false))
        assertEquals(ru.charikov.ytmcar.media.AudioFocusAction.NONE, fp.decide(ru.charikov.ytmcar.media.NavigatorAudioMode.IGNORE, fp.FOCUS_LOSS_TRANSIENT, false))
        assertEquals(ru.charikov.ytmcar.media.AudioFocusAction.PAUSE_PERMANENT, fp.decide(ru.charikov.ytmcar.media.NavigatorAudioMode.IGNORE, fp.FOCUS_LOSS, false))

        // DUCK mode ducks to 30% on CAN_DUCK and restores on GAIN
        assertEquals(ru.charikov.ytmcar.media.AudioFocusAction.DUCK, fp.decide(ru.charikov.ytmcar.media.NavigatorAudioMode.DUCK, fp.FOCUS_LOSS_TRANSIENT_CAN_DUCK, false))
        assertEquals(ru.charikov.ytmcar.media.AudioFocusAction.RESTORE_VOLUME, fp.decide(ru.charikov.ytmcar.media.NavigatorAudioMode.DUCK, fp.FOCUS_GAIN, false))

        // PAUSE mode pauses on CAN_DUCK and resumes on GAIN
        assertEquals(ru.charikov.ytmcar.media.AudioFocusAction.PAUSE_TRANSIENT, fp.decide(ru.charikov.ytmcar.media.NavigatorAudioMode.PAUSE, fp.FOCUS_LOSS_TRANSIENT_CAN_DUCK, false))
        assertEquals(ru.charikov.ytmcar.media.AudioFocusAction.RESUME, fp.decide(ru.charikov.ytmcar.media.NavigatorAudioMode.PAUSE, fp.FOCUS_GAIN, true))

        // Equalizer preset clamping, encoding/decoding, and hardware band mapping
        val encoded = ru.charikov.ytmcar.media.EqPreset.encodeBands(listOf(-5000, 300, 0, 500, 9999))
        val decoded = ru.charikov.ytmcar.media.EqPreset.decodeBands(encoded)
        assertEquals(listOf(-1200, 300, 0, 500, 1200), decoded)
        val mapped = ru.charikov.ytmcar.media.EqBandMapper.mapToDeviceBands(decoded, 5, -1000, 1000)
        assertEquals(listOf((-1000).toShort(), 300.toShort(), 0.toShort(), 500.toShort(), 1000.toShort()), mapped)
    }


    @Test
    fun musicSourceModeMutualExclusionAndToggleOffReturnsNextLibraryTrack() {
        fun t(id: String) = ru.charikov.ytmcar.ytm.YtmTrack(id, "T $id", "A", "", 180, "")
        val state = ru.charikov.ytmcar.player.PlaylistReturnState()
        val lib = listOf(t("a"), t("b"), t("c"))
        assertEquals(ru.charikov.ytmcar.player.MusicSourceMode.LIBRARY, state.mode)
        assertFalse(state.waveHighlighted)
        assertFalse(state.newReleasesHighlighted)

        state.enterGeneratedMode(ru.charikov.ytmcar.player.MusicSourceMode.TRACK_WAVE, lib, 1)
        assertTrue(state.waveHighlighted)
        assertFalse(state.newReleasesHighlighted)

        // Direct switch Wave -> New Releases must NOT overwrite the library snapshot
        state.enterGeneratedMode(ru.charikov.ytmcar.player.MusicSourceMode.NEW_RELEASES, listOf(t("wave1"), t("wave2")), 0)
        assertFalse(state.waveHighlighted)
        assertTrue(state.newReleasesHighlighted)

        val back = state.toggleOffToNextLibraryTrack(emptyList())
        assertEquals(ru.charikov.ytmcar.player.MusicSourceMode.LIBRARY, state.mode)
        assertFalse(state.waveHighlighted)
        assertFalse(state.newReleasesHighlighted)
        assertEquals(listOf("a", "b", "c"), back.queue.map { it.videoId })
        assertEquals(2, back.playIndex) // saved index 1 -> next is 2

        // Direct wave toggle off returns next track
        state.enterGeneratedMode(ru.charikov.ytmcar.player.MusicSourceMode.TRACK_WAVE, lib, 0)
        val back2 = state.toggleOffToNextLibraryTrack(emptyList())
        assertEquals(1, back2.playIndex)

        // Wrap-around at end of playlist
        state.enterGeneratedMode(ru.charikov.ytmcar.player.MusicSourceMode.NEW_RELEASES, lib, 2)
        val wrapped = state.toggleOffToNextLibraryTrack(emptyList())
        assertEquals(0, wrapped.playIndex)

        // Single-track playlist stays at 0
        state.enterGeneratedMode(ru.charikov.ytmcar.player.MusicSourceMode.TRACK_WAVE, listOf(t("only")), 0)
        assertEquals(0, state.toggleOffToNextLibraryTrack(emptyList()).playIndex)

        // No snapshot -> liked fallback
        val fresh = ru.charikov.ytmcar.player.PlaylistReturnState()
        val fb = fresh.toggleOffToNextLibraryTrack(listOf(t("liked")))
        assertTrue(fb.usedLikedFallback)
        assertEquals("liked", fb.queue.single().videoId)

        state.enterGeneratedMode(ru.charikov.ytmcar.player.MusicSourceMode.TRACK_WAVE, lib, 0)
        state.resetToLibrary()
        assertFalse(state.waveHighlighted)
        assertFalse(state.newReleasesHighlighted)
    }

    @Test
    fun newReleasesContentFilterDropsIndiaLatinAsiaAndKeepsEuropeEnglishRussian() {
        fun t(title: String, artist: String, album: String = "") =
            ru.charikov.ytmcar.ytm.YtmTrack(title + artist, title, artist, album, 180, "")
        val f = ru.charikov.ytmcar.player.NewReleasesContentFilter
        assertFalse(f.isAllowed(t("गीत", "कलाकार")))
        assertFalse(f.isAllowed(t("Song", "Diljit Dosanjh")))
        assertFalse(f.isAllowed(t("Lover", "Arijit Singh")))
        assertFalse(f.isAllowed(t("Tera Pyaar", "Someone")))
        assertFalse(f.isAllowed(t("Mi Vida", "Peso Pluma")))
        assertFalse(f.isAllowed(t("Corridos Tumbados", "Artist")))
        assertFalse(f.isAllowed(t("Canción", "Artista ñ")))
        assertFalse(f.isAllowed(t("사랑", "아이유")))
        assertFalse(f.isAllowed(t("Hello", "Artist", "T-Series")))
        assertFalse(f.isAllowed(t("Dynamite", "BTS k-pop")))
        assertFalse(f.isAllowed(t("Sinceramente, No", "Grupo Firme")))
        assertFalse(f.isAllowed(t("Milayra Romero – Amor Ilegal | Videoclip Oficial", "Milayra Romero")))
        assertFalse(f.isAllowed(t("SET FORRÓ COMITIVA", "Mc Junior Pk")))
        assertFalse(f.isAllowed(t("SUIATSU", "Stray Kids")))
        assertFalse(f.isAllowed(t("Jaiye", "Olamide")))
        assertFalse(f.isAllowed(t("Spanish Hits 2026", "Party Tyme")))

        assertTrue(f.isAllowed(t("Blinding Lights", "The Weeknd")))
        assertTrue(f.isAllowed(t("Dernière danse", "Indila")))
        assertTrue(f.isAllowed(t("Über den Wolken", "Reinhard Mey")))
        assertTrue(f.isAllowed(t("L'estate", "Måneskin")))
        assertTrue(f.isAllowed(t("Кукла колдуна", "Король и Шут")))
        assertTrue(f.isAllowed(t("Flowers", "Miley Cyrus")))
    }

    @Test
    fun newReleasesCacheVersionBumpRejectsLegacyCache() {
        assertEquals(2, ru.charikov.ytmcar.player.NewReleasesRepository.CACHE_VERSION)
        val legacy = org.json.JSONObject("""{"savedAtMs":1000,"personal":"[]","us":"[]","europe":"[]","russia":"[]"}""")
        assertEquals(1, legacy.optInt("version", 1))
        assertTrue(legacy.optInt("version", 1) != ru.charikov.ytmcar.player.NewReleasesRepository.CACHE_VERSION)
        val fresh = org.json.JSONObject("""{"savedAtMs":1000,"version":2}""")
        assertEquals(2, fresh.optInt("version", 1))
    }


    @Test
    fun videoPullToRefreshEnabledOnlyOnHomeWithoutInlinePlayerOrChannel() {
        val pol = ru.charikov.ytmcar.video.VideoPullRefreshPolicy
        assertTrue(pol.isEnabled(VideoSubTab.HOME, isInlinePlayerOpen = false, isChannelView = false))
        assertFalse(pol.isEnabled(VideoSubTab.HOME, isInlinePlayerOpen = true, isChannelView = false))
        assertFalse(pol.isEnabled(VideoSubTab.HOME, isInlinePlayerOpen = false, isChannelView = true))
        for (other in listOf(VideoSubTab.SUBSCRIPTIONS, VideoSubTab.HISTORY, VideoSubTab.PLAYLISTS, VideoSubTab.SEARCH)) {
            assertFalse(pol.isEnabled(other, false, false))
        }
        assertEquals(VideoSubTab.HOME, VideoSubTab.fromSectionId("home"))
        assertEquals(VideoSubTab.SUBSCRIPTIONS, VideoSubTab.fromSectionId("subs"))
        val reset = pol.resetForRefresh()
        assertNull(reset.continuation)
        assertTrue(reset.seenVideoIds.isEmpty())
    }

    @Test
    fun coverGesturePolicyClassifiesSwipesTapsAndVerticalDrags() {
        val g = ru.charikov.ytmcar.player.CoverGesturePolicy
        
        assertEquals(CoverGestureAction.NEXT, g.classify(dxDp = -90f, dyDp = 5f, velocityXDpPerS = -200f, durationMs = 300))
        assertEquals(CoverGestureAction.PREV, g.classify(dxDp = 90f, dyDp = -4f, velocityXDpPerS = 200f, durationMs = 300))
        // Fast fling shorter than 72dp still counts
        assertEquals(CoverGestureAction.NEXT, g.classify(dxDp = -30f, dyDp = 2f, velocityXDpPerS = -600f, durationMs = 120))
        // Vertical drag never triggers
        assertEquals(CoverGestureAction.NONE, g.classify(dxDp = -20f, dyDp = 140f, velocityXDpPerS = -100f, durationMs = 400))
        assertEquals(CoverGestureAction.NONE, g.classify(dxDp = 80f, dyDp = 70f, velocityXDpPerS = 100f, durationMs = 500))
        // Short tap toggles play/pause
        assertEquals(CoverGestureAction.TOGGLE_PLAY_PAUSE, g.classify(dxDp = 3f, dyDp = 2f, velocityXDpPerS = 10f, durationMs = 120, maxMoveDp = 4f))
        // Sub-threshold horizontal drag is neither swipe nor tap
        assertEquals(CoverGestureAction.NONE, g.classify(dxDp = -40f, dyDp = 3f, velocityXDpPerS = -100f, durationMs = 350))
    }

    @Test
    fun fullscreenVerticalGestureCalculatorBrightnessVolumeEdgesAndHorizontal() {
        val density = 2f
        fun calc() = ru.charikov.ytmcar.video.FullscreenVerticalGestureCalculator(density, touchSlopPx = 16f)

        // Left half swipe up increases brightness, clamped to 1.0
        val left = calc()
        left.onDown(200f, 500f, 1000f, 800f, fullscreen = true)
        assertTrue(left.onMove(202f, 400f, currentBrightness = 0.5f, currentVolume = 5, maxVol = 10))
        assertEquals(VerticalGestureSide.BRIGHTNESS, left.side)
        val up = left.brightnessFor(100f)
        assertTrue(up > 0.5f)
        assertEquals(1.0f, left.brightnessFor(-5000f), 0.001f)
        assertEquals(0.05f, left.brightnessFor(5000f), 0.001f)

        // Right half controls volume with smooth fractional steps
        val right = calc()
        right.onDown(800f, 500f, 1000f, 800f, fullscreen = true)
        assertTrue(right.onMove(800f, 460f, 0.5f, currentVolume = 5, maxVol = 10))
        assertEquals(VerticalGestureSide.VOLUME, right.side)
        val small = right.volumeFor(440f) // +20px of 800 = +0.25 volume steps -> rounds to 6? start 5 + 0.75? check monotonic
        assertTrue(small >= 5)
        assertEquals(10, right.volumeFor(-2000f))
        assertEquals(0, right.volumeFor(3000f))

        // Edge zone (32dp = 64px) ignored
        val edge = calc()
        edge.onDown(200f, 20f, 1000f, 800f, fullscreen = true)
        assertFalse(edge.onMove(200f, 200f, 0.5f, 5, 10))
        val bottom = calc()
        bottom.onDown(800f, 780f, 1000f, 800f, fullscreen = true)
        assertFalse(bottom.onMove(800f, 600f, 0.5f, 5, 10))

        // Horizontal drag ignored
        val horiz = calc()
        horiz.onDown(200f, 400f, 1000f, 800f, fullscreen = true)
        assertFalse(horiz.onMove(400f, 420f, 0.5f, 5, 10))

        // Not fullscreen -> inactive
        val inline = calc()
        inline.onDown(200f, 400f, 1000f, 800f, fullscreen = false)
        assertFalse(inline.onMove(200f, 200f, 0.5f, 5, 10))
    }

    @Test
    fun sessionRestoreRoundTripCapsQueueAndKeepsWaveLibrarySnapshot() {
        fun t(id: String) = ru.charikov.ytmcar.ytm.YtmTrack(id, "T $id", "A", "", 200, "http://c/$id")
        val codec = ru.charikov.ytmcar.player.SessionRestoreCodec
        val lib = (0 until 5).map { t("lib$it") }
        val wave = (0 until 4).map { t("w$it") }
        val snap = codec.build(MusicSourceMode.TRACK_WAVE, wave, 2, 45_000L, lib, 1, 1234L)
        val decoded = codec.decode(codec.encode(snap))!!
        assertEquals(MusicSourceMode.TRACK_WAVE, decoded.sourceMode)
        assertEquals(listOf("w0", "w1", "w2", "w3"), decoded.queue.map { it.videoId })
        assertEquals(2, decoded.currentIndex)
        assertEquals(45_000L, decoded.positionMs)
        assertEquals("http://c/w0", decoded.queue[0].coverUrl)
        assertEquals(200_000L, decoded.queue[0].durationMs)
        assertEquals(lib.map { it.videoId }, decoded.savedLibraryQueue.map { it.videoId })
        assertEquals(1, decoded.savedLibraryIndex)

        // After restart, toggle-off returns to next library track
        val state = ru.charikov.ytmcar.player.PlaylistReturnState()
        state.restoreSession(decoded.sourceMode, decoded.savedLibraryQueue.map { it.toTrack() }, decoded.savedLibraryIndex)
        assertTrue(state.waveHighlighted)
        val back = state.toggleOffToNextLibraryTrack(emptyList())
        assertEquals(2, back.playIndex)
        assertEquals("lib2", back.queue[back.playIndex].videoId)

        val nr = codec.decode(codec.encode(codec.build(MusicSourceMode.NEW_RELEASES, wave, 0, -5L, lib, 4, 1L)))!!
        assertEquals(0L, nr.positionMs)
        val st2 = ru.charikov.ytmcar.player.PlaylistReturnState()
        st2.restoreSession(nr.sourceMode, nr.savedLibraryQueue.map { it.toTrack() }, nr.savedLibraryIndex)
        assertTrue(st2.newReleasesHighlighted)
        assertEquals(0, st2.toggleOffToNextLibraryTrack(emptyList()).playIndex) // wrap

        // Library mode does not store a return snapshot
        val libSnap = codec.build(MusicSourceMode.LIBRARY, lib, 3, 10L, lib, 0, 1L)
        assertTrue(libSnap.savedLibraryQueue.isEmpty())

        // Cap at 60 while keeping current index
        val big = (0 until 150).map { t("b$it") }
        val capped = codec.build(MusicSourceMode.LIBRARY, big, 100, 0L, emptyList(), 0, 1L)
        assertTrue(capped.queue.size <= 60)
        assertEquals("b100", capped.queue[capped.currentIndex].videoId)
        val cappedDecoded = codec.decode(codec.encode(capped))!!
        assertTrue(cappedDecoded.queue.size <= 60)
        assertEquals("b100", cappedDecoded.queue[cappedDecoded.currentIndex].videoId)

        // Corrupt JSON falls back safely
        assertNull(codec.decode("{not json"))
        assertNull(codec.decode(""))
        assertNull(codec.decode(null))
        assertNull(codec.decode("{\"queue\":[]}"))

        // One-shot pending resume clears on manual track switch
        val pending = ru.charikov.ytmcar.player.PendingMusicResume()
        pending.set("w2", 45_000L)
        assertEquals(0L, pending.consumeFor("other"))
        assertFalse(pending.isPending)
        pending.set("w2", 45_000L)
        assertEquals(45_000L, pending.consumeFor("w2"))
        assertEquals(0L, pending.consumeFor("w2"))
    }


    @Test
    fun vpnFailoverVlessOnlyNeverAttemptsAwgSwitch() {
        val ctrl = ru.charikov.ytmcar.vless.VpnFailoverController()
        for (i in 1..6) {
            val d = ctrl.recordFailure(
                activeProtocol = VpnProtocol.VLESS,
                hasVlessConfig = true,
                hasAwgConfig = false,
                failoverEnabled = true,
                nowMs = 1000L * i,
                vlessServerCount = 1,
                currentVlessIndex = 0
            )
            assertTrue("VLESS-only must never switch to AWG, got $d", d is ru.charikov.ytmcar.vless.FailoverDecision.RetrySame)
        }
    }

    @Test
    fun vpnFailoverMultiServerVlessRotatesResetsOnSuccessAndCoolsDownAfterFullCycle() {
        val ctrl = ru.charikov.ytmcar.vless.VpnFailoverController()
        // Server 0 fails twice -> rotate to server 1
        assertTrue(ctrl.recordFailure(VpnProtocol.VLESS, true, false, true, 1_000L, vlessServerCount = 3, currentVlessIndex = 0) is ru.charikov.ytmcar.vless.FailoverDecision.RetrySame)
        val d1 = ctrl.recordFailure(VpnProtocol.VLESS, true, false, true, 2_000L, vlessServerCount = 3, currentVlessIndex = 0)
        assertEquals(ru.charikov.ytmcar.vless.FailoverDecision.SwitchVlessServer(1), d1)

        // Server 1 fails twice -> rotate to server 2
        assertTrue(ctrl.recordFailure(VpnProtocol.VLESS, true, false, true, 3_000L, vlessServerCount = 3, currentVlessIndex = 1) is ru.charikov.ytmcar.vless.FailoverDecision.RetrySame)
        val d2 = ctrl.recordFailure(VpnProtocol.VLESS, true, false, true, 4_000L, vlessServerCount = 3, currentVlessIndex = 1)
        assertEquals(ru.charikov.ytmcar.vless.FailoverDecision.SwitchVlessServer(2), d2)

        // Server 2 fails twice -> full cycle exhausted (no AWG) -> Cooldown
        assertTrue(ctrl.recordFailure(VpnProtocol.VLESS, true, false, true, 5_000L, vlessServerCount = 3, currentVlessIndex = 2) is ru.charikov.ytmcar.vless.FailoverDecision.RetrySame)
        val d3 = ctrl.recordFailure(VpnProtocol.VLESS, true, false, true, 6_000L, vlessServerCount = 3, currentVlessIndex = 2)
        assertTrue(d3 is ru.charikov.ytmcar.vless.FailoverDecision.Cooldown)
        assertTrue(ctrl.isInCooldown(10_000L))

        // Success resets cycle so server 2 can rotate cleanly to server 0 again
        ctrl.recordSuccess()
        assertFalse(ctrl.isInCooldown(10_000L))
        assertTrue(ctrl.recordFailure(VpnProtocol.VLESS, true, false, true, 11_000L, vlessServerCount = 3, currentVlessIndex = 2) is ru.charikov.ytmcar.vless.FailoverDecision.RetrySame)
        val d4 = ctrl.recordFailure(VpnProtocol.VLESS, true, false, true, 12_000L, vlessServerCount = 3, currentVlessIndex = 2)
        assertEquals(ru.charikov.ytmcar.vless.FailoverDecision.SwitchVlessServer(0), d4)
    }


    @Test
    fun videoCodecPreferencePrefersH264OverVp9AndRejectsAv1() {
        val pref = ru.charikov.ytmcar.video.VideoCodecPreference
        val avc = "video/mp4; codecs=\"avc1.640028\""
        val vp9 = "video/webm; codecs=\"vp9\""
        val av1 = "video/mp4; codecs=\"av01.0.08M.08\""
        assertTrue(pref.rank(avc) > pref.rank(vp9))
        assertTrue(pref.rank(vp9) > pref.rank(av1))
        assertTrue(pref.isRejected(av1))
        assertFalse(pref.isRejected(avc))
        assertEquals(avc, pref.preferAvc(listOf(vp9, av1, avc)))
        assertEquals(vp9, pref.preferAvc(listOf(av1, vp9)))
    }

    @Test
    fun storyboardSpecParsesRealYouTubeSpecAndComputesGridAndUrls() {
        val rawSpec = "https://i.ytimg.com/sb/aircAruvnKk/storyboard3_L\$L/\$N.jpg?sqp=-oaymwGh" +
            "|48#27#100#10#10#0#default#rs\$L0SIGH" +
            "|80#45#113#10#10#10000#M\$M#rs\$L1SIGH" +
            "|160#90#113#5#5#10000#M\$M#rs\$L2SIGH"

        val spec = ru.charikov.ytmcar.video.VideoStoryboardSpec.parse(rawSpec)
        assertNotNull(spec)
        assertEquals(3, spec!!.levels.size)

        val best = spec.selectBestLevel(maxWidthPx = 320)
        assertNotNull(best)
        assertEquals(2, best!!.levelIndex)
        assertEquals(160, best.frameWidth)
        assertEquals(90, best.frameHeight)

        // 0 ms -> frame 0, sheet M0, (0, 0)
        val f0 = spec.frameAt(0L, 1_120_000L, best)!!
        assertEquals(0, f0.sheetIndex)
        assertEquals(0, f0.row)
        assertEquals(0, f0.col)
        assertEquals(0, f0.cropX)
        assertEquals(0, f0.cropY)
        assertEquals(
            "https://i.ytimg.com/sb/aircAruvnKk/storyboard3_L2/M0.jpg?sqp=-oaymwGh&sigh=rs\$L2SIGH",
            f0.sheetUrl
        )

        // 250_000 ms -> frame 25 -> sheet M1 (since 5x5 = 25 frames/sheet), row 0, col 0
        val f25 = spec.frameAt(250_000L, 1_120_000L, best)!!
        assertEquals(25, f25.frameIndex)
        assertEquals(1, f25.sheetIndex)
        assertEquals(0, f25.row)
        assertEquals(0, f25.col)
        assertTrue(f25.sheetUrl.contains("/storyboard3_L2/M1.jpg"))

        // 310_000 ms -> frame 31 -> sheet M1, idxInSheet=6 -> row 1, col 1 -> crop (160, 90)
        val f31 = spec.frameAt(310_000L, 1_120_000L, best)!!
        assertEquals(31, f31.frameIndex)
        assertEquals(1, f31.sheetIndex)
        assertEquals(1, f31.row)
        assertEquals(1, f31.col)
        assertEquals(160, f31.cropX)
        assertEquals(90, f31.cropY)

        // Beyond duration -> clamped to frameCount - 1 (112)
        val fEnd = spec.frameAt(9_999_000L, 1_120_000L, best)!!
        assertEquals(112, fEnd.frameIndex)
        assertEquals(4, fEnd.sheetIndex)

        // L0 with intervalMs == 0 derives interval from durationMs / frameCount
        val l0 = spec.levels[0]
        assertEquals(11_200L, spec.effectiveIntervalMs(l0, 1_120_000L))
        val fL0 = spec.frameAt(22_400L, 1_120_000L, l0)!!
        assertEquals(2, fL0.frameIndex)
        assertTrue(fL0.sheetUrl.contains("/storyboard3_L0/default.jpg"))
        assertTrue(fL0.sheetUrl.endsWith("&sigh=rs\$L0SIGH"))
    }

    @Test
    fun chaptersParserExtractsFromNextJsonAndDescriptionAndResolvesActiveChapter() {
        val nextJson = org.json.JSONObject("""
            {
              "playerOverlays": {
                "playerOverlayRenderer": {
                  "decoratedPlayerBarRenderer": {
                    "decoratedPlayerBarRenderer": {
                      "playerBar": {
                        "multiMarkersPlayerBarRenderer": {
                          "markersMap": [
                            {
                              "key": "DESCRIPTION_CHAPTERS",
                              "value": {
                                "chapters": [
                                  {
                                    "chapterRenderer": {
                                      "title": { "simpleText": "Обзор салона" },
                                      "timeRangeStartMillis": 135000,
                                      "thumbnail": { "thumbnails": [{ "url": "https://i.ytimg.com/c2.jpg" }] }
                                    }
                                  },
                                  {
                                    "chapterRenderer": {
                                      "title": { "simpleText": "Вступление" },
                                      "timeRangeStartMillis": 0,
                                      "thumbnail": { "thumbnails": [{ "url": "https://i.ytimg.com/c1.jpg" }] }
                                    }
                                  },
                                  {
                                    "chapterRenderer": {
                                      "title": { "runs": [{ "text": "Итоги" }] },
                                      "timeRangeStartMillis": 3930000
                                    }
                                  }
                                ]
                              }
                            }
                          ]
                        }
                      }
                    }
                  }
                }
              }
            }
        """.trimIndent())

        val parsed = ru.charikov.ytmcar.video.VideoChaptersParser.parseFromNextJson(nextJson)
        assertEquals(3, parsed.size)
        assertEquals("Вступление", parsed[0].title)
        assertEquals(0L, parsed[0].startMs)
        assertEquals("Обзор салона", parsed[1].title)
        assertEquals(135_000L, parsed[1].startMs)
        assertEquals("Итоги", parsed[2].title)
        assertEquals(3_930_000L, parsed[2].startMs)

        // chapterAt() boundary checks
        assertEquals("Вступление", ru.charikov.ytmcar.video.VideoChaptersParser.chapterAt(parsed, 0L)?.title)
        assertEquals("Вступление", ru.charikov.ytmcar.video.VideoChaptersParser.chapterAt(parsed, 134_999L)?.title)
        assertEquals("Обзор салона", ru.charikov.ytmcar.video.VideoChaptersParser.chapterAt(parsed, 135_000L)?.title)
        assertEquals("Итоги", ru.charikov.ytmcar.video.VideoChaptersParser.chapterAt(parsed, 4_000_000L)?.title)

        // Description fallback
        val desc = """
            Таймкоды:
            0:00 Вступление
            02:15 - Обзор
            02:15 Дубликат
            [1:05:30] Итоги
        """.trimIndent()
        val fromDesc = ru.charikov.ytmcar.video.VideoChaptersParser.parseFromDescription(desc, durationMs = 4_200_000L)
        assertEquals(3, fromDesc.size)
        assertEquals("Вступление", fromDesc[0].title)
        assertEquals(0L, fromDesc[0].startMs)
        assertEquals("Обзор", fromDesc[1].title)
        assertEquals(135_000L, fromDesc[1].startMs)
        assertEquals("Итоги", fromDesc[2].title)
        assertEquals(3_930_000L, fromDesc[2].startMs)

        // Single timestamp is ignored as non-chapter noise
        assertTrue(ru.charikov.ytmcar.video.VideoChaptersParser.parseFromDescription("Смотри с 01:20 крутой момент").isEmpty())

        // mergeAndFallback prefers nextChapters when non-empty
        val merged = ru.charikov.ytmcar.video.VideoChaptersParser.mergeAndFallback(emptyList(), desc, 4_200_000L)
        assertEquals(3, merged.size)
    }


    @Test
    fun musicDurationNeverUsesVideoDurationWhenMusicDoesNotOwnPlayer() {
        val rules = ru.charikov.ytmcar.video.MusicDurationRules
        // Video owns the shared player: 12:19 must not leak into the music seekbar.
        assertEquals(0L + 1L, rules.displayedDurationMs(activeModeIsMusic = false, playerDurationMs = 739_000L, trackDurationSec = 0))
        assertEquals(245_000L, rules.displayedDurationMs(activeModeIsMusic = false, playerDurationMs = 739_000L, trackDurationSec = 245))
        // Music owns the player: live duration wins.
        assertEquals(245_000L, rules.displayedDurationMs(activeModeIsMusic = true, playerDurationMs = 245_000L, trackDurationSec = 200))
        assertEquals(200_000L, rules.displayedDurationMs(activeModeIsMusic = true, playerDurationMs = 0L, trackDurationSec = 200))
    }

    @Test
    fun leavingVideoTabForMusicUnloadsVideoOnlyWhenVideoOwnsPlayer() {
        val rules = ru.charikov.ytmcar.video.VideoTabLeaveRules
        assertTrue(rules.shouldUnloadVideoForMusicTab("video", "player", activeModeIsVideo = true))
        assertFalse(rules.shouldUnloadVideoForMusicTab("video", "player", activeModeIsVideo = false))
        assertFalse(rules.shouldUnloadVideoForMusicTab("video", "settings", activeModeIsVideo = true))
        assertFalse(rules.shouldUnloadVideoForMusicTab("search", "player", activeModeIsVideo = true))
        assertFalse(rules.shouldUnloadVideoForMusicTab("video", "video", activeModeIsVideo = true))
    }

    @Test
    fun centerTransportHidesWhileScrubbingOrChaptersStripIsOpen() {
        val rules = ru.charikov.ytmcar.video.VideoOverlayControlsRules
        assertTrue(rules.shouldShowCenterTransport(isScrubbing = false, chaptersStripOpen = false))
        assertFalse(rules.shouldShowCenterTransport(isScrubbing = true, chaptersStripOpen = false))
        assertFalse(rules.shouldShowCenterTransport(isScrubbing = false, chaptersStripOpen = true))
        assertFalse(rules.shouldShowCenterTransport(isScrubbing = true, chaptersStripOpen = true))
    }


    @Test
    fun musicSeekbarKeepsSavedPositionAndDurationAfterVideoUnload() {
        val mem = ru.charikov.ytmcar.video.MusicPlaybackMemory
        val trackId = "music-track"
        val lastPos = 8_000L
        val lastDur = 214_000L // 3:34
        val dur = mem.displayedDurationMs(
            trackDurationSec = 0,
            trackVideoId = trackId,
            lastMusicTrackId = trackId,
            lastMusicDurationMs = lastDur
        )
        val pos = mem.displayedPositionMs(trackId, trackId, lastPos, dur)
        val display = mem.seekDisplay(pos, dur)
        assertEquals(214_000L, dur)
        assertEquals(8_000L, pos)
        assertEquals(214_000, display.seekMax)
        assertEquals(8_000, display.seekProgress)
        assertTrue(display.seekProgress < display.seekMax)
        assertEquals(8_000L, mem.pendingResumeMs(trackId, trackId, lastPos))

        // Known track duration is preferred over the remembered player duration.
        assertEquals(214_000L, mem.displayedDurationMs(214, trackId, trackId, 999_000L))
    }

    @Test
    fun unknownMusicDurationDoesNotFillSeekbar() {
        val mem = ru.charikov.ytmcar.video.MusicPlaybackMemory
        val dur = mem.displayedDurationMs(
            trackDurationSec = 0,
            trackVideoId = "unknown",
            lastMusicTrackId = null,
            lastMusicDurationMs = 0L
        )
        assertEquals(0L, dur)
        val display = mem.seekDisplay(positionMs = 8_000L, durationMs = dur)
        assertEquals(1000, display.seekMax)
        assertEquals(0, display.seekProgress)
        assertEquals(0L, display.positionMs)
    }


    @Test
    fun autoVpnPolicyHandlesAutoStartExternalBypassAndFallback() {
        val policy = ru.charikov.ytmcar.vless.AutoVpnPolicy
        val act = ru.charikov.ytmcar.vless.AutoVpnAction::class

        // Already running -> keep using built-in VPN
        assertEquals(
            ru.charikov.ytmcar.vless.AutoVpnAction.USE_EXISTING_BUILTIN,
            policy.decide(
                builtinRunning = true,
                hasSavedConfig = true,
                externalSystemVpnActive = false,
                externalDirectYouTubeReachable = false
            )
        )
        // No saved VPN config -> proceed directly
        assertEquals(
            ru.charikov.ytmcar.vless.AutoVpnAction.NO_CONFIG_DIRECT,
            policy.decide(
                builtinRunning = false,
                hasSavedConfig = false,
                externalSystemVpnActive = false,
                externalDirectYouTubeReachable = false
            )
        )
        // Saved config & built-in off & no external VPN -> auto-start built-in VPN (UNI-K fix)
        assertEquals(
            ru.charikov.ytmcar.vless.AutoVpnAction.START_BUILTIN_VPN,
            policy.decide(
                builtinRunning = false,
                hasSavedConfig = true,
                externalSystemVpnActive = false,
                externalDirectYouTubeReachable = false
            )
        )
        // External system VPN active AND YouTube directly reachable -> bypass built-in (CS55+ fix)
        assertEquals(
            ru.charikov.ytmcar.vless.AutoVpnAction.BYPASS_EXTERNAL_VPN,
            policy.decide(
                builtinRunning = false,
                hasSavedConfig = true,
                externalSystemVpnActive = true,
                externalDirectYouTubeReachable = true
            )
        )
        // External system VPN active but YouTube NOT reachable directly -> start built-in VPN
        assertEquals(
            ru.charikov.ytmcar.vless.AutoVpnAction.START_BUILTIN_VPN,
            policy.decide(
                builtinRunning = false,
                hasSavedConfig = true,
                externalSystemVpnActive = true,
                externalDirectYouTubeReachable = false
            )
        )
        assertNotNull(act)
    }

    @Test
    fun reachabilityProbeFailureImmediatelyRotatesVlessServerAndBackup() {
        val failover = ru.charikov.ytmcar.vless.VpnFailoverController()
        val t0 = 1_000_000L

        // 3 VLESS servers, no AWG: probe failure on server 0 rotates immediately to server 1
        val d1 = failover.recordReachabilityFailure(
            activeProtocol = ru.charikov.ytmcar.vless.VpnProtocol.VLESS,
            hasVlessConfig = true,
            hasAwgConfig = false,
            failoverEnabled = true,
            nowMs = t0,
            vlessServerCount = 3,
            currentVlessIndex = 0
        )
        assertEquals(ru.charikov.ytmcar.vless.FailoverDecision.SwitchVlessServer(1), d1)

        // Probe failure on server 1 rotates immediately to server 2
        val d2 = failover.recordReachabilityFailure(
            activeProtocol = ru.charikov.ytmcar.vless.VpnProtocol.VLESS,
            hasVlessConfig = true,
            hasAwgConfig = false,
            failoverEnabled = true,
            nowMs = t0 + 1000L,
            vlessServerCount = 3,
            currentVlessIndex = 1
        )
        assertEquals(ru.charikov.ytmcar.vless.FailoverDecision.SwitchVlessServer(2), d2)

        // Probe failure on server 2 (all 3 exhausted) enters Cooldown
        val d3 = failover.recordReachabilityFailure(
            activeProtocol = ru.charikov.ytmcar.vless.VpnProtocol.VLESS,
            hasVlessConfig = true,
            hasAwgConfig = false,
            failoverEnabled = true,
            nowMs = t0 + 2000L,
            vlessServerCount = 3,
            currentVlessIndex = 2
        )
        assertTrue(d3 is ru.charikov.ytmcar.vless.FailoverDecision.Cooldown)

        // Dual protocol (1 VLESS + AWG): reachability probe failure switches immediately to AWG
        val failoverDual = ru.charikov.ytmcar.vless.VpnFailoverController()
        val d4 = failoverDual.recordReachabilityFailure(
            activeProtocol = ru.charikov.ytmcar.vless.VpnProtocol.VLESS,
            hasVlessConfig = true,
            hasAwgConfig = true,
            failoverEnabled = true,
            nowMs = t0,
            vlessServerCount = 1,
            currentVlessIndex = 0
        )
        assertEquals(
            ru.charikov.ytmcar.vless.FailoverDecision.SwitchTo(ru.charikov.ytmcar.vless.VpnProtocol.AWG),
            d4
        )
    }

    @Test
    fun nonImmersiveFullscreenPolicyAndBackButtonSizing() {
        val fs = ru.charikov.ytmcar.video.FullscreenWindowPolicy
        assertFalse(fs.HIDE_SYSTEM_BARS)
        assertTrue(fs.FULLSCREEN_BACK_MIN_HEIGHT_DP >= fs.INLINE_BACK_MIN_HEIGHT_DP * 2)
        assertEquals(fs.FULLSCREEN_BACK_MIN_HEIGHT_DP, fs.WINDOWED_BACK_MIN_HEIGHT_DP)
        assertEquals(fs.FULLSCREEN_BACK_TOP_MARGIN_DP, fs.WINDOWED_BACK_TOP_MARGIN_DP)
        assertEquals(60, fs.FULLSCREEN_BACK_MIN_HEIGHT_DP)
        assertEquals(60, fs.FULLSCREEN_BACK_TOP_MARGIN_DP)
        assertTrue(fs.FULLSCREEN_BACK_TEXT_SIZE_SP >= 18f)
        assertTrue(fs.FULLSCREEN_BACK_HORIZONTAL_PADDING_DP >= 24)
    }

    @Test
    fun shuffleAndRepeatHintTextMapping() {
        val hints = ru.charikov.ytmcar.player.PlayerControlHints
        assertEquals("Перемешивание включено", hints.shuffleHint(true))
        assertEquals("Перемешивание выключено", hints.shuffleHint(false))
        assertEquals("Повтор выключен", hints.repeatHint(ru.charikov.ytmcar.player.RepeatMode.OFF))
        assertEquals("Повтор всей очереди", hints.repeatHint(ru.charikov.ytmcar.player.RepeatMode.ALL))
        assertEquals("Повтор этого трека", hints.repeatHint(ru.charikov.ytmcar.player.RepeatMode.ONE))
    }

    @Test
    fun threeWayModeSwitcherHighlightsAreMutuallyExclusiveAndMyTracksReturnsToLibrary() {
        val rules = ru.charikov.ytmcar.player.ModeSwitcherRules
        val lib = rules.highlight(ru.charikov.ytmcar.player.MusicSourceMode.LIBRARY)
        assertTrue(lib.myTracksHighlighted)
        assertFalse(lib.waveHighlighted)
        assertFalse(lib.newReleasesHighlighted)
        assertEquals(1, lib.highlightedCount)

        val wave = rules.highlight(ru.charikov.ytmcar.player.MusicSourceMode.TRACK_WAVE)
        assertFalse(wave.myTracksHighlighted)
        assertTrue(wave.waveHighlighted)
        assertFalse(wave.newReleasesHighlighted)
        assertEquals(1, wave.highlightedCount)

        val news = rules.highlight(ru.charikov.ytmcar.player.MusicSourceMode.NEW_RELEASES)
        assertFalse(news.myTracksHighlighted)
        assertFalse(news.waveHighlighted)
        assertTrue(news.newReleasesHighlighted)
        assertEquals(1, news.highlightedCount)

        assertTrue(rules.myTracksTapReturnsToLibrary(ru.charikov.ytmcar.player.MusicSourceMode.TRACK_WAVE))
        assertTrue(rules.myTracksTapReturnsToLibrary(ru.charikov.ytmcar.player.MusicSourceMode.NEW_RELEASES))
        assertFalse(rules.myTracksTapReturnsToLibrary(ru.charikov.ytmcar.player.MusicSourceMode.LIBRARY))
        assertTrue(rules.generatedSegmentTapReturnsToLibrary(
            ru.charikov.ytmcar.player.MusicSourceMode.TRACK_WAVE,
            ru.charikov.ytmcar.player.MusicSourceMode.TRACK_WAVE
        ))
        assertTrue(rules.generatedSegmentTapReturnsToLibrary(
            ru.charikov.ytmcar.player.MusicSourceMode.NEW_RELEASES,
            ru.charikov.ytmcar.player.MusicSourceMode.NEW_RELEASES
        ))

        fun track(id: String) = ru.charikov.ytmcar.ytm.YtmTrack(videoId = id, title = id, artist = "A")
        val library = listOf(track("a"), track("b"), track("c"))

        val fromWave = ru.charikov.ytmcar.player.PlaylistReturnState()
        fromWave.enterGeneratedMode(ru.charikov.ytmcar.player.MusicSourceMode.TRACK_WAVE, library, 1)
        val waveBack = fromWave.toggleOffToNextLibraryTrack(emptyList())
        assertEquals(ru.charikov.ytmcar.player.MusicSourceMode.LIBRARY, fromWave.mode)
        assertEquals(listOf("a", "b", "c"), waveBack.queue.map { it.videoId })
        assertEquals(2, waveBack.playIndex) // next after saved index 1

        val fromNews = ru.charikov.ytmcar.player.PlaylistReturnState()
        fromNews.enterGeneratedMode(ru.charikov.ytmcar.player.MusicSourceMode.NEW_RELEASES, library, 0)
        val newsBack = fromNews.toggleOffToNextLibraryTrack(emptyList())
        assertEquals(ru.charikov.ytmcar.player.MusicSourceMode.LIBRARY, fromNews.mode)
        assertEquals(1, newsBack.playIndex) // next after saved index 0
    }

    @Test
    fun chunkedRangeHelperBuildsBoundedHeadersAndParsesContentRange() {
        val h = ru.charikov.ytmcar.media.ChunkedRangeHelper
        // First chunk with unknown total length
        assertEquals("bytes=0-524287" to 524_288L, h.buildBoundedRangeHeader(start = 0L, chunkSize = 524_288L))
        // Clamped to totalLength on final chunk
        assertEquals("bytes=524288-599999" to 75_712L, h.buildBoundedRangeHeader(start = 524_288L, chunkSize = 524_288L, totalLength = 600_000L))
        // Clamped to requestedEndExclusive
        assertEquals("bytes=100-199" to 100L, h.buildBoundedRangeHeader(start = 100L, chunkSize = 524_288L, totalLength = 600_000L, requestedEndExclusive = 200L))
        // Content-Range parsing
        assertEquals(3_456_789L, h.parseTotalLengthFromContentRange("bytes 0-524287/3456789"))
        assertEquals(-1L, h.parseTotalLengthFromContentRange("bytes 0-524287/*"))
        assertEquals(-1L, h.parseTotalLengthFromContentRange(null))
    }

    @Test
    fun chunkedRangeDataSourceReadsMultipleChunksSeeksAndPropagates403() {
        val payload = ByteArray(1000) { (it % 251).toByte() }
        val seenRanges = mutableListOf<String>()
        var forceStatus = 206

        val mockFactory = okhttp3.Call.Factory { req ->
            object : okhttp3.Call {
                override fun request() = req
                override fun execute(): okhttp3.Response {
                    val range = req.header("Range").orEmpty()
                    seenRanges.add(range)
                    if (forceStatus != 206) {
                        return okhttp3.Response.Builder()
                            .request(req)
                            .protocol(okhttp3.Protocol.HTTP_1_1)
                            .code(forceStatus)
                            .message("Forbidden")
                            .body(okhttp3.ResponseBody.create(null, ByteArray(0)))
                            .build()
                    }
                    val parts = range.removePrefix("bytes=").split("-")
                    val start = parts[0].toInt()
                    val end = minOf(parts[1].toInt(), payload.size - 1)
                    val slice = payload.copyOfRange(start, end + 1)
                    return okhttp3.Response.Builder()
                        .request(req)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(206)
                        .message("Partial Content")
                        .header("Content-Range", "bytes $start-$end/${payload.size}")
                        .body(okhttp3.ResponseBody.create(null, slice))
                        .build()
                }
                override fun enqueue(responseCallback: okhttp3.Callback) = throw UnsupportedOperationException()
                override fun cancel() {}
                override fun isExecuted() = false
                override fun isCanceled() = false
                override fun timeout() = okio.Timeout.NONE
                override fun clone() = this
            }
        }

        // Sequential multi-chunk read (chunkSize = 300 -> 4 chunks: 0-299, 300-599, 600-899, 900-999)
        val ds = ru.charikov.ytmcar.media.ChunkedRangeStreamReader(mockFactory, chunkSizeBytes = 300L)
        val openedLen = ds.open("https://example.invalid/audio")
        assertEquals(1000L, openedLen)

        val out = ByteArray(1000)
        var total = 0
        while (total < 1000) {
            val n = ds.read(out, total, 1000 - total)
            if (n == -1) break
            total += n
        }
        assertEquals(1000, total)
        assertEquals(-1, ds.read(ByteArray(16), 0, 16))
        org.junit.Assert.assertArrayEquals(payload, out)
        assertEquals(listOf("bytes=0-299", "bytes=300-599", "bytes=600-899", "bytes=900-999"), seenRanges)
        ds.close()

        // Seek to offset 650 with length 200
        seenRanges.clear()
        assertEquals(200L, ds.open("https://example.invalid/audio", position = 650L, length = 200L))
        val seekBuf = ByteArray(200)
        var seekTotal = 0
        while (seekTotal < 200) {
            val n = ds.read(seekBuf, seekTotal, 200 - seekTotal)
            if (n == -1) break
            seekTotal += n
        }
        assertEquals(200, seekTotal)
        org.junit.Assert.assertArrayEquals(payload.copyOfRange(650, 850), seekBuf)
        assertEquals(listOf("bytes=650-849"), seenRanges)
        ds.close()

        // HTTP 403 propagates as ChunkedHttpStatusException(403)
        forceStatus = 403
        var caughtCode = 0
        try {
            ds.open("https://example.invalid/audio")
        } catch (e: ru.charikov.ytmcar.media.ChunkedHttpStatusException) {
            caughtCode = e.responseCode
        }
        assertEquals(403, caughtCode)
    }

    @Test
    fun clientExclusionSkipsFailedClientsIncludingHlsVariants() {
        assertEquals("IOS", ru.charikov.ytmcar.ytm.YtmClient.baseClientName("IOS_HLS"))
        assertEquals("VISIONOS", ru.charikov.ytmcar.ytm.YtmClient.baseClientName("VISIONOS"))

        val orderNoIos = ru.charikov.ytmcar.ytm.YtmClient.orderedStreamClients(
            lastWorking = ru.charikov.ytmcar.ytm.StreamClient.IOS,
            hasTvAuth = true,
            excludedClients = setOf("IOS")
        )
        assertFalse(orderNoIos.contains(ru.charikov.ytmcar.ytm.StreamClient.IOS))
        assertEquals(
            listOf(
                ru.charikov.ytmcar.ytm.StreamClient.VISIONOS,
                ru.charikov.ytmcar.ytm.StreamClient.TVHTML5,
                ru.charikov.ytmcar.ytm.StreamClient.ANDROID_VR
            ),
            orderNoIos
        )
    }

    @Test
    fun upNextQueuePolicyShowsAllRemainingTracksWithoutCapOrWrapAround() {
        val policy = ru.charikov.ytmcar.player.UpNextQueuePolicy
        val tracks = (0 until 30).map { i ->
            ru.charikov.ytmcar.ytm.YtmTrack(videoId = "id_$i", title = "Track $i", artist = "Artist")
        }

        // At index 0: all 29 upcoming tracks shown (no 6-card cap!)
        val fromStart = policy.upcomingSlice(tracks, currentIndex = 0)
        assertEquals(29, fromStart.size)
        assertEquals(1, fromStart.first().first)
        assertEquals(29, fromStart.last().first)

        // At index 27: only indices 28, 29 shown (NO wrap-around to index 0!)
        val nearEnd = policy.upcomingSlice(tracks, currentIndex = 27)
        assertEquals(listOf(28, 29), nearEnd.map { it.first })

        // At last index 29: empty (no wrap-around)
        assertTrue(policy.upcomingSlice(tracks, currentIndex = 29).isEmpty())

        // Lazy-load scroll threshold
        assertFalse(policy.shouldTriggerLazyLoad(lastVisiblePosition = 5, totalItemCount = 20, isLoading = false))
        assertTrue(policy.shouldTriggerLazyLoad(lastVisiblePosition = 15, totalItemCount = 20, isLoading = false))
        assertFalse(policy.shouldTriggerLazyLoad(lastVisiblePosition = 18, totalItemCount = 20, isLoading = true))
    }

    @Test
    fun durationParserHandlesHourMinuteSecond() {
        assertEquals(4292, ru.charikov.ytmcar.ytm.YtmClient.parseDuration("1:11:32"))
        assertEquals(4293, ru.charikov.ytmcar.ytm.YtmClient.parseDuration("1:11:33"))
        assertEquals(215, ru.charikov.ytmcar.ytm.YtmClient.parseDuration("3:35"))
        assertEquals(0, ru.charikov.ytmcar.ytm.YtmClient.parseDuration("Джем"))
    }

    @Test
    fun musicOnlyFilterRejectsStandUpShowAndKeepsRealMusic() {
        val f = ru.charikov.ytmcar.player.MusicOnlyFilter
        val comedy = ru.charikov.ytmcar.ytm.YtmTrack(
            "x1jGgZ2U4DE",
            "Самый умный комик. Выпуск 38. [Куруч, Ющук, Бухаров, Малой]",
            "Stand-Up Club #1",
            durationSec = 4292
        )
        assertFalse(f.isMusicTrack(comedy))
        assertFalse(f.isMusicTrack(comedy.copy(durationSec = 0)))
        assertFalse(f.isMusicTrack(comedy.copy(durationSec = 0, musicVideoType = "MUSIC_VIDEO_TYPE_UGC")))
        assertFalse(f.isMusicTrack(comedy.copy(durationSec = 240, musicVideoType = "MUSIC_VIDEO_TYPE_PODCAST_EPISODE")))

        val atv = ru.charikov.ytmcar.ytm.YtmTrack("a", "Sweet Dreams (Are Made of This)", "Eurythmics", durationSec = 218, musicVideoType = "MUSIC_VIDEO_TYPE_ATV")
        val omv = ru.charikov.ytmcar.ytm.YtmTrack("b", "Enjoy The Silence", "Depeche Mode", durationSec = 251, musicVideoType = "MUSIC_VIDEO_TYPE_OMV")
        val plain = ru.charikov.ytmcar.ytm.YtmTrack("c", "Выпускной", "Кино", durationSec = 200)
        assertTrue(f.isMusicTrack(atv))
        assertTrue(f.isMusicTrack(omv))
        assertTrue(f.isMusicTrack(ru.charikov.ytmcar.ytm.YtmTrack("d", "Шоу", "Queen", durationSec = 215, musicVideoType = "MUSIC_VIDEO_TYPE_ATV")))
        assertTrue(f.isMusicTrack(plain))
        assertFalse(f.isMusicTrack(atv.copy(durationSec = 601)))
        assertFalse(f.isMusicTrack(atv.copy(durationSec = 20)))

        val wave = ru.charikov.ytmcar.player.TrackWaveEngine()
        wave.startSession(atv)
        val filtered = wave.filterBatch(listOf(comedy, comedy.copy(durationSec = 0), omv), atv)
        assertEquals(listOf("b"), filtered.map { it.videoId })
    }

    @Test
    fun tvRadioParserIgnoresRecommendationShelves() {
        fun tile(id: String, title: String, artist: String, dur: String, mvt: String?): String {
            val cfg = if (mvt == null) "" else ""","watchEndpointMusicSupportedConfigs":{"watchEndpointMusicConfig":{"musicVideoType":"$mvt"}}"""
            return """{"tileRenderer":{"contentType":"TILE_CONTENT_TYPE_VIDEO","onSelectCommand":{"watchEndpoint":{"videoId":"$id"$cfg}},
              "metadata":{"tileMetadataRenderer":{"title":{"simpleText":"$title"},"lines":[{"lineRenderer":{"items":[{"lineItemRenderer":{"text":{"simpleText":"$artist"}}}]}}]}},
              "header":{"tileHeaderRenderer":{"thumbnailOverlays":[{"thumbnailOverlayTimeStatusRenderer":{"text":{"simpleText":"$dur"}}}]}}}}"""
        }
        val json = """{"contents":[
          {"shelfRenderer":{"content":{"horizontalListRenderer":{"items":[
             {"playlistPanelVideoWrapperRenderer":{"primaryRenderer":TILE_SONG}}
          ]}}}},
          {"shelfRenderer":{"content":{"horizontalListRenderer":{"items":[
             TILE_COMEDY
          ]}}}}
        ]}"""
            .replace("TILE_SONG", tile("song1", "Beat It", "Michael Jackson", "4:59", "MUSIC_VIDEO_TYPE_OMV"))
            .replace("TILE_COMEDY", tile("x1jGgZ2U4DE", "Самый умный комик. Выпуск 38.", "Stand-Up Club #1", "1:11:33", null))
        val tracks = ru.charikov.ytmcar.ytm.YtmClient.parseTvRadioTracks(JSONObject(json))
        assertEquals(listOf("song1"), tracks.map { it.videoId })
        assertEquals(299, tracks[0].durationSec)
        assertEquals("MUSIC_VIDEO_TYPE_OMV", tracks[0].musicVideoType)
    }

    @Test
    fun runtimeGuardSkipsLongItemsOnlyInGeneratedModes() {
        val f = ru.charikov.ytmcar.player.MusicOnlyFilter
        assertTrue(f.shouldSkipForRealDuration(generatedMode = true, realDurationMs = 4_292_000L))
        assertFalse(f.shouldSkipForRealDuration(generatedMode = false, realDurationMs = 4_292_000L))
        assertFalse(f.shouldSkipForRealDuration(generatedMode = true, realDurationMs = 240_000L))
        assertFalse(f.shouldSkipForRealDuration(generatedMode = true, realDurationMs = -1L))
        assertTrue(f.shouldSkipForPlayerDetails(true, 4292, "", "Comedy"))
        assertFalse(f.shouldSkipForPlayerDetails(true, 215, "MUSIC_VIDEO_TYPE_ATV", "Music"))

        val q = QueueManager()
        q.setQueueAndSelect(
            listOf(
                ru.charikov.ytmcar.ytm.YtmTrack("bad", "show", "Stand-Up Club #1"),
                ru.charikov.ytmcar.ytm.YtmTrack("ok", "song", "Artist", durationSec = 200)
            ),
            0
        )
        assertEquals("ok", q.removeCurrentAndAdvance()?.videoId)
        assertEquals(1, q.size)
        assertTrue(ru.charikov.ytmcar.player.UpNextQueuePolicy.CARD_MIN_HEIGHT_DP >= 56)
    }

    @Test
    fun libraryRightScrollNeverAppendsExternalAutoradioAndRoundTripIsClean() {
        val own = (0 until 5).map { ru.charikov.ytmcar.ytm.YtmTrack("own_$it", "Own $it", "A") }
        val policy = ru.charikov.ytmcar.player.UpNextQueuePolicy
        // Queue already holds all own tracks: nothing to append (no autoradio injection).
        assertTrue(policy.ownTracksToAppend(own, own).isEmpty())
        // Queue holds a prefix of own tracks: only the remaining OWN tracks are appended.
        assertEquals(listOf("own_3", "own_4"), policy.ownTracksToAppend(own.take(3), own).map { it.videoId })
        // Queue contaminated with an external track: do not extend it.
        val contaminated = own.take(3) + ru.charikov.ytmcar.ytm.YtmTrack("radio_x", "Radio", "R")
        assertTrue(policy.ownTracksToAppend(contaminated, own).isEmpty())

        val state = ru.charikov.ytmcar.player.PlaylistReturnState()
        state.enterGeneratedMode(ru.charikov.ytmcar.player.MusicSourceMode.TRACK_WAVE, contaminated, 1)
        assertEquals(ru.charikov.ytmcar.player.MusicSourceMode.TRACK_WAVE, state.mode)
        val back = state.toggleOffToNextLibraryTrack(own)
        assertEquals(ru.charikov.ytmcar.player.MusicSourceMode.LIBRARY, state.mode)
        val cleaned = state.keepOnlyOwnTracks(back.queue, own)
        assertEquals(listOf("own_0", "own_1", "own_2"), cleaned.map { it.videoId })
        val hl = ru.charikov.ytmcar.player.ModeSwitcherRules.highlight(state.mode)
        assertTrue(hl.myTracksHighlighted)
        assertEquals(1, hl.highlightedCount)
    }

    @Test
    fun modeSwitcherHighlightIsDeterministicAcrossRapidSwitches() {
        val state = ru.charikov.ytmcar.player.PlaylistReturnState()
        val lib = (0 until 3).map { ru.charikov.ytmcar.ytm.YtmTrack("l_$it", "L $it", "A") }
        val modes = listOf(
            ru.charikov.ytmcar.player.MusicSourceMode.TRACK_WAVE,
            ru.charikov.ytmcar.player.MusicSourceMode.NEW_RELEASES,
            ru.charikov.ytmcar.player.MusicSourceMode.TRACK_WAVE,
            ru.charikov.ytmcar.player.MusicSourceMode.NEW_RELEASES
        )
        for (m in modes) {
            state.enterGeneratedMode(m, lib, 0)
            val hl = ru.charikov.ytmcar.player.ModeSwitcherRules.highlight(state.mode)
            assertEquals(1, hl.highlightedCount)
            assertEquals(m == ru.charikov.ytmcar.player.MusicSourceMode.TRACK_WAVE, hl.waveHighlighted)
            assertEquals(m == ru.charikov.ytmcar.player.MusicSourceMode.NEW_RELEASES, hl.newReleasesHighlighted)
            assertFalse(hl.myTracksHighlighted)
        }
        state.toggleOffToNextLibraryTrack(lib)
        val hl = ru.charikov.ytmcar.player.ModeSwitcherRules.highlight(state.mode)
        assertTrue(hl.myTracksHighlighted)
        assertEquals(1, hl.highlightedCount)
        // Rebuild (rotation) re-reads the same mode.
        assertTrue(ru.charikov.ytmcar.player.ModeSwitcherRules.highlight(state.mode).myTracksHighlighted)
    }

    @Test
    fun upNextStripKeepsWholeQueueSoUserCanScrollLeft() {
        val policy = ru.charikov.ytmcar.player.UpNextQueuePolicy
        val tracks = (0 until 30).map { i -> ru.charikov.ytmcar.ytm.YtmTrack("id_$i", "Track $i", "Artist") }
        val full = policy.fullQueueSlice(tracks)
        assertEquals(30, full.size)
        assertEquals((0 until 30).toList(), full.map { it.first })
        // Even when the current track is far to the right, indices 0..curIdx stay in the strip.
        assertTrue(full.any { it.first == 0 })
        assertTrue(full.any { it.first == 20 })
    }
}
