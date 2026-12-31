package ru.charikov.ytmcar.media

import android.content.Context
import android.media.AudioAttributes as AndroidAudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer

/**
 * Manages car audio features on top of ExoPlayer:
 * 1) Loudness normalization (ExoPlayer volume attenuation + LoudnessEnhancer boost)
 * 2) Navigator audio focus policy (IGNORE [default] / DUCK 30% / PAUSE)
 * 3) Safe 5-band native Equalizer attached to ExoPlayer's audioSessionId
 */
class CarAudioController(
    context: Context,
    private val player: ExoPlayer
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    @Volatile var loudnessEnabled: Boolean = true
    @Volatile var navigatorMode: NavigatorAudioMode = NavigatorAudioMode.IGNORE
    @Volatile var eqEnabled: Boolean = false
    @Volatile var eqBandsMb: List<Int> = EqPreset.FLAT.bandsMb

    private var currentLoudnessDb: Float? = null
    private var duckMultiplier: Float = 1.0f
    private var pausedByTransientFocus: Boolean = false
    private var pausingForTransientFocus: Boolean = false
    private var hasAudioFocus: Boolean = false

    private var attachedSessionId: Int = 0
    private var equalizer: Equalizer? = null
    private var loudnessEnhancer: LoudnessEnhancer? = null

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        val action = AudioFocusPolicy.decide(navigatorMode, change, pausedByTransientFocus)
        when (action) {
            AudioFocusAction.NONE -> Unit
            AudioFocusAction.DUCK -> {
                duckMultiplier = AudioFocusPolicy.DUCK_VOLUME_MULTIPLIER
                applyVolumeAndEnhancer()
            }
            AudioFocusAction.RESTORE_VOLUME -> {
                duckMultiplier = 1.0f
                applyVolumeAndEnhancer()
            }
            AudioFocusAction.PAUSE_TRANSIENT -> {
                if (player.playWhenReady) {
                    pausedByTransientFocus = true
                    pausingForTransientFocus = true
                    // P1: this technical pause must not be mistaken for a manual user Pause.
                    PlaybackService.markTechnicalFocusPause()
                    try {
                        player.pause()
                    } finally {
                        pausingForTransientFocus = false
                    }
                }
            }
            AudioFocusAction.PAUSE_PERMANENT -> {
                PlaybackService.clearTechnicalFocusPause()
                pausedByTransientFocus = false
                duckMultiplier = 1.0f
                hasAudioFocus = false
                player.pause()
            }
            AudioFocusAction.RESUME -> {
                pausedByTransientFocus = false
                duckMultiplier = 1.0f
                applyVolumeAndEnhancer()
                // #11-B: an explicit Pause during the transient loss must not be undone by FOCUS_GAIN.
                val blocked = isExplicitlyPaused()
                PlaybackService.clearTechnicalFocusPause()
                if (!blocked) {
                    player.play()
                }
            }
        }
    }

    private val focusRequest: AudioFocusRequest? = try {
        val attrs = AndroidAudioAttributes.Builder()
            .setUsage(AndroidAudioAttributes.USAGE_MEDIA)
            .setContentType(AndroidAudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setAcceptsDelayedFocusGain(false)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener(focusListener)
            .build()
    } catch (_: Throwable) {
        null
    }

    /** #11-B: drop permission to resume after a transient navigator focus loss. */
    fun clearTransientPause() {
        pausedByTransientFocus = false
    }

    private fun isExplicitlyPaused(): Boolean {
        // P1.1: the decision is scoped to the mode that currently owns the shared player.
        if (PlaybackModeCoordinator.activeMode == PlaybackMode.VIDEO) {
            return PlaybackService.videoExplicitlyPaused
        }
        if (PlaybackService.isExternalPauseActive()) return true
        return PlaybackService.isUserPausedProvider?.invoke() == true
    }

    fun requestFocusForPlayback() {
        val am = audioManager ?: return
        val req = focusRequest ?: return
        if (hasAudioFocus) return
        try {
            val res = am.requestAudioFocus(req)
            hasAudioFocus = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        } catch (_: Throwable) {}
    }

    fun onPlayWhenReadyChanged(playWhenReady: Boolean) {
        if (playWhenReady) PlaybackService.clearTechnicalFocusPause()
        if (AudioFocusPolicy.shouldAbandonFocusOnPause(playWhenReady, pausingForTransientFocus)) {
            pausedByTransientFocus = false
            abandonFocus()
        } else if (playWhenReady) {
            pausedByTransientFocus = false
            requestFocusForPlayback()
        }
    }

    fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED) {
            pausedByTransientFocus = false
            abandonFocus()
        }
    }

    fun abandonFocus() {
        pausedByTransientFocus = false
        duckMultiplier = 1.0f
        val am = audioManager ?: return
        val req = focusRequest ?: return
        if (!hasAudioFocus) return
        try {
            am.abandonAudioFocusRequest(req)
        } catch (_: Throwable) {}
        hasAudioFocus = false
    }

    fun attachToSession(sessionId: Int) {
        if (sessionId <= 0) return
        if (sessionId == attachedSessionId && (equalizer != null || loudnessEnhancer != null)) {
            applyEqualizer()
            applyVolumeAndEnhancer()
            return
        }
        releaseEffects()
        attachedSessionId = sessionId
        try {
            equalizer = Equalizer(0, sessionId)
        } catch (_: Throwable) {
            equalizer = null
        }
        try {
            loudnessEnhancer = LoudnessEnhancer(sessionId)
        } catch (_: Throwable) {
            loudnessEnhancer = null
        }
        applyEqualizer()
        applyVolumeAndEnhancer()
    }

    fun updateSettings(
        loudnessOn: Boolean,
        navMode: NavigatorAudioMode,
        eqOn: Boolean,
        bandsMb: List<Int>
    ) {
        loudnessEnabled = loudnessOn
        navigatorMode = navMode
        eqEnabled = eqOn
        eqBandsMb = EqPreset.clampBands(bandsMb)
        if (navMode == NavigatorAudioMode.IGNORE && duckMultiplier < 1.0f) {
            duckMultiplier = 1.0f
        }
        applyEqualizer()
        applyVolumeAndEnhancer()
    }

    fun setTrackLoudness(loudnessDb: Float?) {
        currentLoudnessDb = loudnessDb
        applyVolumeAndEnhancer()
    }

    private fun applyEqualizer() {
        val eq = equalizer ?: return
        try {
            eq.enabled = eqEnabled
            if (!eqEnabled) return
            val count = eq.numberOfBands.toInt()
            val range = eq.bandLevelRange
            val minMb = range.getOrNull(0)?.toInt() ?: EqPreset.MIN_MB
            val maxMb = range.getOrNull(1)?.toInt() ?: EqPreset.MAX_MB
            val mapped = EqBandMapper.mapToDeviceBands(eqBandsMb, count, minMb, maxMb)
            for (i in mapped.indices) {
                eq.setBandLevel(i.toShort(), mapped[i])
            }
        } catch (_: Throwable) {}
    }

    private fun applyVolumeAndEnhancer() {
        val gain = LoudnessNormalizer.computeGain(currentLoudnessDb, loudnessEnabled)
        try {
            player.volume = (gain.playerVolume * duckMultiplier).coerceIn(0.05f, 1.0f)
        } catch (_: Throwable) {}
        val le = loudnessEnhancer ?: return
        try {
            if (gain.enhancerGainMb > 0) {
                le.setTargetGain(gain.enhancerGainMb)
                le.enabled = true
            } else {
                le.setTargetGain(0)
                le.enabled = false
            }
        } catch (_: Throwable) {}
    }

    private fun releaseEffects() {
        try { equalizer?.release() } catch (_: Throwable) {}
        equalizer = null
        try { loudnessEnhancer?.release() } catch (_: Throwable) {}
        loudnessEnhancer = null
    }

    fun release() {
        abandonFocus()
        releaseEffects()
    }
}
