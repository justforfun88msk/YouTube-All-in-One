package ru.charikov.ytmcar.ytm

import org.json.JSONArray
import org.json.JSONObject

data class YtmTrack(
    val videoId: String,
    val title: String,
    val artist: String,
    val album: String = "",
    val durationSec: Int = 0,
    val thumbnailUrl: String = "",
    /** YouTube Music video type (MUSIC_VIDEO_TYPE_ATV / OMV / OFFICIAL_SOURCE_MUSIC / UGC / PODCAST_EPISODE), "" if unknown. */
    val musicVideoType: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("videoId", videoId)
        put("title", title)
        put("artist", artist)
        put("album", album)
        put("durationSec", durationSec)
        put("thumbnailUrl", thumbnailUrl)
        put("musicVideoType", musicVideoType)
    }

    companion object {
        fun fromJson(o: JSONObject): YtmTrack = YtmTrack(
            videoId = o.optString("videoId"),
            title = o.optString("title", "Без названия"),
            artist = o.optString("artist", ""),
            album = o.optString("album", ""),
            durationSec = o.optInt("durationSec", 0),
            thumbnailUrl = o.optString("thumbnailUrl", ""),
            musicVideoType = o.optString("musicVideoType", "")
        )

        fun listToJson(list: List<YtmTrack>): String {
            val arr = JSONArray()
            list.forEach { arr.put(it.toJson()) }
            return arr.toString()
        }

        fun listFromJson(raw: String?): List<YtmTrack> {
            if (raw.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(raw)
                (0 until arr.length()).map { fromJson(arr.getJSONObject(it)) }
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
}

data class DeviceCodeSession(
    val deviceCode: String,
    val userCode: String,
    val verificationUrl: String,
    val intervalSec: Int,
    val expiresInSec: Int,
    val clientId: String,
    val clientSecret: String
)

data class OAuthTokenResult(
    val accessToken: String,
    val refreshToken: String,
    val expiresInSec: Long
)

data class StreamCandidate(
    val url: String,
    val userAgent: String,
    val clientName: String,
    val mimeType: String,
    val bitrate: Int,
    val contentLength: Long = -1L,
    val loudnessDb: Float? = null,
    val requiresChunkedRange: Boolean = false,
    val isHls: Boolean = false
)
