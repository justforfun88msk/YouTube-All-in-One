package ru.charikov.ytmcar.video

enum class VideoQuality(val id: String, val label: String, val maxHeight: Int) {
    AUTO("auto", "Авто (до 720p)", 720),
    Q360("360p", "360p", 360),
    Q480("480p", "480p", 480),
    Q720("720p", "720p", 720),
    Q1080("1080p", "1080p", 1080);

    fun shortLabel(): String = when (this) {
        AUTO -> "720p"
        Q360 -> "360p"
        Q480 -> "480p"
        Q720 -> "720p"
        Q1080 -> "1080p"
    }

    fun recommendedLabel(): String = if (maxHeight == 720) "720p (рекомендуется)" else shortLabel()

    companion object {
        val DEFAULT = Q720
        val USER_CHOICES = listOf(Q360, Q480, Q720, Q1080)

        /** Old AUTO (up to 720p) and missing/invalid preference both migrate to explicit 720p. */
        fun fromId(id: String?): VideoQuality =
            USER_CHOICES.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: DEFAULT
    }
}

data class VideoItem(
    val videoId: String,
    val title: String,
    val channelName: String,
    val channelId: String = "",
    val channelBrowseParams: String = "",
    val thumbnailUrl: String = "",
    val durationText: String = "",
    val durationSec: Int = 0,
    val viewsText: String = "",
    val publishedText: String = "",
    val watchedPercent: Int = 0,
    val resumeTimeSec: Int = 0
)

data class ChannelItem(
    val channelId: String,
    val title: String,
    val avatarUrl: String = "",
    val browseId: String = "FEsubscriptions",
    val browseParams: String = ""
)

data class VideoPlaylistItem(
    val playlistId: String,
    val title: String,
    val countText: String = "",
    val thumbnailUrl: String = "",
    val browseId: String = ""
)

data class VideoFeedPage(
    val videos: List<VideoItem>,
    val channels: List<ChannelItem> = emptyList(),
    val continuation: String? = null
)

data class ResolvedVideoStream(
    val qualityLabel: String,
    val height: Int,
    val videoUrl: String,
    val audioUrl: String?,
    val userAgent: String,
    val clientName: String,
    val codec: String = "avc1",
    val isMuxed: Boolean = audioUrl == null,
    val loudnessDb: Float? = null,
    val isHls: Boolean = false,
    val audioPreferenceRank: Int = 0
)

data class VideoStreamBundle(
    val streams: List<ResolvedVideoStream>,
    val selected: ResolvedVideoStream,
    val storyboardSpec: String? = null,
    val shortDescription: String = "",
    val durationMs: Long = 0L,
    val chapters: List<VideoChapter> = emptyList()
)

object VideoPlayerRules {
    /**
     * Resume position after a playback error. Prefers the player's live position (so a recent
     * backward seek is kept) and falls back to the last UI position only when the live position
     * is unavailable or is 0 while the UI knew a later position (player reset to IDLE).
     */
    fun resolveErrorResumePositionMs(playerPosMs: Long?, lastKnownPosMs: Long, isPlayerIdle: Boolean): Long {
        val lastKnown = lastKnownPosMs.coerceAtLeast(0L)
        val livePos = playerPosMs?.takeIf { it >= 0L && (!isPlayerIdle || it > 0L) }
        if (livePos == null) return lastKnown
        if (livePos == 0L && lastKnown > 0L) return lastKnown
        return livePos
    }

    val SPEED_STEPS = listOf(1.0f, 1.25f, 1.5f, 2.0f)

    fun nextPlaybackSpeed(current: Float): Float {
        val idx = SPEED_STEPS.indexOfFirst { kotlin.math.abs(it - current) < 0.05f }
        return if (idx < 0 || idx + 1 >= SPEED_STEPS.size) SPEED_STEPS[0] else SPEED_STEPS[idx + 1]
    }

    fun formatSpeedLabel(speed: Float): String {
        return when {
            kotlin.math.abs(speed - 1.0f) < 0.05f -> "1x"
            kotlin.math.abs(speed - 1.25f) < 0.05f -> "1.25x"
            kotlin.math.abs(speed - 1.5f) < 0.05f -> "1.5x"
            kotlin.math.abs(speed - 2.0f) < 0.05f -> "2x"
            else -> String.format(java.util.Locale.US, "%.2gx", speed)
        }
    }

