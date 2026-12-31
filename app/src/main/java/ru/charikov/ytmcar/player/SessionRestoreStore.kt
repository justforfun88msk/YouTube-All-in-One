package ru.charikov.ytmcar.player

import org.json.JSONArray
import org.json.JSONObject
import ru.charikov.ytmcar.ytm.YtmTrack

/** Compact track record stored in the session snapshot. */
data class SessionTrack(
    val videoId: String,
    val title: String,
    val artist: String,
    val coverUrl: String,
    val durationMs: Long,
    val album: String = ""
) {
    fun toTrack(): YtmTrack = YtmTrack(
        videoId = videoId,
        title = title,
        artist = artist,
        album = album,
        durationSec = (durationMs / 1000L).toInt().coerceAtLeast(0),
        thumbnailUrl = coverUrl
    )

    companion object {
        fun fromTrack(t: YtmTrack) = SessionTrack(
            videoId = t.videoId,
            title = t.title,
            artist = t.artist,
            coverUrl = t.thumbnailUrl,
            durationMs = t.durationSec.coerceAtLeast(0) * 1000L,
            album = t.album
        )
    }
}

/**
 * #24: Provenance of the active playback queue. [MusicSourceMode.LIBRARY] is shared by
 * «Мои треки», Search, History and Playlists, so the origin is stored separately.
 */
enum class QueueOrigin {
    LIBRARY,
    SEARCH,
    HISTORY,
    PLAYLIST,
    WAVE,
    NEW_RELEASES,
    /** Origin is not known (legacy snapshot that was not proven to be «Мои треки»). */
    UNKNOWN;

    companion object {
        fun parse(raw: String?): QueueOrigin? {
            if (raw.isNullOrBlank()) return null
            return entries.firstOrNull { it.name == raw.trim().uppercase() }
        }
    }
}

data class PlaybackSessionSnapshot(
    val sourceMode: MusicSourceMode,
    val queue: List<SessionTrack>,
    val currentIndex: Int,
    val positionMs: Long,
    val savedLibraryQueue: List<SessionTrack>,
    val savedLibraryIndex: Int,
    val savedAtMs: Long,
    /** Null for snapshots written by older versions (origin unknown). */
    val queueOrigin: QueueOrigin? = null,
    /** #24: origin of the queue saved before entering «Волна» / «Новинки». */
    val queueOriginBeforeGenerated: QueueOrigin? = null
) {
    val isValid: Boolean get() = queue.isNotEmpty() && queue.any { it.videoId.isNotBlank() }
}

/** Pure-Kotlin JSON codec for the playback session. Corrupt input safely yields null. */
object SessionRestoreCodec {
    const val MAX_TRACKS = 60
    const val VERSION = 1

    /**
     * Caps a list to [MAX_TRACKS] while keeping [index] inside the kept window.
     * Returns the capped list and the adjusted index.
     */
    fun cap(list: List<SessionTrack>, index: Int): Pair<List<SessionTrack>, Int> {
        if (list.isEmpty()) return emptyList<SessionTrack>() to 0
        val idx = index.coerceIn(0, list.lastIndex)
        if (list.size <= MAX_TRACKS) return list to idx
        // Keep some history before the current track, then fill forward.
        var start = (idx - 10).coerceAtLeast(0)
        if (start + MAX_TRACKS > list.size) start = list.size - MAX_TRACKS
        val slice = list.subList(start, start + MAX_TRACKS).toList()
        return slice to (idx - start)
    }

    fun build(
        mode: MusicSourceMode,
        queue: List<YtmTrack>,
        currentIndex: Int,
        positionMs: Long,
        savedLibraryQueue: List<YtmTrack>,
        savedLibraryIndex: Int,
        nowMs: Long,
        queueOrigin: QueueOrigin? = null,
        queueOriginBeforeGenerated: QueueOrigin? = null
    ): PlaybackSessionSnapshot {
        val (q, qi) = cap(queue.filter { it.videoId.isNotBlank() }.map { SessionTrack.fromTrack(it) }, currentIndex)
        val keepLib = mode != MusicSourceMode.LIBRARY
        val (lib, li) = if (keepLib) cap(savedLibraryQueue.filter { it.videoId.isNotBlank() }.map { SessionTrack.fromTrack(it) }, savedLibraryIndex)
        else emptyList<SessionTrack>() to 0
        return PlaybackSessionSnapshot(
            sourceMode = mode,
            queue = q,
            currentIndex = qi,
            positionMs = positionMs.coerceAtLeast(0L),
            savedLibraryQueue = lib,
            savedLibraryIndex = li,
            savedAtMs = nowMs,
            queueOrigin = queueOrigin,
            queueOriginBeforeGenerated = queueOriginBeforeGenerated
        )
    }

    private fun trackToJson(t: SessionTrack) = JSONObject().apply {
        put("videoId", t.videoId)
        put("title", t.title)
        put("artist", t.artist)
        put("coverUrl", t.coverUrl)
        put("durationMs", t.durationMs)
        if (t.album.isNotBlank()) put("album", t.album)
    }

    private fun trackFromJson(o: JSONObject) = SessionTrack(
        videoId = o.optString("videoId"),
        title = o.optString("title", "Без названия"),
        artist = o.optString("artist", ""),
        coverUrl = o.optString("coverUrl", ""),
        durationMs = o.optLong("durationMs", 0L).coerceAtLeast(0L),
        album = o.optString("album", "")
    )

    private fun listToJson(list: List<SessionTrack>) = JSONArray().apply { list.forEach { put(trackToJson(it)) } }

