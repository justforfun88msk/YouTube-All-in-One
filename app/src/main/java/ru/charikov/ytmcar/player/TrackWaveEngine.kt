package ru.charikov.ytmcar.player

import ru.charikov.ytmcar.ytm.YtmTrack
import java.util.Locale

/**
 * Yandex-Music-style ranking for native YouTube Music track radio.
 * Pure Kotlin so session rules can be unit-tested without Android.
 */
class TrackWaveEngine {
    var active: Boolean = false
        private set
    var sessionId: Long = 0L
        private set
    var seedVideoId: String = ""
        private set
    var anchorVideoId: String = ""
        private set
    var continuation: String? = null
    var positiveAnchorVideoId: String? = null
        private set

    private val playedIds = LinkedHashSet<String>()
    private val playedKeys = LinkedHashSet<String>()
    private val artistPenalty = HashMap<String, Int>()
    private val sessionArtistsTail = ArrayList<String>()

    fun startSession(seed: YtmTrack): Long {
        sessionId += 1
        active = true
        seedVideoId = seed.videoId
        anchorVideoId = seed.videoId
        continuation = null
        positiveAnchorVideoId = null
        playedIds.clear()
        playedKeys.clear()
        artistPenalty.clear()
        sessionArtistsTail.clear()
        remember(seed)
        return sessionId
    }

    fun deactivate() {
        if (!active) return
        active = false
        sessionId += 1
        continuation = null
    }

    fun isCurrentSession(id: Long): Boolean = active && id == sessionId

    fun remember(track: YtmTrack) {
        if (track.videoId.isNotBlank()) playedIds.add(track.videoId)
        val key = trackKey(track)
        if (key.isNotBlank()) playedKeys.add(key)
        val artist = normalize(track.artist)
        if (artist.isNotBlank()) {
            sessionArtistsTail.add(artist)
            if (sessionArtistsTail.size > 8) sessionArtistsTail.removeAt(0)
        }
    }

    fun markPlayed(track: YtmTrack) {
        remember(track)
        if (anchorVideoId.isBlank()) anchorVideoId = track.videoId
    }

    /** Next radio seed: positive listen drifts the wave, otherwise the original anchor. */
    fun driftSeedVideoId(): String {
        return positiveAnchorVideoId?.takeIf { it.isNotBlank() } ?: anchorVideoId.ifBlank { seedVideoId }
    }

    /** Excludes a disliked track from repeating in this session WITHOUT penalizing its artist. */
    fun excludeTrackWithoutArtistPenalty(track: YtmTrack) {
        if (track.videoId.isNotBlank()) playedIds.add(track.videoId)
        val key = trackKey(track)
        if (key.isNotBlank()) playedKeys.add(key)
    }

    fun onUserSkip(track: YtmTrack, positionMs: Long) {
        if (!active) return
        if (positionMs < 20_000L) {
            val artist = normalize(track.artist)
            if (artist.isNotBlank()) artistPenalty[artist] = (artistPenalty[artist] ?: 0) + 1
        }
    }

    fun onPositiveListen(track: YtmTrack, positionMs: Long, durationMs: Long, completed: Boolean, liked: Boolean) {
        if (!active) return
        val ratioOk = durationMs > 0L && positionMs.toDouble() / durationMs.toDouble() >= 0.65
        if (completed || liked || ratioOk) {
            positiveAnchorVideoId = track.videoId
            anchorVideoId = track.videoId
        }
    }

    fun artistPenaltyOf(artist: String): Int = artistPenalty[normalize(artist)] ?: 0

    fun remainingTracks(queueSize: Int, currentIndex: Int): Int {
        if (queueSize <= 0 || currentIndex < 0) return 0
        return (queueSize - 1 - currentIndex).coerceAtLeast(0)
    }

    fun shouldAutoRefill(queueSize: Int, currentIndex: Int): Boolean {
        return active && remainingTracks(queueSize, currentIndex) <= 4
    }

