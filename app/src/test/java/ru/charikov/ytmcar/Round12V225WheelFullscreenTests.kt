package ru.charikov.ytmcar

import org.junit.Assert.*
import org.junit.Test
import ru.charikov.ytmcar.media.WheelPreviousPolicy
import ru.charikov.ytmcar.media.WheelPreviousPolicy.Action
import ru.charikov.ytmcar.video.VideoPosterRules
import java.io.File

class Round12V225WheelFullscreenTests {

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
        assertTrue("missing end " + endMarker, b >= 0)
        return text.substring(a, b)
    }

    // ---------- Steering wheel Previous policy ----------

    @Test
    fun previousFirstTapAfter3sRestartsTrack() {
        assertEquals(Action.SEEK_TO_START, WheelPreviousPolicy.decide(10_000L, 100_000L, 0L))
        assertEquals(Action.SEEK_TO_START, WheelPreviousPolicy.decide(3_001L, 100_000L, 0L))
    }

    @Test
    fun previousSecondTapWithinWindowGoesToPreviousTrackEvenIfPositionAbove3s() {
        val first = 100_000L
        assertEquals(Action.SEEK_TO_START, WheelPreviousPolicy.decide(20_000L, first, 0L))
        // seek to 0 not yet reflected in the reported position
        assertEquals(Action.PREVIOUS_TRACK, WheelPreviousPolicy.decide(20_000L, first + 900L, first))
        assertEquals(Action.PREVIOUS_TRACK, WheelPreviousPolicy.decide(3_200L, first + 3_500L, first))
    }

    @Test
    fun previousTapWithinFirst3sGoesToPreviousTrack() {
        assertEquals(Action.PREVIOUS_TRACK, WheelPreviousPolicy.decide(3_000L, 50_000L, 0L))
        assertEquals(Action.PREVIOUS_TRACK, WheelPreviousPolicy.decide(0L, 50_000L, 0L))
    }

    @Test
    fun previousAfterWindowExpiresRestartsAgain() {
        assertEquals(Action.SEEK_TO_START, WheelPreviousPolicy.decide(9_000L, 100_000L + 3_501L, 100_000L))
    }

    @Test
    fun duplicateDeliveryOfSamePressIsIgnored() {
        assertEquals(Action.DUPLICATE, WheelPreviousPolicy.decide(0L, 100_050L, 100_000L))
        assertTrue(WheelPreviousPolicy.isDuplicate(100_100L, 100_000L))
        assertFalse(WheelPreviousPolicy.isDuplicate(100_500L, 100_000L))
    }

    @Test
    fun forwardingPlayerAdvertisesAndRoutesNextPrevious() {
        val s = src("media/PlaybackService.kt")
        assertTrue(s.contains("override fun hasNextMediaItem(): Boolean = true"))
        assertTrue(s.contains("override fun hasPreviousMediaItem(): Boolean = true"))
        for (c in listOf("COMMAND_SEEK_TO_NEXT", "COMMAND_SEEK_TO_NEXT_MEDIA_ITEM", "COMMAND_SEEK_TO_PREVIOUS", "COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM")) {
            assertTrue(c, s.contains("Player." + c))
        }
        val next = section(s, "override fun seekToNext() {", "override fun seekToPrevious() {")
        assertTrue(next.contains("handleWheelNext("))
        assertFalse(next.contains("super.seekToNext"))
        val prev = section(s, "override fun seekToPrevious() {", "// #11: MediaSession")
        assertTrue(prev.contains("override fun seekToPreviousMediaItem()"))
        assertEquals(2, Regex("handleWheelPrevious\\(").findAll(prev).count())
        assertFalse(prev.contains("super.seekToPrevious"))
    }

    @Test
    fun mediaButtonsAndActivityKeysUseSameWheelHandlers() {
        val s = src("media/PlaybackService.kt")
        val cb = section(s, "override fun onMediaButtonEvent(", ".build()")
        assertTrue(cb.contains("KeyEvent.KEYCODE_MEDIA_NEXT"))
        assertTrue(cb.contains("KeyEvent.KEYCODE_MEDIA_PREVIOUS"))
        assertTrue(cb.contains("handleWheelNext(\"button\")"))
        assertTrue(cb.contains("handleWheelPrevious(\"button\")"))
        assertTrue(cb.contains("return true"))
        val m = src("MainActivity.kt")
        val dk = section(m, "override fun dispatchKeyEvent(", "override fun onResume()")
        assertTrue(dk.contains("KEYCODE_MEDIA_NEXT"))
        assertTrue(dk.contains("KEYCODE_MEDIA_PREVIOUS"))
        assertTrue(dk.contains("PlaybackService.handleWheelNext(\"activity\")"))
        assertTrue(dk.contains("PlaybackService.handleWheelPrevious(\"activity\")"))
        assertTrue(m.contains("playPrevTrack(forcePrevious = true)"))
        assertTrue(m.contains("val posMs = if (forcePrevious) 0L"))
    }

    // ---------- Fullscreen poster flash ----------

    @Test
    fun fullscreenToggleOfRenderedVideoKeepsPosterHidden() {
        assertTrue(VideoPosterRules.shouldKeepPosterHiddenOnRebuild(true, true, true, false))
    }

    @Test
    fun posterStillShownOnInitialLoadAndOtherRebuilds() {
        // before first frame
        assertFalse(VideoPosterRules.shouldKeepPosterHiddenOnRebuild(true, true, false, false))
        // not a fullscreen toggle (tab return / background)
        assertFalse(VideoPosterRules.shouldKeepPosterHiddenOnRebuild(false, true, true, false))
        // music owns the player -> poster
        assertFalse(VideoPosterRules.shouldKeepPosterHiddenOnRebuild(true, false, true, false))
        // loading
        assertFalse(VideoPosterRules.shouldKeepPosterHiddenOnRebuild(true, true, true, true))
        assertTrue(VideoPosterRules.shouldShowPoster(true, false, false))
    }

    @Test
    fun videoControllerAppliesPosterRuleOnRebuild() {
        val v = src("video/VideoTabController.kt")
        val build = section(v, "private fun buildVideoPlayerView(", "attachVideoSizeListener()")
        assertTrue(build.contains("VideoPosterRules.shouldKeepPosterHiddenOnRebuild("))
        assertTrue(build.contains("poster.visibility = View.GONE"))
        val fs = section(v, "private fun setFullscreen(full: Boolean) {", "private fun setOverlayVisible")
        assertTrue(fs.contains("fullscreenToggleRebuildPending = true"))
    }

    // ---------- Review v2.24 ----------

    @Test
    fun navigatorTransientPauseIsNotTreatedAsManualPause() {
        val a = src("media/CarAudioController.kt")
        val transient = section(a, "AudioFocusAction.PAUSE_TRANSIENT -> {", "AudioFocusAction.PAUSE_PERMANENT")
        assertTrue(transient.contains("PlaybackService.markTechnicalFocusPause()"))
        val m = src("MainActivity.kt")
        val listener = section(m, "override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {", "override fun onPlayerError")
        assertTrue(listener.contains("PlaybackService.isTechnicalFocusPause()"))
        val s = src("media/PlaybackService.kt")
        assertTrue(s.contains("fun isTechnicalFocusPause(): Boolean"))
    }

    @Test
    fun musicPauseDoesNotBlockVideoResumeAfterNavigator() {
        val a = src("media/CarAudioController.kt")
        val f = section(a, "private fun isExplicitlyPaused(): Boolean {", "fun requestFocusForPlayback")
        assertTrue(f.contains("PlaybackModeCoordinator.activeMode == PlaybackMode.VIDEO"))
        assertTrue(f.contains("PlaybackService.videoExplicitlyPaused"))
        val v = src("video/VideoTabController.kt")
        assertTrue(v.contains("PlaybackService.noteVideoUserPause()"))
        val s = src("media/PlaybackService.kt")
        val note = section(s, "private fun noteExternalPauseCommand() {", "private fun noteExternalPlayCommand()")
        assertTrue(note.contains("videoExplicitlyPaused = true"))
    }

    @Test
    fun explicitPlayIsRoutedToSelectedSessionWhenPausedIntent() {
        val s = src("media/PlaybackService.kt")
        assertTrue(s.contains("private fun routeExternalPlayToActivity(): Boolean"))
        assertTrue(s.contains("pausedIntent && (loading || stale)"))
        assertTrue(s.contains("KeyEvent.KEYCODE_MEDIA_PLAY"))
        val m = src("MainActivity.kt")
        assertTrue(m.contains("private fun playControllerDirectly(ctrl: Player)"))
        val cb = section(m, "PlaybackService.onExternalPlayRequested = {", "connectMediaSession()")
        assertTrue(cb.contains("playerHasSelected"))
        assertTrue(cb.contains("playTrackAt("))
    }

    @Test
    fun pauseIconWinsOverLoadingAfterExplicitPause() {
        val m = src("MainActivity.kt")
        val f = section(m, "private fun shouldShowPauseNow(): Boolean {", "private fun buildPlayerView")
        val pausedAt = f.indexOf("if (userPausedMusic) return false")
        val loadingRuleAt = f.indexOf("PlayerUiRules.shouldShowPauseIcon(")
        assertTrue(pausedAt >= 0)
        assertTrue(loadingRuleAt > pausedAt)
    }

    @Test
    fun vpnWaitFlagClearedWhenMusicSessionCancelled() {
        val m = src("MainActivity.kt")
        val c = section(m, "PlaybackModeCoordinator.onCancelMusic = {", "PlaybackModeCoordinator.onCancelVideo")
        assertTrue(c.contains("isWaitingVpnForPlay = false"))
        assertTrue(c.contains("vpnPlayRequestGen++"))
    }

    @Test
    fun thumbnailCacheSeparatesCompactAndPosterSizes() {
        val v = src("video/VideoTabController.kt")
        assertTrue(v.contains("thumbCacheKey(videoId?.ifBlank { url } ?: url, preferCompactThumb)"))
        assertTrue(v.contains("(if (compact) \"compact|\" else \"hd|\") + base"))
    }
}
