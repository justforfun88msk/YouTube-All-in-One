package ru.charikov.ytmcar.video

import org.json.JSONObject
import java.util.Locale

/** Per-app preference; never inherits the head unit's system language. */
enum class VideoAudioLanguage(val id: String, val label: String) {
    RUSSIAN("ru", "Русский"),
    ENGLISH("en", "Английский"),
    ORIGINAL("original", "Оригинальная озвучка"),
    KAZAKH("kk", "Казахский"),
    UKRAINIAN("uk", "Украинский"),
    GERMAN("de", "Немецкий"),
    FRENCH("fr", "Французский"),
    SPANISH("es", "Испанский"),
    ITALIAN("it", "Итальянский"),
    PORTUGUESE("pt", "Португальский"),
    TURKISH("tr", "Турецкий"),
    CHINESE("zh", "Китайский"),
    JAPANESE("ja", "Японский"),
    KOREAN("ko", "Корейский"),
    ARABIC("ar", "Арабский"),
    HINDI("hi", "Хинди");

    val preferredTag: String? get() = id.takeUnless { this == ORIGINAL }

    companion object {
        val DEFAULT = RUSSIAN
        fun fromId(id: String?): VideoAudioLanguage =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: DEFAULT
    }
}

/** Metadata from an already provided audio format, not a request/access mechanism. */
data class VideoAudioTrack(
    val language: String?,
    val original: Boolean = false,
    val defaultTrack: Boolean = false,
    val knownTrack: Boolean = false
) {
    companion object {
        private val originalLabel = Regex("""(?:^|\()\s*(original|оригинал|оригинальная(?: озвучка| дорожка)?)\s*\)?\s*$""",
            RegexOption.IGNORE_CASE)
        private val threeLetterCodes = VideoAudioLanguage.entries.mapNotNull {
            val tag = it.preferredTag ?: return@mapNotNull null
            runCatching { Locale.forLanguageTag(tag).getISO3Language() to tag }.getOrNull()
        }.toMap()

        fun primaryLanguage(raw: String?): String? {
            val tag = raw.orEmpty().trim().substringBefore('.').replace('_', '-')
            if (tag.isEmpty()) return null
            val language = Locale.forLanguageTag(tag).language.lowercase(Locale.ROOT)
            return (threeLetterCodes[language] ?: language).takeIf {
                it.matches(Regex("[a-z]{2,3}")) && it != "und"
            }
        }

        fun isOriginalLabel(label: String?): Boolean =
            originalLabel.containsMatchIn(label.orEmpty())

        fun fromLocalTrack(language: String?, label: String?, main: Boolean, dubbed: Boolean, default: Boolean): VideoAudioTrack =
            VideoAudioTrack(
                language = primaryLanguage(language),
                original = isOriginalLabel(label) || (main && !dubbed),
                defaultTrack = default,
                knownTrack = !language.isNullOrBlank() || !label.isNullOrBlank()
            )

        fun fromFormat(format: JSONObject): VideoAudioTrack {
            val track = format.optJSONObject("audioTrack")
            val original = track?.optBoolean("audioIsOriginal", false) == true ||
                track?.optBoolean("isOriginal", false) == true ||
                isOriginalLabel(track?.optString("displayName"))
            val language = primaryLanguage(track?.optString("languageCode")) ?:
                primaryLanguage(track?.optString("id")) ?:
                primaryLanguage(format.optString("languageCode"))
            return VideoAudioTrack(
                language = language,
                original = original,
                defaultTrack = track?.optBoolean("audioIsDefault", false) == true,
                knownTrack = track != null || language != null
            )
        }
    }

    /** Language first, explicit original next, provider default when original metadata is absent. */
    fun preferenceRank(preference: VideoAudioLanguage): Int {
        if (preference.preferredTag != null && language == preference.preferredTag) {
            return if (original) 6 else if (defaultTrack) 5 else 4
        }
        return when {
            original -> 3
            defaultTrack -> 2
            !knownTrack -> 1
            else -> 0
        }
    }
}

/** Preserve the Android 9 codec and bitrate preference within the same language class. */
object VideoAudioTrackPolicy {
    fun rank(format: JSONObject, preference: VideoAudioLanguage): Int =
        VideoAudioTrack.fromFormat(format).preferenceRank(preference)

    // All variants in the requested language are equally eligible for the video resolution picker.
    fun languageClass(rank: Int): Int = rank.coerceAtMost(4)

    fun score(format: JSONObject, preference: VideoAudioLanguage): Long {
        val mime = format.optString("mimeType").lowercase(Locale.ROOT)
        val compatibleCodec = if (mime.startsWith("audio/mp4")) 1_000_000L else 0L
        val bitrate = format.optInt("bitrate", 0).coerceIn(0, 999_999)
        return rank(format, preference) * 10_000_000L + compatibleCodec + bitrate
    }
}
