package ru.charikov.ytmcar.player

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject
import ru.charikov.ytmcar.ytm.YtmClient
import ru.charikov.ytmcar.ytm.YtmTrack

class NewReleasesRepository(
    private val client: YtmClient,
    private val readCache: () -> String,
    private val writeCache: (String) -> Unit,
    private val likedProvider: () -> List<YtmTrack>,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    @Volatile
    private var memory: Cached? = null

    /** Error from the last failed fresh fetch, used for the user-facing hint. */
    @Volatile
    var lastError: Throwable? = null
        private set

    private suspend fun sliceTracks(gl: String, hl: String): List<YtmTrack> {
        val res = client.browseNewReleaseSlice(gl, hl)
        res.exceptionOrNull()?.let { lastError = it }
        return res.getOrNull()?.tracks.orEmpty()
    }

    data class Cached(
        val savedAtMs: Long,
        val buckets: NewReleaseBuckets,
        val version: Int = CACHE_VERSION
    )

    private val loadMutex = kotlinx.coroutines.sync.Mutex()

    suspend fun load(force: Boolean = false): NewReleaseBuckets {
        loadMutex.lock()
        try {
            return loadLocked(force)
        } finally {
            loadMutex.unlock()
        }
    }

    private suspend fun loadLocked(force: Boolean): NewReleaseBuckets {
        val now = clock()
        val mem = (memory ?: readDisk()?.also { memory = it })?.takeIf { isUsable(it) }
        if (!force && mem != null && NewReleasesMixer.isCacheFresh(mem.savedAtMs, now)) {
            return mem.buckets
        }
        val fetched = fetchFresh()
        if (fetched != null && !isEmpty(fetched)) {
            val cached = Cached(now, fetched)
            memory = cached
            writeDisk(cached)
            return fetched
        }
        if (mem != null) return mem.buckets
        return NewReleaseBuckets()
    }

    fun cachedIfFresh(): NewReleaseBuckets? {
        val mem = memory ?: readDisk()?.also { memory = it } ?: return null
        return if (isUsable(mem) && NewReleasesMixer.isCacheFresh(mem.savedAtMs, clock())) mem.buckets else null
    }

    private fun isUsable(c: Cached): Boolean = c.version == CACHE_VERSION && !isEmpty(c.buckets)

    private suspend fun fetchFresh(): NewReleaseBuckets? = coroutineScope {
        lastError = null
        val personalDef = async { client.browsePersonalizedNewReleases().getOrNull().orEmpty() }
        val usDef = async { sliceTracks("US", "en") }
        val gbDef = async { sliceTracks("GB", "en") }
        val deDef = async { sliceTracks("DE", "en") }
        val frDef = async { sliceTracks("FR", "fr") }
        val ruDef = async { sliceTracks("RU", "ru") }
        val personalAuth = personalDef.await()
        val us = usDef.await()
        val gb = gbDef.await()
        val de = deDef.await()
        val fr = frDef.await()
        val ru = ruDef.await()
        if (personalAuth.isEmpty() && us.isEmpty() && gb.isEmpty() && de.isEmpty() && fr.isEmpty() && ru.isEmpty()) return@coroutineScope null
        val liked = likedProvider()
        val europe = clean(gb + de + fr)
        val buckets = NewReleaseBuckets(
            personal = clean(personalAuth),
            usGlobal = clean(us),
            europe = europe,
            russia = clean(ru)
        )
        // Personalization also happens in the mixer via liked artists; keep liked available to caller.
        liked.size
        buckets.takeUnless { isEmpty(it) }
    }

    private fun readDisk(): Cached? {
        val raw = readCache()
        if (raw.isBlank()) return null
        return try {
            val o = JSONObject(raw)
            Cached(
                savedAtMs = o.optLong("savedAtMs"),
                version = o.optInt("version", 1),
                buckets = NewReleaseBuckets(
                    personal = YtmTrack.listFromJson(o.optString("personal")),
                    usGlobal = YtmTrack.listFromJson(o.optString("us")),
                    europe = YtmTrack.listFromJson(o.optString("europe")),
                    russia = YtmTrack.listFromJson(o.optString("russia"))
                )
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun writeDisk(cached: Cached) {
        val o = JSONObject()
        o.put("savedAtMs", cached.savedAtMs)
        o.put("version", CACHE_VERSION)
        o.put("personal", YtmTrack.listToJson(cached.buckets.personal))
        o.put("us", YtmTrack.listToJson(cached.buckets.usGlobal))
        o.put("europe", YtmTrack.listToJson(cached.buckets.europe))
        o.put("russia", YtmTrack.listToJson(cached.buckets.russia))
        writeCache(o.toString())
    }
    companion object {
        const val CACHE_VERSION = 2

        fun isEmpty(b: NewReleaseBuckets): Boolean =
            b.personal.isEmpty() && b.usGlobal.isEmpty() && b.europe.isEmpty() && b.russia.isEmpty()

        /** Region + music-only gate. Items without a known duration must also pass the non-music text check. */
        fun clean(tracks: List<YtmTrack>): List<YtmTrack> =
            MusicOnlyFilter.filter(NewReleasesContentFilter.filter(NewReleasesMixer.dedupe(tracks)))
                .filter { it.durationSec > 0 || !MusicOnlyFilter.looksNonMusic(it) }
    }
}
