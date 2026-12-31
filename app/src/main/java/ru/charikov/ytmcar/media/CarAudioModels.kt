package ru.charikov.ytmcar.media

import org.json.JSONObject
import kotlin.math.pow
import kotlin.math.roundToInt

enum class NavigatorAudioMode(val id: String, val label: String) {
    IGNORE("ignore", "Не приглушать"),
    DUCK("duck", "Приглушать"),
    PAUSE("pause", "Пауза");

    companion object {
        fun fromId(id: String?): NavigatorAudioMode =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: IGNORE
    }
}

enum class EqPreset(val id: String, val label: String, val bandsMb: List<Int>) {
    FLAT("flat", "Плоский", listOf(0, 0, 0, 0, 0)),
    CAR("car", "Авто", listOf(300, 100, -100, 150, 250)),
    BASS("bass", "Бас", listOf(500, 300, 0, 0, 100)),
    VOCAL("vocal", "Вокал", listOf(-100, 150, 400, 300, 100)),
    ROCK("rock", "Рок", listOf(400, 200, -100, 250, 400)),
    CUSTOM("custom", "Свой", listOf(0, 0, 0, 0, 0));

    companion object {
        val BAND_LABELS = listOf("60 Гц", "230 Гц", "910 Гц", "3.6 кГц", "14 кГц")
        const val MIN_MB = -1200
        const val MAX_MB = 1200

        fun fromId(id: String?): EqPreset =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: FLAT

        fun clampBands(raw: List<Int>): List<Int> {
            return (0 until 5).map { i -> (raw.getOrNull(i) ?: 0).coerceIn(MIN_MB, MAX_MB) }
        }

        fun encodeBands(bands: List<Int>): String = clampBands(bands).joinToString(",")

        fun decodeBands(raw: String?): List<Int> {
            if (raw.isNullOrBlank()) return FLAT.bandsMb
            val parsed = raw.split(",").map { it.trim().toIntOrNull() ?: 0 }
            return clampBands(parsed)
        }
    }
}

data class LoudnessGain(
    val playerVolume: Float,
    val enhancerGainMb: Int
)

/**
 * Pure-Kotlin loudness normalizer based on YouTube's playerConfig.audioConfig.loudnessDb
 * (relative to YouTube's -14 LUFS reference: positive = louder than target, negative = quieter).
 */
object LoudnessNormalizer {
    const val MAX_ATTENUATION_DB = 12.0f
    const val MAX_BOOST_DB = 10.0f
    const val MIN_PLAYER_VOLUME = 0.25f

    fun parseLoudnessDb(playerResponse: JSONObject?): Float? {
        val ac = playerResponse?.optJSONObject("playerConfig")?.optJSONObject("audioConfig") ?: return null
        if (!ac.has("loudnessDb")) return null
        val v = ac.optDouble("loudnessDb", Double.NaN)
        if (v.isNaN() || v.isInfinite()) return null
        return v.toFloat()
    }

    fun computeGain(loudnessDb: Float?, enabled: Boolean): LoudnessGain {
        if (!enabled || loudnessDb == null || loudnessDb.isNaN() || loudnessDb.isInfinite()) {
            return LoudnessGain(playerVolume = 1.0f, enhancerGainMb = 0)
        }
        return when {
            loudnessDb > 0.2f -> {
                val attenDb = loudnessDb.coerceAtMost(MAX_ATTENUATION_DB)
                val vol = 10.0.pow((-attenDb / 20.0)).toFloat().coerceIn(MIN_PLAYER_VOLUME, 1.0f)
                LoudnessGain(playerVolume = vol, enhancerGainMb = 0)
            }
            loudnessDb < -0.2f -> {
                val boostDb = (-loudnessDb).coerceAtMost(MAX_BOOST_DB)
                val gainMb = (boostDb * 100.0f).roundToInt().coerceIn(0, (MAX_BOOST_DB * 100).toInt())
                LoudnessGain(playerVolume = 1.0f, enhancerGainMb = gainMb)
            }
            else -> LoudnessGain(playerVolume = 1.0f, enhancerGainMb = 0)
        }
    }
}

enum class AudioFocusAction {
    NONE,
    DUCK,
    RESTORE_VOLUME,
    PAUSE_TRANSIENT,
    PAUSE_PERMANENT,
    RESUME
}

/**
 * Pure-Kotlin audio focus policy for car navigator voice prompts.
 * Uses Android AudioManager constant values directly so unit tests run without Robolectric.
 */
object AudioFocusPolicy {
    const val FOCUS_GAIN = 1
    const val FOCUS_LOSS = -1
    const val FOCUS_LOSS_TRANSIENT = -2
    const val FOCUS_LOSS_TRANSIENT_CAN_DUCK = -3
    const val DUCK_VOLUME_MULTIPLIER = 0.30f

    fun decide(mode: NavigatorAudioMode, focusChange: Int, pausedByTransient: Boolean): AudioFocusAction {
        return when (focusChange) {
            FOCUS_LOSS_TRANSIENT_CAN_DUCK -> when (mode) {
                NavigatorAudioMode.IGNORE -> AudioFocusAction.NONE
                NavigatorAudioMode.DUCK -> AudioFocusAction.DUCK
                NavigatorAudioMode.PAUSE -> AudioFocusAction.PAUSE_TRANSIENT
            }
            FOCUS_LOSS_TRANSIENT -> when (mode) {
                NavigatorAudioMode.IGNORE -> AudioFocusAction.NONE
                NavigatorAudioMode.DUCK -> AudioFocusAction.PAUSE_TRANSIENT
                NavigatorAudioMode.PAUSE -> AudioFocusAction.PAUSE_TRANSIENT
            }
            FOCUS_LOSS -> AudioFocusAction.PAUSE_PERMANENT
            FOCUS_GAIN -> if (pausedByTransient) AudioFocusAction.RESUME else AudioFocusAction.RESTORE_VOLUME
            else -> AudioFocusAction.NONE
        }
    }

    /**
     * Abandon system audio focus on pause/stop unless the pause was triggered by a transient
     * audio-focus loss (e.g. a navigator prompt) where we expect AUDIOFOCUS_GAIN to resume.
     */
    fun shouldAbandonFocusOnPause(playWhenReady: Boolean, isTransientFocusPause: Boolean): Boolean =
        !playWhenReady && !isTransientFocusPause
}

object EqBandMapper {
    fun mapToDeviceBands(logical5Mb: List<Int>, deviceBandCount: Int, minMb: Int, maxMb: Int): List<Short> {
        if (deviceBandCount <= 0) return emptyList()
        val src = EqPreset.clampBands(logical5Mb)
        return (0 until deviceBandCount).map { i ->
            val idx = if (deviceBandCount == 1) 2 else ((i * 4.0) / (deviceBandCount - 1)).roundToInt().coerceIn(0, 4)
            src[idx].coerceIn(minMb, maxMb).toShort()
        }
    }
}