    /**
     * Picks the best stream matching preferred quality.
     * - Prefers hardware-decodable H.264 (avc1) over VP9/AV1 at the same height.
     * - For AUTO: picks highest quality <= 720p (falling back to lowest available if all > 720p).
     * - For explicit 360p/480p/720p/1080p: picks exact height match if present, else closest <= target, else closest overall.
     */
    fun selectStreamForQuality(
        streams: List<ResolvedVideoStream>,
        preferred: VideoQuality
    ): ResolvedVideoStream? {
        if (streams.isEmpty()) return null
        fun rank(s: ResolvedVideoStream): Int {
            val avcBonus = if (s.codec.contains("avc1", ignoreCase = true)) 100 else 0
            val adaptiveBonus = if (!s.isMuxed && s.height >= 720) 10 else 0
            return avcBonus + adaptiveBonus
        }

        // Preserve the preferred audio language even if that means a nearby video resolution.
        val maxAudioRank = streams.maxOf { VideoAudioTrackPolicy.languageClass(it.audioPreferenceRank) }
        val candidates = streams.filter { VideoAudioTrackPolicy.languageClass(it.audioPreferenceRank) == maxAudioRank }
        val target = preferred.maxHeight
        val exact = candidates.filter { it.height == target }.maxByOrNull { rank(it) }
        if (exact != null) return exact

        val atOrBelow = candidates.filter { it.height <= target }
        if (atOrBelow.isNotEmpty()) {
            val bestH = atOrBelow.maxOf { it.height }
            return atOrBelow.filter { it.height == bestH }.maxByOrNull { rank(it) }
        }

        val minH = candidates.minOf { it.height }
        return candidates.filter { it.height == minH }.maxByOrNull { rank(it) }
    }

    /** HLS height is a local adaptive-playback target, not a fixed representation. */
    fun applyLocalQualityTarget(stream: ResolvedVideoStream, preferred: VideoQuality): ResolvedVideoStream =
        if (stream.isHls) stream.copy(height = preferred.maxHeight, qualityLabel = "до " + preferred.shortLabel())
        else stream

    /** Ordering by language among an already provided bundle, stable for equal ranks. */
    fun orderProvidedAudioAlternatives(streams: List<ResolvedVideoStream>): List<ResolvedVideoStream> =
        streams.sortedByDescending { VideoAudioTrackPolicy.languageClass(it.audioPreferenceRank) }

    /**
     * Computes the resume position in ms (> 5s and < 95% of duration).
     * Priority: 1) Local saved position, 2) YouTube watchEndpoint startTimeSeconds, 3) YouTube watchedPercent.
     */
    fun computeResumePositionMs(
        savedPosMs: Long,
        savedDurMs: Long,
        ytResumeSec: Int,
        ytWatchedPercent: Int,
        totalDurSec: Int
    ): Long {
        if (savedPosMs >= 5_000L) {
            val dur = if (savedDurMs > 0L) savedDurMs else totalDurSec * 1000L
            if (dur <= 0L || savedPosMs < (dur * 95L) / 100L) {
                return savedPosMs
            }
        }
        if (ytResumeSec >= 5) {
            if (totalDurSec <= 0 || ytResumeSec < (totalDurSec * 95) / 100) {
                return ytResumeSec * 1000L
            }
        }
        if (ytWatchedPercent in 5..94 && totalDurSec >= 30) {
            val posMs = (totalDurSec.toLong() * 1000L * ytWatchedPercent.toLong()) / 100L
            if (posMs >= 5_000L) return posMs
        }
        return 0L
    }

    fun parseDurationTextToSec(text: String): Int {
        val cleaned = text.trim()
        if (cleaned.isEmpty() || !cleaned.contains(":")) return 0
        val parts = cleaned.split(":").mapNotNull { it.trim().toIntOrNull() }
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> 0
        }
    }
}

/**
 * Pure sizing rules for the native video surface so the picture always fits
 * inside the visible working area (letterboxed, never stretched or cropped).
 */
object VideoFrameSizer {
    const val DEFAULT_ASPECT = 16f / 9f

    fun aspectRatio(width: Int, height: Int, pixelWidthHeightRatio: Float): Float {
        if (width <= 0 || height <= 0) return DEFAULT_ASPECT
        val par = if (pixelWidthHeightRatio > 0f) pixelWidthHeightRatio else 1f
        val ratio = (width.toFloat() * par) / height.toFloat()
        return if (ratio.isFinite() && ratio > 0.1f) ratio else DEFAULT_ASPECT
    }

    /** Portrait inline: min(width * 9/16, availableHeight * 0.45). */
    fun portraitInlineHeightPx(containerWidthPx: Int, availableHeightPx: Int): Int {
        val byWidth = (containerWidthPx.coerceAtLeast(1) * 9) / 16
        val cap = (availableHeightPx.coerceAtLeast(1) * 0.45f).toInt()
        return minOf(byWidth, cap).coerceAtLeast(1)
    }

    /** Landscape inline uses the whole available height (two-column layout). */
    fun landscapeInlineHeightPx(availableHeightPx: Int): Int = availableHeightPx.coerceAtLeast(1)

    /** Size of the fitted (letterboxed) video rectangle inside a container. */
    fun fittedVideoSize(containerW: Int, containerH: Int, aspect: Float): Pair<Int, Int> {
        if (containerW <= 0 || containerH <= 0) return 0 to 0
        val a = if (aspect > 0.1f) aspect else DEFAULT_ASPECT
        val containerAspect = containerW.toFloat() / containerH.toFloat()
        return if (containerAspect > a) {
            val h = containerH
            val w = (h * a).toInt().coerceIn(1, containerW)
            w to h
        } else {
            val w = containerW
            val h = (w / a).toInt().coerceIn(1, containerH)
            w to h
        }
    }
}

