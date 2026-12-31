package ru.charikov.ytmcar.video

import kotlin.math.abs

enum class VerticalGestureSide { NONE, BRIGHTNESS, VOLUME }

/**
 * Fullscreen-video vertical swipes: left half -> brightness, right half -> volume.
 * Pure Kotlin and unit-testable. Distances are in px, thresholds derived from density.
 */
class FullscreenVerticalGestureCalculator(
    private val density: Float,
    private val touchSlopPx: Float
) {
    var side: VerticalGestureSide = VerticalGestureSide.NONE
        private set
    var active: Boolean = false
        private set

    private var startX = 0f
    private var startY = 0f
    private var width = 1f
    private var height = 1f
    private var eligible = false
    private var startBrightness = 0.5f
    private var startVolume = 0f
    private var maxVolume = 1
    private var volumeAccumulator = 0f

    private val edgePx get() = EDGE_ZONE_DP * density

    fun onDown(x: Float, y: Float, viewWidth: Float, viewHeight: Float, fullscreen: Boolean) {
        startX = x
        startY = y
        width = viewWidth.coerceAtLeast(1f)
        height = viewHeight.coerceAtLeast(1f)
        side = VerticalGestureSide.NONE
        active = false
        val inEdge = y < edgePx || y > height - edgePx
        eligible = fullscreen && !inEdge
    }

    /**
     * Returns true once the gesture has become (or already is) a vertical brightness/volume drag.
     */
    fun onMove(x: Float, y: Float, currentBrightness: Float, currentVolume: Int, maxVol: Int): Boolean {
        if (!eligible) return false
        if (active) return true
        val dx = x - startX
        val dy = y - startY
        if (abs(dy) > touchSlopPx && abs(dy) > abs(dx) * VERTICAL_DOMINANCE) {
            active = true
            side = if (startX < width / 2f) VerticalGestureSide.BRIGHTNESS else VerticalGestureSide.VOLUME
            startBrightness = currentBrightness.coerceIn(MIN_BRIGHTNESS, 1f)
            maxVolume = maxVol.coerceAtLeast(1)
            startVolume = currentVolume.coerceIn(0, maxVolume).toFloat()
            volumeAccumulator = startVolume
            return true
        }
        return false
    }

    /** Brightness for the current finger position, clamped to 0.05..1.0. Swipe up increases. */
    fun brightnessFor(y: Float): Float {
        val delta = (startY - y) / height
        return (startBrightness + delta).coerceIn(MIN_BRIGHTNESS, 1f)
    }

    /** Volume index for the current finger position. Fractional accumulator keeps small drags smooth. */
    fun volumeFor(y: Float): Int {
        val delta = (startY - y) / height
        volumeAccumulator = (startVolume + delta * maxVolume).coerceIn(0f, maxVolume.toFloat())
        return Math.round(volumeAccumulator).coerceIn(0, maxVolume)
    }

    fun volumePercent(): Int = Math.round(volumeAccumulator / maxVolume.coerceAtLeast(1) * 100f).coerceIn(0, 100)

    fun onUp() {
        active = false
        eligible = false
    }

    companion object {
        const val EDGE_ZONE_DP = 32f
        const val VERTICAL_DOMINANCE = 1.5f
        const val MIN_BRIGHTNESS = 0.05f
        const val HUD_HIDE_DELAY_MS = 600L

        fun brightnessPercent(b: Float): Int = Math.round(b.coerceIn(0f, 1f) * 100f)
    }
}
