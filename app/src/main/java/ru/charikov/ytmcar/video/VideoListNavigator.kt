package ru.charikov.ytmcar.video

/**
 * Active video playlist for Prev / Next buttons (YouTube-style).
 * Pure Kotlin so list traversal, boundaries and related-video fallback are unit-testable.
 */
class VideoListNavigator {
    private val items = mutableListOf<VideoItem>()
    var index: Int = -1
        private set

    val size: Int get() = items.size

    fun snapshot(): List<VideoItem> = items.toList()

    fun current(): VideoItem? = items.getOrNull(index)

    /** Replaces the active list with [source] and points at [current] (appended if missing). */
    fun setSourceList(source: List<VideoItem>, current: VideoItem) {
        items.clear()
        val seen = HashSet<String>()
        for (v in source) {
            if (v.videoId.isNotBlank() && seen.add(v.videoId)) items.add(v)
        }
        val idx = items.indexOfFirst { it.videoId == current.videoId }
        if (idx >= 0) {
            index = idx
        } else {
            items.add(current)
            index = items.lastIndex
        }
    }

    /** Keeps the current list and moves to [video], appending it when it is not already present. */
    fun moveToOrAppend(video: VideoItem) {
        val idx = items.indexOfFirst { it.videoId == video.videoId }
        if (idx >= 0) {
            index = idx
        } else {
            // Insert right after the video being watched so Prev returns to it.
            val insertAt = if (index >= 0) index + 1 else items.size
            items.add(insertAt, video)
            index = insertAt
        }
    }

    fun canGoPrev(): Boolean = index > 0

    fun peekPrev(): VideoItem? = if (canGoPrev()) items[index - 1] else null

    fun goPrev(): VideoItem? {
        val prev = peekPrev() ?: return null
        index -= 1
        return prev
    }

    fun canGoNext(related: List<VideoItem> = emptyList()): Boolean {
        if (index >= 0 && index < items.lastIndex) return true
        return nextRelatedCandidate(related) != null
    }

    /**
     * Next item in the active list, or the first related video not already in the list
     * (appended so Prev can step back). Returns null when nothing is available.
     */
    fun goNext(related: List<VideoItem> = emptyList()): VideoItem? {
        if (index >= 0 && index < items.lastIndex) {
            index += 1
            return items[index]
        }
        val candidate = nextRelatedCandidate(related) ?: return null
        items.add(candidate)
        index = items.lastIndex
        return candidate
    }

    private fun nextRelatedCandidate(related: List<VideoItem>): VideoItem? {
        val known = items.mapTo(HashSet()) { it.videoId }
        return related.firstOrNull { it.videoId.isNotBlank() && it.videoId !in known }
    }
}

/** Poster thumbnail rules for the video surface. */
object VideoPosterRules {
    /**
     * Poster stays visible while loading, while Music owns the player, or until the
     * first video frame is rendered in VIDEO mode.
     */
    fun shouldShowPoster(
        activeModeIsVideo: Boolean,
        renderedFirstFrame: Boolean,
        loading: Boolean
    ): Boolean {
        if (!activeModeIsVideo) return true
        if (loading) return true
        return !renderedFirstFrame
    }

    fun shouldHidePosterOnFirstFrame(activeModeIsVideo: Boolean): Boolean = activeModeIsVideo

    /**
     * Fullscreen <-> windowed rebuild of an already rendered, active video must keep the poster
     * hidden (black background only), otherwise the cover flashes for a few frames until the new
     * SurfaceView renders. The poster is still shown on the initial load before the first frame.
     */
    fun shouldKeepPosterHiddenOnRebuild(
        rebuildingForFullscreenToggle: Boolean,
        activeModeIsVideo: Boolean,
        renderedFirstFrameBeforeRebuild: Boolean,
        loading: Boolean
    ): Boolean = rebuildingForFullscreenToggle && activeModeIsVideo &&
        renderedFirstFrameBeforeRebuild && !loading
}
