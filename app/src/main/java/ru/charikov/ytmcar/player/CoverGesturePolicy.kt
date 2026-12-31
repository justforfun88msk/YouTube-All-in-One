package ru.charikov.ytmcar.player

import kotlin.math.abs

enum class CoverGestureAction { NONE, NEXT, PREV, TOGGLE_PLAY_PAUSE }

/**
 * Album-cover gestures on the music player. Pure Kotlin; all thresholds are in dp.
 * Swipe left -> NEXT, swipe right -> PREV, short tap -> TOGGLE_PLAY_PAUSE.
 */
object CoverGesturePolicy {
    const val SWIPE_DISTANCE_DP = 72f
    const val SWIPE_VELOCITY_DP_PER_S = 400f
    const val HORIZONTAL_DOMINANCE = 1.4f
    const val TAP_MAX_MOVE_DP = 16f
    const val TAP_MAX_DURATION_MS = 400L
    /** Minimum travel for a fling to count, so a tiny fast jitter is not a swipe. */
    const val FLING_MIN_DISTANCE_DP = 24f

    fun classify(
        dxDp: Float,
        dyDp: Float,
        velocityXDpPerS: Float,
        durationMs: Long,
        maxMoveDp: Float = maxOf(abs(dxDp), abs(dyDp))
    ): CoverGestureAction {
        val adx = abs(dxDp)
        val ady = abs(dyDp)
        val horizontal = adx > ady * HORIZONTAL_DOMINANCE
        if (horizontal) {
            val farEnough = adx >= SWIPE_DISTANCE_DP
            val fastEnough = abs(velocityXDpPerS) >= SWIPE_VELOCITY_DP_PER_S && adx >= FLING_MIN_DISTANCE_DP
            if (farEnough || fastEnough) {
                return if (dxDp < 0f) CoverGestureAction.NEXT else CoverGestureAction.PREV
            }
        }
        if (maxMoveDp < TAP_MAX_MOVE_DP && durationMs <= TAP_MAX_DURATION_MS) {
            return CoverGestureAction.TOGGLE_PLAY_PAUSE
        }
        return CoverGestureAction.NONE
    }

    /** Visual drag feedback, damped and capped so the cover never leaves its slot. */
    fun feedbackTranslationDp(dxDp: Float, maxDp: Float = 36f): Float {
        val damped = dxDp * 0.35f
        return damped.coerceIn(-maxDp, maxDp)
    }
}