    /**
     * Filters a radio batch: drops the seed, session repeats, long tracks and live/concert spam,
     * then spaces artists so the same artist appears at most once in any 5 consecutive tracks.
     * [recentArtists] are artists already at the tail of the current wave queue.
     */
    fun filterBatch(
        candidates: List<YtmTrack>,
        seed: YtmTrack?,
        recentArtists: List<String> = sessionArtistsTail
    ): List<YtmTrack> {
        val seedId = seed?.videoId ?: seedVideoId
        val seedKey = seed?.let { trackKey(it) }.orEmpty()
        val seenIds = HashSet(playedIds)
        val seenKeys = HashSet(playedKeys)

        val clean = ArrayList<YtmTrack>()
        val spam = ArrayList<YtmTrack>()
        for (t in candidates) {
            if (t.videoId.isBlank()) continue
            if (t.videoId == seedId) continue
            val key = trackKey(t)
            if (!seenIds.add(t.videoId)) continue
            if (key.isNotBlank() && !seenKeys.add(key)) continue
            // Music-only gate: never fall back to rejected non-music / >10 min items.
            if (isTooLong(t) || isLiveSpam(t) || !MusicOnlyFilter.isMusicTrack(t)) continue
            clean.add(t)
        }
        val pool = clean
        if (pool.isEmpty()) return emptyList()

        val ranked = pool.sortedBy { artistPenaltyOf(it.artist) }
        val spaced = spaceArtists(ranked, recentArtists.map { normalize(it) })
        for (t in spaced) {
            playedIds.add(t.videoId)
            val key = trackKey(t)
            if (key.isNotBlank()) playedKeys.add(key)
        }
        return spaced
    }

    private fun spaceArtists(ranked: List<YtmTrack>, recent: List<String>): List<YtmTrack> {
        val placed = ArrayList<YtmTrack>()
        val artists = ArrayList(recent.takeLast(4))
        val deferred = ArrayList<YtmTrack>()
        for (t in ranked) {
            if (violatesSpacing(normalize(t.artist), artists)) deferred.add(t) else {
                placed.add(t)
                artists.add(normalize(t.artist))
            }
        }
        val still = ArrayList<YtmTrack>()
        for (t in deferred) {
            val artist = normalize(t.artist)
            var inserted = false
            // Try to place later by appending only if the current tail allows it.
            if (!violatesSpacing(artist, artists)) {
                placed.add(t)
                artists.add(artist)
                inserted = true
            } else {
                // Look for a slot after the end is impossible; try inserting before an earlier position
                // only if both sides keep the window rule. Otherwise drop when other tracks exist.
                for (i in placed.indices) {
                    val before = artistsBefore(recent, placed, i)
                    if (!violatesSpacing(artist, before) && !breaksFollowing(artist, placed, i)) {
                        placed.add(i, t)
                        inserted = true
                        break
                    }
                }
            }
            if (!inserted) still.add(t)
        }
        if (placed.isEmpty()) return still
        return placed
    }

    private fun artistsBefore(recent: List<String>, placed: List<YtmTrack>, index: Int): List<String> {
        val all = ArrayList<String>()
        all.addAll(recent.map { normalize(it) })
        for (i in 0 until index) all.add(normalize(placed[i].artist))
        return all.takeLast(4)
    }

    private fun breaksFollowing(artist: String, placed: List<YtmTrack>, index: Int): Boolean {
        val end = (index + 4).coerceAtMost(placed.size)
        for (i in index until end) {
            if (normalize(placed[i].artist) == artist && artist.isNotBlank()) return true
        }
        return false
    }

    private fun violatesSpacing(artist: String, tail: List<String>): Boolean {
        if (artist.isBlank()) return false
        return tail.takeLast(4).any { it == artist }
    }

    companion object {
        private val RE_BRACKETS = Regex("\\(.*?\\)|\\[.*?]")
        private val RE_NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")
        private val RE_SPACES = Regex("\\s+")

        fun normalize(value: String): String {
            return value.lowercase(Locale.ROOT)
                .replace(RE_BRACKETS, " ")
                .replace(RE_NON_ALNUM, " ")
                .trim()
                .replace(RE_SPACES, " ")
        }

        fun trackKey(track: YtmTrack): String {
            val title = normalize(track.title)
            val artist = normalize(track.artist)
            if (title.isBlank() && artist.isBlank()) return ""
            return title + "|" + artist
        }

        fun isTooLong(track: YtmTrack): Boolean = track.durationSec > 600

        fun isLiveSpam(track: YtmTrack): Boolean {
            val text = (track.title + " " + track.album).lowercase(Locale.ROOT)
            val needles = listOf("(live)", "live at", "concert", "full album", "1 hour", "podcast", "megamix")
            return needles.any { text.contains(it) }
        }
    }
}
