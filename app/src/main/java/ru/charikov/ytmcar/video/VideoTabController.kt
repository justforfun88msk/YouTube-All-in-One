package ru.charikov.ytmcar.video

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.LruCache
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.app.Activity
import android.content.ContextWrapper
import android.media.AudioManager
import android.provider.Settings
import android.view.ViewConfiguration
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.HttpDataSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import ru.charikov.ytmcar.R
import ru.charikov.ytmcar.data.AppPrefs
import ru.charikov.ytmcar.media.PlaybackMode
import ru.charikov.ytmcar.media.PlaybackModeCoordinator
import ru.charikov.ytmcar.media.PlaybackService
import ru.charikov.ytmcar.player.PlayerUiRules
import ru.charikov.ytmcar.player.SeekBarStateController
import ru.charikov.ytmcar.skin.CarSkin
import ru.charikov.ytmcar.ytm.CoverUrlUpgrader
import ru.charikov.ytmcar.ytm.YtmClient

class VideoTabController(
    private val context: Context,
    private val scope: LifecycleCoroutineScope,
    private val prefs: AppPrefs,
    private val ytm: YtmClient,
    private val videoClient: YtVideoClient,
    private val progressStore: VideoProgressStore,
    private val skinProvider: () -> CarSkin,
    private val isLandscapeProvider: () -> Boolean,
    private val onToast: (String) -> Unit,
    private val onFullscreenChanged: (Boolean) -> Unit,
    private val onRequestRebuild: () -> Unit,
    private val ensureVpnReady: suspend () -> Boolean = { true },
    private val onLoginRequested: () -> Unit = {},
    private val onUserError: ((ru.charikov.ytmcar.ui.UserFacingError) -> Unit)? = null,
    private val onDismissUserError: () -> Unit = {}
) {
    private var feedUserError: ru.charikov.ytmcar.ui.UserFacingError? = null
    private var feedGuestGate: Boolean = false
    private var feedLoadedWithOAuth: Boolean? = null

    private fun hasOAuth(): Boolean = prefs.ytmOAuthToken.isNotBlank()

    private fun userError(err: Throwable?, ctx: ru.charikov.ytmcar.ui.ErrorContext): ru.charikov.ytmcar.ui.UserFacingError =
        ru.charikov.ytmcar.ui.UserFacingErrors.from(err, ctx, hasOAuth())

    private fun showUserError(e: ru.charikov.ytmcar.ui.UserFacingError) {
        val cb = onUserError
        if (cb != null) cb(e) else onToast(e.fullText)
    }

    private fun setFeedError(err: Throwable?) {
        val e = userError(err, ru.charikov.ytmcar.ui.ErrorContext.VIDEO)
        feedUserError = e
        feedGuestGate = false
        feedError = e.message
    }

    /** Account changed: drop the feed that belonged to the previous guest/account state. */
    fun onAuthChanged() {
        // Results from the previous identity cannot update the new session.
        if (activeVideo != null) {
            closeVideoPlayerView(reloadFeed = false)
        }
        loadFeedJob?.cancel()
        homeRefreshJob?.cancel()
        feedSwipeRefresh?.isRefreshing = false
        isLoadingFeed = false
        feedVideos = emptyList()
        feedChannels = emptyList()
        feedPlaylists = emptyList()
        feedContinuation = null
        feedError = null
        feedUserError = null
        feedGuestGate = false
        activeChannel = null
        activePlaylist = null
        homeSeenVideoIds = HashSet()
        feedLoadedWithOAuth = null
        onRequestRebuild()
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val thumbCache = object : LruCache<String, Bitmap>(36) {}
    private val thumbDownloadSemaphore = Semaphore(VideoThumbPolicy.MAX_PARALLEL_THUMBS)
    private val relatedThumbJobs = mutableListOf<Job>()
    private var relatedThumbGeneration: Int = 0
    private var relatedThumbNotBeforeElapsedMs: Long = 0L
    private var relatedLoadJob: Job? = null

    // Section state
    private var activeSection: String = "home" // home, subs, history, playlists, search
    private var searchQuery: String = ""
    private var feedVideos: List<VideoItem> = emptyList()
    private var feedChannels: List<ChannelItem> = emptyList()
    private var feedPlaylists: List<VideoPlaylistItem> = emptyList()
    private var feedContinuation: String? = null
    private var isLoadingFeed: Boolean = false
    private var feedError: String? = null

    // Drill-down states (channel videos or playlist videos)
    private var activeChannel: ChannelItem? = null
    private var activePlaylist: VideoPlaylistItem? = null

    // Active Video Player state
    var activeVideo: VideoItem? = null
        private set
    var isFullscreen: Boolean = false
        private set
    private var activeAudioLanguage = VideoAudioLanguage.DEFAULT
    private var activeStreamBundle: VideoStreamBundle? = null
    private var activeStream: ResolvedVideoStream? = null
    private var isLoadingVideoStream: Boolean = false
    private var relatedVideos: List<VideoItem> = emptyList()
    private var overlayVisible: Boolean = true
    private var lastProgressSaveMs: Long = 0L

    private val videoSeekController = SeekBarStateController()
    private var loadFeedJob: Job? = null
    private var loadVideoJob: Job? = null

    // Live player view refs for in-place 250ms updates
    private var surfaceView: SurfaceView? = null
    private var feedRecycler: RecyclerView? = null
    private var feedSwipeRefresh: SwipeRefreshLayout? = null
    private var homeRefreshJob: Job? = null
    private var homeSeenVideoIds: MutableSet<String> = HashSet()
    private var gestureHud: LinearLayout? = null
    private var gestureHudIcon: ImageView? = null
    private var gestureHudText: TextView? = null
    private var gestureHudBar: ProgressBar? = null
    private var feedAdapter: VideoGridAdapter? = null
    private var loadMoreButton: TextView? = null
    private var loadMoreWrap: View? = null
    private var aspectRatioFrame: AspectRatioFrameLayout? = null
    private var videoSizeListener: Player.Listener? = null
    private var currentAspectRatio: Float = VideoFrameSizer.DEFAULT_ASPECT
    private val failedVideoClients: MutableSet<String> = HashSet()
    private val videoRecovery = ru.charikov.ytmcar.media.StreamRecoveryPolicy()
    private val triedVideoStreamKeys: MutableSet<String> = HashSet()
    private var activeVideoEpoch: Long = -1L
    private var overlayView: View? = null
    private var seekFeedbackView: TextView? = null
    private var playerSeekBar: SeekBar? = null
    private var playerElapsedTv: TextView? = null
    private var playerDurationTv: TextView? = null
    private var playerSpeedTv: TextView? = null
    private var playerPlayIcon: ImageView? = null
    private var lastPlayIconRes: Int = 0
    private var playerQualityPill: TextView? = null
    private var playerRatePill: TextView? = null
    private var playerLoadingSpinner: ProgressBar? = null
    private var videoPosterPreview: ImageView? = null
    private var renderedFirstFrame: Boolean = false
    private var fullscreenToggleRebuildPending: Boolean = false
    private var suspendedPositionMs: Long = 0L
    private var lastKnownVideoPositionMs: Long = 0L
    private var lastKnownVideoId: String? = null
    private var videoSessionOwnsPlayer: Boolean = false
    private var prevVideoBtn: FrameLayout? = null
    private var nextVideoBtn: FrameLayout? = null
    val listNavigator = VideoListNavigator()

    // YouTube TV-style horizontal storyboard filmstrip + chapters («Разделы»)
    private val storyboardLoader = VideoStoryboardLoader { videoClient.httpClient() }
    private var activeStoryboardSpec: VideoStoryboardSpec? = null
    private var activeChapters: List<VideoChapter> = emptyList()
    private var chaptersStripVisible: Boolean = false
    private var scrubFilmstripContainer: LinearLayout? = null
    private var scrubTimeBadge: TextView? = null
    private var scrubChapterTitle: TextView? = null
    private var scrubFrameViews: List<ImageView> = emptyList()
    private var scrubLoadJob: Job? = null
    private var chaptersLoadJob: Job? = null
    private var chaptersBtnPill: TextView? = null
    private var chaptersStripScroll: HorizontalScrollView? = null
    private var chaptersStripRow: LinearLayout? = null
    private var chapterCardContainers: List<Pair<VideoChapter, LinearLayout>> = emptyList()
    private var lastHighlightedChapterStartMs: Long = -1L
    private var centerTransportRow: LinearLayout? = null
    private var isScrubbing: Boolean = false

    private val hideOverlayRunnable = Runnable {
        if (activeVideo != null && isPlayingNow()) {
            setOverlayVisible(false)
        }
    }

    private val hideSeekFeedbackRunnable = Runnable {
        seekFeedbackView?.visibility = View.GONE
    }


    private fun pullRefreshEnabled(): Boolean = VideoPullRefreshPolicy.isEnabled(
        VideoSubTab.fromSectionId(activeSection),
        isInlinePlayerOpen = activeVideo != null,
        isChannelView = activeChannel != null || activePlaylist != null
    )

    /** Pull-to-refresh on «Главная»: fresh FEwhat_to_watch, continuation and seen ids reset. */
    private fun refreshHomeFeed() {
        if (!pullRefreshEnabled()) {
            feedSwipeRefresh?.isRefreshing = false
            return
        }
        val reset = VideoPullRefreshPolicy.resetForRefresh()
        feedContinuation = reset.continuation
        homeSeenVideoIds = reset.seenVideoIds.toMutableSet()
        loadFeedJob?.cancel()
        homeRefreshJob?.cancel()
        homeRefreshJob = scope.launch {
            val res = videoClient.getHomeFeed(null)
            val swipe = feedSwipeRefresh
            res.onSuccess { page ->
                val fresh = page.videos.filter { it.videoId.isNotBlank() && homeSeenVideoIds.add(it.videoId) }
                if (fresh.isEmpty()) {
                    swipe?.isRefreshing = false
                    showUserError(ru.charikov.ytmcar.ui.UserFacingErrors.fromMessage("empty", ru.charikov.ytmcar.ui.ErrorContext.VIDEO, hasOAuth()))
                    return@onSuccess
                }
                feedVideos = fresh
                feedError = null
                feedContinuation = page.continuation
                isLoadingFeed = false
                swipe?.isRefreshing = false
                onRequestRebuild()
                feedRecycler?.scrollToPosition(0)
                feedRecycler?.post { feedRecycler?.smoothScrollToPosition(0) }
            }.onFailure { err ->
                // Keep the existing list on network failure.
                swipe?.isRefreshing = false
                showUserError(userError(err, ru.charikov.ytmcar.ui.ErrorContext.VIDEO))
            }
        }
    }


    private fun hideKeyboard(target: View? = null) {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        val focused = target ?: hostActivity()?.currentFocus
        if (focused != null) {
            focused.clearFocus()
            imm.hideSoftInputFromWindow(focused.windowToken, 0)
        } else {
            hostActivity()?.window?.decorView?.windowToken?.let { imm.hideSoftInputFromWindow(it, 0) }
        }
    }

    private fun hostActivity(): Activity? {
        var c: Context? = context
        while (c is ContextWrapper) {
            if (c is Activity) return c
            c = c.baseContext
        }
        return null
    }

    private val hideGestureHudRunnable = Runnable {
        gestureHud?.animate()?.alpha(0f)?.setDuration(220L)?.withEndAction {
            gestureHud?.visibility = View.GONE
        }?.start()
    }

    private fun showGestureHud(side: VerticalGestureSide, percent: Int, skin: CarSkin) {
        val hud = gestureHud ?: return
        uiHandler.removeCallbacks(hideGestureHudRunnable)
        hud.animate().cancel()
        hud.alpha = 1f
        hud.visibility = View.VISIBLE
        gestureHudText?.text = if (side == VerticalGestureSide.BRIGHTNESS) "Яркость $percent%" else "Громкость $percent%"
        gestureHudIcon?.setImageResource(if (side == VerticalGestureSide.BRIGHTNESS) R.drawable.ic_hud_brightness else R.drawable.ic_hud_volume)
        gestureHudBar?.progress = percent
        gestureHudBar?.progressTintList = ColorStateList.valueOf(skin.accent)
    }

    private fun attachFullscreenGestures(videoBox: FrameLayout, detector: GestureDetector, skin: CarSkin) {
        val calc = FullscreenVerticalGestureCalculator(
            density = context.resources.displayMetrics.density,
            touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
        )
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        var suppressTaps = false

        val hudBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(skin.accent)
            progressBackgroundTintList = ColorStateList.valueOf(Color.argb(90, 255, 255, 255))
            layoutParams = LinearLayout.LayoutParams(dp(150), dp(4)).apply { topMargin = dp(6) }
        }
        val hudIcon = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
            setColorFilter(Color.WHITE)
        }
        val hudText = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(14f))
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(8), 0, 0, 0)
        }
        val hudRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(hudIcon)
            addView(hudText)
        }
        val hud = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(12), dp(18), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.argb(210, 20, 20, 24))
            }
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
            addView(hudRow)
            addView(hudBar)
        }
        videoBox.addView(hud)
        gestureHud = hud
        gestureHudIcon = hudIcon
        gestureHudText = hudText
        gestureHudBar = hudBar

        fun currentBrightness(): Float {
            val w = hostActivity()?.window?.attributes?.screenBrightness ?: -1f
            if (w >= 0f) return w
            val sys = try {
                Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
            } catch (_: Exception) { 128 }
            return (sys / 255f).coerceIn(0.05f, 1f)
        }

        videoBox.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    suppressTaps = false
                    calc.onDown(event.x, event.y, v.width.toFloat(), v.height.toFloat(), isFullscreen)
                }
                MotionEvent.ACTION_MOVE -> {
                    val wasActive = calc.active
                    val nowActive = calc.onMove(
                        event.x, event.y,
                        currentBrightness(),
                        audio.getStreamVolume(AudioManager.STREAM_MUSIC),
                        audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    )
                    if (nowActive) {
                        if (!wasActive) {
                            suppressTaps = true
                            // Cancel pending tap / double-tap detection for this gesture.
                            val cancel = MotionEvent.obtain(event)
                            cancel.action = MotionEvent.ACTION_CANCEL
                            detector.onTouchEvent(cancel)
                            cancel.recycle()
                        }
                        if (calc.side == VerticalGestureSide.BRIGHTNESS) {
                            val b = calc.brightnessFor(event.y)
                            hostActivity()?.window?.let { win ->
                                val lp = win.attributes
                                lp.screenBrightness = b
                                win.attributes = lp
                            }
                            showGestureHud(calc.side, FullscreenVerticalGestureCalculator.brightnessPercent(b), skin)
                        } else if (calc.side == VerticalGestureSide.VOLUME) {
                            val vol = calc.volumeFor(event.y)
                            try { audio.setStreamVolume(AudioManager.STREAM_MUSIC, vol, 0) } catch (_: Exception) {}
                            showGestureHud(calc.side, calc.volumePercent(), skin)
                        }
                        return@setOnTouchListener true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (calc.active || suppressTaps) {
                        calc.onUp()
                        uiHandler.removeCallbacks(hideGestureHudRunnable)
                        uiHandler.postDelayed(hideGestureHudRunnable, FullscreenVerticalGestureCalculator.HUD_HIDE_DELAY_MS)
                        return@setOnTouchListener true
                    }
                    calc.onUp()
                }
            }
            detector.onTouchEvent(event)
            true
        }
    }

    fun ensureInitialLoad() {
        val loadedWith = feedLoadedWithOAuth
        if (loadedWith != null && loadedWith != hasOAuth()) onAuthChanged()
        if (feedVideos.isEmpty() && feedPlaylists.isEmpty() && !isLoadingFeed && activeVideo == null) {
            loadSection(activeSection)
        }
    }

    fun handleBackPressed(): Boolean {
        if (isFullscreen) {
            setFullscreen(false)
            return true
        }
        if (activeVideo != null) {
            closeVideoPlayerView()
            return true
        }
        if (activeChannel != null) {
            activeChannel = null
            loadSection("subs")
            return true
        }
        if (activePlaylist != null) {
            activePlaylist = null
            loadSection("playlists")
            return true
        }
        return false
    }

    /**
     * User switched from the Video tab to «Музыка» while Video still owns the shared player.
     * Save the position, release the video decoder/surface, and leave VIDEO mode so the
     * Music seekbar cannot inherit the video duration. Returning to Video shows the poster.
     */
    fun unloadVideoForMusicTab() {
        if (PlaybackModeCoordinator.activeMode != PlaybackMode.VIDEO) return
        loadVideoJob?.cancel()
        cancelRelatedThumbnailWork()
        saveCurrentProgressNow(force = true)
        val vid = activeVideo
        if (vid != null) {
            val stored = progressStore.get(vid.videoId)?.positionMs ?: 0L
            suspendedPositionMs = when {
                stored > 0L -> stored
                lastKnownVideoPositionMs > 0L -> lastKnownVideoPositionMs
                else -> suspendedPositionMs
            }
        }
        val player = PlaybackService.exoPlayerInstance
        val sv = surfaceView
        if (player != null) {
            try {
                player.playWhenReady = false
                player.stop()
                player.clearMediaItems()
                if (sv != null) player.clearVideoSurfaceView(sv) else player.clearVideoSurface()
                player.setPlaybackSpeed(1.0f)
            } catch (_: Exception) {}
        }
        videoSessionOwnsPlayer = false
        PlaybackModeCoordinator.stopAll()
        isScrubbing = false
        chaptersStripVisible = false
        overlayVisible = true
        overlayView?.visibility = View.VISIBLE
        isLoadingVideoStream = false
        renderedFirstFrame = false
        showPosterPreview()
        applySuspendedSeekUi()
    }

    fun cancelForModeSwitch() {
        val wasOwning = videoSessionOwnsPlayer || loadVideoJob?.isActive == true
        loadVideoJob?.cancel()
        cancelRelatedThumbnailWork()
        if (!wasOwning) return
        // Mode is already MUSIC here; saveCurrentProgressNow verifies mediaId/lastKnownVideoId
        // so a music track's position can never overwrite the saved video position.
        saveCurrentProgressNow(force = true)
        videoSessionOwnsPlayer = false
        val vid = activeVideo
        if (vid != null) {
            val stored = progressStore.get(vid.videoId)?.positionMs ?: 0L
            val knownForVid = if (lastKnownVideoId == vid.videoId) lastKnownVideoPositionMs else 0L
            suspendedPositionMs = when {
                stored > 0L -> stored
                knownForVid > 0L -> knownForVid
                else -> suspendedPositionMs
            }
        }
        overlayVisible = true
        overlayView?.visibility = View.VISIBLE
        detachSurfaceForBackground()
        isLoadingVideoStream = false
        renderedFirstFrame = false
        showPosterPreview()
    }

    fun onVideoTabShown() {
        if (activeVideo == null) return
        if (PlaybackModeCoordinator.activeMode == PlaybackMode.VIDEO) {
            // Surface may have been destroyed while the tab or app was away.
            // Show the poster until this surface renders a frame again.
            renderedFirstFrame = false
            reattachSurface()
            showPosterPreview()
        } else {
            renderedFirstFrame = false
            showPosterPreview()
            overlayVisible = true
            overlayView?.visibility = View.VISIBLE
            applySuspendedSeekUi()
        }
        updatePrevNextButtons()
    }

    fun recoverAfterNetworkRestore(): Boolean {
        val vid = activeVideo ?: return false
        if (PlaybackModeCoordinator.activeMode != PlaybackMode.VIDEO) return false
        val player = PlaybackService.exoPlayerInstance
        val stalled = player == null || player.playerError != null ||
            player.playbackState == Player.STATE_IDLE ||
            (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING)
        if (!stalled) return false
        saveCurrentProgressNow(force = true)
        renderedFirstFrame = false
        showPosterPreview()
        openVideo(vid, keepList = true)
        return true
    }

    fun detachSurfaceForBackground() {
        val sv = surfaceView ?: return
        val p = PlaybackService.exoPlayerInstance ?: return
        try {
            p.clearVideoSurfaceView(sv)
        } catch (_: Exception) {}
    }

    fun reattachSurface() {
        val sv = surfaceView ?: return
        if (activeVideo == null || PlaybackModeCoordinator.activeMode != PlaybackMode.VIDEO) return
        val p = PlaybackService.exoPlayerInstance ?: return
        try {
            p.setVideoSurfaceView(sv)
        } catch (_: Exception) {}
    }


    private fun cancelRelatedThumbnailWork() {
        relatedThumbGeneration++
        relatedThumbJobs.forEach { it.cancel() }
        relatedThumbJobs.clear()
        relatedLoadJob?.cancel()
        relatedLoadJob = null
    }

    fun onDestroy() {
        videoSizeListener?.let { l ->
            try { PlaybackService.exoPlayerInstance?.removeListener(l) } catch (_: Exception) {}
        }
        videoSizeListener = null
        uiHandler.removeCallbacksAndMessages(null)
        loadFeedJob?.cancel()
        loadVideoJob?.cancel()
        cancelRelatedThumbnailWork()
        detachSurfaceForBackground()
    }

    fun onTick(nowElapsedMs: Long, speedText: String, speedActive: Boolean) {
        val vid = activeVideo ?: return
        val player = PlaybackService.exoPlayerInstance ?: return
        if (PlaybackModeCoordinator.activeMode != PlaybackMode.VIDEO) {
            showPosterPreview()
            applySuspendedSeekUi()
            playerPlayIcon?.let {
                if (lastPlayIconRes != R.drawable.ic_ios_play) {
                    lastPlayIconRes = R.drawable.ic_ios_play
                    it.setImageResource(R.drawable.ic_ios_play)
                }
            }
            return
        }

        val rawDur = player.duration
        val durMs = when {
            rawDur > 0L -> rawDur
            vid.durationSec > 0 -> vid.durationSec * 1000L
            else -> 1L
        }
        playerSeekBar?.let { sb ->
            if (sb.max != durMs.toInt()) sb.max = durMs.toInt()
        }
        val durTxt = if (durMs > 1L) formatMs(durMs) else "0:00"
        playerDurationTv?.let { if (it.text != durTxt) it.text = durTxt }

        val isReady = player.playbackState == Player.STATE_READY
        val disp = videoSeekController.resolveDisplayedPosition(
            reportedPosMs = player.currentPosition,
            isReady = isReady,
            nowMs = nowElapsedMs
        )
        if (disp != null) {
            val clamped = disp.coerceIn(0L, durMs)
            val playerMatches = PlaybackService.exoPlayerInstance?.currentMediaItem?.mediaId == activeVideo?.videoId
            if (playerMatches) {
                lastKnownVideoPositionMs = clamped
                lastKnownVideoId = activeVideo?.videoId
            }
            playerSeekBar?.let { if (it.progress != clamped.toInt()) it.progress = clamped.toInt() }
            val posTxt = formatMs(clamped)
            playerElapsedTv?.let { if (it.text != posTxt) it.text = posTxt }
            if (chaptersStripVisible && activeChapters.isNotEmpty()) {
                val activeCh = VideoChaptersParser.chapterAt(activeChapters, clamped)
                val activeStart = activeCh?.startMs ?: -1L
                if (activeStart != lastHighlightedChapterStartMs) {
                    updateChapterCardsHighlight(activeStart)
                }
            }

            // Persist resume position every 5 seconds while playing
            // #18: periodic save only when the shared player really holds THIS video.
            val playerMatchesForSave = playerMatches && activeVideo?.videoId == vid.videoId
            if (isReady && playerMatchesForSave && nowElapsedMs - lastProgressSaveMs >= 5_000L) {
                lastProgressSaveMs = nowElapsedMs
                progressStore.save(vid.videoId, clamped, durMs)
            }
        }

        val showPause = PlayerUiRules.shouldShowPauseIcon(
            isLoadingStream = isLoadingVideoStream,
            playWhenReady = player.playWhenReady,
            playbackState = player.playbackState
        )
        val iconRes = if (showPause) R.drawable.ic_ios_pause else R.drawable.ic_ios_play
        if (lastPlayIconRes != iconRes) {
            lastPlayIconRes = iconRes
            playerPlayIcon?.setImageResource(iconRes)
        }

        val buffering = isLoadingVideoStream || player.playbackState == Player.STATE_BUFFERING
        playerLoadingSpinner?.visibility = if (buffering) View.VISIBLE else View.GONE

        playerSpeedTv?.let { tv ->
            if (tv.text != speedText) tv.text = speedText
            val targetAlpha = if (speedActive) 0.92f else 0.55f
            if (tv.alpha != targetAlpha) tv.alpha = targetAlpha
        }
    }

    fun buildView(): View {
        val vid = activeVideo
        if (vid != null) {
            return buildVideoPlayerView(vid)
        }
        return buildBrowseView()
    }

    // ==================== BROWSE VIEW (TV SIDEBAR / PILL BAR + GRID) ====================
    private fun buildBrowseView(): View {
        val skin = skinProvider()
        val landscape = isLandscapeProvider()

        if (landscape) {
            val outer = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            }
            val sidebar = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(dp(136), ViewGroup.LayoutParams.MATCH_PARENT)
                setBackgroundColor(skin.surface)
                setPadding(dp(8), dp(10), dp(8), dp(10))
            }
            sidebar.addView(TextView(context).apply {
                text = "YouTube TV"
                setTextColor(skin.accent)
                setTypeface(null, Typeface.BOLD)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(14f))
                setPadding(dp(8), dp(2), dp(8), dp(10))
            })
            for ((id, label) in SECTIONS) {
                val active = activeSection == id && activeChannel == null && activePlaylist == null
                sidebar.addView(sidebarItem(label, active) {
                    activeChannel = null
                    activePlaylist = null
                    loadSection(id)
                })
                sidebar.addView(spaceV(5))
            }
            outer.addView(sidebar)

            val contentCol = buildFeedContentColumn(skin)
            contentCol.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            outer.addView(contentCol)
            return outer
        } else {
            val outer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            }
            val pillScroll = HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                setBackgroundColor(skin.surface)
                setPadding(dp(10), dp(8), dp(10), dp(8))
            }
            val pillRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for ((id, label) in SECTIONS) {
                val active = activeSection == id && activeChannel == null && activePlaylist == null
                pillRow.addView(pillBtn(label, active) {
                    activeChannel = null
                    activePlaylist = null
                    loadSection(id)
                })
                pillRow.addView(spaceH(6))
            }
            pillScroll.addView(pillRow)
            outer.addView(pillScroll)

            val contentCol = buildFeedContentColumn(skin)
            contentCol.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            outer.addView(contentCol)
            return outer
        }
    }

    private fun buildFeedContentColumn(skin: CarSkin): LinearLayout {
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(6))
        }

        // Back header when inside a channel or playlist
        val ch = activeChannel
        val pl = activePlaylist
        if (ch != null || pl != null) {
            val hdr = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(8))
            }
            hdr.addView(pillBtn(if (ch != null) "← Подписки" else "← Плейлисты", false) {
                if (ch != null) {
                    activeChannel = null
                    loadSection("subs")
                } else {
                    activePlaylist = null
                    loadSection("playlists")
                }
            })
            hdr.addView(spaceH(10))
            hdr.addView(TextView(context).apply {
                text = ch?.title ?: pl?.title.orEmpty()
                setTextColor(skin.text)
                setTypeface(null, Typeface.BOLD)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(15f))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            col.addView(hdr)
        }

        // Search bar when in Search section
        if (activeSection == "search" && ch == null && pl == null) {
            val searchRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(8))
            }
            val et = EditText(context).apply {
                hint = "Поиск видео на YouTube..."
                setText(searchQuery)
                setTextColor(skin.text)
                setHintTextColor(skin.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(14f))
                setSingleLine(true)
                imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
                background = cardBg(skin.surface2, skin.border, skin.radiusDp)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val doSearch = {
                hideKeyboard(et)
                val q = et.text.toString().trim()
                if (q.isNotEmpty()) {
                    searchQuery = q
                    performVideoSearch(q)
                }
            }
            et.setOnEditorActionListener { _, actionId, event ->
                val isEnter = event != null && event.keyCode == android.view.KeyEvent.KEYCODE_ENTER && event.action == android.view.KeyEvent.ACTION_DOWN
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE || isEnter) {
                    doSearch()
                    true
                } else false
            }
            val etWrap = FrameLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
            }
            et.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            et.setPadding(dp(12), dp(8), dp(44), dp(8))
            val clearBtn = ImageView(context).apply {
                setImageResource(R.drawable.ic_search_clear)
                imageTintList = ColorStateList.valueOf(skin.textMuted)
                contentDescription = "Очистить"
                setPadding(dp(10), dp(10), dp(10), dp(10))
                layoutParams = FrameLayout.LayoutParams(dp(44), dp(44), Gravity.END or Gravity.CENTER_VERTICAL)
                visibility = if (et.text.isNullOrEmpty()) View.GONE else View.VISIBLE
                setOnClickListener {
                    et.setText("")
                    et.requestFocus()
                    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.showSoftInput(et, InputMethodManager.SHOW_IMPLICIT)
                }
            }
            et.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    clearBtn.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                }
            })
            et.setOnClickListener {
                et.requestFocus()
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(et, InputMethodManager.SHOW_IMPLICIT)
            }
            etWrap.addView(et)
            etWrap.addView(clearBtn)
            searchRow.addView(etWrap)
            searchRow.addView(spaceH(8))
            searchRow.addView(pillBtn("Найти", true) { doSearch() })
            col.addView(searchRow)
        }

        // Subscriptions channel avatar strip
        if (activeSection == "subs" && ch == null && feedChannels.isNotEmpty()) {
            val chScroll = HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                setPadding(0, 0, 0, dp(8))
            }
            val chRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for (item in feedChannels.take(40)) {
                val chip = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(dp(6), dp(4), dp(6), dp(4))
                    background = cardBg(skin.surface2, skin.border, skin.radiusDp)
                    layoutParams = LinearLayout.LayoutParams(dp(78), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = dp(6)
                    }
                    setOnClickListener { openChannel(item) }
                }
                val avatar = ImageView(context).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = cardBg(skin.surface, skin.border, 21)
                    outlineProvider = ViewOutlineProvider.BACKGROUND
                    clipToOutline = true
                }
                loadThumbInto(avatar, item.avatarUrl, null, preferCompactThumb = true)
                val lbl = TextView(context).apply {
                    text = item.title
                    setTextColor(skin.text)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(10f))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER
                    setPadding(0, dp(4), 0, 0)
                }
                chip.addView(avatar)
                chip.addView(lbl)
                chRow.addView(chip)
            }
            chScroll.addView(chRow)
            col.addView(chScroll)
        }

        // Loading / Error banner
        if (isLoadingFeed && feedVideos.isEmpty() && feedPlaylists.isEmpty()) {
            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            }
            box.addView(ProgressBar(context))
            box.addView(TextView(context).apply {
                text = "Загружаю YouTube TV..."
                setTextColor(skin.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(13f))
                setPadding(0, dp(10), 0, 0)
            })
            col.addView(box)
            return col
        }

        val err = feedError
        if (err != null && feedVideos.isEmpty() && feedPlaylists.isEmpty()) {
            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            }
            val ue = feedUserError ?: ru.charikov.ytmcar.ui.UserFacingErrors.fromMessage(err, ru.charikov.ytmcar.ui.ErrorContext.VIDEO, hasOAuth())
            box.addView(TextView(context).apply {
                text = ue.message
                setTextColor(skin.text)
                setTypeface(null, Typeface.BOLD)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(16f))
                gravity = Gravity.CENTER
                setPadding(dp(24), 0, dp(24), dp(6))
            })
            box.addView(TextView(context).apply {
                text = ue.hint
                setTextColor(skin.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(13f))
                gravity = Gravity.CENTER
                setPadding(dp(24), 0, dp(24), dp(14))
            })
            val actions = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            if (ue.requiresLogin) {
                actions.addView(pillBtn(ru.charikov.ytmcar.ui.UserFacingErrors.LOGIN_CTA, true) { onLoginRequested() }.apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(14f))
                    setPadding(dp(18), dp(10), dp(18), dp(10))
                })
                if (!feedGuestGate) actions.addView(spaceH(10))
            }
            if (!feedGuestGate) {
                actions.addView(pillBtn("Повторить", !ue.requiresLogin) { loadSection(activeSection) })
            }
            box.addView(actions)
            col.addView(box)
            return col
        }

        // Playlists grid view
        if (activeSection == "playlists" && pl == null) {
            val rv = RecyclerView(context).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                layoutManager = GridLayoutManager(context, computeGridColumns())
                adapter = PlaylistGridAdapter(feedPlaylists, skin) { chosen -> openPlaylist(chosen) }
            }
            col.addView(rv)
            return col
        }

        // Video feed grid (RecyclerView + GridLayoutManager)
        val adapter = VideoGridAdapter(feedVideos.toMutableList(), skin) { chosen -> openVideo(chosen) }
        val rv = RecyclerView(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            layoutManager = GridLayoutManager(context, computeGridColumns())
            this.adapter = adapter
        }
        feedRecycler = rv
        feedAdapter = adapter
        val swipe = SwipeRefreshLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            setColorSchemeColors(skin.accent)
            setProgressBackgroundColorSchemeColor(skin.surface2)
            isEnabled = pullRefreshEnabled()
            setOnRefreshListener { refreshHomeFeed() }
            addView(rv, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        rv.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        feedSwipeRefresh = swipe
        col.addView(swipe)

        // Pagination footer — updated in place so loading more never rebuilds the grid.
        val moreWrap = FrameLayout(context).apply {
            setPadding(0, dp(6), 0, dp(2))
            visibility = if (!feedContinuation.isNullOrBlank()) View.VISIBLE else View.GONE
        }
        val moreBtn = pillBtn(if (isLoadingFeed) "Загрузка..." else "Загрузить ещё", false) {
            if (!isLoadingFeed) loadMoreFeed()
        }.apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        moreWrap.addView(moreBtn)
        loadMoreWrap = moreWrap
        loadMoreButton = moreBtn
        col.addView(moreWrap)

        return col
    }

    // ==================== NATIVE VIDEO PLAYER VIEW (INLINE + FULLSCREEN, NO PIP) ====================
    private fun buildVideoPlayerView(video: VideoItem): View {
        val skin = skinProvider()

        val landscapeInline = !isFullscreen && isLandscapeProvider()
        val videoBox = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = when {
                isFullscreen || landscapeInline ->
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                else -> {
                    val dm = context.resources.displayMetrics
                    val h = VideoFrameSizer.portraitInlineHeightPx(dm.widthPixels, dm.heightPixels)
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h)
                }
            }
        }

        // Media3 AspectRatioFrameLayout keeps the decoded picture letterboxed (FIT) and centered.
        val aspectFrame = AspectRatioFrameLayout(context).apply {
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setAspectRatio(currentAspectRatio)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        }
        aspectRatioFrame = aspectFrame

        val sv = SurfaceView(context).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER)
        }
        sv.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                if (PlaybackModeCoordinator.activeMode == PlaybackMode.VIDEO) {
                    try { PlaybackService.exoPlayerInstance?.setVideoSurfaceView(sv) } catch (_: Exception) {}
                }
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                try { PlaybackService.exoPlayerInstance?.clearVideoSurfaceView(sv) } catch (_: Exception) {}
            }
        })
        surfaceView = sv
        aspectFrame.addView(sv)
        val poster = ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
        }
        videoPosterPreview = poster
        aspectFrame.addView(poster)
        loadThumbInto(poster, video.thumbnailUrl, video.videoId)
        videoBox.addView(aspectFrame)
        // A rebuilt SurfaceView has not rendered yet (tab return, background).
        // Keep the poster until ExoPlayer reports a frame on this surface — except for a
        // fullscreen <-> windowed toggle of an already rendered active video: there the poster
        // stays GONE over the black container so the cover never flashes.
        val keepPosterHidden = VideoPosterRules.shouldKeepPosterHiddenOnRebuild(
            rebuildingForFullscreenToggle = fullscreenToggleRebuildPending,
            activeModeIsVideo = PlaybackModeCoordinator.activeMode == PlaybackMode.VIDEO,
            renderedFirstFrameBeforeRebuild = renderedFirstFrame,
            loading = isLoadingVideoStream
        )
        fullscreenToggleRebuildPending = false
        if (keepPosterHidden) {
            renderedFirstFrame = true
            poster.visibility = View.GONE
        } else {
            renderedFirstFrame = false
            updatePosterVisibility()
        }
        attachVideoSizeListener()

        // Buffering spinner
        val spinner = ProgressBar(context).apply {
            layoutParams = FrameLayout.LayoutParams(dp(42), dp(42), Gravity.CENTER)
            visibility = if (isLoadingVideoStream) View.VISIBLE else View.GONE
        }
        playerLoadingSpinner = spinner
        videoBox.addView(spinner)

        // Double-tap seek feedback badge
        val fb = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(16f))
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = cardBg(Color.argb(180, 0, 0, 0), Color.TRANSPARENT, 18)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        seekFeedbackView = fb
        videoBox.addView(fb)

        // Tap overlay (Top: Back + Title + Quality + Speed; Center: -10s / Play / +10s; Bottom: SeekBar + Time + Speed + Fullscreen)
        val overlay = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(Color.argb(135, 0, 0, 0))
            visibility = if (overlayVisible) View.VISIBLE else View.GONE
        }
        overlayView = overlay

        // Top bar (in both fullscreen and windowed video modes: shifted ~1 cm down and Back button is 2x larger for easy tapping while driving)
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val topPad = dp(
                if (isFullscreen) FullscreenWindowPolicy.FULLSCREEN_BACK_TOP_MARGIN_DP
                else FullscreenWindowPolicy.WINDOWED_BACK_TOP_MARGIN_DP
            )
            val sidePad = dp(16)
            setPadding(sidePad, topPad, sidePad, dp(6))
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        }
        val backBtnView: View = TextView(context).apply {
            text = "← Назад"
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(FullscreenWindowPolicy.FULLSCREEN_BACK_TEXT_SIZE_SP))
            gravity = Gravity.CENTER
            minHeight = dp(
                if (isFullscreen) FullscreenWindowPolicy.FULLSCREEN_BACK_MIN_HEIGHT_DP
                else FullscreenWindowPolicy.WINDOWED_BACK_MIN_HEIGHT_DP
            )
            val hPad = dp(FullscreenWindowPolicy.FULLSCREEN_BACK_HORIZONTAL_PADDING_DP)
            val vPad = dp(FullscreenWindowPolicy.FULLSCREEN_BACK_VERTICAL_PADDING_DP)
            setPadding(hPad, vPad, hPad, vPad)
            background = cardBg(Color.argb(205, 22, 22, 28), Color.argb(150, 255, 255, 255), 30)
            setOnClickListener {
                if (isFullscreen) setFullscreen(false) else closeVideoPlayerView()
            }
        }
        topBar.addView(backBtnView)
        topBar.addView(spaceH(8))
        topBar.addView(TextView(context).apply {
            text = video.title
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(13.5f))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        topBar.addView(spaceH(6))
        val qPill = overlayPill(activeStream?.qualityLabel ?: prefs.videoQuality.shortLabel()) {
            showQualityPickerDialog()
        }
        playerQualityPill = qPill
        topBar.addView(qPill)
        topBar.addView(spaceH(6))
        val rPill = overlayPill(VideoPlayerRules.formatSpeedLabel(prefs.videoPlaybackSpeed)) {
            cyclePlaybackSpeed()
        }
        playerRatePill = rPill
        topBar.addView(rPill)
        overlay.addView(topBar)

        // Center controls: |< Prev | −10с | Play/Pause | +10с | Next >|
        val compactControls = context.resources.displayMetrics.widthPixels / context.resources.displayMetrics.density < 700f
        val skipDp = if (compactControls) 40 else 46
        val seekDp = if (compactControls) 42 else 50
        val gapDp = if (compactControls) 8 else 14
        val centerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
            visibility = if (VideoOverlayControlsRules.shouldShowCenterTransport(isScrubbing, chaptersStripVisible && activeChapters.isNotEmpty())) View.VISIBLE else View.INVISIBLE
        }
        centerTransportRow = centerRow
        val prevBtn = overlayCircleIconBtn(R.drawable.ic_ios_prev, skipDp) { playPreviousVideo() }
        prevVideoBtn = prevBtn
        centerRow.addView(prevBtn)
        centerRow.addView(spaceH(gapDp))
        centerRow.addView(overlayCircleTextBtn("−10с", seekDp) { seekByDeltaMs(-10_000L) })
        centerRow.addView(spaceH(gapDp))
        val playBox = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
            background = cardBg(skin.accent, skin.accent, 32)
            setOnClickListener {
                toggleVideoPlayPause()
                scheduleOverlayAutoHide()
            }
        }
        val playIv = ImageView(context).apply {
            val initRes = if (isPlayingNow() || isLoadingVideoStream) R.drawable.ic_ios_pause else R.drawable.ic_ios_play
            lastPlayIconRes = initRes
            setImageResource(initRes)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            layoutParams = FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER)
        }
        playerPlayIcon = playIv
        playBox.addView(playIv)
        centerRow.addView(playBox)
        centerRow.addView(spaceH(gapDp))
        centerRow.addView(overlayCircleTextBtn("+10с", seekDp) { seekByDeltaMs(10_000L) })
        centerRow.addView(spaceH(gapDp))
        val nextBtn = overlayCircleIconBtn(R.drawable.ic_ios_next, skipDp) { playNextVideo() }
        nextVideoBtn = nextBtn
        centerRow.addView(nextBtn)
        overlay.addView(centerRow)
        updatePrevNextButtons()

        // Bottom bar: Storyboard Filmstrip + Chapters Strip + SeekBar + elapsed/duration + Разделы + Fullscreen
        val bottomCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(8))
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        }

        // YouTube TV-style horizontal filmstrip (раскадровка) visible while scrubbing
        val wideScreen = (context.resources.displayMetrics.widthPixels / context.resources.displayMetrics.density) >= 600f
        val frameCount = if (wideScreen) 5 else 3
        val centerIdx = frameCount / 2
        val filmstripBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            setPadding(dp(6), dp(4), dp(6), dp(6))
        }
        val scrubHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), dp(4))
        }
        val timeBadge = TextView(context).apply {
            text = "0:00"
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
            background = cardBg(skin.accent, skin.accent, 8)
            setPadding(dp(8), dp(2), dp(8), dp(2))
        }
        val chapTitleTv = TextView(context).apply {
            text = ""
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12.5f))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), 0, 0, 0)
            visibility = View.GONE
        }
        scrubHeader.addView(timeBadge)
        scrubHeader.addView(chapTitleTv)
        filmstripBox.addView(scrubHeader)

        val framesRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val frameIvs = mutableListOf<ImageView>()
        for (i in 0 until frameCount) {
            val isCenter = i == centerIdx
            val wDp = if (isCenter) (if (isFullscreen) 160 else 132) else (if (isFullscreen) 112 else 90)
            val hDp = (wDp * 9) / 16
            val frameWrap = FrameLayout(context).apply {
                background = cardBg(
                    Color.argb(220, 18, 18, 22),
                    if (isCenter) skin.accent else Color.argb(110, 255, 255, 255),
                    8
                )
                val pad = if (isCenter) dp(2) else dp(1)
                setPadding(pad, pad, pad, pad)
                alpha = if (isCenter) 1.0f else 0.78f
                layoutParams = LinearLayout.LayoutParams(dp(wDp), dp(hDp)).apply {
                    if (i > 0) marginStart = dp(6)
                }
            }
            val iv = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.rgb(24, 24, 30))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            frameWrap.addView(iv)
            framesRow.addView(frameWrap)
            frameIvs.add(iv)
        }
        filmstripBox.addView(framesRow)
        scrubFilmstripContainer = filmstripBox
        scrubTimeBadge = timeBadge
        scrubChapterTitle = chapTitleTv
        scrubFrameViews = frameIvs
        bottomCol.addView(filmstripBox)

        // Horizontal Chapters Strip («Разделы») toggled from controls bar
        val chRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(6))
        }
        val chScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            visibility = if (chaptersStripVisible && activeChapters.isNotEmpty()) View.VISIBLE else View.GONE
            addView(chRow)
        }
        chaptersStripRow = chRow
        chaptersStripScroll = chScroll
        bottomCol.addView(chScroll)
        if (chaptersStripVisible && activeChapters.isNotEmpty()) {
            populateChaptersStrip(skin)
        }

        val sb = SeekBar(context).apply {
            progressTintList = ColorStateList.valueOf(skin.accent)
            thumbTintList = ColorStateList.valueOf(skin.accent)
            progressBackgroundTintList = ColorStateList.valueOf(Color.argb(110, 255, 255, 255))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val posMs = videoSeekController.onUserProgressChanged(progress.toLong())
                        playerElapsedTv?.text = formatMs(posMs)
                        updateScrubFilmstrip(posMs)
                    }
                }
                override fun onStartTrackingTouch(s: SeekBar?) {
                    videoSeekController.onStartTracking()
                    isScrubbing = true
                    updateCenterTransportVisibility()
                    uiHandler.removeCallbacks(hideOverlayRunnable)
                    if (chaptersStripVisible) {
                        chaptersStripVisible = false
                        chaptersStripScroll?.visibility = View.GONE
                        updateChaptersButtonStyle(skin)
                    }
                    scrubFilmstripContainer?.apply {
                        animate().cancel()
                        alpha = 1f
                        visibility = View.VISIBLE
                    }
                    updateScrubFilmstrip((s?.progress ?: 0).toLong())
                }
                override fun onStopTrackingTouch(s: SeekBar?) {
                    isScrubbing = false
                    updateCenterTransportVisibility()
                    hideScrubFilmstripSmoothly()
                    if (PlaybackModeCoordinator.activeMode != PlaybackMode.VIDEO) return
                    val target = s?.progress?.toLong() ?: return
                    videoSeekController.onStopTracking(target, SystemClock.elapsedRealtime())
                    PlaybackService.exoPlayerInstance?.seekTo(target)
                    scheduleOverlayAutoHide()
                }
            })
        }
        playerSeekBar = sb
        bottomCol.addView(sb)

        val metaRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), 0)
        }
        val tvElapsed = TextView(context).apply {
            text = "0:00"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(11.5f))
        }
        val tvSlash = TextView(context).apply {
            text = " / "
            setTextColor(Color.argb(180, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(11.5f))
        }
        val tvDur = TextView(context).apply {
            text = video.durationText.ifBlank { "0:00" }
            setTextColor(Color.argb(200, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(11.5f))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvSpeed = TextView(context).apply {
            text = "↓ 0 Кбит/с"
            setTextColor(Color.argb(220, 255, 255, 255))
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(10.5f))
            setPadding(0, 0, dp(10), 0)
        }
        val chBtn = TextView(context).apply {
            text = "Разделы"
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(11f))
            setPadding(dp(10), dp(4), dp(10), dp(4))
            visibility = if (activeChapters.isNotEmpty()) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
            setOnClickListener {
                chaptersStripVisible = !chaptersStripVisible
                updateChaptersButtonStyle(skin)
                if (chaptersStripVisible) {
                    uiHandler.removeCallbacks(hideOverlayRunnable)
                    populateChaptersStrip(skin)
                    chaptersStripScroll?.visibility = View.VISIBLE
                } else {
                    chaptersStripScroll?.visibility = View.GONE
                    scheduleOverlayAutoHide()
                }
                updateCenterTransportVisibility()
            }
        }
        chaptersBtnPill = chBtn
        updateChaptersButtonStyle(skin)
        playerElapsedTv = tvElapsed
        playerDurationTv = tvDur
        playerSpeedTv = tvSpeed

        metaRow.addView(tvElapsed)
        metaRow.addView(tvSlash)
        metaRow.addView(tvDur)
        metaRow.addView(tvSpeed)
        metaRow.addView(chBtn)
        metaRow.addView(fullscreenIconButton())
        bottomCol.addView(metaRow)
        overlay.addView(bottomCol)
        videoBox.addView(overlay)

        // Single-tap toggles overlay; Double-tap left/right seeks -10s / +10s!
        val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                setOverlayVisible(!overlayVisible)
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                val w = videoBox.width.coerceAtLeast(1)
                if (e.x < w / 2f) {
                    seekByDeltaMs(-10_000L)
                    showSeekFeedback("−10 сек")
                } else {
                    seekByDeltaMs(10_000L)
                    showSeekFeedback("+10 сек")
                }
                return true
            }
        })
        if (isFullscreen) {
            attachFullscreenGestures(videoBox, detector, skin)
        } else {
            videoBox.setOnTouchListener { _, event ->
                detector.onTouchEvent(event)
                true
            }
        }

        if (overlayVisible) scheduleOverlayAutoHide()
        if (isFullscreen) return videoBox

        // Landscape inline: two columns — video fills the available height (FIT, letterboxed),
        // title / «На весь экран» / related videos live in a scrollable side panel.
        if (landscapeInline) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            }
            videoBox.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.66f)
            row.addView(videoBox)
            val sideScroll = ScrollView(context).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.34f)
                setBackgroundColor(skin.bg)
            }
            val side = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(10), dp(10), dp(12))
            }
            side.addView(buildVideoInfoBlock(video, skin))
            if (relatedVideos.isNotEmpty()) {
                side.addView(TextView(context).apply {
                    text = "Похожие видео"
                    setTextColor(skin.text)
                    setTypeface(null, Typeface.BOLD)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(13.5f))
                    setPadding(dp(4), dp(6), dp(4), dp(6))
                })
                for (rel in relatedVideos.take(15)) side.addView(buildRelatedRow(rel, skin))
            }
            sideScroll.addView(side)
            row.addView(sideScroll)
            return row
        }

        // Portrait inline: bounded 16:9 video at top + title / «На весь экран» + related videos below
        val scroll = ScrollView(context).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(16))
        }
        root.addView(videoBox)

        root.addView(buildVideoInfoBlock(video, skin))

        // Related videos
        if (relatedVideos.isNotEmpty()) {
            root.addView(TextView(context).apply {
                text = "Похожие видео"
                setTextColor(skin.text)
                setTypeface(null, Typeface.BOLD)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(14f))
                setPadding(dp(14), dp(4), dp(14), dp(8))
            })
            for (rel in relatedVideos.take(15)) {
                root.addView(buildRelatedRow(rel, skin))
            }
        }

        scroll.addView(root)
        return scroll
    }


    private fun buildVideoInfoBlock(video: VideoItem, skin: CarSkin): View {
        val infoBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        infoBox.addView(TextView(context).apply {
            text = video.title
            setTextColor(skin.text)
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(15.5f))
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        })
        infoBox.addView(TextView(context).apply {
            val meta = listOf(video.channelName, video.viewsText, video.publishedText).filter { it.isNotBlank() }.joinToString(" · ")
            text = meta.ifBlank { "YouTube" }
            setTextColor(skin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12.5f))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, dp(8))
            setOnClickListener {
                if (video.channelName.isNotBlank()) {
                    searchQuery = video.channelName
                    closeVideoPlayerView()
                    activeSection = "search"
                    performVideoSearch(video.channelName)
                }
            }
        })
        val fsBtn = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(9), dp(16), dp(9))
            background = cardBg(skin.accent, skin.accent, 18)
            contentDescription = "На весь экран"
            setOnClickListener { setFullscreen(true) }
        }
        fsBtn.addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_ios_fullscreen)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
        })
        fsBtn.addView(TextView(context).apply {
            text = "На весь экран"
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(13f))
            setPadding(dp(8), 0, 0, 0)
        })
        infoBox.addView(fsBtn)
        return infoBox
    }

    private fun fullscreenIconButton(): FrameLayout {
        val box = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            background = cardBg(Color.argb(190, 20, 20, 25), Color.argb(120, 255, 255, 255), 22)
            contentDescription = if (isFullscreen) "Свернуть" else "На весь экран"
            setOnClickListener {
                setFullscreen(!isFullscreen)
            }
        }
        box.addView(ImageView(context).apply {
            setImageResource(if (isFullscreen) R.drawable.ic_ios_fullscreen_exit else R.drawable.ic_ios_fullscreen)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
        })
        return box
    }

    private fun attachVideoSizeListener() {
        val player = PlaybackService.exoPlayerInstance ?: return
        videoSizeListener?.let {
            try { player.removeListener(it) } catch (_: Exception) {}
        }
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (!VideoPosterRules.shouldHidePosterOnFirstFrame(PlaybackModeCoordinator.activeMode == PlaybackMode.VIDEO)) return
                renderedFirstFrame = true
                videoPosterPreview?.visibility = View.GONE
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (PlaybackModeCoordinator.activeMode != PlaybackMode.VIDEO) return
                currentAspectRatio = VideoFrameSizer.aspectRatio(
                    videoSize.width,
                    videoSize.height,
                    videoSize.pixelWidthHeightRatio
                )
                aspectRatioFrame?.setAspectRatio(currentAspectRatio)
            }

            override fun onPlayerError(error: PlaybackException) {
                if (PlaybackModeCoordinator.activeMode != PlaybackMode.VIDEO) return
                handleVideoPlayerError(error)
            }
        }
        videoSizeListener = listener
        player.addListener(listener)
        val vs = player.videoSize
        if (vs.width > 0 && vs.height > 0) {
            currentAspectRatio = VideoFrameSizer.aspectRatio(vs.width, vs.height, vs.pixelWidthHeightRatio)
            aspectRatioFrame?.setAspectRatio(currentAspectRatio)
        }
    }

    private fun streamKey(s: ResolvedVideoStream): String =
        s.clientName + "|" + s.qualityLabel + "|" + s.videoUrl

    private fun findHttpResponseCode(error: Throwable?): Int? {
        PlaybackService.httpResponseCode(error)?.let { return it }
        var cur = error
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is HttpDataSource.InvalidResponseCodeException) return cur.responseCode
            cur = cur.cause
            depth++
        }
        return null
    }

    private fun handleVideoPlayerError(error: PlaybackException) {
        val video = activeVideo ?: return
        val epoch = activeVideoEpoch
        if (!PlaybackModeCoordinator.isCurrent(epoch, PlaybackMode.VIDEO)) return

        val httpCode = findHttpResponseCode(error)
        val isAuthOrForbidden = httpCode == 401 || httpCode == 403 || httpCode == 410
        val failedStream = activeStream
        if (failedStream != null) {
            triedVideoStreamKeys.add(streamKey(failedStream))
        }
        val player = PlaybackService.exoPlayerInstance
        val resumePosMs = VideoPlayerRules.resolveErrorResumePositionMs(
            playerPosMs = player?.currentPosition,
            lastKnownPosMs = lastKnownVideoPositionMs,
            isPlayerIdle = player == null || player.playbackState == Player.STATE_IDLE
        )

        if (videoClient.shouldInvalidateTvDeciphererOnPlaybackError(failedStream?.clientName, httpCode)) {
            // R2-F2: TVHTML5 stream rejected (401/403/410) -> drop stale TV player JS (as in Music mode).
            videoClient.invalidateTvDecipherer()
        }

        val recovery = if (isAuthOrForbidden) videoRecovery.next(httpCode, failedStream?.clientName, resumePosMs) else null
        if (recovery != null) {
            failedStream?.clientName?.takeIf { it.isNotBlank() }?.let {
                failedVideoClients.add(YtmClient.baseClientName(it))
            }
            if (!hasOAuth() && prefs.ytmCookies.isBlank()) videoClient.invalidateGuestPoToken()
            val excludedSnapshot = recovery.excludedClients
            isLoadingVideoStream = true
            android.util.Log.i("StreamRecovery", "video attempt " + recovery.number + " HTTP " + httpCode + " excluded=" + excludedSnapshot)
            loadVideoJob?.cancel()
            loadVideoJob = scope.launch {
                var retryRes = videoClient.resolveVideoStreams(
                    videoId = video.videoId,
                    preferredQuality = prefs.videoQuality,
                    excludedClients = excludedSnapshot,
                    preferredAudio = activeAudioLanguage
                )
                if (retryRes.isFailure && recovery.number == 1 && (hasOAuth() || prefs.ytmCookies.isNotBlank()) &&
                    PlaybackModeCoordinator.isCurrent(epoch, PlaybackMode.VIDEO)) {
                    retryRes = videoClient.resolveVideoStreams(videoId = video.videoId, preferredQuality = prefs.videoQuality, preferredAudio = activeAudioLanguage)
                }
                if (!PlaybackModeCoordinator.isCurrent(epoch, PlaybackMode.VIDEO)) return@launch
                retryRes.onSuccess { bundle ->
                    if (!PlaybackModeCoordinator.isCurrent(epoch, PlaybackMode.VIDEO)) return@onSuccess
                    activeStreamBundle = bundle
                    activeStream = bundle.selected
                    triedVideoStreamKeys.add(streamKey(bundle.selected))
                    isLoadingVideoStream = false
                    playerQualityPill?.text = bundle.selected.qualityLabel
                    val ok = PlaybackService.playVideoStream(
                        epoch = epoch,
                        videoId = video.videoId,
                        videoUrl = bundle.selected.videoUrl,
                        audioUrl = bundle.selected.audioUrl,
                        title = video.title,
                        channelName = video.channelName,
                        artworkUrl = video.thumbnailUrl,
                        userAgent = bundle.selected.userAgent,
                        startPositionMs = recovery.resumePosMs,
                        playbackSpeed = prefs.videoPlaybackSpeed,
                        loudnessDb = bundle.selected.loudnessDb,
                        resetSurfaceView = surfaceView,
                        isHls = bundle.selected.isHls,
                        hlsMaxHeight = bundle.selected.height,
                        audioLanguage = activeAudioLanguage
                    )
                    if (ok) {
                        reattachSurface()
                        scheduleOverlayAutoHide()
                    } else {
                        showUserError(PlaybackService.describePlaybackError(error, httpCode, error.errorCodeName, hasOAuth()))
                    }
                }.onFailure { err ->
                    if (!PlaybackModeCoordinator.isCurrent(epoch, PlaybackMode.VIDEO)) return@onFailure
                    isLoadingVideoStream = false
                    showUserError(userError(err, ru.charikov.ytmcar.ui.ErrorContext.STREAM))
                }
            }
            return
        }

        isLoadingVideoStream = false
        showUserError(PlaybackService.describePlaybackError(error, httpCode, error.errorCodeName, hasOAuth()))
    }

    private fun buildRelatedRow(item: VideoItem, skin: CarSkin): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(6), dp(14), dp(6))
            setOnClickListener { openVideo(item) }
        }
        val thumbWrap = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(132), dp(74))
            background = cardBg(skin.surface2, skin.border, 8)
            outlineProvider = ViewOutlineProvider.BACKGROUND
            clipToOutline = true
        }
        val iv = ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        loadThumbInto(iv, item.thumbnailUrl, item.videoId, preferCompactThumb = true, deferForPlayback = true)
        thumbWrap.addView(iv)
        if (item.durationText.isNotBlank()) {
            thumbWrap.addView(TextView(context).apply {
                text = item.durationText
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(9.5f))
                setPadding(dp(4), dp(1), dp(4), dp(1))
                background = cardBg(Color.argb(190, 0, 0, 0), Color.TRANSPARENT, 4)
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                    marginEnd = dp(4)
                    bottomMargin = dp(4)
                }
            })
        }
        row.addView(thumbWrap)

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(context).apply {
            text = item.title
            setTextColor(skin.text)
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(13f))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        textCol.addView(TextView(context).apply {
            text = listOf(item.channelName, item.viewsText).filter { it.isNotBlank() }.joinToString(" · ")
            setTextColor(skin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(11.5f))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, 0)
        })
        row.addView(textCol)
        return row
    }

    // ==================== ACTIONS ====================
    private fun loadSection(section: String) {
        hideKeyboard()
        activeSection = section
        feedError = null
        feedUserError = null
        feedGuestGate = false
        feedContinuation = null
        feedLoadedWithOAuth = hasOAuth()
        homeRefreshJob?.cancel()
        if (ru.charikov.ytmcar.ui.GuestMode.videoSectionNeedsLogin(section, prefs.ytmOAuthToken)) {
            loadFeedJob?.cancel()
            isLoadingFeed = false
            feedVideos = emptyList()
            feedChannels = emptyList()
            feedPlaylists = emptyList()
            activeChannel = null
            activePlaylist = null
            val gate = ru.charikov.ytmcar.ui.UserFacingError(
                ru.charikov.ytmcar.ui.ErrorKind.LOGIN_REQUIRED,
                ru.charikov.ytmcar.ui.GuestMode.videoLoginMessage(section),
                if (prefs.ytmCookies.isNotBlank()) "Для этого раздела нужен вход по коду: откройте «Настройки» и нажмите «Получить код»"
                else ru.charikov.ytmcar.ui.UserFacingErrors.LOGIN_HINT,
                requiresLogin = true
            )
            feedUserError = gate
            feedGuestGate = true
            feedError = gate.message
            onRequestRebuild()
            return
        }
        if (section == "search" && searchQuery.isBlank()) {
            loadFeedJob?.cancel()
            feedPlaylists = emptyList()
            feedVideos = emptyList()
            isLoadingFeed = false
            onRequestRebuild()
            return
        }
        isLoadingFeed = true
        feedVideos = emptyList()
        if (section != "subs") feedChannels = emptyList()
        if (section != "playlists") feedPlaylists = emptyList()
        onRequestRebuild()

        loadFeedJob?.cancel()
        loadFeedJob = scope.launch {
            ensureVpnReady()
            when (section) {
                "home" -> applyPageResult(videoClient.getHomeFeed())
                "subs" -> applyPageResult(videoClient.getSubscriptions())
                "history" -> applyPageResult(videoClient.getHistory())
                "playlists" -> {
                    val res = videoClient.getPlaylists()
                    isLoadingFeed = false
                    res.onSuccess { feedPlaylists = it }
                        .onFailure { setFeedError(it) }
                    onRequestRebuild()
                }
                "search" -> applyPageResult(videoClient.searchVideos(searchQuery))
            }
        }
    }

    private fun performVideoSearch(query: String) {
        activeSection = "search"
        activeChannel = null
        activePlaylist = null
        feedError = null
        feedUserError = null
        feedGuestGate = false
        feedLoadedWithOAuth = hasOAuth()
        homeRefreshJob?.cancel()
        feedPlaylists = emptyList()
        feedContinuation = null
        feedVideos = emptyList()
        isLoadingFeed = true
        onRequestRebuild()
        loadFeedJob?.cancel()
        loadFeedJob = scope.launch {
            applyPageResult(videoClient.searchVideos(query))
        }
    }

    private fun openChannel(ch: ChannelItem) {
        activeChannel = ch
        feedError = null
        feedUserError = null
        feedGuestGate = false
        feedContinuation = null
        feedVideos = emptyList()
        isLoadingFeed = true
        onRequestRebuild()
        loadFeedJob?.cancel()
        loadFeedJob = scope.launch {
            applyPageResult(videoClient.getChannelVideos(ch.browseId, ch.browseParams))
        }
    }

    private fun openPlaylist(pl: VideoPlaylistItem) {
        activePlaylist = pl
        feedError = null
        feedUserError = null
        feedGuestGate = false
        feedContinuation = null
        feedVideos = emptyList()
        isLoadingFeed = true
        onRequestRebuild()
        loadFeedJob?.cancel()
        loadFeedJob = scope.launch {
            applyPageResult(videoClient.getPlaylistVideos(pl.browseId))
        }
    }

    private fun loadMoreFeed() {
        val tok = feedContinuation ?: return
        if (isLoadingFeed) return
        isLoadingFeed = true
        loadMoreButton?.text = "Загрузка..."
        loadFeedJob?.cancel()
        loadFeedJob = scope.launch {
            val res = when {
                activeChannel != null -> videoClient.getChannelVideos(activeChannel!!.browseId, activeChannel!!.browseParams, tok)
                activePlaylist != null -> videoClient.getPlaylistVideos(activePlaylist!!.browseId, tok)
                activeSection == "home" -> videoClient.getHomeFeed(tok)
                activeSection == "subs" -> videoClient.getSubscriptions(tok)
                activeSection == "history" -> videoClient.getHistory(tok)
                activeSection == "search" -> videoClient.searchVideos(searchQuery, tok)
                else -> Result.success(VideoFeedPage(emptyList()))
            }
            isLoadingFeed = false
            res.onSuccess { page ->
                val existingIds = feedVideos.mapTo(HashSet()) { it.videoId }
                if (activeSection == "home" && activeChannel == null && activePlaylist == null) existingIds.addAll(homeSeenVideoIds)
                val fresh = page.videos.filter { existingIds.add(it.videoId) }
                if (activeSection == "home") homeSeenVideoIds.addAll(fresh.map { it.videoId })
                // If the server echoed the same token, stop paging to avoid loops.
                feedContinuation = page.continuation?.takeIf { it.isNotBlank() && it != tok }
                val adapter = feedAdapter
                if (adapter != null && fresh.isNotEmpty()) {
                    val start = adapter.appendItems(fresh)
                    feedVideos = adapter.snapshot()
                    adapter.notifyItemRangeInserted(start, fresh.size)
                } else {
                    feedVideos = feedVideos + fresh
                }
                loadMoreButton?.text = "Загрузить ещё"
                loadMoreWrap?.visibility = if (!feedContinuation.isNullOrBlank()) View.VISIBLE else View.GONE
                if (fresh.isEmpty() && feedContinuation.isNullOrBlank()) {
                    loadMoreWrap?.visibility = View.GONE
                }
            }.onFailure { err ->
                loadMoreButton?.text = "Загрузить ещё"
                showUserError(userError(err, ru.charikov.ytmcar.ui.ErrorContext.VIDEO))
            }
        }
    }

    private fun applyPageResult(res: Result<VideoFeedPage>) {
        isLoadingFeed = false
        res.onSuccess { page ->
            feedVideos = page.videos
            if (activeSection == "home") {
                homeSeenVideoIds = page.videos.mapTo(HashSet()) { it.videoId }
            }
            if (page.channels.isNotEmpty()) feedChannels = page.channels
            feedContinuation = page.continuation
        }.onFailure { err ->
            setFeedError(err)
        }
        onRequestRebuild()
    }

    private fun openVideo(video: VideoItem, keepList: Boolean = false) {
        hideKeyboard()
        onDismissUserError()
        // Save the previous video's position BEFORE switching activeVideo/ExoPlayer to the new video (#24).
        val prevVid = activeVideo
        if (prevVid != null && prevVid.videoId != video.videoId &&
            (PlaybackModeCoordinator.activeMode == PlaybackMode.VIDEO || videoSessionOwnsPlayer)
        ) {
            saveCurrentProgressNow(force = true)
        }
        lastKnownVideoPositionMs = 0L
        lastKnownVideoId = video.videoId
        videoSessionOwnsPlayer = true
        if (!keepList) {
            val inFeed = feedVideos.any { it.videoId == video.videoId }
            if (inFeed) {
                listNavigator.setSourceList(feedVideos, video)
            } else if (relatedVideos.any { it.videoId == video.videoId } && listNavigator.size > 0) {
                listNavigator.moveToOrAppend(video)
            } else if (listNavigator.current()?.videoId != video.videoId) {
                listNavigator.setSourceList(feedVideos.ifEmpty { listOf(video) }, video)
            }
        } else {
            listNavigator.moveToOrAppend(video)
        }
        renderedFirstFrame = false
        suspendedPositionMs = 0L
        val epoch = PlaybackModeCoordinator.beginVideoSession(video.videoId)
        activeVideoEpoch = epoch
        failedVideoClients.clear()
        videoRecovery.reset()
        triedVideoStreamKeys.clear()
        activeVideo = video
        activeAudioLanguage = prefs.videoAudioLanguage
        activeStreamBundle = null
        activeStream = null
        activeStoryboardSpec = null
        activeChapters = emptyList()
        chaptersStripVisible = false
        lastHighlightedChapterStartMs = -1L
        scrubLoadJob?.cancel()
        chaptersLoadJob?.cancel()
        storyboardLoader.clear()
        cancelRelatedThumbnailWork()
        relatedThumbNotBeforeElapsedMs = SystemClock.elapsedRealtime() + VideoThumbPolicy.RELATED_THUMB_DELAY_MS
        relatedVideos = emptyList()
        isLoadingVideoStream = true
        overlayVisible = true
        videoSeekController.onTrackSwitched()
        onRequestRebuild()

        loadVideoJob?.cancel()
        loadVideoJob = scope.launch {
            ensureVpnReady()
            if (!PlaybackModeCoordinator.isCurrent(epoch, PlaybackMode.VIDEO)) return@launch
            val saved = progressStore.get(video.videoId)
            val resumeMs = VideoPlayerRules.computeResumePositionMs(
                savedPosMs = saved?.positionMs ?: 0L,
                savedDurMs = saved?.durationMs ?: 0L,
                ytResumeSec = video.resumeTimeSec,
                ytWatchedPercent = video.watchedPercent,
                totalDurSec = video.durationSec
            )

            val streamRes = videoClient.resolveVideoStreams(video.videoId, prefs.videoQuality, preferredAudio = activeAudioLanguage)
            if (!PlaybackModeCoordinator.isCurrent(epoch, PlaybackMode.VIDEO)) return@launch

            streamRes.onSuccess { bundle ->
                if (!PlaybackModeCoordinator.isCurrent(epoch, PlaybackMode.VIDEO)) return@onSuccess
                activeStreamBundle = bundle
                activeStream = bundle.selected
                triedVideoStreamKeys.add(streamKey(bundle.selected))
                activeStoryboardSpec = VideoStoryboardSpec.parse(bundle.storyboardSpec)
                if (bundle.chapters.isNotEmpty()) {
                    activeChapters = bundle.chapters
                    chaptersBtnPill?.visibility = View.VISIBLE
                }
                isLoadingVideoStream = false
                playerQualityPill?.text = bundle.selected.qualityLabel
                // Load structured chapters from InnerTube next (with description fallback) in parallel
                chaptersLoadJob?.cancel()
                chaptersLoadJob = scope.launch {
                    val chaps = videoClient.getVideoChapters(
                        videoId = video.videoId,
                        shortDescription = bundle.shortDescription,
                        durationMs = if (bundle.durationMs > 0L) bundle.durationMs else video.durationSec * 1000L
                    )
                    if (activeVideo?.videoId == video.videoId && chaps.isNotEmpty()) {
                        activeChapters = chaps
                        chaptersBtnPill?.visibility = View.VISIBLE
                        if (chaptersStripVisible) {
                            populateChaptersStrip(skinProvider())
                        }
                    }
                }
                val ok = PlaybackService.playVideoStream(
                    epoch = epoch,
                    videoId = video.videoId,
                    videoUrl = bundle.selected.videoUrl,
                    audioUrl = bundle.selected.audioUrl,
                    title = video.title,
                    channelName = video.channelName,
                    artworkUrl = video.thumbnailUrl,
                    userAgent = bundle.selected.userAgent,
                    startPositionMs = resumeMs,
                    playbackSpeed = prefs.videoPlaybackSpeed,
                    loudnessDb = bundle.selected.loudnessDb,
                        isHls = bundle.selected.isHls,
                        hlsMaxHeight = bundle.selected.height,
                        audioLanguage = activeAudioLanguage
                )
                if (!ok) {
                    if (PlaybackModeCoordinator.isCurrent(epoch, PlaybackMode.VIDEO)) {
                        onToast("Плеер запускается, повторите попытку")
                    }
                } else {
                    reattachSurface()
                    if (resumeMs >= 5_000L) {
                        onToast("Продолжаем с " + formatMs(resumeMs))
                    }
                    scheduleOverlayAutoHide()
                }
            }.onFailure { err ->
                if (!PlaybackModeCoordinator.isCurrent(epoch, PlaybackMode.VIDEO)) return@onFailure
                isLoadingVideoStream = false
                showUserError(userError(err, ru.charikov.ytmcar.ui.ErrorContext.STREAM))
            }

            // Defer related videos so the opening video stream gets the tunnel first.
            relatedLoadJob?.cancel()
            relatedLoadJob = scope.launch {
                delay(VideoThumbPolicy.RELATED_THUMB_DELAY_MS)
                if (activeVideo?.videoId != video.videoId) return@launch
                if (!PlaybackModeCoordinator.isCurrent(epoch, PlaybackMode.VIDEO)) return@launch
            videoClient.getRelatedVideos(video.videoId).onSuccess { rel ->
                if (activeVideo?.videoId == video.videoId) {
                    relatedVideos = rel
                    updatePrevNextButtons()
                    if (!isFullscreen && PlaybackModeCoordinator.isCurrent(epoch, PlaybackMode.VIDEO)) onRequestRebuild()
                }
            }
            }
        }
    }

    private fun closeVideoPlayerView(reloadFeed: Boolean = true) {
        setFullscreen(false)
        loadVideoJob?.cancel()
        cancelRelatedThumbnailWork()
        scrubLoadJob?.cancel()
        chaptersLoadJob?.cancel()
        storyboardLoader.clear()
        activeStoryboardSpec = null
        activeChapters = emptyList()
        chaptersStripVisible = false
        saveCurrentProgressNow()
        detachSurfaceForBackground()
        if (PlaybackModeCoordinator.activeMode == PlaybackMode.VIDEO) {
            PlaybackModeCoordinator.stopAll()
        }
        activeVideo = null
        activeStreamBundle = null
        activeStream = null
        isLoadingVideoStream = false
        videoSessionOwnsPlayer = false
        surfaceView = null
        overlayView = null
        if (!reloadFeed) return
        if (feedLoadedWithOAuth == null && feedVideos.isEmpty() && feedPlaylists.isEmpty() && !isLoadingFeed) {
            loadSection(activeSection)
            return
        }
        onRequestRebuild()
    }

    private fun setFullscreen(full: Boolean) {
        if (isFullscreen == full) return
        isFullscreen = full
        // Keep the already rendered picture's poster hidden across the rebuild (no cover flash).
        fullscreenToggleRebuildPending = true
        onFullscreenChanged(full)
        onRequestRebuild()
        fullscreenToggleRebuildPending = false
    }

    private fun setOverlayVisible(visible: Boolean) {
        overlayVisible = visible
        overlayView?.visibility = if (visible) View.VISIBLE else View.GONE
        uiHandler.removeCallbacks(hideOverlayRunnable)
        if (visible) scheduleOverlayAutoHide()
    }

    private fun scheduleOverlayAutoHide() {
        uiHandler.removeCallbacks(hideOverlayRunnable)
        uiHandler.postDelayed(hideOverlayRunnable, 4000L)
    }

    private fun toggleVideoPlayPause() {
        val vid = activeVideo ?: return
        if (PlaybackModeCoordinator.activeMode != PlaybackMode.VIDEO) {
            renderedFirstFrame = false
            showPosterPreview()
            openVideo(vid, keepList = true)
            return
        }
        val p = PlaybackService.exoPlayerInstance ?: return
        if (p.isPlaying || p.playWhenReady) {
            PlaybackService.noteVideoUserPause()
            p.pause()
        } else {
            PlaybackService.noteVideoUserPlay()
            p.play()
        }
    }

    private fun seekByDeltaMs(deltaMs: Long) {
        if (PlaybackModeCoordinator.activeMode != PlaybackMode.VIDEO) return
        val p = PlaybackService.exoPlayerInstance ?: return
        val dur = p.duration.coerceAtLeast(0L)
        val target = (p.currentPosition + deltaMs).coerceIn(0L, if (dur > 0L) dur else Long.MAX_VALUE)
        videoSeekController.onStopTracking(target, SystemClock.elapsedRealtime())
        p.seekTo(target)
        scheduleOverlayAutoHide()
    }

    private fun showSeekFeedback(text: String) {
        val tv = seekFeedbackView ?: return
        tv.text = text
        tv.visibility = View.VISIBLE
        uiHandler.removeCallbacks(hideSeekFeedbackRunnable)
        uiHandler.postDelayed(hideSeekFeedbackRunnable, 850L)
    }

    private fun cyclePlaybackSpeed() {
        val next = VideoPlayerRules.nextPlaybackSpeed(prefs.videoPlaybackSpeed)
        prefs.videoPlaybackSpeed = next
        PlaybackService.exoPlayerInstance?.setPlaybackSpeed(next)
        val label = VideoPlayerRules.formatSpeedLabel(next)
        playerRatePill?.text = label
        onToast("Скорость: " + label)
        scheduleOverlayAutoHide()
    }

    private fun updateCenterTransportVisibility() {
        val show = VideoOverlayControlsRules.shouldShowCenterTransport(
            isScrubbing = isScrubbing,
            chaptersStripOpen = chaptersStripVisible && activeChapters.isNotEmpty()
        )
        centerTransportRow?.visibility = if (show) View.VISIBLE else View.INVISIBLE
    }

    private fun currentVideoDurationMs(): Long {
        val playerDur = PlaybackService.exoPlayerInstance?.duration ?: 0L
        if (playerDur > 0L) return playerDur
        val bundleDur = activeStreamBundle?.durationMs ?: 0L
        if (bundleDur > 0L) return bundleDur
        return (activeVideo?.durationSec ?: 0) * 1000L
    }

    private fun updateScrubFilmstrip(centerPosMs: Long) {
        val durMs = currentVideoDurationMs().coerceAtLeast(1L)
        val clamped = centerPosMs.coerceIn(0L, durMs)
        scrubTimeBadge?.text = formatMs(clamped)
        val ch = VideoChaptersParser.chapterAt(activeChapters, clamped)
        scrubChapterTitle?.apply {
            if (ch != null) {
                text = ch.title
                visibility = View.VISIBLE
            } else {
                visibility = View.GONE
            }
        }
        val spec = activeStoryboardSpec
        val views = scrubFrameViews
        if (views.isEmpty()) return
        val centerIdx = views.size / 2
        val level = spec?.selectBestLevel()
        val stepMs = if (spec != null && level != null) {
            spec.effectiveIntervalMs(level, durMs).coerceAtLeast(2_000L)
        } else {
            (durMs / 60L).coerceIn(5_000L, 15_000L)
        }
        val timestamps = List(views.size) { i ->
            (clamped + (i - centerIdx).toLong() * stepMs).coerceIn(0L, durMs)
        }
        if (spec == null) {
            val fallbackThumb = ch?.thumbnailUrl?.takeIf { it.isNotBlank() } ?: activeVideo?.thumbnailUrl.orEmpty()
            if (fallbackThumb.isNotBlank()) {
                for (iv in views) {
                    loadThumbInto(iv, fallbackThumb, null, preferCompactThumb = true)
                }
            }
            return
        }
        scrubLoadJob?.cancel()
        scrubLoadJob = scope.launch {
            for (i in views.indices) {
                val bmp = storyboardLoader.loadFrame(spec, timestamps[i], durMs)
                if (bmp != null) {
                    views[i].setImageBitmap(bmp)
                }
            }
        }
    }

    private fun hideScrubFilmstripSmoothly() {
        scrubLoadJob?.cancel()
        val box = scrubFilmstripContainer ?: return
        box.animate().cancel()
        box.animate()
            .alpha(0f)
            .setDuration(150L)
            .withEndAction {
                box.visibility = View.GONE
                box.alpha = 1f
            }
            .start()
    }

    private fun updateChaptersButtonStyle(skin: CarSkin) {
        chaptersBtnPill?.background = cardBg(
            if (chaptersStripVisible) skin.accent else Color.argb(145, 255, 255, 255).let { Color.argb(150, 20, 20, 26) },
            if (chaptersStripVisible) skin.accent else Color.argb(110, 255, 255, 255),
            12
        )
    }

    private fun populateChaptersStrip(skin: CarSkin) {
        val row = chaptersStripRow ?: return
        row.removeAllViews()
        val chapters = activeChapters
        if (chapters.isEmpty()) {
            chapterCardContainers = emptyList()
            return
        }
        val durMs = currentVideoDurationMs()
        val curPos = PlaybackService.exoPlayerInstance?.currentPosition ?: lastKnownVideoPositionMs
        val activeCh = VideoChaptersParser.chapterAt(chapters, curPos)
        val activeStart = activeCh?.startMs ?: -1L
        lastHighlightedChapterStartMs = activeStart
        val spec = activeStoryboardSpec
        val cards = mutableListOf<Pair<VideoChapter, LinearLayout>>()

        for ((idx, ch) in chapters.withIndex()) {
            val isActive = ch.startMs == activeStart
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = cardBg(
                    Color.argb(220, 18, 20, 26),
                    if (isActive) skin.accent else Color.argb(85, 255, 255, 255),
                    10
                )
                setPadding(dp(5), dp(5), dp(5), dp(5))
                layoutParams = LinearLayout.LayoutParams(dp(140), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) marginStart = dp(8)
                }
                setOnClickListener {
                    if (PlaybackModeCoordinator.activeMode != PlaybackMode.VIDEO) return@setOnClickListener
                    videoSeekController.onStopTracking(ch.startMs, SystemClock.elapsedRealtime())
                    PlaybackService.exoPlayerInstance?.seekTo(ch.startMs)
                    playerSeekBar?.progress = ch.startMs.toInt()
                    playerElapsedTv?.text = formatMs(ch.startMs)
                    chaptersStripVisible = false
                    chaptersStripScroll?.visibility = View.GONE
                    updateChaptersButtonStyle(skin)
                    updateCenterTransportVisibility()
                    onToast(formatMs(ch.startMs) + " • " + ch.title)
                    scheduleOverlayAutoHide()
                }
            }
            val thumbIv = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.rgb(28, 28, 34))
                layoutParams = LinearLayout.LayoutParams(dp(130), dp(73))
            }
            if (spec != null) {
                scope.launch {
                    val bmp = storyboardLoader.loadFrame(spec, ch.startMs, durMs)
                    if (bmp != null) {
                        thumbIv.setImageBitmap(bmp)
                    } else if (ch.thumbnailUrl.isNotBlank()) {
                        loadThumbInto(thumbIv, ch.thumbnailUrl, null, preferCompactThumb = true)
                    }
                }
            } else if (ch.thumbnailUrl.isNotBlank()) {
                loadThumbInto(thumbIv, ch.thumbnailUrl, null, preferCompactThumb = true)
            }
            val timeTv = TextView(context).apply {
                text = formatMs(ch.startMs)
                setTextColor(skin.accent)
                setTypeface(null, Typeface.BOLD)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(10.5f))
                setPadding(dp(2), dp(4), dp(2), 0)
            }
            val titleTv = TextView(context).apply {
                text = ch.title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(11f))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(2), dp(1), dp(2), 0)
            }
            card.addView(thumbIv)
            card.addView(timeTv)
            card.addView(titleTv)
            row.addView(card)
            cards.add(ch to card)
        }
        chapterCardContainers = cards
    }

    private fun updateChapterCardsHighlight(activeStartMs: Long) {
        lastHighlightedChapterStartMs = activeStartMs
        val skin = skinProvider()
        for ((ch, card) in chapterCardContainers) {
            val isActive = ch.startMs == activeStartMs
            card.background = cardBg(
                Color.argb(220, 18, 20, 26),
                if (isActive) skin.accent else Color.argb(85, 255, 255, 255),
                10
            )
        }
    }

    private fun showQualityPickerDialog() {
        val bundle = activeStreamBundle
        val available = bundle?.streams.orEmpty()
        val choices = VideoQuality.USER_CHOICES
        val labels = choices.map { q ->
            val has = available.any { it.isHls } || VideoPlayerRules.selectStreamForQuality(available, q)?.height == q.maxHeight
            val active = activeStream?.height == q.maxHeight
            (if (active) "✓ " else "") + q.label + (if (available.isNotEmpty() && !has) " (ближайшее)" else "")
        }.toTypedArray()

        AlertDialog.Builder(context)
            .setTitle("Качество видео")
            .setItems(labels) { _, which ->
                val picked = choices[which]
                prefs.videoQuality = picked
                val vid = activeVideo ?: return@setItems
                val player = PlaybackService.exoPlayerInstance
                // #26: the shared player may belong to music (video poster / suspended video).
                // Only read position/play state from it when it really plays THIS video.
                val videoOwnsPlayerNow = PlaybackModeCoordinator.activeMode == PlaybackMode.VIDEO &&
                    player?.currentMediaItem?.mediaId == vid.videoId
                val resumePos: Long
                val wasPlaying: Boolean
                if (videoOwnsPlayerNow) {
                    resumePos = (player?.currentPosition ?: 0L).coerceAtLeast(0L)
                    wasPlaying = player?.playWhenReady ?: true
                } else {
                    val stored = progressStore.get(vid.videoId)?.positionMs ?: 0L
                    val known = if (lastKnownVideoId == vid.videoId) lastKnownVideoPositionMs else 0L
                    resumePos = maxOf(stored, known, suspendedPositionMs).coerceAtLeast(0L)
                    wasPlaying = false
                }
                val chosenStream = VideoPlayerRules.selectStreamForQuality(available, picked)?.let { stream ->
                    VideoPlayerRules.applyLocalQualityTarget(stream, picked)
                }
                if (chosenStream != null) {
                    // #26: changing quality on a video poster while music owns playback must not
                    // start a video session, stop music, or steal audio focus.
                    if (PlaybackModeCoordinator.activeMode != PlaybackMode.VIDEO) {
                        activeStream = chosenStream
                        playerQualityPill?.text = chosenStream.qualityLabel
                        onToast("Качество: " + chosenStream.qualityLabel)
                        return@setItems
                    }
                    val epoch = PlaybackModeCoordinator.beginVideoSession(vid.videoId)
                    activeVideoEpoch = epoch
                    // #26: this video session now owns the shared player, so a later
                    // cancelForModeSwitch saves its progress.
                    videoSessionOwnsPlayer = true
                    failedVideoClients.clear()
                    videoRecovery.reset()
                    triedVideoStreamKeys.clear()
                    activeStream = chosenStream
                    playerQualityPill?.text = chosenStream.qualityLabel
                    renderedFirstFrame = false
                    PlaybackService.playVideoStream(
                        epoch = epoch,
                        videoId = vid.videoId,
                        videoUrl = chosenStream.videoUrl,
                        audioUrl = chosenStream.audioUrl,
                        title = vid.title,
                        channelName = vid.channelName,
                        artworkUrl = vid.thumbnailUrl,
                        userAgent = chosenStream.userAgent,
                        startPositionMs = resumePos,
                        playbackSpeed = prefs.videoPlaybackSpeed,
                        loudnessDb = chosenStream.loudnessDb,
                        playWhenReady = wasPlaying,
                        resetSurfaceView = surfaceView,
                        isHls = chosenStream.isHls,
                        hlsMaxHeight = chosenStream.height,
                        audioLanguage = activeAudioLanguage
                    )
                    aspectRatioFrame?.setAspectRatio(currentAspectRatio)
                    onToast("Качество: " + chosenStream.qualityLabel)
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun saveCurrentProgressNow(force: Boolean = false) {
        val vid = activeVideo ?: return
        val p = PlaybackService.exoPlayerInstance
        if (!force && PlaybackModeCoordinator.activeMode != PlaybackMode.VIDEO) return
        val playerMatchesVideo = p != null && p.currentMediaItem?.mediaId == vid.videoId
        val pos: Long
        val dur: Long
        if (playerMatchesVideo) {
            val rawPos = p!!.currentPosition
            pos = if (force && rawPos <= 0L && lastKnownVideoId == vid.videoId && lastKnownVideoPositionMs > 0L) {
                lastKnownVideoPositionMs
            } else {
                rawPos
            }
            dur = if (p.duration > 0L) p.duration else vid.durationSec * 1000L
        } else if (force && lastKnownVideoId == vid.videoId && lastKnownVideoPositionMs > 0L) {
            pos = lastKnownVideoPositionMs
            dur = vid.durationSec * 1000L
        } else {
            // ExoPlayer holds a music track or another video; never write its position under vid.videoId.
            return
        }
        progressStore.save(vid.videoId, pos, dur)
    }

    private fun isPlayingNow(): Boolean {
        if (PlaybackModeCoordinator.activeMode != PlaybackMode.VIDEO) return false
        val p = PlaybackService.exoPlayerInstance ?: return false
        return p.playWhenReady && p.playbackState != Player.STATE_IDLE && p.playbackState != Player.STATE_ENDED
    }

    // ==================== RECYCLERVIEW ADAPTERS ====================
    private inner class VideoGridAdapter(
        private val items: MutableList<VideoItem>,
        private val skin: CarSkin,
        private val onClick: (VideoItem) -> Unit
    ) : RecyclerView.Adapter<VideoGridAdapter.VH>() {

        fun appendItems(fresh: List<VideoItem>): Int {
            val start = items.size
            items.addAll(fresh)
            return start
        }

        fun snapshot(): List<VideoItem> = items.toList()

        inner class VH(
            val root: LinearLayout,
            val thumb: ImageView,
            val duration: TextView,
            val progressFill: View,
            val progressBg: View,
            val title: TextView,
            val subtitle: TextView
        ) : RecyclerView.ViewHolder(root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(dp(5), dp(5), dp(5), dp(8))
                }
                background = cardBg(skin.surface, skin.border, skin.radiusDp)
                outlineProvider = ViewOutlineProvider.BACKGROUND
                clipToOutline = true
            }
            val thumbWrap = AspectRatio16x9FrameLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setBackgroundColor(skin.surface2)
            }
            val thumb = ImageView(context).apply {
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            val dur = TextView(context).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(10.5f))
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(5), dp(2), dp(5), dp(2))
                background = cardBg(Color.argb(200, 0, 0, 0), Color.TRANSPARENT, 5)
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                    marginEnd = dp(6)
                    bottomMargin = dp(6)
                }
            }
            val progBg = FrameLayout(context).apply {
                setBackgroundColor(Color.argb(120, 255, 255, 255))
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3), Gravity.BOTTOM)
                visibility = View.GONE
            }
            val progFill = View(context).apply {
                setBackgroundColor(skin.accent)
                layoutParams = FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT)
            }
            progBg.addView(progFill)
            thumbWrap.addView(thumb)
            thumbWrap.addView(dur)
            thumbWrap.addView(progBg)
            card.addView(thumbWrap)

            val meta = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(9), dp(7), dp(9), dp(9))
            }
            val title = TextView(context).apply {
                setTextColor(skin.text)
                setTypeface(null, Typeface.BOLD)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(13f))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            val sub = TextView(context).apply {
                setTextColor(skin.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(11.5f))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, 0)
            }
            meta.addView(title)
            meta.addView(sub)
            card.addView(meta)
            return VH(card, thumb, dur, progFill, progBg, title, sub)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val item = items[position]
            h.title.text = item.title
            h.subtitle.text = listOf(item.channelName, item.viewsText, item.publishedText)
                .filter { it.isNotBlank() }.joinToString(" · ")
            if (item.durationText.isNotBlank()) {
                h.duration.text = item.durationText
                h.duration.visibility = View.VISIBLE
            } else {
                h.duration.visibility = View.GONE
            }

            // Show watched-progress bar from YouTube History or local VideoProgressStore
            val saved = progressStore.get(item.videoId)
            val localPct = if (saved != null && saved.durationMs > 0L) {
                ((saved.positionMs * 100L) / saved.durationMs).toInt().coerceIn(0, 100)
            } else 0
            val pct = maxOf(item.watchedPercent, localPct)
            if (pct > 0) {
                h.progressBg.visibility = View.VISIBLE
                h.progressBg.post {
                    val w = (h.progressBg.width * pct) / 100
                    h.progressFill.layoutParams = FrameLayout.LayoutParams(w.coerceAtLeast(dp(4)), ViewGroup.LayoutParams.MATCH_PARENT)
                }
            } else {
                h.progressBg.visibility = View.GONE
            }

            loadThumbInto(h.thumb, item.thumbnailUrl, item.videoId, preferCompactThumb = true)
            h.root.setOnClickListener { onClick(item) }
        }
    }

    private inner class PlaylistGridAdapter(
        private val items: List<VideoPlaylistItem>,
        private val skin: CarSkin,
        private val onClick: (VideoPlaylistItem) -> Unit
    ) : RecyclerView.Adapter<PlaylistGridAdapter.VH>() {

        inner class VH(val root: LinearLayout, val thumb: ImageView, val count: TextView, val title: TextView) : RecyclerView.ViewHolder(root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(dp(5), dp(5), dp(5), dp(8))
                }
                background = cardBg(skin.surface, skin.border, skin.radiusDp)
                outlineProvider = ViewOutlineProvider.BACKGROUND
                clipToOutline = true
            }
            val thumbWrap = AspectRatio16x9FrameLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setBackgroundColor(skin.surface2)
            }
            val iv = ImageView(context).apply {
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            val cnt = TextView(context).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(10.5f))
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = cardBg(Color.argb(200, 0, 0, 0), Color.TRANSPARENT, 5)
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                    marginEnd = dp(6)
                    bottomMargin = dp(6)
                }
            }
            thumbWrap.addView(iv)
            thumbWrap.addView(cnt)
            card.addView(thumbWrap)
            val title = TextView(context).apply {
                setTextColor(skin.text)
                setTypeface(null, Typeface.BOLD)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(13.5f))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(10), dp(8), dp(10), dp(10))
            }
            card.addView(title)
            return VH(card, iv, cnt, title)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val item = items[position]
            h.title.text = item.title
            h.count.text = item.countText.ifBlank { "Плейлист" }
            loadThumbInto(h.thumb, item.thumbnailUrl, null, preferCompactThumb = true)
            h.root.setOnClickListener { onClick(item) }
        }
    }

    // ==================== HELPERS ====================
    private class AspectRatio16x9FrameLayout(context: Context) : FrameLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            val h = (w * 9) / 16
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h.coerceAtLeast(1), MeasureSpec.EXACTLY)
            )
        }
    }

    private fun computeGridColumns(): Int {
        val dm = context.resources.displayMetrics
        val widthDp = (dm.widthPixels / dm.density.coerceAtLeast(1f)).toInt()
        val availDp = if (isLandscapeProvider()) widthDp - 140 else widthDp
        return when {
            availDp >= 1350 -> 4
            availDp >= 860 -> 3
            availDp >= 520 -> 2
            else -> 1
        }
    }

    private fun loadThumbInto(
        iv: ImageView,
        url: String,
        videoId: String?,
        preferCompactThumb: Boolean = false,
        deferForPlayback: Boolean = false
    ) {
        // Separate cache entries per size class: a compact card image must never become the big poster.
        val key = thumbCacheKey(videoId?.ifBlank { url } ?: url, preferCompactThumb)
        iv.tag = key
        if (url.isBlank()) {
            iv.setImageBitmap(null)
            return
        }
        thumbCache.get(key)?.let {
            iv.setImageBitmap(it)
            return
        }
        iv.setImageBitmap(null)
        val generation = relatedThumbGeneration
        val job = scope.launch(Dispatchers.IO) {
            if (deferForPlayback) {
                val wait = relatedThumbNotBeforeElapsedMs - SystemClock.elapsedRealtime()
                if (wait > 0L) delay(wait)
                if (generation != relatedThumbGeneration) return@launch
            }
            thumbDownloadSemaphore.withPermit {
                if (deferForPlayback && generation != relatedThumbGeneration) return@withPermit
                downloadThumbCandidates(iv, url, videoId, key, preferCompactThumb)
            }
        }
        if (deferForPlayback) relatedThumbJobs.add(job)
    }

    private fun thumbCacheKey(base: String, compact: Boolean): String =
        (if (compact) "compact|" else "hd|") + base

    private suspend fun downloadThumbCandidates(
        iv: ImageView,
        url: String,
        videoId: String?,
        key: String,
        preferCompactThumb: Boolean
    ) {
            val candidates = if (preferCompactThumb) {
                VideoThumbPolicy.compactThumbCandidates(url, videoId)
            } else {
                CoverUrlUpgrader.buildHdCoverCandidates(url, videoId)
            }
            var bmp: Bitmap? = null
            for (cand in candidates) {
                try {
                    val req = Request.Builder().url(cand).build()
                    ytm.buildHttpClient().newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val bytes = resp.body?.bytes()
                            if (bytes != null && bytes.size > 1500) {
                                val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                if (decoded != null && decoded.width >= 200) {
                                    bmp = decoded
                                }
                            }
                        }
                    }
                } catch (_: Exception) {}
                if (bmp != null) break
            }
            if (bmp != null) {
                thumbCache.put(key, bmp!!)
                withContext(Dispatchers.Main) {
                    if (iv.tag == key) iv.setImageBitmap(bmp)
                }
            }
    }

    private fun sidebarItem(label: String, active: Boolean, onClick: () -> Unit): TextView {
        val skin = skinProvider()
        return TextView(context).apply {
            text = label
            setTextColor(if (active) Color.WHITE else skin.text)
            setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(13f))
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = cardBg(if (active) skin.accent else skin.surface2, if (active) skin.accent else skin.border, skin.radiusDp)
            setOnClickListener { onClick() }
        }
    }

    private fun pillBtn(label: String, active: Boolean, onClick: () -> Unit): TextView {
        val skin = skinProvider()
        return TextView(context).apply {
            text = label
            setTextColor(if (active) Color.WHITE else skin.text)
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12.5f))
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = cardBg(if (active) skin.accent else skin.surface2, if (active) skin.accent else skin.border, 16)
            setOnClickListener { onClick() }
        }
    }

    private fun overlayPill(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(11.5f))
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = cardBg(Color.argb(175, 25, 25, 30), Color.argb(90, 255, 255, 255), 14)
            setOnClickListener { onClick() }
        }
    }


    private fun showPosterPreview() {
        videoPosterPreview?.visibility = View.VISIBLE
    }

    private fun updatePosterVisibility() {
        val show = VideoPosterRules.shouldShowPoster(
            activeModeIsVideo = PlaybackModeCoordinator.activeMode == PlaybackMode.VIDEO,
            renderedFirstFrame = renderedFirstFrame,
            loading = isLoadingVideoStream
        )
        videoPosterPreview?.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun applySuspendedSeekUi() {
        val vid = activeVideo ?: return
        val saved = progressStore.get(vid.videoId)
        val pos = when {
            suspendedPositionMs > 0L -> suspendedPositionMs
            saved != null -> saved.positionMs
            else -> 0L
        }
        val dur = when {
            saved != null && saved.durationMs > 0L -> saved.durationMs
            vid.durationSec > 0 -> vid.durationSec * 1000L
            else -> 1L
        }
        playerSeekBar?.let {
            if (it.max != dur.toInt()) it.max = dur.toInt()
            val p = pos.coerceIn(0L, dur).toInt()
            if (it.progress != p) it.progress = p
        }
        playerElapsedTv?.text = formatMs(pos)
        playerDurationTv?.text = if (dur > 1L) formatMs(dur) else vid.durationText.ifBlank { "0:00" }
    }

    fun playNextVideo() {
        val next = listNavigator.goNext(relatedVideos) ?: return
        renderedFirstFrame = false
        openVideo(next, keepList = true)
    }

    fun playPreviousVideo() {
        val prev = listNavigator.goPrev() ?: return
        renderedFirstFrame = false
        openVideo(prev, keepList = true)
    }

    private fun updatePrevNextButtons() {
        val prevOn = listNavigator.canGoPrev()
        val nextOn = listNavigator.canGoNext(relatedVideos)
        prevVideoBtn?.alpha = if (prevOn) 1.0f else 0.35f
        prevVideoBtn?.isEnabled = prevOn
        nextVideoBtn?.alpha = if (nextOn) 1.0f else 0.35f
        nextVideoBtn?.isEnabled = nextOn
    }

    private fun overlayCircleIconBtn(iconRes: Int, sizeDp: Int, onClick: () -> Unit): FrameLayout {
        val box = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
            background = cardBg(Color.argb(170, 20, 20, 25), Color.argb(100, 255, 255, 255), sizeDp / 2)
            setOnClickListener { onClick() }
        }
        box.addView(ImageView(context).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            val icon = (sizeDp * 0.46f).toInt().coerceAtLeast(16)
            layoutParams = FrameLayout.LayoutParams(dp(icon), dp(icon), Gravity.CENTER)
        })
        return box
    }

    private fun overlayCircleTextBtn(label: String, sizeDp: Int, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12.5f))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
            background = cardBg(Color.argb(170, 20, 20, 25), Color.argb(100, 255, 255, 255), sizeDp / 2)
            setOnClickListener { onClick() }
        }
    }

    private fun cardBg(fill: Int, stroke: Int, radiusDp: Number): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = radiusDp.toFloat() * context.resources.displayMetrics.density
        if (stroke != Color.TRANSPARENT) setStroke(dp(1), stroke)
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
    private fun spScaled(v: Float): Float = v * (prefs.uiScale / 100f)
    private fun spaceH(wDp: Int): View = View(context).apply { layoutParams = LinearLayout.LayoutParams(dp(wDp), 1) }
    private fun spaceV(hDp: Int): View = View(context).apply { layoutParams = LinearLayout.LayoutParams(1, dp(hDp)) }

    private fun formatMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
    }

    companion object {
        private val SECTIONS = listOf(
            "home" to "Главная",
            "subs" to "Подписки",
            "history" to "История",
            "playlists" to "Плейлисты",
            "search" to "Поиск"
        )
    }
}
