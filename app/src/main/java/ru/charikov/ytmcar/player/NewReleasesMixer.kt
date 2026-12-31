package ru.charikov.ytmcar.player

import ru.charikov.ytmcar.ytm.YtmTrack

enum class NewReleaseSlice {
    ALL,
    PERSONAL,
    US_GLOBAL,
    EUROPE,
    RUSSIA
}

data class NewReleaseBuckets(
    val personal: List<YtmTrack> = emptyList(),
    val usGlobal: List<YtmTrack> = emptyList(),
    val europe: List<YtmTrack> = emptyList(),
    val russia: List<YtmTrack> = emptyList()
)

/**
 * Deduplicates regional new-release slices and builds the mixed "Все" stream:
 * about 80% global/US/Europe (personalized first) and 20% Russia, interleaved.
 */
object NewReleasesMixer {
    const val CACHE_TTL_MS: Long = 6L * 60L * 60L * 1000L

    fun isCacheFresh(savedAtMs: Long, nowMs: Long, ttlMs: Long = CACHE_TTL_MS): Boolean {
        if (savedAtMs <= 0L) return false
        val age = nowMs - savedAtMs
        return age in 0 until ttlMs
    }

    fun dedupe(tracks: List<YtmTrack>): List<YtmTrack> {
        val ids = HashSet<String>()
        val keys = HashSet<String>()
        val out = ArrayList<YtmTrack>()
        for (t in tracks) {
            if (t.videoId.isBlank()) continue
            val key = TrackWaveEngine.trackKey(t)
            if (!ids.add(t.videoId)) continue
            if (key.isNotBlank() && !keys.add(key)) continue
            out.add(t)
        }
        return out
    }

    fun tasteArtists(likedOrLibrary: List<YtmTrack>): Set<String> {
        return likedOrLibrary.map { TrackWaveEngine.normalize(it.artist) }.filter { it.isNotBlank() }.toSet()
    }

    fun personalize(buckets: NewReleaseBuckets, likedOrLibrary: List<YtmTrack>): List<YtmTrack> {
        val taste = tasteArtists(likedOrLibrary)
        val matched = (buckets.usGlobal + buckets.europe + buckets.russia).filter {
            TrackWaveEngine.normalize(it.artist) in taste
        }
        return dedupe(buckets.personal + matched)
    }

    fun slice(buckets: NewReleaseBuckets, slice: NewReleaseSlice, likedOrLibrary: List<YtmTrack> = emptyList()): List<YtmTrack> {
        return when (slice) {
            NewReleaseSlice.ALL -> mixAll(buckets, likedOrLibrary)
            NewReleaseSlice.PERSONAL -> personalize(buckets, likedOrLibrary)
            NewReleaseSlice.US_GLOBAL -> dedupe(buckets.usGlobal)
            NewReleaseSlice.EUROPE -> dedupe(buckets.europe)
            NewReleaseSlice.RUSSIA -> dedupe(buckets.russia)
        }
    }

    fun mixAll(buckets: NewReleaseBuckets, likedOrLibrary: List<YtmTrack> = emptyList()): List<YtmTrack> {
        val personal = personalize(buckets, likedOrLibrary)
        val personalIds = personal.map { it.videoId }.toHashSet()
        val personalKeys = personal.map { TrackWaveEngine.trackKey(it) }.toHashSet()

        val russia = dedupe(buckets.russia).filter { it.videoId !in personalIds && TrackWaveEngine.trackKey(it) !in personalKeys }
        val globalRaw = dedupe(personal + buckets.usGlobal + buckets.europe)
        // Personalized tracks lead the global side, then the rest of US/Europe.
        val russiaIds = russia.mapTo(HashSet()) { it.videoId }
        val russiaKeys = russia.mapNotNullTo(HashSet()) { TrackWaveEngine.trackKey(it).takeIf { k -> k.isNotBlank() } }
        val global = globalRaw.filter {
            it.videoId in personalIds || (it.videoId !in russiaIds && TrackWaveEngine.trackKey(it) !in russiaKeys)
        }
        val globalIds = global.mapTo(HashSet()) { it.videoId }

        val globalQ = ArrayDeque(spreadArtists(global))
        val russiaQ = ArrayDeque(spreadArtists(russia.filter { it.videoId !in globalIds }))

        val out = ArrayList<YtmTrack>()
        var sinceRussia = 0
        while (globalQ.isNotEmpty() || russiaQ.isNotEmpty()) {
            val wantRussia = sinceRussia >= 4 && russiaQ.isNotEmpty()
            if (wantRussia) {
                out.add(russiaQ.removeFirst())
                sinceRussia = 0
            } else if (globalQ.isNotEmpty()) {
                out.add(globalQ.removeFirst())
                sinceRussia++
            } else if (russiaQ.isNotEmpty()) {
                out.add(russiaQ.removeFirst())
                sinceRussia = 0
            }
        }
        return dedupe(out)
    }

    private fun sameKey(a: YtmTrack, b: YtmTrack): Boolean {
        val ka = TrackWaveEngine.trackKey(a)
        return ka.isNotBlank() && ka == TrackWaveEngine.trackKey(b)
    }

    /** Avoid a wall of one artist by deferring immediate repeats when another artist exists. */
    private fun spreadArtists(tracks: List<YtmTrack>): List<YtmTrack> {
        val pending = tracks.toMutableList()
        val out = ArrayList<YtmTrack>()
        while (pending.isNotEmpty()) {
            val last = out.lastOrNull()?.let { TrackWaveEngine.normalize(it.artist) }
            val idx = pending.indexOfFirst { TrackWaveEngine.normalize(it.artist) != last }
            val pick = if (idx >= 0) idx else 0
            out.add(pending.removeAt(pick))
        }
        return out
    }
}
