package ru.charikov.ytmcar.media

/**
 * #11-A: decide whether a combined steering-wheel / headset Play-Pause toggle means PAUSE.
 * During track loading the underlying player is often IDLE with playWhenReady=false, so Media3
 * would turn the toggle into Play. The user's intent follows the selected music session instead.
 */
object MediaButtonTogglePolicy {
    fun shouldPauseOnPlayPauseToggle(
        isPlayerPlaying: Boolean,
        isLoadingStream: Boolean,
        isWaitingVpnForPlay: Boolean,
        userPausedMusic: Boolean,
        externalPauseActive: Boolean
    ): Boolean {
        val alreadyPaused = userPausedMusic || externalPauseActive
        if (alreadyPaused && !isPlayerPlaying) return false
        if ((isLoadingStream || isWaitingVpnForPlay) && !alreadyPaused) return true
        return isPlayerPlaying
    }
}