/** Android 9 decoder preference: H.264 first, VP9 only as fallback, AV1 rejected. */
object VideoCodecPreference {
    fun rank(mimeOrCodec: String): Int {
        val m = mimeOrCodec.lowercase()
        return when {
            m.contains("avc1") || m.contains("avc3") -> 300
            m.contains("vp9") || m.contains("vp09") -> 100
            m.contains("av01") -> -1
            else -> 0
        }
    }

    fun isRejected(mimeOrCodec: String): Boolean = rank(mimeOrCodec) < 0

    fun preferAvc(candidates: List<String>): String? =
        candidates.filter { !isRejected(it) }.maxByOrNull { rank(it) }
}

/** Music seekbar duration: never show the shared player's duration unless Music owns it. */
object MusicDurationRules {
    fun displayedDurationMs(
        activeModeIsMusic: Boolean,
        playerDurationMs: Long,
        trackDurationSec: Int
    ): Long {
        if (activeModeIsMusic && playerDurationMs > 0L) return playerDurationMs
        if (trackDurationSec > 0) return trackDurationSec * 1000L
        return 1L
    }
}

/** Leaving the Video tab for «Музыка» unloads the video player if Video still owns it. */
object VideoTabLeaveRules {
    fun shouldUnloadVideoForMusicTab(fromTab: String, toTab: String, activeModeIsVideo: Boolean): Boolean {
        return fromTab == "video" && toTab == "player" && activeModeIsVideo
    }
}

/** Center transport row is hidden while the storyboard filmstrip or «Разделы» strip is open. */
object VideoOverlayControlsRules {
    fun shouldShowCenterTransport(isScrubbing: Boolean, chaptersStripOpen: Boolean): Boolean {
        return !isScrubbing && !chaptersStripOpen
    }
}

data class MusicSeekDisplay(
    val seekMax: Int,
    val seekProgress: Int,
    val positionMs: Long,
    val durationMs: Long
)

/**
 * Remembers the last Music track position and duration while Music owns the shared player,
 * so returning from Video can show and resume that exact point.
 */
object MusicPlaybackMemory {
    fun displayedDurationMs(
        trackDurationSec: Int,
        trackVideoId: String?,
        lastMusicTrackId: String?,
        lastMusicDurationMs: Long
    ): Long {
        if (trackDurationSec > 0) return trackDurationSec * 1000L
        if (trackVideoId != null && trackVideoId == lastMusicTrackId && lastMusicDurationMs > 0L) {
            return lastMusicDurationMs
        }
        return 0L
    }

    fun displayedPositionMs(
        trackVideoId: String?,
        lastMusicTrackId: String?,
        lastMusicPositionMs: Long,
        durationMs: Long
    ): Long {
        if (trackVideoId == null || trackVideoId != lastMusicTrackId) return 0L
        val pos = lastMusicPositionMs.coerceAtLeast(0L)
        return if (durationMs > 0L) pos.coerceAtMost(durationMs) else pos
    }

    fun seekDisplay(positionMs: Long, durationMs: Long): MusicSeekDisplay {
        if (durationMs <= 0L) {
            return MusicSeekDisplay(seekMax = 1000, seekProgress = 0, positionMs = 0L, durationMs = 0L)
        }
        val pos = positionMs.coerceIn(0L, durationMs)
        return MusicSeekDisplay(
            seekMax = durationMs.toInt().coerceAtLeast(1),
            seekProgress = pos.toInt(),
            positionMs = pos,
            durationMs = durationMs
        )
    }

    fun pendingResumeMs(trackVideoId: String?, lastMusicTrackId: String?, lastMusicPositionMs: Long): Long {
        if (trackVideoId == null || trackVideoId != lastMusicTrackId) return 0L
        return lastMusicPositionMs.coerceAtLeast(0L)
    }
}

/**
 * Fullscreen video expands strictly within the app window (never hides Android system bars
 * or car head-unit side docks/menus). The fullscreen Back button is 2x larger and shifted ~1 cm down.
 */
object FullscreenWindowPolicy {
    const val HIDE_SYSTEM_BARS: Boolean = false
    const val FULLSCREEN_BACK_MIN_HEIGHT_DP: Int = 60
    const val FULLSCREEN_BACK_HORIZONTAL_PADDING_DP: Int = 24
    const val FULLSCREEN_BACK_VERTICAL_PADDING_DP: Int = 12
    const val FULLSCREEN_BACK_TEXT_SIZE_SP: Float = 18f
    const val FULLSCREEN_BACK_TOP_MARGIN_DP: Int = 60
    // Windowed video playback uses the exact same 2x larger + ~1 cm lower Back button for safe driving taps
    const val WINDOWED_BACK_MIN_HEIGHT_DP: Int = FULLSCREEN_BACK_MIN_HEIGHT_DP
    const val WINDOWED_BACK_TOP_MARGIN_DP: Int = FULLSCREEN_BACK_TOP_MARGIN_DP
    const val INLINE_BACK_MIN_HEIGHT_DP: Int = 30
}
