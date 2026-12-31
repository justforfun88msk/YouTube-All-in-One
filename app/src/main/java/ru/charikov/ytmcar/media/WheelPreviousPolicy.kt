package ru.charikov.ytmcar.media

/**
 * Car-standard steering-wheel / headset Previous behaviour, shared by every input path
 * (ForwardingPlayer.seekToPrevious / seekToPreviousMediaItem, MediaSession media buttons,
 * Activity key events).
 *
 * 1st press while the track played more than 3 s -> restart the current track.
 * 2nd press within 3.5 s of the previous Previous press -> previous track,
 * even if the position is still reported above 3 s (stale controller position / buffering).
 * Press within the first 3 s -> previous track.
 */
object WheelPreviousPolicy {
    const val RESTART_THRESHOLD_MS: Long = 3_000L
    const val DOUBLE_TAP_WINDOW_MS: Long = 3_500L
    /** Same physical press delivered through two paths (session + Activity) is ignored. */
    const val DUPLICATE_WINDOW_MS: Long = 120L

    enum class Action { SEEK_TO_START, PREVIOUS_TRACK, DUPLICATE }

    fun decide(positionMs: Long, nowMs: Long, lastPreviousTapMs: Long): Action {
        if (lastPreviousTapMs > 0L) {
            val dt = nowMs - lastPreviousTapMs
            if (dt in 0 until DUPLICATE_WINDOW_MS) return Action.DUPLICATE
            if (dt in 0..DOUBLE_TAP_WINDOW_MS) return Action.PREVIOUS_TRACK
        }
        return if (positionMs > RESTART_THRESHOLD_MS) Action.SEEK_TO_START else Action.PREVIOUS_TRACK
    }

    /** True when [nowMs] is a duplicate delivery of the press recorded at [lastMs]. */
    fun isDuplicate(nowMs: Long, lastMs: Long): Boolean =
        lastMs > 0L && (nowMs - lastMs) in 0 until DUPLICATE_WINDOW_MS
}
