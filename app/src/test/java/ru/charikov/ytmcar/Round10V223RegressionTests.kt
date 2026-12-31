package ru.charikov.ytmcar

import org.junit.Assert.*
import org.junit.Test
import ru.charikov.ytmcar.player.MusicSourceMode
import ru.charikov.ytmcar.player.PlaylistReturn
import ru.charikov.ytmcar.player.PlaylistReturnState
import ru.charikov.ytmcar.player.QueueOrigin
import ru.charikov.ytmcar.ytm.YtmTrack
import java.io.File

/**
 * v2.23 regression tests for the remaining #11 and #24 tails.
 */
class Round10V223RegressionTests {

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

    private fun track(id: String) = YtmTrack(id, "Song " + id, "Artist", "", 180, "")

    @Test
    fun n11_forwardingPlayerRecordsPauseEvenWhenAlreadyPaused() {
        val service = src("media/PlaybackService.kt")
        val forwarding = section(service, "val forwardingPlayer = object : ForwardingPlayer(exoPlayer)", "mediaSession = MediaSession.Builder")
        assertTrue(forwarding.contains("override fun pause()"))
        assertTrue(forwarding.contains("override fun setPlayWhenReady(playWhenReady: Boolean)"))
        val pause = section(forwarding, "override fun pause()", "override fun setPlayWhenReady")
        assertTrue(pause.contains("noteExternalPauseCommand()"))
        assertFalse("pause must be recorded even if playWhenReady is already false", pause.contains("if (playWhenReady)"))
        val setPwr = section(forwarding, "override fun setPlayWhenReady(playWhenReady: Boolean)", "override fun play()")
        assertTrue(setPwr.contains("noteExternalPauseCommand()"))
        assertTrue(service.contains("onExternalPauseRequested?.invoke()"))
        assertTrue(service.contains("externalPauseGeneration++"))
    }

    @Test
    fun n11_preparedMusicStreamHonorsExternalPause() {
        val service = src("media/PlaybackService.kt")
        val music = section(service, "fun playMusicStream(", "fun playVideoStream(")
        val handler = section(music, "Handler(player.applicationLooper).post {", "return true")
        val suppress = handler.indexOf("shouldSuppressMusicAutoPlay(epoch)")
        val assign = handler.indexOf("player.playWhenReady = !suppressAutoPlay")
        assertTrue(suppress >= 0)
        assertTrue(assign > suppress)
        assertFalse(handler.contains("player.playWhenReady = true"))
        assertTrue(service.contains("onShouldAutoPlayMusic?.invoke(epoch) == false"))
    }

    @Test
    fun n11_activityWiresExternalPauseAndStillPreparesPausedTrack() {
        val main = src("MainActivity.kt")
        val wire = section(main, "PlaybackService.onExternalPauseRequested = {", "PlaybackService.onShouldAutoPlayMusic")
        assertTrue(wire.contains("userPausedMusic = true"))
        assertTrue(wire.contains("musicNeedsRecovery = false"))
        assertTrue(wire.contains("isWaitingVpnForPlay = false"))
        assertTrue(wire.contains("vpnPlayRequestGen++"))
        assertTrue(wire.contains("updatePlayPauseIconInPlace()"))
        assertTrue(main.contains("PlaybackService.onShouldAutoPlayMusic = { _ -> !userPausedMusic }"))

        val play = section(main, "private fun playTrackAt(index: Int", "private fun maybeFetchAutoradioAsync(")
        assertTrue(play.contains("pauseMusicPlayerInternally(previousCtrl)"))
        assertFalse("internal track-switch pause must not look like a wheel pause", play.contains("previousCtrl?.pause()"))

        val prep = section(main, "private fun prepareAndPlayCandidate(", "private fun findHttpResponseCode(")
        assertTrue(prep.contains("if (userPausedMusic)"))
        assertTrue(prep.contains("PlaybackService.playMusicStream("))
        assertTrue(prep.contains("shouldPreparePausedMusic()"))
    }

    @Test
    fun n11_secondTapCancelsPendingVpnPlayAndGenerationIsChecked() {
        val main = src("MainActivity.kt")
        val show = section(main, "private fun shouldShowPauseNow(): Boolean {", "private fun buildPlayerView()")
        assertTrue(show.contains("if (isWaitingVpnForPlay) return true"))

        val toggle = section(main, "private fun togglePlayPause() {", "private fun playNextTrack(")
        val pauseBranch = section(toggle, "if (shouldShowPauseNow()) {", "} else if (ctrl.mediaItemCount > 0)")
        assertTrue(pauseBranch.contains("isWaitingVpnForPlay = false"))
        assertTrue(pauseBranch.contains("vpnPlayRequestGen++"))
        assertTrue(pauseBranch.contains("userPausedMusic = true"))

        val playBranch = section(toggle, "} else if (ctrl.mediaItemCount > 0)", "} else if (queueManager.isNotEmpty)")
        assertTrue(playBranch.contains("isWaitingVpnForPlay = true"))
        assertTrue(playBranch.contains("val reqGen = ++vpnPlayRequestGen"))
        assertTrue(playBranch.contains("val epochAtRequest = currentMusicEpoch"))
        val delayed = section(playBranch, "ensureVpnReadyIfNeeded {", "ctrl.play()")
        assertTrue(delayed.contains("if (reqGen != vpnPlayRequestGen) return@ensureVpnReadyIfNeeded"))
        assertTrue(delayed.contains("if (userPausedMusic)"))
        assertTrue(delayed.contains("PlaybackModeCoordinator.activeMode != PlaybackMode.MUSIC"))
        assertTrue(delayed.contains("epochAtRequest != currentMusicEpoch"))
    }

