package ru.charikov.ytmcar.player

import ru.charikov.ytmcar.ytm.YtmTrack
import java.util.Locale

/**
 * Music-only gate for generated queues («Волна», «Новинки», autoradio).
 *
 * Root cause of the 71-minute stand-up show in «Волна» (v2.15): authenticated TVHTML5 "next"
 * (client 7.x) no longer returns the radio playlist panel; it returns the radio shelf PLUS
 * unrelated YouTube recommendation shelves (stand-up, podcasts, news, documentaries).
 * parseTvTracksFromJson collected every tileRenderer and stored durationSec = 0, so the
 * "duration > 600" rule never fired.
 */
object MusicOnlyFilter {
    const val MAX_MUSIC_DURATION_SEC = 600
    const val MIN_MUSIC_DURATION_SEC = 30
    const val MAX_MUSIC_DURATION_MS = MAX_MUSIC_DURATION_SEC * 1000L

    const val TYPE_ATV = "MUSIC_VIDEO_TYPE_ATV"
    const val TYPE_OMV = "MUSIC_VIDEO_TYPE_OMV"
    const val TYPE_OFFICIAL = "MUSIC_VIDEO_TYPE_OFFICIAL_SOURCE_MUSIC"
    const val TYPE_UGC = "MUSIC_VIDEO_TYPE_UGC"
    const val TYPE_PODCAST = "MUSIC_VIDEO_TYPE_PODCAST_EPISODE"

    private val KNOWN_MUSIC_TYPES = setOf(TYPE_ATV, TYPE_OMV, TYPE_OFFICIAL)

    /** Obvious non-music formats (matched on title + artist + album, normalized). */
    private val NON_MUSIC_PHRASES = listOf(
        "stand up", "стендап", "стенд ап", "выпуск", "подкаст", "podcast", "интервью", "interview",
        "влог", "vlog", "обзор", "стрим", "stream", "эфир", "лекция", "lecture", "аудиокнига",
        "аудио книга", "audiobook", "реакция", "reaction", "нарезка", "episode", "эпизод",
        "full show", "full concert", "commentary", "документальный", "documentary", "разбор",
        "прямой эфир", "live stream", "трансляция"
    )
    private val NON_MUSIC_CHANNEL_MARKERS = listOf(
        "stand up", "standup", "стендап", "comedy club", "podcast", "подкаст"
    )

    fun normalize(value: String): String {
        return value.lowercase(Locale.ROOT)
            .replace('ё', 'е')
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")
    }

    fun looksNonMusic(track: YtmTrack): Boolean {
        val text = " " + normalize(track.title + " " + track.album) + " "
        if (NON_MUSIC_PHRASES.any { text.contains(" " + normalize(it) + " ") }) return true
        val artist = " " + normalize(track.artist) + " "
        if (NON_MUSIC_CHANNEL_MARKERS.any { artist.contains(" " + normalize(it) + " ") }) return true
        return false
    }

    fun isDurationOutOfRange(durationSec: Int): Boolean {
        if (durationSec <= 0) return false
        return durationSec > MAX_MUSIC_DURATION_SEC || durationSec < MIN_MUSIC_DURATION_SEC
    }

    /** True when [track] is acceptable as a music track in a generated queue. */
    fun isMusicTrack(track: YtmTrack): Boolean {
        if (track.videoId.isBlank()) return false
        if (isDurationOutOfRange(track.durationSec)) return false
        val type = track.musicVideoType.trim()
        if (type == TYPE_PODCAST) return false
        if (type in KNOWN_MUSIC_TYPES) return true
        // UGC or unknown type: require a plausible song duration when known and no non-music markers.
        if (looksNonMusic(track)) return false
        if (type == TYPE_UGC && track.durationSec <= 0) return false
        if (type.isEmpty() && track.durationSec <= 0) return false
        return true
    }

    fun filter(tracks: List<YtmTrack>): List<YtmTrack> = tracks.filter { isMusicTrack(it) }

    /** Runtime guard: real duration learned from ExoPlayer / player response. */
    fun shouldSkipForRealDuration(generatedMode: Boolean, realDurationMs: Long): Boolean {
        return generatedMode && realDurationMs > MAX_MUSIC_DURATION_MS
    }

    /** Runtime guard using /player videoDetails when available. */
    fun shouldSkipForPlayerDetails(generatedMode: Boolean, lengthSeconds: Int, musicVideoType: String, category: String): Boolean {
        if (!generatedMode) return false
        if (lengthSeconds > MAX_MUSIC_DURATION_SEC) return true
        if (musicVideoType == TYPE_PODCAST) return true
        val cat = category.lowercase(Locale.ROOT)
        if (musicVideoType !in KNOWN_MUSIC_TYPES && (cat.contains("comedy") || cat.contains("news") || cat.contains("podcast"))) return true
        return false
    }
}
