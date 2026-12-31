package ru.charikov.ytmcar.media

import android.content.Intent
import android.view.KeyEvent
import android.net.Uri
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import ru.charikov.ytmcar.data.AppPrefs
import ru.charikov.ytmcar.vless.XrayManager
import ru.charikov.ytmcar.video.VideoAudioLanguage
import ru.charikov.ytmcar.video.VideoAudioTrack
import ru.charikov.ytmcar.ytm.YtmClient
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private var carAudioController: CarAudioController? = null
    private var okHttpClient: OkHttpClient? = null

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        val okHttp = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .retryOnConnectionFailure(true)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val all = Dns.SYSTEM.lookup(hostname)
                    val v4 = all.filterIsInstance<Inet4Address>()
                    val rest = all.filterNot { it is Inet4Address }
                    return if (v4.isNotEmpty()) v4 + rest else all
                }
            })
            .proxySelector(object : java.net.ProxySelector() {
                override fun select(uri: java.net.URI?): List<Proxy> {
                    return if (XrayManager.isRunning) {
                        listOf(XrayManager.httpProxy())
                    } else {
                        listOf(Proxy.NO_PROXY)
                    }
                }
                override fun connectFailed(uri: java.net.URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?) {}
            })
            .addInterceptor { chain ->
                val req = chain.request().newBuilder()
                    .header("User-Agent", activeUserAgent)
                    .header("Accept-Encoding", "identity")
                    .build()
                chain.proceed(req)
            }
            .build()

        okHttpClient = okHttp
        val dataSourceFactory = OkHttpDataSource.Factory(okHttp)
        dataSourceFactoryInstance = dataSourceFactory
        chunkedDataSourceFactoryInstance = ChunkedRangeHttpDataSource.Factory(okHttp)
        videoChunkedDataSourceFactoryInstance = ChunkedRangeHttpDataSource.Factory(okHttp, VIDEO_CHUNK_SIZE_BYTES)

        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                30_000, // minBufferMs
                60_000, // maxBufferMs
                2_500,  // bufferForPlaybackMs
                5_000   // bufferForPlaybackAfterRebufferMs
            )
            .build()

        val exoPlayer = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttrs, false)
            .setHandleAudioBecomingNoisy(true)
            .build()

        exoPlayerInstance = exoPlayer
        val prefs = AppPrefs(this)
        val audioCtrl = CarAudioController(this, exoPlayer).apply {
            updateSettings(
                loudnessOn = prefs.loudnessNormalizationEnabled,
                navMode = prefs.navigatorAudioMode,
                eqOn = prefs.eqEnabled,
                bandsMb = prefs.activeEqBandsMb()
            )
            attachToSession(exoPlayer.audioSessionId)
        }
        carAudioController = audioCtrl
        carAudioInstance = audioCtrl
        exoPlayer.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                chooseExposedVideoAudio(exoPlayer, tracks)
            }
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                audioCtrl.attachToSession(audioSessionId)
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    audioCtrl.requestFocusForPlayback()
                    audioCtrl.attachToSession(exoPlayer.audioSessionId)
                }
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                audioCtrl.onPlayWhenReadyChanged(playWhenReady)
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                audioCtrl.onPlaybackStateChanged(playbackState)
            }
        })
        PlaybackModeCoordinator.onStopPlayer = {
            stopAndClearPlayer(exoPlayer)
        }

        val forwardingPlayer = object : ForwardingPlayer(exoPlayer) {
            override fun getAvailableCommands(): Player.Commands {
                return super.getAvailableCommands().buildUpon()
                    .add(Player.COMMAND_SEEK_TO_NEXT)
                    .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .build()
            }

            override fun isCommandAvailable(command: Int): Boolean {
                return when (command) {
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> true
                    else -> super.isCommandAvailable(command)
                }
            }

            override fun hasNextMediaItem(): Boolean = true
            override fun hasPreviousMediaItem(): Boolean = true

            override fun seekToNext() {
                handleWheelNext("session")
            }

            override fun seekToNextMediaItem() {
                handleWheelNext("session")
            }

            override fun seekToPrevious() {
                handleWheelPrevious("session")
            }

            override fun seekToPreviousMediaItem() {
                // Legacy AVRCP "previous" must follow the same car-standard rule as seekToPrevious.
                handleWheelPrevious("session")
            }

            // #11: MediaSession / steering-wheel / headset Pause is delivered here even when
            // the underlying player is already paused (playWhenReady == false) while track B loads.
            override fun pause() {
                noteExternalPauseCommand()
                super.pause()
            }

            override fun setPlayWhenReady(playWhenReady: Boolean) {
                if (!playWhenReady) {
                    noteExternalPauseCommand()
                    super.setPlayWhenReady(false)
                } else {
                    if (routeExternalPlayToActivity()) return
                    noteExternalPlayCommand()
                    super.setPlayWhenReady(true)
                }
            }

            override fun play() {
                if (routeExternalPlayToActivity()) return
                noteExternalPlayCommand()
                super.play()
            }

            /**
             * #11-A: an external Play (AVRCP onPlay, notification, headset) while the selected music
             * track is still loading / was paused by the user before it got prepared is routed to the
             * Activity, which owns the selected session. App-initiated plays set [directPlayFromApp].
             */
            private fun routeExternalPlayToActivity(): Boolean {
                if (PlaybackModeCoordinator.activeMode != PlaybackMode.MUSIC) return false
                if (directPlayFromApp) return false
                val cb = onExternalPlayRequested ?: return false
                val loading = isMusicLoadingProvider?.invoke() == true
                val pausedIntent = isUserPausedProvider?.invoke() == true || isExternalPauseActive()
                val selected = selectedMusicTrackIdProvider?.invoke()
                val currentId = exoPlayer.currentMediaItem?.mediaId
                val stale = selected != null && currentId != selected
                // Only a paused intent is re-routed: app auto-play during loading must reach the player.
                if (!(pausedIntent && (loading || stale))) return false
                noteExternalPlayCommand()
                cb.invoke()
                return true
            }
        }

        mediaSession = MediaSession.Builder(this, forwardingPlayer)
            .setCallback(object : MediaSession.Callback {
                override fun onMediaButtonEvent(
                    session: MediaSession,
                    controllerInfo: MediaSession.ControllerInfo,
                    intent: Intent
                ): Boolean {
                    @Suppress("DEPRECATION")
                    val event = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
                    val code = event.keyCode
                    val isNext = code == KeyEvent.KEYCODE_MEDIA_NEXT
                    val isPrev = code == KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    if (isNext || isPrev) {
                        // Handle explicitly so Next/Previous never depend on Media3 timeline checks
                        // of the single-item player. Consume ACTION_UP too so nothing fires twice.
                        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                            if (isNext) handleWheelNext("button") else handleWheelPrevious("button")
                        }
                        return true
                    }
                    if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return false
                    val isToggle = code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || code == KeyEvent.KEYCODE_HEADSETHOOK
                    val isPlay = code == KeyEvent.KEYCODE_MEDIA_PLAY
                    if (!isToggle && !isPlay) return false
                    if (PlaybackModeCoordinator.activeMode != PlaybackMode.MUSIC) return false
                    val loading = isMusicLoadingProvider?.invoke() == true
                    val pausedIntent = isUserPausedProvider?.invoke() == true || isExternalPauseActive()
                    // #11-A: after a Pause cancelled the VPN wait / while the selected track is not
                    // the one in the player, a Play (or toggle meaning Play) goes through the
                    // Activity intent path instead of Media3 playing the stale underlying item.
                    if (isPlay) {
                        if (!loading && !pausedIntent) return false
                        noteExternalPlayCommand()
                        val playCb = onExternalPlayRequested
                        if (playCb != null) playCb.invoke() else forwardingPlayer.play()
                        return true
                    }
                    // Outside track-load / VPN-wait / paused intent, keep Media3 default handling.
                    if (!loading && !pausedIntent) return false
                    val pause = if (loading) {
                        MediaButtonTogglePolicy.shouldPauseOnPlayPauseToggle(
                            isPlayerPlaying = forwardingPlayer.isPlaying,
                            isLoadingStream = loading,
                            isWaitingVpnForPlay = false,
                            userPausedMusic = isUserPausedProvider?.invoke() == true,
                            externalPauseActive = isExternalPauseActive()
                        )
                    } else {
                        false // paused intent and not loading: toggle means Play
                    }
                    if (pause) {
                        noteExternalPauseCommand()
                        forwardingPlayer.pause()
                    } else {
                        noteExternalPlayCommand()
                        val playCb = onExternalPlayRequested
                        if (playCb != null) playCb.invoke() else forwardingPlayer.play()
                    }
                    return true
                }
            })
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        PlaybackModeCoordinator.onStopPlayer = null
        carAudioController?.release()
        carAudioController = null
        carAudioInstance = null
        exoPlayerInstance = null
        activeVideoAudioTag = null
        dataSourceFactoryInstance = null
        chunkedDataSourceFactoryInstance = null
        videoChunkedDataSourceFactoryInstance = null
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        okHttpClient?.let { client ->
            try {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            } catch (_: Exception) {}
        }
        okHttpClient = null
        super.onDestroy()
    }

    companion object {
        /** Local MediaItem tag, not transmitted over the network. Every attached video is unique. */
        private data class VideoAudioTag(val epoch: Long, val videoId: String, val language: VideoAudioLanguage)
        private var activeVideoAudioTag: VideoAudioTag? = null

        @OptIn(UnstableApi::class)
        private fun chooseExposedVideoAudio(player: ExoPlayer, tracks: Tracks) {
            val tag = player.currentMediaItem?.localConfiguration?.tag as? VideoAudioTag ?: return
            if (tag !== activeVideoAudioTag || player.currentMediaItem?.mediaId != tag.videoId ||
                !PlaybackModeCoordinator.isCurrent(tag.epoch, PlaybackMode.VIDEO)) return

            data class Candidate(val group: Tracks.Group, val index: Int, val rank: Int, val language: String?)
            val candidates = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.flatMap { group ->
                (0 until group.length).filter { group.isTrackSupported(it) }.map { index ->
                    val f = group.getTrackFormat(index)
                    val meta = VideoAudioTrack.fromLocalTrack(
                        f.language, f.label,
                        main = f.roleFlags and C.ROLE_FLAG_MAIN != 0,
                        dubbed = f.roleFlags and C.ROLE_FLAG_DUB != 0,
                        default = f.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0
                    )
                    val ancillary = f.roleFlags and (C.ROLE_FLAG_COMMENTARY or C.ROLE_FLAG_DESCRIBES_VIDEO) != 0
                    val rank = if (ancillary) 0 else meta.preferenceRank(tag.language)
                    Candidate(group, index, rank, meta.language)
                }
            }
            val best = candidates.maxByOrNull { it.rank } ?: return
            // Unknown metadata cannot identify an original; leave Media3's native fallback alone.
            if (best.rank < 2) return
            if (candidates.any { it.rank == best.rank && it.group.isTrackSelected(it.index) }) return
            val indices = if (best.group.isAdaptiveSupported) {
                candidates.filter { it.group === best.group && it.rank == best.rank && it.language == best.language }
                    .map { it.index }
            } else listOf(best.index)
            val override = TrackSelectionOverride(best.group.mediaTrackGroup, indices)
            val old = player.trackSelectionParameters
            if (old.overrides[best.group.mediaTrackGroup] == override) return
            player.trackSelectionParameters = old.buildUpon().setOverrideForType(override).build()
        }

        /** Russian, actionable description of a playback failure reported by the shared player. */
        fun describePlaybackError(
            error: Throwable?,
            httpCode: Int?,
            errorCodeName: String?,
            loggedIn: Boolean = false
        ): ru.charikov.ytmcar.ui.UserFacingError {
            val raw = buildString {
                if (httpCode != null) append("HTTP ").append(httpCode).append(' ')
                append(errorCodeName.orEmpty())
                var cur = error
                var depth = 0
                while (cur != null && depth < 8) {
                    append(' ').append(cur.javaClass.simpleName).append(' ').append(cur.message.orEmpty())
                    cur = cur.cause
                    depth++
                }
            }
            return ru.charikov.ytmcar.ui.UserFacingErrors.fromMessage(raw, ru.charikov.ytmcar.ui.ErrorContext.STREAM, loggedIn)
        }

        /** P1: set while the shared player was paused by a transient navigator focus loss. */
        @Volatile private var technicalFocusPause: Boolean = false
        /** P1.1: explicit Pause of the video (not music) — blocks video auto-resume after navigator. */
        @Volatile var videoExplicitlyPaused: Boolean = false
        /** #11-A: true while the Activity itself issues play() through its MediaController. */
        @Volatile var directPlayFromApp: Boolean = false
        /** #11-A: videoId of the track the Activity currently selected for music playback. */
        @Volatile var selectedMusicTrackIdProvider: (() -> String?)? = null

        fun markTechnicalFocusPause() { technicalFocusPause = true }
        fun clearTechnicalFocusPause() { technicalFocusPause = false }
        fun isTechnicalFocusPause(): Boolean = technicalFocusPause

        /** Video UI play/pause button uses the raw ExoPlayer; record the user's intent here. */
        fun noteVideoUserPause() { videoExplicitlyPaused = true }
        fun noteVideoUserPlay() { videoExplicitlyPaused = false }

        private val mainHandler = Handler(android.os.Looper.getMainLooper())
        @Volatile private var lastWheelPreviousTapMs: Long = 0L
        @Volatile private var lastWheelNextTapMs: Long = 0L

        private fun postToMain(block: () -> Unit) {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) block() else mainHandler.post(block)
        }

        /** Steering-wheel / headset Next from any path. Duplicate deliveries within 120 ms are ignored. */
        fun handleWheelNext(source: String) {
            val now = android.os.SystemClock.elapsedRealtime()
            synchronized(this) {
                if (WheelPreviousPolicy.isDuplicate(now, lastWheelNextTapMs)) return
                lastWheelNextTapMs = now
            }
            postToMain { onSkipNext?.invoke() }
        }

        /** Steering-wheel / headset Previous from any path, using [WheelPreviousPolicy]. */
        fun handleWheelPrevious(source: String) {
            val now = android.os.SystemClock.elapsedRealtime()
            val player = exoPlayerInstance
            val pos = try { player?.currentPosition ?: 0L } catch (_: Exception) { 0L }
            val action: WheelPreviousPolicy.Action
            synchronized(this) {
                action = WheelPreviousPolicy.decide(pos, now, lastWheelPreviousTapMs)
                if (action != WheelPreviousPolicy.Action.DUPLICATE) lastWheelPreviousTapMs = now
            }
            when (action) {
                WheelPreviousPolicy.Action.DUPLICATE -> Unit
                WheelPreviousPolicy.Action.SEEK_TO_START -> postToMain {
                    if (onWheelSeekToStart != null) onWheelSeekToStart?.invoke()
                    else try { player?.seekTo(0L) } catch (_: Exception) {}
                }
                WheelPreviousPolicy.Action.PREVIOUS_TRACK -> postToMain {
                    // Force the previous track: the Activity must not re-apply its own >4 s restart rule.
                    if (onWheelPreviousTrack != null) onWheelPreviousTrack?.invoke()
                    else onSkipPrev?.invoke()
                }
            }
        }

        @Volatile var onWheelPreviousTrack: (() -> Unit)? = null
        @Volatile var onWheelSeekToStart: (() -> Unit)? = null

        @Volatile var onSkipNext: (() -> Unit)? = null
        @Volatile var onSkipPrev: (() -> Unit)? = null
        /** #11: external Pause arrived through the MediaSession player (even if already paused). */
        @Volatile var onExternalPauseRequested: (() -> Unit)? = null
        /** #11-A: combined Play/Pause while a track is loading and the user already paused. */
        @Volatile var onExternalPlayRequested: (() -> Unit)? = null
        /** #11-A: true while music stream is loading or Play is waiting for VPN. */
        @Volatile var isMusicLoadingProvider: (() -> Boolean)? = null
        /** #11-A: activity-side manual pause flag. */
        @Volatile var isUserPausedProvider: (() -> Boolean)? = null
        /** #11: activity-side auto-play permission for a prepared music epoch. */
        @Volatile var onShouldAutoPlayMusic: ((Long) -> Boolean)? = null

        @Volatile private var externalPauseActive: Boolean = false
        @Volatile private var externalPauseEpoch: Long = Long.MIN_VALUE
        @Volatile var externalPauseGeneration: Long = 0L
            private set

        private fun noteExternalPauseCommand() {
            if (PlaybackModeCoordinator.activeMode == PlaybackMode.VIDEO) {
                // P1.1: explicit video pause (wheel / notification) blocks navigator auto-resume of video.
                videoExplicitlyPaused = true
                return
            }
            if (PlaybackModeCoordinator.activeMode != PlaybackMode.MUSIC) return
            externalPauseActive = true
            externalPauseEpoch = PlaybackModeCoordinator.currentEpoch
            externalPauseGeneration++
            // #11-B: explicit pause cancels navigator-focus auto-resume even if PWR did not change.
            carAudioInstance?.clearTransientPause()
            onExternalPauseRequested?.invoke()
        }

        private fun noteExternalPlayCommand() {
            if (PlaybackModeCoordinator.activeMode == PlaybackMode.VIDEO) {
                videoExplicitlyPaused = false
                return
            }
            if (PlaybackModeCoordinator.activeMode != PlaybackMode.MUSIC) return
            externalPauseActive = false
        }

        /** A new explicit music play supersedes an earlier external pause. */
        fun clearExternalPauseSuppression() {
            externalPauseActive = false
        }

        fun isExternalPauseActive(): Boolean = externalPauseActive

        fun shouldSuppressMusicAutoPlay(epoch: Long): Boolean {
            if (onShouldAutoPlayMusic?.invoke(epoch) == false) return true
            if (!externalPauseActive) return false
            return externalPauseEpoch == epoch || epoch == PlaybackModeCoordinator.currentEpoch
        }

        /** Prepare the resolved stream but keep it paused when the user already asked to pause. */
        fun shouldPreparePausedMusic(): Boolean = true
        @Volatile var activeUserAgent: String = YtmClient.VISIONOS_USER_AGENT
            private set

        @Volatile var exoPlayerInstance: ExoPlayer? = null
            private set

        @Volatile var dataSourceFactoryInstance: OkHttpDataSource.Factory? = null
            private set

        @Volatile var chunkedDataSourceFactoryInstance: ChunkedRangeHttpDataSource.Factory? = null
            private set

        const val VIDEO_CHUNK_SIZE_BYTES: Long = 2_097_152L

        @Volatile var videoChunkedDataSourceFactoryInstance: ChunkedRangeHttpDataSource.Factory? = null
            private set

        @Volatile var carAudioInstance: CarAudioController? = null
            private set

        fun applyAudioSettings(loudnessOn: Boolean, navMode: NavigatorAudioMode, eqOn: Boolean, bandsMb: List<Int>) {
            val player = exoPlayerInstance ?: return
            Handler(player.applicationLooper).post {
                carAudioInstance?.updateSettings(loudnessOn, navMode, eqOn, bandsMb)
            }
        }

        fun applyTrackLoudness(loudnessDb: Float?) {
            val player = exoPlayerInstance ?: return
            Handler(player.applicationLooper).post {
                carAudioInstance?.setTrackLoudness(loudnessDb)
            }
        }

        /** HTTP status carried by a player error, if any. */
        @OptIn(UnstableApi::class)
        fun httpResponseCode(error: Throwable?): Int? {
            var cur = error
            var depth = 0
            while (cur != null && depth < 8) {
                if (cur is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) return cur.responseCode
                if (cur is ChunkedHttpStatusException) return cur.responseCode
                cur = cur.cause
                depth++
            }
            // A MediaController may deliver a serialized copy whose cause lost its type.
            cur = error
            depth = 0
            while (cur != null && depth < 8) {
                StreamRecoveryPolicy.codeFromMessage(cur.message)?.let { return it }
                cur = cur.cause
                depth++
            }
            return null
        }

        /** Recovery budget for the currently selected music track. */
        val musicRecovery = StreamRecoveryPolicy()

        private fun resetTrackSelection(player: ExoPlayer) {
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .clearVideoSizeConstraints()
                .setPreferredVideoMimeTypes()
                .build()
        }

        fun setActiveUserAgent(ua: String) {
            if (ua.isNotBlank()) activeUserAgent = ua
        }

        private fun stopAndClearPlayer(player: ExoPlayer) {
            Handler(player.applicationLooper).post {
                try {
                    player.playWhenReady = false
                    player.stop()
                    player.clearMediaItems()
                    player.clearVideoSurface()
                    player.setPlaybackSpeed(1.0f)
                    carAudioInstance?.abandonFocus()
                } catch (_: Exception) {}
            }
        }

        /**
         * Plays a YouTube Music audio stream atomically if and only if [epoch] is still
         * the active MUSIC session in [PlaybackModeCoordinator].
         */
        @OptIn(UnstableApi::class)
        fun playMusicStream(
            epoch: Long,
            trackId: String,
            audioUrl: String,
            title: String,
            artist: String,
            album: String,
            artworkUrl: String,
            userAgent: String,
            startPositionMs: Long = 0L,
            loudnessDb: Float? = null,
            requiresChunkedRange: Boolean = false,
            isHls: Boolean = false
        ): Boolean {
            if (!PlaybackModeCoordinator.isCurrent(epoch, PlaybackMode.MUSIC)) return false
            val player = exoPlayerInstance ?: return false

            val meta = MediaMetadata.Builder()
                .setTitle(title)
                .setArtist(artist)
                .setAlbumTitle(album)
                .apply {
                    if (artworkUrl.isNotBlank()) {
                        try { setArtworkUri(Uri.parse(artworkUrl)) } catch (_: Exception) {}
                    }
                }
                .build()

            val item = MediaItem.Builder()
                .setMediaId(trackId)
                .setUri(audioUrl)
                .setMediaMetadata(meta)
                .build()

            Handler(player.applicationLooper).post {
                if (!PlaybackModeCoordinator.isCurrent(epoch, PlaybackMode.MUSIC)) return@post
                try {
                    setActiveUserAgent(userAgent)
                    player.clearVideoSurface()
                    player.setPlaybackSpeed(1.0f)
                    carAudioInstance?.setTrackLoudness(loudnessDb)
                    // #11-D: decide pause suppression before taking audio focus.
                    var suppressAutoPlay = shouldSuppressMusicAutoPlay(epoch)
                    if (!suppressAutoPlay) {
                        carAudioInstance?.requestFocusForPlayback()
                    } else {
                        carAudioInstance?.abandonFocus()
                    }
                    activeVideoAudioTag = null
                    // Shared player: never carry video language/role overrides into music.
                    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                        .setPreferredAudioLanguages()
                        .setPreferredAudioRoleFlags(0)
                        .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                        .build()
                    val chunked = chunkedDataSourceFactoryInstance
                    val plainDs = dataSourceFactoryInstance
                    if (ru.charikov.ytmcar.ytm.HlsSupport.isHls(audioUrl, isHls) && plainDs != null) {
                        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                            .build()
                        val source = HlsMediaSource.Factory(plainDs).setAllowChunklessPreparation(true).createMediaSource(item)
                        player.setMediaSource(source, startPositionMs.coerceAtLeast(0L))
                    } else if (requiresChunkedRange && chunked != null) {
                        resetTrackSelection(player)
                        if (ru.charikov.ytmcar.ytm.GuestStreams.isMuxedUrl(audioUrl)) {
                            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                                .build()
                        }
                        val source = ProgressiveMediaSource.Factory(chunked).createMediaSource(item)
                        player.setMediaSource(source, startPositionMs.coerceAtLeast(0L))
                    } else {
                        resetTrackSelection(player)
                        player.setMediaItem(item, startPositionMs.coerceAtLeast(0L))
                    }
                    player.prepare()
                    // #11: do not auto-play if the user paused from the wheel/headset while this track loaded.
                    // Re-check in case pause arrived while the source was being attached.
                    suppressAutoPlay = suppressAutoPlay || shouldSuppressMusicAutoPlay(epoch)
                    player.playWhenReady = !suppressAutoPlay
                    if (suppressAutoPlay) {
                        carAudioInstance?.abandonFocus()
                    }
                } catch (_: Exception) {}
            }
            return true
        }

        /**
         * Plays a YouTube TV video stream (muxed or adaptive video+audio via MergingMediaSource)
         * atomically if and only if [epoch] is still the active VIDEO session in [PlaybackModeCoordinator].
         */
        @OptIn(UnstableApi::class)
        fun playVideoStream(
            epoch: Long,
            videoId: String,
            videoUrl: String,
            audioUrl: String?,
            title: String,
            channelName: String,
            artworkUrl: String,
            userAgent: String,
            startPositionMs: Long = 0L,
            playbackSpeed: Float = 1.0f,
            loudnessDb: Float? = null,
            playWhenReady: Boolean = true,
            resetSurfaceView: android.view.SurfaceView? = null,
            isHls: Boolean = false,
            hlsMaxHeight: Int = 0,
            audioLanguage: VideoAudioLanguage = VideoAudioLanguage.DEFAULT
        ): Boolean {
            if (!PlaybackModeCoordinator.isCurrent(epoch, PlaybackMode.VIDEO)) return false
            val player = exoPlayerInstance ?: return false
            val videoDsFactory = videoChunkedDataSourceFactoryInstance ?: dataSourceFactoryInstance ?: return false

            val meta = MediaMetadata.Builder()
                .setTitle(title)
                .setArtist(channelName)
                .apply {
                    if (artworkUrl.isNotBlank()) {
                        try { setArtworkUri(Uri.parse(artworkUrl)) } catch (_: Exception) {}
                    }
                }
                .build()

            val audioTag = VideoAudioTag(epoch, videoId, audioLanguage)
            val videoItem = MediaItem.Builder()
                .setMediaId(videoId)
                .setTag(audioTag)
                .setUri(videoUrl)
                .setMediaMetadata(meta)
                .build()

            Handler(player.applicationLooper).post {
                if (!PlaybackModeCoordinator.isCurrent(epoch, PlaybackMode.VIDEO)) return@post
                try {
                    activeVideoAudioTag = audioTag
                    setActiveUserAgent(userAgent)
                    if (resetSurfaceView != null) {
                        // Android 9: release the old MediaCodec/surface before switching quality,
                        // otherwise the picture can freeze on the last decoded frame.
                        player.stop()
                        player.clearMediaItems()
                        player.clearVideoSurfaceView(resetSurfaceView)
                        player.setVideoSurfaceView(resetSurfaceView)
                    }
                    resetTrackSelection(player)
                    // For multiple in-container/HLS tracks, prefer the app setting, then MAIN/default.
                    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                        .setPreferredAudioLanguages(*listOfNotNull(audioLanguage.preferredTag).toTypedArray())
                        .setPreferredAudioRoleFlags(C.ROLE_FLAG_MAIN)
                        .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                        .build()
                    val hlsDs = dataSourceFactoryInstance
                    if (ru.charikov.ytmcar.ytm.HlsSupport.isHls(videoUrl, isHls) && hlsDs != null) {
                        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                            .setPreferredVideoMimeType(androidx.media3.common.MimeTypes.VIDEO_H264)
                            .apply { if (hlsMaxHeight > 0) setMaxVideoSize(Int.MAX_VALUE, hlsMaxHeight) }
                            .build()
                        val hlsSrc = HlsMediaSource.Factory(hlsDs).setAllowChunklessPreparation(true).createMediaSource(videoItem)
                        player.setMediaSource(hlsSrc, startPositionMs.coerceAtLeast(0L))
                    } else if (!audioUrl.isNullOrBlank()) {
                        val videoSrc = ProgressiveMediaSource.Factory(videoDsFactory).createMediaSource(videoItem)
                        val audioSrc = ProgressiveMediaSource.Factory(videoDsFactory).createMediaSource(MediaItem.fromUri(audioUrl))
                        val merged = MergingMediaSource(true, videoSrc, audioSrc)
                        player.setMediaSource(merged, startPositionMs.coerceAtLeast(0L))
                    } else {
                        val videoSrc = ProgressiveMediaSource.Factory(videoDsFactory).createMediaSource(videoItem)
                        player.setMediaSource(videoSrc, startPositionMs.coerceAtLeast(0L))
                    }
                    carAudioInstance?.setTrackLoudness(loudnessDb)
                    carAudioInstance?.requestFocusForPlayback()
                    player.setPlaybackSpeed(playbackSpeed.coerceIn(0.5f, 2.5f))
                    player.prepare()
                    player.playWhenReady = playWhenReady
                } catch (_: Exception) {}
            }
            return true
        }
    }
}
