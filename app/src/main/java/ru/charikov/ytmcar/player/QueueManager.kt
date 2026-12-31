package ru.charikov.ytmcar.player

import ru.charikov.ytmcar.ytm.YtmTrack

enum class RepeatMode(val code: Int) {
    OFF(0),
    ALL(1),
    ONE(2);

    fun nextMode(): RepeatMode = when (this) {
        OFF -> ALL
        ALL -> ONE
        ONE -> OFF
    }
}

sealed class PrevAction {
    object None : PrevAction()
    object SeekToStart : PrevAction()
    data class SwitchTrack(val index: Int, val track: YtmTrack) : PrevAction()
}

/**
 * Single Source of Truth for playback queue, active track index, shuffle, repeat mode,
 * and autoradio appending. Pure Kotlin with zero Android dependencies for 100% deterministic testing.
 */
class QueueManager(
    private val randomPicker: (List<Int>) -> Int = { it.random() }
) {
    private val _tracks = mutableListOf<YtmTrack>()
    val tracks: List<YtmTrack> get() = _tracks.toList()

    var currentIndex: Int = -1
        private set

    var shuffle: Boolean = false
        private set

    var repeatMode: RepeatMode = RepeatMode.ALL
        private set

    val size: Int get() = _tracks.size
    val isEmpty: Boolean get() = _tracks.isEmpty()
    val isNotEmpty: Boolean get() = _tracks.isNotEmpty()

    val currentTrack: YtmTrack?
        get() = _tracks.getOrNull(currentIndex)

    fun setQueueAndSelect(newTracks: List<YtmTrack>, index: Int): YtmTrack? {
        _tracks.clear()
        _tracks.addAll(newTracks)
        if (_tracks.isEmpty()) {
            currentIndex = -1
            return null
        }
        currentIndex = index.coerceIn(0, _tracks.lastIndex)
        return _tracks[currentIndex]
    }

    fun restoreSavedQueue(savedTracks: List<YtmTrack>, savedIndex: Int) {
        _tracks.clear()
        _tracks.addAll(savedTracks)
        currentIndex = if (_tracks.isEmpty()) -1 else savedIndex.coerceIn(0, _tracks.lastIndex)
    }

    /** Fill in a missing duration for the current track without changing the queue order. */
    fun updateCurrentDurationSec(durationSec: Int): Boolean {
        if (durationSec <= 0) return false
        val cur = currentTrack ?: return false
        if (cur.durationSec > 0) return false
        _tracks[currentIndex] = cur.copy(durationSec = durationSec)
        return true
    }

    fun selectIndex(index: Int): YtmTrack? {
        if (index !in _tracks.indices) return null
        currentIndex = index
        return _tracks[currentIndex]
    }

    fun next(fromUser: Boolean): YtmTrack? {
        if (_tracks.isEmpty()) return null
        if (!fromUser && repeatMode == RepeatMode.ONE) {
            return currentTrack
        }
        if (_tracks.size == 1) {
            currentIndex = 0
            return _tracks[0]
        }
        val nextIdx = if (shuffle) {
            val candidates = _tracks.indices.filter { it != currentIndex }
            randomPicker(candidates)
        } else {
            val candidate = currentIndex + 1
            if (candidate <= _tracks.lastIndex) {
                candidate
            } else if (fromUser || repeatMode == RepeatMode.ALL) {
                0
            } else {
                return null
            }
        }
        currentIndex = nextIdx
        return _tracks[currentIndex]
    }

    fun prev(positionMs: Long): PrevAction {
        if (_tracks.isEmpty()) return PrevAction.None
        if (positionMs > 4000L) return PrevAction.SeekToStart
        if (_tracks.size == 1) {
            currentIndex = 0
            return PrevAction.SwitchTrack(0, _tracks[0])
        }
        val prevIdx = if (currentIndex > 0) currentIndex - 1 else _tracks.lastIndex
        currentIndex = prevIdx
        return PrevAction.SwitchTrack(prevIdx, _tracks[prevIdx])
    }

    /**
     * Appends deduplicated autoradio tracks strictly AFTER the existing queue.
     * NEVER modifies indices 0..currentIndex and NEVER resets currentIndex.
     */
    /**
     * Autoradio should ONLY trigger when the user is near the actual END of their
     * current queue (at most 2 tracks remaining after currentIndex).
     */
    fun shouldFetchAutoradio(autoradioEnabled: Boolean): Boolean {
        if (!autoradioEnabled || _tracks.isEmpty() || currentIndex < 0) return false
        val remainingAfterCurrent = (_tracks.size - 1) - currentIndex
        return remainingAfterCurrent <= 2
    }

    /**
     * Removes the current track (runtime non-music guard) and selects the following track.
     * Returns the new current track, or null if the queue became empty / nothing follows.
     */
    fun removeCurrentAndAdvance(): YtmTrack? {
        if (currentIndex !in _tracks.indices) return null
        _tracks.removeAt(currentIndex)
        if (_tracks.isEmpty()) {
            currentIndex = -1
            return null
        }
        if (currentIndex > _tracks.lastIndex) currentIndex = _tracks.lastIndex
        return _tracks[currentIndex]
    }

    fun appendAutoradio(related: List<YtmTrack>): Int {
        if (related.isEmpty()) return 0
        val existingIds = _tracks.map { it.videoId }.toHashSet()
        var added = 0
        for (t in related) {
            if (t.videoId.isNotBlank() && existingIds.add(t.videoId)) {
                _tracks.add(t)
                added++
            }
        }
        return added
    }

    fun toggleShuffle(): Boolean {
        shuffle = !shuffle
        return shuffle
    }

    fun cycleRepeatMode(): RepeatMode {
        repeatMode = repeatMode.nextMode()
        return repeatMode
    }

    fun setRepeatMode(mode: RepeatMode) {
        repeatMode = mode
    }
}