    @Test
    fun n24_returnFromGeneratedModeKeepsSearchHistoryPlaylistAndUnknownIntact() {
        val state = PlaylistReturnState()
        val a = track("A")
        val x = track("X")
        val b = track("B")
        val searchQueue = listOf(a, x, b)
        val liked = listOf(a, b, track("C"))
        state.enterGeneratedMode(MusicSourceMode.TRACK_WAVE, searchQueue, 0)
        val raw = state.toggleOffToNextLibraryTrack(liked)
        assertEquals(listOf("A", "X", "B"), raw.queue.map { it.videoId })
        assertEquals(1, raw.playIndex)
        assertFalse(raw.usedLikedFallback)

        for (origin in listOf(QueueOrigin.SEARCH, QueueOrigin.HISTORY, QueueOrigin.PLAYLIST, QueueOrigin.UNKNOWN)) {
            val restored = PlaylistReturnState.restoreSavedQueueForOrigin(raw, origin, liked) { q, own ->
                state.keepOnlyOwnTracks(q, own)
            }
            assertEquals(origin.name, listOf("A", "X", "B"), restored.queue.map { it.videoId })
            assertEquals(origin.name, 1, restored.playIndex)
            assertEquals("X", restored.queue[restored.playIndex].videoId)
        }

        val library = PlaylistReturnState.restoreSavedQueueForOrigin(raw, QueueOrigin.LIBRARY, liked) { q, own ->
            state.keepOnlyOwnTracks(q, own)
        }
        assertEquals(listOf("A", "B"), library.queue.map { it.videoId })
        assertEquals(0, library.playIndex)
    }

    @Test
    fun n24_returnToLibraryPlaylistReadsOriginBeforeFiltering() {
        val main = src("MainActivity.kt")
        val ret = section(main, "private fun returnToLibraryPlaylist() {", "private fun maybeRefillTrackWave(")
        val originRead = ret.indexOf("val returningOrigin = queueOriginBeforeGenerated")
        val restore = ret.indexOf("restoreSavedQueueForOrigin(")
        assertTrue(originRead >= 0)
        assertTrue(restore > originRead)
        assertFalse(
            "return path must not unconditionally filter the saved queue",
            ret.contains("val ownOnly = playlistReturn.keepOnlyOwnTracks(rawResult.queue, ownLibraryTracks())")
        )
        assertTrue(ret.contains("else returningOrigin"))
    }

    @Test
    fun n24_lazyLoadAppendsLikedTracksOnlyForLibraryOrigin() {
        assertTrue(PlaylistReturnState.shouldLazyAppendLikedTracks(MusicSourceMode.LIBRARY, QueueOrigin.LIBRARY))
        for (origin in listOf(QueueOrigin.SEARCH, QueueOrigin.HISTORY, QueueOrigin.PLAYLIST, QueueOrigin.UNKNOWN, QueueOrigin.WAVE, QueueOrigin.NEW_RELEASES)) {
            assertFalse(origin.name, PlaylistReturnState.shouldLazyAppendLikedTracks(MusicSourceMode.LIBRARY, origin))
        }
        assertFalse(PlaylistReturnState.shouldLazyAppendLikedTracks(MusicSourceMode.TRACK_WAVE, QueueOrigin.LIBRARY))

        val main = src("MainActivity.kt")
        val lazy = section(main, "private fun lazyLoadMoreLibraryQueue() {", "private fun updatePlayerUpNextInPlace()")
        val gate = lazy.indexOf("shouldLazyAppendLikedTracks(playlistReturn.mode, queueOrigin)")
        val append = lazy.indexOf("UpNextQueuePolicy.ownTracksToAppend")
        assertTrue(gate >= 0)
        assertTrue(append > gate)
        assertTrue(lazy.contains("queueOrigin"))
    }

    @Test
    fun n24_likedFallbackIsNotRewrittenByOriginFilter() {
        val fallback = PlaylistReturn(listOf(track("A"), track("B")), 0, usedLikedFallback = true)
        val restored = PlaylistReturnState.restoreSavedQueueForOrigin(
            fallback,
            QueueOrigin.SEARCH,
            listOf(track("A"))
        ) { q, own -> PlaylistReturnState().keepOnlyOwnTracks(q, own) }
        assertEquals(listOf("A", "B"), restored.queue.map { it.videoId })
        assertTrue(restored.usedLikedFallback)
    }
}
