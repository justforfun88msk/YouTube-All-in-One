package ru.charikov.ytmcar.video

import org.json.JSONArray
import org.json.JSONObject

data class SavedVideoProgress(
    val videoId: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAtMs: Long
)

/**
 * Persistent local resume-position store (max 300 entries, LRU eviction).
 * Clears entries automatically once playback reaches >= 95% of duration.
 */
class VideoProgressStore(
    private val readJson: () -> String,
    private val writeJson: (String) -> Unit,
    private val maxEntries: Int = 300
) {
    private val map = LinkedHashMap<String, SavedVideoProgress>()

    init {
        loadFromJson(readJson())
    }

    @Synchronized
    fun get(videoId: String): SavedVideoProgress? = map[videoId]

    @Synchronized
    fun save(videoId: String, positionMs: Long, durationMs: Long, nowMs: Long = System.currentTimeMillis()) {
        if (videoId.isBlank()) return
        if (durationMs > 0L && positionMs >= (durationMs * 95L) / 100L) {
            if (map.remove(videoId) != null) persist()
            return
        }
        if (positionMs < 5_000L) return
        map[videoId] = SavedVideoProgress(videoId, positionMs, durationMs, nowMs)
        if (map.size > maxEntries) {
            val oldest = map.values.sortedBy { it.updatedAtMs }.take(map.size - maxEntries)
            oldest.forEach { map.remove(it.videoId) }
        }
        persist()
    }

    @Synchronized
    fun clear(videoId: String) {
        if (map.remove(videoId) != null) persist()
    }

    @Synchronized
    fun size(): Int = map.size

    private fun loadFromJson(raw: String) {
        if (raw.isBlank()) return
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isNotBlank()) {
                    map[id] = SavedVideoProgress(
                        videoId = id,
                        positionMs = o.optLong("pos", 0L),
                        durationMs = o.optLong("dur", 0L),
                        updatedAtMs = o.optLong("ts", 0L)
                    )
                }
            }
        } catch (_: Exception) {}
    }

    private fun persist() {
        val arr = JSONArray()
        for (e in map.values) {
            arr.put(JSONObject().apply {
                put("id", e.videoId)
                put("pos", e.positionMs)
                put("dur", e.durationMs)
                put("ts", e.updatedAtMs)
            })
        }
        writeJson(arr.toString())
    }
}
