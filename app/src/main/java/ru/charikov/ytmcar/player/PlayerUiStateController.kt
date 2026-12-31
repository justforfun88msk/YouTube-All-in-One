package ru.charikov.ytmcar.player

import java.util.Locale
import kotlin.math.abs

/**
 * Pure state machine for the player seek bar so user drags and releases never snap
 * back to 0:00 while ExoPlayer is seeking/buffering.
 */
class SeekBarStateController(
    private val settleWindowMs: Long = 2500L,
    private val settleToleranceMs: Long = 1500L
) {
    var isUserSeeking: Boolean = false
        private set
    var pendingSeekTargetMs: Long = -1L
        private set
    var pendingSeekSettleUntilMs: Long = 0L
        private set
    var lastDisplayedPosMs: Long = 0L
        private set

    fun onStartTracking() {
        isUserSeeking = true
    }

    fun onUserProgressChanged(progressMs: Long): Long {
        val clamped = progressMs.coerceAtLeast(0L)
        lastDisplayedPosMs = clamped
        return clamped
    }

    fun onStopTracking(targetMs: Long, nowMs: Long): Long {
        val clamped = targetMs.coerceAtLeast(0L)
        isUserSeeking = false
        pendingSeekTargetMs = clamped
        pendingSeekSettleUntilMs = nowMs + settleWindowMs
        lastDisplayedPosMs = clamped
        return clamped
    }

    fun onTrackSwitched() {
        isUserSeeking = false
        pendingSeekTargetMs = -1L
        pendingSeekSettleUntilMs = 0L
        lastDisplayedPosMs = 0L
    }

    /**
     * Resolves what position (in ms) the seek bar and elapsed timer should display.
     * Returns null while the user is actively dragging so polling never fights the thumb.
     */
    fun resolveDisplayedPosition(
        reportedPosMs: Long,
        isReady: Boolean,
        nowMs: Long
    ): Long? {
        if (isUserSeeking) return null
        val safeReported = reportedPosMs.coerceAtLeast(0L)
        if (pendingSeekTargetMs >= 0L) {
            val reachedTarget = isReady && abs(safeReported - pendingSeekTargetMs) <= settleToleranceMs
            val timedOut = nowMs > pendingSeekSettleUntilMs
            if (reachedTarget || timedOut) {
                pendingSeekTargetMs = -1L
                pendingSeekSettleUntilMs = 0L
                lastDisplayedPosMs = safeReported
                return safeReported
            }
            lastDisplayedPosMs = pendingSeekTargetMs
            return pendingSeekTargetMs
        }
        lastDisplayedPosMs = safeReported
        return safeReported
    }
}

/**
 * Pure UI rules shared between MainActivity and unit tests.
 */
object PlayerUiRules {
    // Matches androidx.media3.common.Player state constants
    const val STATE_IDLE = 1
    const val STATE_BUFFERING = 2
    const val STATE_READY = 3
    const val STATE_ENDED = 4

    /**
     * Keeps the transport button steadily on Pause (||) while loading a stream or buffering
     * with playWhenReady=true, avoiding the || -> ▶ -> || flicker on track switches.
     */
    fun shouldShowPauseIcon(
        isLoadingStream: Boolean,
        playWhenReady: Boolean,
        playbackState: Int
    ): Boolean {
        if (isLoadingStream) return true
        return playWhenReady && playbackState != STATE_IDLE && playbackState != STATE_ENDED
    }

    /**
     * Horizontal / landscape layout when width > height (covers 1920x720 fullscreen,
     * 768x720 ~40% car windowed mode, and landscape screens).
     */
    fun isLandscapeLayout(widthPx: Int, heightPx: Int): Boolean {
        return widthPx > heightPx
    }

    /**
     * Formats incoming download speed in bytes/sec into a compact Russian bitrate string:
     * "↓ 0 Кбит/с", "↓ 320 Кбит/с", or "↓ 2.4 Мбит/с" when >= 1 Mbit/s.
     */
    fun formatSpeedBps(bytesPerSec: Long): String {
        val safeBytes = bytesPerSec.coerceAtLeast(0L)
        val bitsPerSec = safeBytes * 8L
        return if (bitsPerSec < 1_000_000L) {
            "↓ " + (bitsPerSec / 1000L) + " Кбит/с"
        } else {
            String.format(Locale.US, "↓ %.1f Мбит/с", bitsPerSec / 1_000_000.0)
        }
    }
}
