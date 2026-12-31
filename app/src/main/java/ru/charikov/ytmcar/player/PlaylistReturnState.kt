package ru.charikov.ytmcar.player

import ru.charikov.ytmcar.ytm.YtmTrack

enum class MusicSourceMode {
    LIBRARY,
    TRACK_WAVE,
    NEW_RELEASES
}

data class PlaylistReturn(
    val queue: List<YtmTrack>,
    val playIndex: Int,
    val usedLikedFallback: Boolean
)

/**
 * Mutually exclusive music source mode plus the Library playlist snapshot used
 * when the user turns Wave or New Releases back off.
 */
class PlaylistReturnState {
    var mode: MusicSourceMode = MusicSourceMode.LIBRARY
        private set

    private var savedLibraryQueue: List<YtmTrack>? = null
    private var savedLibraryIndex: Int = 0

    val waveHighlighted: Boolean get() = mode == MusicSourceMode.TRACK_WAVE
    val newReleasesHighlighted: Boolean get() = mode == MusicSourceMode.NEW_RELEASES

    fun hasSnapshot(): Boolean = !savedLibraryQueue.isNullOrEmpty()

    /** Enter Wave or New Releases. Snapshot is taken only when leaving LIBRARY. */
    fun enterGeneratedMode(target: MusicSourceMode, currentQueue: List<YtmTrack>, currentIndex: Int) {
        require(target == MusicSourceMode.TRACK_WAVE || target == MusicSourceMode.NEW_RELEASES)
        if (mode == MusicSourceMode.LIBRARY) {
            savedLibraryQueue = currentQueue.toList()
            savedLibraryIndex = if (currentQueue.isEmpty()) 0 else currentIndex.coerceIn(0, currentQueue.lastIndex)
        }
        mode = target
    }

    val savedQueueSnapshot: List<YtmTrack> get() = savedLibraryQueue.orEmpty()
    val savedIndexSnapshot: Int get() = savedLibraryIndex

    /** Restore mode + library snapshot after a cold start. */
    fun restoreSession(restoredMode: MusicSourceMode, savedQueue: List<YtmTrack>, savedIndex: Int) {
        mode = restoredMode
        if (restoredMode != MusicSourceMode.LIBRARY && savedQueue.isNotEmpty()) {
            savedLibraryQueue = savedQueue.toList()
            savedLibraryIndex = savedIndex.coerceIn(0, savedQueue.lastIndex)
        } else {
            savedLibraryQueue = null
            savedLibraryIndex = 0
        }
    }

    fun resetToLibrary() {
        mode = MusicSourceMode.LIBRARY
    }

    companion object {
        /** #24: liked-track filtering is only valid for a queue that is really «Мои треки». */
        fun shouldFilterReturnedQueueToOwnTracks(returningOrigin: QueueOrigin, usedLikedFallback: Boolean): Boolean {
            if (usedLikedFallback) return false
            return returningOrigin == QueueOrigin.LIBRARY
        }

        fun shouldLazyAppendLikedTracks(mode: MusicSourceMode, origin: QueueOrigin): Boolean {
            return mode == MusicSourceMode.LIBRARY && origin == QueueOrigin.LIBRARY
        }

        fun restoreSavedQueueForOrigin(
            raw: PlaylistReturn,
            returningOrigin: QueueOrigin,
            ownTracks: List<YtmTrack>,
            keepOnlyOwn: (List<YtmTrack>, List<YtmTrack>) -> List<YtmTrack>
        ): PlaylistReturn {
            if (!shouldFilterReturnedQueueToOwnTracks(returningOrigin, raw.usedLikedFallback)) return raw
            val ownOnly = keepOnlyOwn(raw.queue, ownTracks)
            if (ownOnly.size == raw.queue.size) return raw
            val idx = raw.queue.getOrNull(raw.playIndex)?.let { t -> ownOnly.indexOfFirst { it.videoId == t.videoId } } ?: -1
            return raw.copy(queue = ownOnly, playIndex = if (idx >= 0) idx else 0)
        }
    }

