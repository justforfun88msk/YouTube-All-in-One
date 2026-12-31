package ru.charikov.ytmcar.player

/** Rules that make a tap on «Волна» start playback on the first tap. */
object WaveAutoStartPolicy {
    /**
     * Whether the internal pause issued while switching tracks will produce a playWhenReady=false
     * event. The real ExoPlayer state is authoritative; the MediaController mirror may lag behind.
     */
    fun expectsInternalPauseEvent(exoPlayWhenReady: Boolean?, controllerPlayWhenReady: Boolean?): Boolean =
        exoPlayWhenReady ?: (controllerPlayWhenReady == true)

    /**
     * True when a prepared wave track sits paused although nobody paused it since the wave tap.
     */
    fun shouldForceStart(
        waveActive: Boolean,
        sameRequest: Boolean,
        playerHasTrack: Boolean,
        playWhenReady: Boolean,
        externalPauseSinceTap: Boolean,
        userPaused: Boolean,
        focusPaused: Boolean
    ): Boolean = waveActive && sameRequest && playerHasTrack && !playWhenReady &&
        !externalPauseSinceTap && !userPaused && !focusPaused
}
