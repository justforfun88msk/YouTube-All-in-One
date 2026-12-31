package ru.charikov.ytmcar.player

import ru.charikov.ytmcar.ytm.YtmTrack

/**
 * Pure-Kotlin rules for the horizontal «Далее в очереди» strip:
 * - Shows ALL upcoming tracks strictly after currentIndex (NO 6-card cap, NO wrap-around).
 * - Triggers lazy pagination when the user swipes near the right edge.
 */
object UpNextQueuePolicy {
    const val LAZY_LOAD_THRESHOLD_ITEMS: Int = 4
    /** Title + artist + vertical padding, so cards are never clipped at the bottom. */
    const val CARD_MIN_HEIGHT_DP: Int = 58

    /**
     * Full horizontal queue strip: EVERY track 0..lastIndex, including tracks before the
     * currently playing one, so the user can scroll LEFT back to the start of their list.
     */
    fun fullQueueSlice(tracks: List<YtmTrack>): List<Pair<Int, YtmTrack>> {
        return tracks.mapIndexed { i, t -> i to t }
    }

    /**
     * «Мои треки» right-scroll: only the user's OWN tracks (current playlist / Liked Music)
     * that are not already in the queue. Never external autoradio.
     */
    fun ownTracksToAppend(queue: List<YtmTrack>, ownTracks: List<YtmTrack>): List<YtmTrack> {
        if (ownTracks.isEmpty() || queue.isEmpty()) return emptyList()
        val ownIds = ownTracks.map { it.videoId }.toHashSet()
        // Only extend when the queue itself is made of the user's own tracks.
        if (queue.any { it.videoId !in ownIds }) return emptyList()
        val inQueue = queue.map { it.videoId }.toHashSet()
        return ownTracks.filter { it.videoId.isNotBlank() && it.videoId !in inQueue }
    }

    fun upcomingSlice(tracks: List<YtmTrack>, currentIndex: Int): List<Pair<Int, YtmTrack>> {
        if (tracks.isEmpty()) return emptyList()
        val start = (currentIndex + 1).coerceAtLeast(1)
        if (start >= tracks.size) return emptyList()
        val out = ArrayList<Pair<Int, YtmTrack>>(tracks.size - start)
        for (i in start until tracks.size) {
            out.add(i to tracks[i])
        }
        return out
    }

    fun shouldTriggerLazyLoad(
        lastVisiblePosition: Int,
        totalItemCount: Int,
        isLoading: Boolean,
        threshold: Int = LAZY_LOAD_THRESHOLD_ITEMS
    ): Boolean {
        if (isLoading || totalItemCount <= 0 || lastVisiblePosition < 0) return false
        val triggerIndex = (totalItemCount - 1 - threshold).coerceAtLeast(0)
        return lastVisiblePosition >= triggerIndex
    }
}
