package ru.charikov.ytmcar.media

import java.util.concurrent.atomic.AtomicLong

enum class PlaybackMode {
    NONE,
    MUSIC,
    VIDEO
}

/**
 * Single source of truth coordinating exclusive ownership of the shared ExoPlayer
 * between Music (YouTube Music) and Video (YouTube TV).
 *
 * Every session gets a strictly monotonic epoch so late async stream-resolve callbacks
 * from a previous mode or track are dropped 100% of the time.
 */
object PlaybackModeCoordinator {
    private val epochCounter = AtomicLong(0L)

    @Volatile
    var activeMode: PlaybackMode = PlaybackMode.NONE
        private set

    @Volatile
    var activeItemId: String? = null
        private set

    @Volatile
    var onCancelVideo: (() -> Unit)? = null

    @Volatile
    var onCancelMusic: (() -> Unit)? = null

    @Volatile
    var onStopPlayer: (() -> Unit)? = null

    val currentEpoch: Long
        get() = epochCounter.get()

    fun beginMusicSession(trackId: String): Long {
        val prevMode = activeMode
        val epoch = epochCounter.incrementAndGet()
        activeMode = PlaybackMode.MUSIC
        activeItemId = trackId
        if (prevMode != PlaybackMode.MUSIC) {
            onCancelVideo?.invoke()
        }
        onStopPlayer?.invoke()
        return epoch
    }

    fun beginVideoSession(videoId: String): Long {
        val prevMode = activeMode
        val epoch = epochCounter.incrementAndGet()
        activeMode = PlaybackMode.VIDEO
        activeItemId = videoId
        if (prevMode != PlaybackMode.VIDEO) {
            onCancelMusic?.invoke()
        }
        onStopPlayer?.invoke()
        return epoch
    }

    fun isCurrent(epoch: Long, expectedMode: PlaybackMode): Boolean {
        return epoch == epochCounter.get() && activeMode == expectedMode
    }

    fun stopAll() {
        epochCounter.incrementAndGet()
        activeMode = PlaybackMode.NONE
        activeItemId = null
        onStopPlayer?.invoke()
    }

    fun resetForTests() {
        epochCounter.set(0L)
        activeMode = PlaybackMode.NONE
        activeItemId = null
        onCancelVideo = null
        onCancelMusic = null
        onStopPlayer = null
    }
}
