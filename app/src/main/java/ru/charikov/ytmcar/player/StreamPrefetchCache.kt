package ru.charikov.ytmcar.player

import ru.charikov.ytmcar.ytm.StreamCandidate

/**
 * In-memory LRU + TTL cache for resolved audio StreamCandidates.
 * Keeps i+1, i+2, i-1 tracks ready so Next/Prev track switches start in 0 ms
 * without waiting for InnerTube or JS decipher round-trips.
 */
class StreamPrefetchCache(
    private val ttlMs: Long = 15L * 60_000L,
    private val maxEntries: Int = 30,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private data class Entry(
        val candidates: List<StreamCandidate>,
        val savedAtMs: Long
    )

    private val map = LinkedHashMap<String, Entry>(maxEntries + 2, 0.75f, true)

    @Synchronized
    fun get(videoId: String): List<StreamCandidate>? {
        if (videoId.isBlank()) return null
        val entry = map[videoId] ?: return null
        if (clockMs() - entry.savedAtMs > ttlMs) {
            map.remove(videoId)
            return null
        }
        return entry.candidates
    }

    @Synchronized
    fun put(videoId: String, candidates: List<StreamCandidate>) {
        if (videoId.isBlank() || candidates.isEmpty()) return
        map[videoId] = Entry(candidates.toList(), clockMs())
        while (map.size > maxEntries) {
            val eldestKey = map.entries.firstOrNull()?.key ?: break
            map.remove(eldestKey)
        }
    }

    @Synchronized
    fun invalidate(videoId: String) {
        if (videoId.isNotBlank()) map.remove(videoId)
    }

    @Synchronized
    fun clear() {
        map.clear()
    }

    @Synchronized
    fun size(): Int = map.size

    companion object {
        /**
         * Returns ordered neighbor indices to prefetch around currentIndex:
         * [i+1, i+2, i-1] (wrapped within queueSize, deduplicated, excluding currentIndex).
         */
        fun prefetchTargets(queueSize: Int, currentIndex: Int): List<Int> {
            if (queueSize <= 1 || currentIndex !in 0 until queueSize) return emptyList()
            val out = LinkedHashSet<Int>()
            for (delta in listOf(1, 2, -1)) {
                val idx = ((currentIndex + delta) % queueSize + queueSize) % queueSize
                if (idx != currentIndex) out.add(idx)
            }
            return out.toList()
        }
    }
}