    private fun listFromJson(arr: JSONArray?): List<SessionTrack> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { trackFromJson(it) } }
            .filter { it.videoId.isNotBlank() }
    }

    fun encode(s: PlaybackSessionSnapshot): String = JSONObject().apply {
        put("v", VERSION)
        put("sourceMode", s.sourceMode.name)
        put("queue", listToJson(s.queue.take(MAX_TRACKS)))
        put("currentIndex", s.currentIndex)
        put("positionMs", s.positionMs.coerceAtLeast(0L))
        put("savedLibraryQueue", listToJson(s.savedLibraryQueue.take(MAX_TRACKS)))
        put("savedLibraryIndex", s.savedLibraryIndex)
        put("savedAtMs", s.savedAtMs)
        s.queueOrigin?.let { put("queueOrigin", it.name) }
        s.queueOriginBeforeGenerated?.let { put("queueOriginBeforeGenerated", it.name) }
    }.toString()

    fun decode(raw: String?): PlaybackSessionSnapshot? {
        if (raw.isNullOrBlank()) return null
        return try {
            val o = JSONObject(raw)
            val queue = listFromJson(o.optJSONArray("queue")).take(MAX_TRACKS)
            if (queue.isEmpty()) return null
            val mode = runCatching { MusicSourceMode.valueOf(o.optString("sourceMode", "LIBRARY")) }
                .getOrDefault(MusicSourceMode.LIBRARY)
            val lib = if (mode != MusicSourceMode.LIBRARY) listFromJson(o.optJSONArray("savedLibraryQueue")).take(MAX_TRACKS) else emptyList()
            PlaybackSessionSnapshot(
                sourceMode = mode,
                queue = queue,
                currentIndex = o.optInt("currentIndex", 0).coerceIn(0, queue.lastIndex),
                positionMs = o.optLong("positionMs", 0L).coerceAtLeast(0L),
                savedLibraryQueue = lib,
                savedLibraryIndex = if (lib.isEmpty()) 0 else o.optInt("savedLibraryIndex", 0).coerceIn(0, lib.lastIndex),
                savedAtMs = o.optLong("savedAtMs", 0L),
                queueOrigin = QueueOrigin.parse(o.optString("queueOrigin", "")),
                queueOriginBeforeGenerated = QueueOrigin.parse(o.optString("queueOriginBeforeGenerated", ""))
            )
        } catch (_: Exception) {
            null
        }
    }
}

/** One-shot pending resume position applied on the first play after a cold start. */
class PendingMusicResume {
    var positionMs: Long = -1L
        private set
    var videoId: String? = null
        private set

    val isPending: Boolean get() = positionMs >= 0L && videoId != null

    fun set(videoId: String, positionMs: Long) {
        this.videoId = videoId
        this.positionMs = positionMs.coerceAtLeast(0L)
    }

    /** Returns the resume position if [forVideoId] is the restored track, consuming it. Otherwise clears and returns 0. */
    fun consumeFor(forVideoId: String): Long {
        if (!isPending) return 0L
        val pos = if (videoId == forVideoId) positionMs else 0L
        clear()
        return pos
    }

    fun clear() {
        positionMs = -1L
        videoId = null
    }
}

/** #24: decides whether a restored LIBRARY-mode snapshot may be expanded to the full liked cache. */
object SessionQueueRestorePolicy {
    /**
     * Only a queue that genuinely came from «Мои треки» (liked library) may be replaced by the
     * full liked cache. Search / History / Playlist queues keep their own snapshot.
     * Legacy snapshots (no origin) are expanded only when the snapshot is provably a window of
     * the liked list: it was capped (>= [SessionRestoreCodec.MAX_TRACKS]) and its IDs appear in
     * the liked cache in the same relative order. Otherwise the snapshot is kept as is.
     */
    fun shouldHydrateFullLikedLibrary(
        sourceMode: MusicSourceMode,
        origin: QueueOrigin?,
        snapshotIds: List<String>,
        likedIds: List<String>
    ): Boolean {
        if (sourceMode != MusicSourceMode.LIBRARY) return false
        if (likedIds.size <= snapshotIds.size) return false
        return when (origin) {
            QueueOrigin.LIBRARY -> true
            QueueOrigin.SEARCH, QueueOrigin.HISTORY, QueueOrigin.PLAYLIST,
            QueueOrigin.WAVE, QueueOrigin.NEW_RELEASES, QueueOrigin.UNKNOWN -> false
            null -> snapshotIds.size >= SessionRestoreCodec.MAX_TRACKS && isOrderedSubsequence(snapshotIds, likedIds)
        }
    }

    fun isOrderedSubsequence(sub: List<String>, full: List<String>): Boolean {
        if (sub.isEmpty()) return false
        var j = 0
        for (id in sub) {
            while (j < full.size && full[j] != id) j++
            if (j >= full.size) return false
            j++
        }
        return true
    }
}

/** #23: decides how a library fetch result is merged into the locally cached liked list. */
object LibraryCachePolicy {
    /**
     * Complete fetch replaces the cache (likes removed on YouTube disappear locally too).
     * Partial fetch never deletes: existing cached tracks missing from the partial list are kept
     * (appended after the fetched prefix), so a mid-pagination network failure cannot wipe likes.
     */
    fun <T> mergeLikedCache(
        existing: List<T>,
        fetched: List<T>,
        complete: Boolean,
        idOf: (T) -> String
    ): List<T> {
        if (complete) return fetched
        if (fetched.isEmpty()) return existing
        val fetchedIds = fetched.map(idOf).toHashSet()
        val kept = existing.filter { idOf(it) !in fetchedIds }
        return fetched + kept
    }
}