    /**
     * Drops tracks that are not part of the user's own library/playlist (e.g. autoradio
     * tracks appended by older versions) from a library queue. Keeps order.
     */
    fun keepOnlyOwnTracks(queue: List<YtmTrack>, ownTracks: List<YtmTrack>): List<YtmTrack> {
        if (ownTracks.isEmpty()) return queue
        val ownIds = ownTracks.map { it.videoId }.toHashSet()
        val kept = queue.filter { it.videoId in ownIds }
        // If none of the queue belongs to the known own tracks (e.g. a separate playlist), keep it as is.
        return if (kept.isEmpty()) queue else kept
    }

    /**
     * Turn the active generated mode off and return the library queue positioned
     * on the NEXT track after the saved index.
     */
    fun toggleOffToNextLibraryTrack(likedFallback: List<YtmTrack>): PlaylistReturn {
        mode = MusicSourceMode.LIBRARY
        val snap = savedLibraryQueue
        if (snap.isNullOrEmpty()) {
            return PlaylistReturn(likedFallback.toList(), 0, usedLikedFallback = true)
        }
        val next = if (snap.size == 1) 0 else (savedLibraryIndex + 1) % snap.size
        return PlaylistReturn(snap.toList(), next, usedLikedFallback = false)
    }
}

/** Bottom hint text for Shuffle / Repeat taps. */
object PlayerControlHints {
    fun shuffleHint(enabled: Boolean): String =
        if (enabled) "Перемешивание включено" else "Перемешивание выключено"

    fun repeatHint(mode: RepeatMode): String = when (mode) {
        RepeatMode.OFF -> "Повтор выключен"
        RepeatMode.ALL -> "Повтор всей очереди"
        RepeatMode.ONE -> "Повтор этого трека"
    }
}

data class ModeSwitcherHighlight(
    val myTracksHighlighted: Boolean,
    val waveHighlighted: Boolean,
    val newReleasesHighlighted: Boolean
) {
    val highlightedCount: Int
        get() = listOf(myTracksHighlighted, waveHighlighted, newReleasesHighlighted).count { it }
}

object ModeSwitcherRules {
    fun highlight(mode: MusicSourceMode): ModeSwitcherHighlight = ModeSwitcherHighlight(
        myTracksHighlighted = mode == MusicSourceMode.LIBRARY,
        waveHighlighted = mode == MusicSourceMode.TRACK_WAVE,
        newReleasesHighlighted = mode == MusicSourceMode.NEW_RELEASES
    )

    /** Tapping «Мои треки» returns to the saved library only when a generated mode is active. */
    fun myTracksTapReturnsToLibrary(mode: MusicSourceMode): Boolean =
        mode == MusicSourceMode.TRACK_WAVE || mode == MusicSourceMode.NEW_RELEASES

    /** Tapping the already-active «Волна» or «Новинки» segment returns to «Мои треки». */
    fun generatedSegmentTapReturnsToLibrary(mode: MusicSourceMode, tapped: MusicSourceMode): Boolean =
        tapped != MusicSourceMode.LIBRARY && mode == tapped

    /** Preserves active generated mode («Волна»/«Новинки») when starting/resuming playback from the current queue. */
    fun shouldKeepGeneratedModeOnPlay(mode: MusicSourceMode): Boolean =
        mode != MusicSourceMode.LIBRARY

    /** A single-track queue may ask YouTube for autoradio continuation only outside «Мои треки». */
    fun shouldFetchAutoradioForSingleTrack(mode: MusicSourceMode): Boolean =
        mode != MusicSourceMode.LIBRARY

    /** Filters external autoradio tracks according to the active music source mode. */
    fun filterAutoradioForMode(mode: MusicSourceMode, rawTracks: List<YtmTrack>): List<YtmTrack> {
        if (mode == MusicSourceMode.LIBRARY) return emptyList()
        val musicOnly = MusicOnlyFilter.filter(rawTracks)
        return if (mode == MusicSourceMode.NEW_RELEASES) {
            NewReleasesContentFilter.filter(musicOnly)
        } else {
            musicOnly
        }
    }
}
