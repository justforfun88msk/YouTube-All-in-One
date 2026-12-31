package ru.charikov.ytmcar

import android.app.AlertDialog
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.TransitionDrawable
import android.os.SystemClock
import android.view.ViewOutlineProvider
import ru.charikov.ytmcar.player.PlayerUiRules
import ru.charikov.ytmcar.player.SeekBarStateController
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ru.charikov.ytmcar.player.StreamPrefetchCache
import ru.charikov.ytmcar.player.UpNextQueuePolicy
import android.content.ComponentName
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.util.LruCache
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.TrafficStats
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.NonCancellable
import okhttp3.Request
import ru.charikov.ytmcar.data.AppPrefs
import ru.charikov.ytmcar.ui.ErrorContext
import ru.charikov.ytmcar.ui.ErrorKind
import ru.charikov.ytmcar.ui.GuestMode
import ru.charikov.ytmcar.ui.SetupWizard
import ru.charikov.ytmcar.ui.WizardAuthPresentation
import ru.charikov.ytmcar.ui.SessionDiagnostics
import ru.charikov.ytmcar.ui.UserFacingError
import ru.charikov.ytmcar.ui.UserFacingErrors
import ru.charikov.ytmcar.media.PlaybackMode
import ru.charikov.ytmcar.media.PlaybackModeCoordinator
import ru.charikov.ytmcar.media.EqPreset
import ru.charikov.ytmcar.media.NavigatorAudioMode
import ru.charikov.ytmcar.media.PlaybackService
import ru.charikov.ytmcar.player.TrackRating
import ru.charikov.ytmcar.player.TrackRatingStore
import ru.charikov.ytmcar.player.PlaylistReturnState
import ru.charikov.ytmcar.player.ModeSwitcherRules
import ru.charikov.ytmcar.player.MusicSourceMode
import ru.charikov.ytmcar.vless.FailoverDecision
import ru.charikov.ytmcar.vless.NetworkRecoveryManager
import ru.charikov.ytmcar.vless.VpnFailoverController
import ru.charikov.ytmcar.video.VideoProgressStore
import ru.charikov.ytmcar.video.VideoAudioLanguage
import ru.charikov.ytmcar.video.VideoQuality
import ru.charikov.ytmcar.video.VideoTabController
import ru.charikov.ytmcar.video.YtVideoClient
import ru.charikov.ytmcar.player.PrevAction
import ru.charikov.ytmcar.player.QueueManager
import ru.charikov.ytmcar.player.MusicOnlyFilter
import ru.charikov.ytmcar.player.TrackWaveEngine
import ru.charikov.ytmcar.player.NewReleasesMixer
import ru.charikov.ytmcar.player.NewReleaseSlice
import ru.charikov.ytmcar.player.NewReleasesRepository
import ru.charikov.ytmcar.player.NewReleaseBuckets
import ru.charikov.ytmcar.player.RepeatMode
import java.util.concurrent.atomic.AtomicLong
import ru.charikov.ytmcar.skin.CarSkin
import ru.charikov.ytmcar.skin.SkinRepository
import ru.charikov.ytmcar.ui.QrGenerator
import ru.charikov.ytmcar.vless.SystemVpnService
import ru.charikov.ytmcar.vless.VlessMode
import ru.charikov.ytmcar.vless.AwgConfigParser
import ru.charikov.ytmcar.vless.VlessParser
import ru.charikov.ytmcar.vless.VlessProfile
import ru.charikov.ytmcar.vless.VpnLogBuffer
import ru.charikov.ytmcar.vless.VpnProtocol
import ru.charikov.ytmcar.vless.WifiConfigServer
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.charikov.ytmcar.vless.AutoVpnAction
import ru.charikov.ytmcar.vless.AutoVpnPolicy
import ru.charikov.ytmcar.vless.ExternalVpnDetector
import ru.charikov.ytmcar.vless.XrayManager
import ru.charikov.ytmcar.vless.YouTubeReachabilityProbe
import ru.charikov.ytmcar.ytm.CookieAuthManager
import ru.charikov.ytmcar.ytm.DeviceAuthManager
import ru.charikov.ytmcar.ytm.DeviceCodeSession
import ru.charikov.ytmcar.ytm.StreamCandidate
import ru.charikov.ytmcar.ytm.TvJsDecipherer
import ru.charikov.ytmcar.ytm.YtmClient
import ru.charikov.ytmcar.ytm.YtmTrack
import ru.charikov.ytmcar.ytm.CoverUrlUpgrader

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: AppPrefs
    private var setupWizard: SetupWizard? = null
    private lateinit var ytm: YtmClient
    private var wifiServer: WifiConfigServer? = null
    private var wifiServerGen: Long = 0L
    private var wifiQrDialog: AlertDialog? = null

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null

    private lateinit var rootLayout: LinearLayout
    private lateinit var contentContainer: FrameLayout
    private lateinit var bottomNav: LinearLayout

    private var activeTab = "player"
    private var currentSkin: CarSkin = SkinRepository.skins[0]
    private var currentBgColor: Int = SkinRepository.skins[0].bg
    private var bgAnimator: ValueAnimator? = null
    private var currentCoverBitmap: Bitmap? = null
    private val coverCache = LruCache<String, Bitmap>(12)

    private val queueManager = QueueManager()
    private val trackWave = TrackWaveEngine()
    private val playlistReturn = PlaylistReturnState()
    private val pendingMusicResume = ru.charikov.ytmcar.player.PendingMusicResume()
    private var sessionRestored = false
    private var restoredPositionMs: Long = 0L
    private var lastValidMusicPositionMs: Long = 0L
    /** #10: track ID that [lastValidMusicPositionMs] belongs to (fallback only for the same track). */
    private var lastValidMusicTrackId: String? = null
    /** #24: provenance of the active queue (LIBRARY / SEARCH / HISTORY / PLAYLIST / WAVE / NEW_RELEASES). */
    private var queueOrigin: ru.charikov.ytmcar.player.QueueOrigin = ru.charikov.ytmcar.player.QueueOrigin.LIBRARY
    /** #24: origin of the queue snapshotted when entering «Волна» / «Новинки». */
    private var queueOriginBeforeGenerated: ru.charikov.ytmcar.player.QueueOrigin = ru.charikov.ytmcar.player.QueueOrigin.LIBRARY
    /** #11: the user explicitly paused music; network recovery must not auto-resume until a new Play. */
    private var userPausedMusic: Boolean = false
    /** #11: playTrackAt pauses the previous item itself; that callback is not a user pause. */
    private var ignoreInternalPauseIntent: Boolean = false
    /** #11: Play was tapped while VPN was off and is waiting for the tunnel. */
    private var isWaitingVpnForPlay: Boolean = false
    /** #11: generation of the pending VPN-play request; a second tap invalidates it. */
    private var vpnPlayRequestGen: Long = 0L
    /** #16: generation of quiet full-library refreshes; stale refreshes cannot overwrite newer state. */
    private val libraryRefreshGeneration = AtomicLong(0L)
    /** #08: VPN intent generation; bumped by a manual «Выкл» so in-flight starts cannot re-enable VPN. */
    private val vpnIntentGeneration = AtomicLong(0L)
    private var vpnConnectJob: Job? = null
    private var lastMusicTrackId: String? = null
    private var lastMusicPositionMs: Long = 0L
    private var lastMusicDurationMs: Long = 0L
    /** Start position requested for the current music play, kept across stream-candidate fallback. */
    private var musicStartPositionMs: Long = 0L
    private var lastSessionSaveMs: Long = 0L
    private lateinit var newReleasesRepo: NewReleasesRepository
    private var newReleaseSlice: NewReleaseSlice = NewReleaseSlice.ALL
    private var newReleaseBuckets: NewReleaseBuckets = NewReleaseBuckets()
    private var newReleasesLoading: Boolean = false
    /** Incremented on every user mode switch; stale async completions are ignored. */
    private var modeSwitchGeneration: Long = 0L
    private var modeSegmentMyTracks: TextView? = null
    private var modeSegmentWave: TextView? = null
    private var modeSegmentNewReleases: TextView? = null
    private var waveJob: Job? = null
    private var waveRefillJob: Job? = null
    private var waveAdvanceAfterRefill: Boolean = false
    private var waveButton: View? = null
    private val seekController = SeekBarStateController()
    private val streamPrefetchCache = StreamPrefetchCache()
    private var prefetchJob: Job? = null
    private var currentPlayUsedCache: Boolean = false
    private val libraryByTab: MutableMap<String, List<YtmTrack>> = mutableMapOf()
    private val playRequestId = AtomicLong(0L)
    private var coverLoadJob: Job? = null
    private var isSwitchingTrack: Boolean = false
    private var isLoadingStream: Boolean = false
    private var lastNavTriggerMs: Long = 0L
    private var isPlaying: Boolean = false
    private val ratingStore = TrackRatingStore()
    private val vpnFailover = VpnFailoverController()
    private var networkRecovery: NetworkRecoveryManager? = null
    private var recoveryJob: Job? = null
    private var musicNeedsRecovery: Boolean = false
    private var musicRecoveryPosMs: Long = 0L
    private var musicRecoveryTrackId: String? = null

    private var searchQuery: String = ""
    private var searchFilter: String = "Все"
    private var searchResults: List<YtmTrack> = emptyList()
    private var libraryTab: String = "Понравившиеся"
    private var libraryTracks: List<YtmTrack> = emptyList()

    private var vlessLatencyMs: Long = 0
    private var vlessStatusText: String = "Выкл"
    private val vpnStartMutex = Mutex()
    @Volatile private var isVpnTransitioning: Boolean = false
    private var vpnTransitionLabel: String = "Подключение…"
    @Volatile private var externalSystemVpnBypassed: Boolean = false
    @Volatile private var lastExternalProbeAtMs: Long = 0L
    @Volatile private var lastExternalProbeOk: Boolean = false
    private var deviceSession: DeviceCodeSession? = null
    private var deviceAuthStatus: String = "Не подключено"
    private var deviceAuthPhase = WizardAuthPresentation.Phase.IDLE
    private var deviceCodeDeadlineElapsedMs = 0L
    private var deviceAuthPollInFlight = false
    private var deviceAuthConfirmedGeneration: Long? = null
    private var devicePollJob: Job? = null
    private var playJob: Job? = null
    private var currentMusicEpoch: Long = 0L
    private var pendingMediaItem: MediaItem? = null
    private lateinit var tvDecipherer: TvJsDecipherer
    private var poTokenProvider: ru.charikov.ytmcar.ytm.PoTokenProvider? = null
    private lateinit var videoTabController: VideoTabController
    private var currentStreamCandidates: List<StreamCandidate> = emptyList()
    private var currentCandidateIndex: Int = 0
    private var currentTrackForFallback: YtmTrack? = null
    private val failedClientsForCurrentTrack = mutableSetOf<String>()
    private var upNextLazyLoading: Boolean = false
    private var upNextLazyJob: Job? = null

    private var pendingSystemVpnStart: Boolean = false
    private var lastRenderedPlayerLandscape: Boolean? = null
    private var lastSpeedSampleMs: Long = 0L
    private var lastRxBytes: Long = -1L
    private var lastSpeedText: String = "↓ 0 Кбит/с"
    private var lastSpeedActive: Boolean = false
    private var vpnLogTextView: TextView? = null
    private var vpnLogScrollView: ScrollView? = null

    private class PlayerViews(
        val coverView: ImageView,
        val titleView: TextView,
        val artistView: TextView,
        val seekBar: SeekBar,
        val elapsedView: TextView,
        val durationView: TextView,
        val playPauseBtn: FrameLayout,
        val playPauseIcon: ImageView,
        val likeBtn: FrameLayout,
        val likeIcon: ImageView,
        val dislikeBtn: FrameLayout,
        val dislikeIcon: ImageView,
        val shuffleBtn: FrameLayout,
        val shuffleIcon: ImageView,
        val repeatBtn: FrameLayout,
        val repeatIcon: ImageView,
        val prevBtn: FrameLayout,
        val prevIcon: ImageView,
        val nextBtn: FrameLayout,
        val nextIcon: ImageView,
        val upNextHeaderTitle: TextView,
        val upNextContainer: FrameLayout,
        val speedView: TextView,
        val btnSizeSmallDp: Int,
        val btnSizeMidDp: Int,
        val btnSizePlayDp: Int
    ) {
        var lastPlayPauseIconRes: Int = 0
        var upNextRecycler: RecyclerView? = null
        var upNextAdapter: UpNextAdapter? = null
        var lastUpNextTrackId: String? = null
        var loginBtn: TextView? = null
    }

    private var playerViews: PlayerViews? = null

    private class SquareImageView(context: Context) : ImageView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val availW = MeasureSpec.getSize(widthMeasureSpec)
            val availH = MeasureSpec.getSize(heightMeasureSpec)
            val side = when {
                availW > 0 && availH > 0 -> minOf(availW, availH)
                availW > 0 -> availW
                else -> availH
            }.coerceAtLeast(1)
            setMeasuredDimension(side, side)
        }
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val progressTicker = object : Runnable {
        override fun run() {
            val ctrl = mediaController
            val pv = playerViews
            rememberMusicPlaybackIfActive(ctrl)
            maybeSkipNonMusicInGeneratedMode(ctrl)
            if (ctrl != null && pv != null && activeTab == "player" && PlaybackModeCoordinator.activeMode == PlaybackMode.MUSIC) {
                val track = queueManager.currentTrack
                val rawDur = ctrl.duration
                val durMs = when {
                    rawDur > 0L -> rawDur
                    track != null && track.durationSec > 0 -> track.durationSec * 1000L
                    else -> 1L
                }
                if (pv.seekBar.max != durMs.toInt()) {
                    pv.seekBar.max = durMs.toInt()
                }
                val durText = if (durMs > 1L) formatMs(durMs) else "0:00"
                if (pv.durationView.text != durText) {
                    pv.durationView.text = durText
                }

                val isReady = ctrl.playbackState == Player.STATE_READY
                val displayPos = seekController.resolveDisplayedPosition(
                    reportedPosMs = ctrl.currentPosition,
                    isReady = isReady,
                    nowMs = SystemClock.elapsedRealtime()
                )
                if (displayPos != null) {
                    val clamped = displayPos.coerceIn(0L, durMs)
                    if (pv.seekBar.progress != clamped.toInt()) {
                        pv.seekBar.progress = clamped.toInt()
                    }
                    val posText = formatMs(clamped)
                    if (pv.elapsedView.text != posText) {
                        pv.elapsedView.text = posText
                    }
                }
            }
            val nowElapsed = SystemClock.elapsedRealtime()
            if (lastSpeedSampleMs == 0L) {
                lastSpeedSampleMs = nowElapsed
                lastRxBytes = TrafficStats.getUidRxBytes(Process.myUid())
            } else if (nowElapsed - lastSpeedSampleMs >= 1000L) {
                val curRx = TrafficStats.getUidRxBytes(Process.myUid())
                val dtMs = (nowElapsed - lastSpeedSampleMs).coerceAtLeast(1L)
                val bps = if (curRx >= 0L && lastRxBytes >= 0L) {
                    val delta = (curRx - lastRxBytes).coerceAtLeast(0L)
                    (delta * 1000L) / dtMs
                } else 0L
                lastRxBytes = curRx
                lastSpeedSampleMs = nowElapsed
                lastSpeedText = PlayerUiRules.formatSpeedBps(bps)
                lastSpeedActive = bps > 0L
            }
            if (pv != null && activeTab == "player") {
                if (pv.speedView.text != lastSpeedText) {
                    pv.speedView.text = lastSpeedText
                }
                val targetAlpha = if (lastSpeedActive) 0.88f else 0.50f
                if (pv.speedView.alpha != targetAlpha) {
                    pv.speedView.alpha = targetAlpha
                }
            }
            if (activeTab == "video" && ::videoTabController.isInitialized) {
                videoTabController.onTick(nowElapsed, lastSpeedText, lastSpeedActive)
            }
            maybePeriodicSessionSave()
            uiHandler.postDelayed(this, 250L)
        }
    }

    private val vpnPermissionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == RESULT_OK && pendingSystemVpnStart) {
            pendingSystemVpnStart = false
            startSystemVpnTunnel()
        } else {
            pendingSystemVpnStart = false
            showUserError(UserFacingErrors.fromMessage("permission", ErrorContext.VPN_CONNECT))
        }
    }

    private val vlessFilePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val text = readTextFromUri(uri)
            if (text != null) importVlessInput(text) else showUserError(UserFacingErrors.vpnImport("file_read"))
        }
    }

    private val cookiesFilePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val text = readTextFromUri(uri)
            if (text != null) importCookiesText(text) else showUserError(UserFacingErrors.vpnImport("file_read"))
        }
    }

    private val voiceSearchLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val matches = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
        val spoken = matches?.firstOrNull()?.trim().orEmpty()
        if (spoken.isNotEmpty()) {
            searchQuery = spoken
            switchTab("search")
            performSearch(spoken)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = AppPrefs(this)
        tvDecipherer = TvJsDecipherer(
            context = applicationContext,
            httpClientProvider = { ytm.buildHttpClient() }
        )
        poTokenProvider = ru.charikov.ytmcar.ytm.PoTokenProvider(
            context = applicationContext,
            httpClientProvider = { ytm.buildHttpClient() }
        )
        ytm = YtmClient(
            cookieProvider = { prefs.ytmCookies },
            oauthTokenProvider = { prefs.ytmOAuthToken },
            tokenRefresher = { refreshOAuthIfNeeded() },
            decipherer = tvDecipherer,
            poTokenProvider = poTokenProvider
        )

        val videoClient = YtVideoClient(
            httpClientProvider = { ytm.buildHttpClient() },
            oauthTokenProvider = { prefs.ytmOAuthToken },
            tokenRefresher = { refreshOAuthIfNeeded() },
            decipherer = tvDecipherer,
            cookieProvider = { prefs.ytmCookies },
            poTokenProvider = poTokenProvider
        )
        val videoProgressStore = VideoProgressStore(
            readJson = { prefs.videoProgressJson },
            writeJson = { prefs.videoProgressJson = it }
        )
        videoTabController = VideoTabController(
            context = this,
            scope = lifecycleScope,
            prefs = prefs,
            ytm = ytm,
            videoClient = videoClient,
            progressStore = videoProgressStore,
            skinProvider = { currentSkin },
            isLandscapeProvider = { isLandscapeNow() },
            onToast = { toast(it) },
            onFullscreenChanged = { full -> setVideoFullscreenMode(full) },
            onRequestRebuild = { if (activeTab == "video") renderContent(animate = false) },
            ensureVpnReady = { ensureVpnReadyIfNeeded() },
            onLoginRequested = { openLoginSettings() },
            onUserError = { if (activeTab == "video") showUserError(it) },
            onDismissUserError = { if (activeTab == "video") dismissErrorBanner() }
        )
        libraryTab = GuestMode.initialLibraryTab(isLoggedIn())

        newReleasesRepo = NewReleasesRepository(
            client = ytm,
            readCache = { prefs.newReleasesCacheJson },
            writeCache = { prefs.newReleasesCacheJson = it },
            likedProvider = { prefs.likedTracks }
        )
        ratingStore.syncLikedTracks(prefs.likedTracks)
        queueManager.restoreSavedQueue(prefs.savedQueue, prefs.lastTrackIndex)
        restorePlaybackSession()
        networkRecovery = NetworkRecoveryManager(
            context = this,
            settleWindowMs = 1_800L,
            onNetworkLostUi = {
                VpnLogBuffer.append("[Recovery] Потеря сети")
                if (PlaybackModeCoordinator.activeMode == PlaybackMode.MUSIC && (isPlaying || isLoadingStream)) {
                    val curTrackId = queueManager.currentTrack?.videoId
                    val ctrl = mediaController
                    val mediaMatches = curTrackId != null && ctrl?.currentMediaItem?.mediaId == curTrackId
                    musicRecoveryPosMs = (if (mediaMatches) ctrl?.currentPosition else seekController.lastDisplayedPosMs)?.coerceAtLeast(0L) ?: 0L
                    musicRecoveryTrackId = curTrackId
                    musicNeedsRecovery = true
                }
            },
            onNetworkRecoveredUi = { reason ->
                handleNetworkRecovered(reason)
            }
        ).also { it.start() }
        currentSkin = SkinRepository.byIndex(prefs.skinIndex)
        currentBgColor = currentSkin.bg

        buildRootShell()
        PlaybackModeCoordinator.onCancelMusic = {
            runOnUiThread {
                playJob?.cancel()
                isLoadingStream = false
                isSwitchingTrack = false
                isPlaying = false
                musicNeedsRecovery = false
                musicRecoveryPosMs = 0L
                musicRecoveryTrackId = null
                // #11-E: a pending VPN-wait Play belongs to the cancelled music session.
                isWaitingVpnForPlay = false
                vpnPlayRequestGen++
                preserveMusicResumeAfterVideo()
                updatePlayPauseIconInPlace()
            }
        }
        PlaybackModeCoordinator.onCancelVideo = {
            runOnUiThread {
                if (::videoTabController.isInitialized) {
                    videoTabController.cancelForModeSwitch()
                }
            }
        }
        PlaybackService.onSkipNext = {
            runOnUiThread {
                when (PlaybackModeCoordinator.activeMode) {
                    PlaybackMode.MUSIC -> playNextTrack()
                    PlaybackMode.VIDEO -> if (::videoTabController.isInitialized) videoTabController.playNextVideo()
                    else -> {}
                }
            }
        }
        PlaybackService.onSkipPrev = {
            runOnUiThread {
                when (PlaybackModeCoordinator.activeMode) {
                    PlaybackMode.MUSIC -> playPrevTrack()
                    PlaybackMode.VIDEO -> if (::videoTabController.isInitialized) videoTabController.playPreviousVideo()
                    else -> {}
                }
            }
        }
        // v2.25: steering-wheel Previous decided by WheelPreviousPolicy in PlaybackService.
        PlaybackService.onWheelPreviousTrack = {
            runOnUiThread {
                when (PlaybackModeCoordinator.activeMode) {
                    PlaybackMode.MUSIC -> playPrevTrack(forcePrevious = true)
                    PlaybackMode.VIDEO -> if (::videoTabController.isInitialized) videoTabController.playPreviousVideo()
                    else -> {}
                }
            }
        }
        PlaybackService.onWheelSeekToStart = {
            runOnUiThread {
                if (PlaybackModeCoordinator.activeMode == PlaybackMode.MUSIC) {
                    seekController.onStopTracking(0L, SystemClock.elapsedRealtime())
                    playerViews?.let { pv ->
                        pv.seekBar.progress = 0
                        pv.elapsedView.text = "0:00"
                    }
                    mediaController?.seekTo(0)
                } else if (PlaybackModeCoordinator.activeMode == PlaybackMode.VIDEO) {
                    PlaybackService.exoPlayerInstance?.seekTo(0)
                }
            }
        }
        PlaybackService.selectedMusicTrackIdProvider = {
            if (PlaybackModeCoordinator.activeMode == PlaybackMode.MUSIC) queueManager.currentTrack?.videoId else null
        }
        PlaybackService.onExternalPauseRequested = {
            runOnUiThread {
                if (PlaybackModeCoordinator.activeMode != PlaybackMode.MUSIC) return@runOnUiThread
                // #11: steering-wheel / headset Pause counts even when the player was already paused.
                userPausedMusic = true
                musicNeedsRecovery = false
                isWaitingVpnForPlay = false
                vpnPlayRequestGen++
                updatePlayPauseIconInPlace()
            }
        }
        PlaybackService.onShouldAutoPlayMusic = { _ -> !userPausedMusic }
        PlaybackService.isMusicLoadingProvider = { isLoadingStream || isWaitingVpnForPlay }
        PlaybackService.isUserPausedProvider = { userPausedMusic }
        PlaybackService.onExternalPlayRequested = {
            runOnUiThread {
                if (PlaybackModeCoordinator.activeMode != PlaybackMode.MUSIC) return@runOnUiThread
                // #11-A: explicit Play (combined toggle, KEYCODE_MEDIA_PLAY, AVRCP onPlay) after a pause.
                userPausedMusic = false
                PlaybackService.clearExternalPauseSuppression()
                musicNeedsRecovery = false
                val ctrl = mediaController
                val selectedId = queueManager.currentTrack?.videoId
                val playerHasSelected = ctrl != null && selectedId != null &&
                    ctrl.mediaItemCount > 0 && ctrl.currentMediaItem?.mediaId == selectedId
                if (isLoadingStream) {
                    // Selected track is still being resolved; it will start because the pause was cleared.
                    updatePlayPauseIconInPlace()
                    return@runOnUiThread
                }
                if (ctrl != null && playerHasSelected) {
                    if (ctrl.playWhenReady) {
                        updatePlayPauseIconInPlace()
                        return@runOnUiThread
                    }
                    if (!XrayManager.isRunning && hasAnyConfiguredVpn()) {
                        isWaitingVpnForPlay = true
                        val reqGen = ++vpnPlayRequestGen
                        val epochAtRequest = currentMusicEpoch
                        updatePlayPauseIconInPlace()
                        ensureVpnReadyIfNeeded {
                            if (reqGen != vpnPlayRequestGen) return@ensureVpnReadyIfNeeded
                            isWaitingVpnForPlay = false
                            if (userPausedMusic) return@ensureVpnReadyIfNeeded
                            if (PlaybackModeCoordinator.activeMode != PlaybackMode.MUSIC) return@ensureVpnReadyIfNeeded
                            if (epochAtRequest != currentMusicEpoch) return@ensureVpnReadyIfNeeded
                            playControllerDirectly(ctrl)
                            isPlaying = true
                            updatePlayPauseIconInPlace()
                        }
                        return@runOnUiThread
                    }
                    playControllerDirectly(ctrl)
                    isPlaying = true
                } else if (queueManager.isNotEmpty) {
                    // Nothing prepared for the selected track (e.g. Play cancelled while waiting for VPN).
                    playTrackAt(
                        queueManager.currentIndex.coerceAtLeast(0),
                        keepWave = ModeSwitcherRules.shouldKeepGeneratedModeOnPlay(playlistReturn.mode)
                    )
                }
                updatePlayPauseIconInPlace()
            }
        }
        connectMediaSession()
        XrayManager.onUnexpectedExit = {
            // R4-F1: SystemVpnService tears down its own TUN via its own XrayManager
            // listener, independent of this Activity (which may be finishing/destroyed).
            // This callback only keeps the UI in sync while the Activity is alive.
            val exitGen = XrayManager.currentEngineGeneration()
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                // #10: Stale exit from an older engine must not tear down or overwrite a newer VPN.
                if (XrayManager.isRunning || XrayManager.currentEngineGeneration() != exitGen) return@runOnUiThread
                // Native child died after a successful start: drop the 0.0.0.0/0 TUN
                // so system traffic is not forwarded into dead 127.0.0.1:10808.
                if (SystemVpnService.isSystemVpnActive) {
                    stopSystemVpnTunnel()
                }
                vlessLatencyMs = 0
                vlessStatusText = "Выкл"
                refreshTabPreserveScroll("settings")
            }
        }
        renderAll()

        // Only automatically show on a fresh install or resume an unfinished wizard.
        // Existing installations keep all preferences and can open it from Settings.
        if (shouldShowSetupWizardOnLaunch()) {
            rootLayout.post { if (!isFinishing && !isDestroyed) showSetupWizard() }
        }

        if (prefs.autoStartMusic) {
            runAutoStartSequence()
        } else if (sessionRestored) {
            loadCoverForCurrent(playRequestId.incrementAndGet())
            if (prefs.likedTracks.size <= 200 && (prefs.ytmOAuthToken.isNotBlank() || prefs.ytmCookies.isNotBlank())) {
                refreshFullLikedLibraryQuietly()
            }
        } else if ((queueManager.isEmpty || queueManager.size < 20) && (prefs.ytmOAuthToken.isNotBlank() || prefs.ytmCookies.isNotBlank())) {
            loadLibraryAndPlay(autoPlay = false)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        contentContainer.post {
            if (activeTab == "player" && isLandscapeNow() != lastRenderedPlayerLandscape) {
                renderContent(animate = false)
            } else if (activeTab == "video") {
                renderContent(animate = false)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (activeTab == "video" && ::videoTabController.isInitialized) {
            videoTabController.onVideoTabShown()
        }
    }

    override fun onStop() {
        if (::videoTabController.isInitialized) {
            // Detach video surface so audio continues seamlessly in the background (no PiP)
            videoTabController.detachSurfaceForBackground()
        }
        super.onStop()
        savePlaybackSession()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (activeTab == "video" && ::videoTabController.isInitialized && videoTabController.handleBackPressed()) {
            return
        }
        super.onBackPressed()
    }

    private fun setVideoFullscreenMode(full: Boolean) {
        // App-window fullscreen only: never hide Android status bar or car head-unit side docks/menus.
        bottomNav.visibility = if (full) View.GONE else View.VISIBLE
        if (!full) {
            ViewCompat.requestApplyInsets(rootLayout)
        }
    }

    /**
     * Some Android 9 head units deliver steering-wheel keys straight to the focused Activity
     * instead of the MediaSession. Use the same Next / Previous policy; PlaybackService drops
     * duplicate deliveries of the same press.
     */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val code = event.keyCode
        if (code == android.view.KeyEvent.KEYCODE_MEDIA_NEXT || code == android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
            if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (code == android.view.KeyEvent.KEYCODE_MEDIA_NEXT) {
                    PlaybackService.handleWheelNext("activity")
                } else {
                    PlaybackService.handleWheelPrevious("activity")
                }
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() {
        super.onResume()
        uiHandler.removeCallbacks(progressTicker)
        uiHandler.post(progressTicker)
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(progressTicker)
    }

    override fun onDestroy() {
        setupWizard?.dismiss()
        setupWizard = null
        bgAnimator?.cancel()
        if (::videoTabController.isInitialized) {
            videoTabController.onDestroy()
        }
        PlaybackModeCoordinator.onCancelMusic = null
        PlaybackModeCoordinator.onCancelVideo = null
        PlaybackService.onSkipNext = null
        PlaybackService.onSkipPrev = null
        PlaybackService.onWheelPreviousTrack = null
        PlaybackService.onWheelSeekToStart = null
        PlaybackService.selectedMusicTrackIdProvider = null
        PlaybackService.onExternalPauseRequested = null
        PlaybackService.onExternalPlayRequested = null
        PlaybackService.isMusicLoadingProvider = null
        PlaybackService.isUserPausedProvider = null
        PlaybackService.onShouldAutoPlayMusic = null
        VpnLogBuffer.onChanged = null
        XrayManager.onUnexpectedExit = null
        playJob?.cancel()
        prefetchJob?.cancel()
        coverLoadJob?.cancel()
        devicePollJob?.cancel()
        uiHandler.removeCallbacksAndMessages(null)
        networkRecovery?.stop()
        networkRecovery = null
        recoveryJob?.cancel()
        wifiQrDialog?.dismiss()
        wifiQrDialog = null
        stopWifiConfigServer()
        poTokenProvider?.close()
        poTokenProvider = null
        if (::tvDecipherer.isInitialized) {
            tvDecipherer.close()
        }
        savePlaybackSession()
        controllerFuture?.let { MediaController.releaseFuture(it) }
        super.onDestroy()
    }

    private fun buildRootShell() {
        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        contentContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                val newW = right - left
                val newH = bottom - top
                val oldW = oldRight - oldLeft
                val oldH = oldBottom - oldTop
                if ((newW != oldW || newH != oldH) && newW > 0 && newH > 0 && activeTab == "player") {
                    val nowLand = PlayerUiRules.isLandscapeLayout(newW, newH)
                    if (lastRenderedPlayerLandscape != null && nowLand != lastRenderedPlayerLandscape) {
                        post {
                            if (activeTab == "player" && isLandscapeNow() != lastRenderedPlayerLandscape) {
                                renderContent(animate = false)
                            }
                        }
                    }
                }
            }
        }
        bottomNav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }
        rootLayout.addView(contentContainer)
        rootLayout.addView(bottomNav)
        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            // Keep content clear of status bar AND left/right camera cutouts in landscape.
            rootLayout.setPadding(bars.left, bars.top, bars.right, 0)
            bottomNav.setPadding(dp(4), dp(8), dp(4), dp(10) + bars.bottom)
            insets
        }
        setContentView(rootLayout)
    }

    private fun isLandscapeNow(): Boolean {
        val w = when {
            contentContainer.width > 0 -> contentContainer.width
            rootLayout.width > 0 -> rootLayout.width
            else -> resources.displayMetrics.widthPixels
        }
        val h = when {
            contentContainer.height > 0 -> contentContainer.height
            rootLayout.height > 0 -> rootLayout.height
            else -> resources.displayMetrics.heightPixels
        }
        return PlayerUiRules.isLandscapeLayout(w, h)
    }

    private fun connectMediaSession() {
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        controllerFuture = future
        future.addListener({
            try {
                val ctrl = future.get()
                mediaController = ctrl
                syncAudioSettingsToService()
                ctrl.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(playing: Boolean) {
                        if (PlaybackModeCoordinator.activeMode != PlaybackMode.MUSIC) return
                        if (playing) {
                            isSwitchingTrack = false
                            isLoadingStream = false
                            musicNeedsRecovery = false
                            vpnFailover.recordSuccess()
                        }
                        isPlaying = playing
                        updatePlayPauseIconInPlace()
                    }

                    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                        if (PlaybackModeCoordinator.activeMode != PlaybackMode.MUSIC) return
                        // #11: pause from media buttons / steering wheel / notification is a user pause too
                        // (audio-focus pauses have a different reason and keep auto-resume).
                        if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
                            if (ignoreInternalPauseIntent) {
                                // Programmatic pause issued by playTrackAt while switching tracks.
                                ignoreInternalPauseIntent = false
                            } else if (PlaybackService.isTechnicalFocusPause()) {
                                // P1: pause caused by a transient navigator focus loss is not a manual Pause.
                            } else {
                                // #11: steering-wheel / media-button pause counts even during a track switch.
                                userPausedMusic = true
                                musicNeedsRecovery = false
                            }
                        } else if (playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
                            ignoreInternalPauseIntent = false
                            userPausedMusic = false
                        }
                        updatePlayPauseIconInPlace()
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (PlaybackModeCoordinator.activeMode != PlaybackMode.MUSIC) return
                        // #11: a manual pause must not be undone by fallback playback after an error.
                        if (userPausedMusic) {
                            isLoadingStream = false
                            isSwitchingTrack = false
                            isPlaying = false
                            musicNeedsRecovery = false
                            updatePlayPauseIconInPlace()
                            return
                        }
                        val failedCand = currentStreamCandidates.getOrNull(currentCandidateIndex)
                        val httpCode = findHttpResponseCode(error)
                        val curFallbackId = currentTrackForFallback?.videoId
                        val mediaMatches = curFallbackId != null && mediaController?.currentMediaItem?.mediaId == curFallbackId
                        val savedPos = (if (mediaMatches) mediaController?.currentPosition else seekController.lastDisplayedPosMs)?.coerceAtLeast(0L) ?: 0L
                        val rememberedPos = if (curFallbackId != null && curFallbackId == lastMusicTrackId) lastMusicPositionMs else 0L
                        val prevRecoveryPos = if (curFallbackId != null && curFallbackId == musicRecoveryTrackId) musicRecoveryPosMs else 0L
                        val fallbackStartMs = maxOf(savedPos, musicStartPositionMs, rememberedPos, prevRecoveryPos)
                        if (fallbackStartMs > 0L) {
                            musicRecoveryPosMs = fallbackStartMs
                            musicRecoveryTrackId = curFallbackId
                        }
                        musicNeedsRecovery = true
                        val isAuthOrForbidden = httpCode == 401 || httpCode == 403 || httpCode == 410
                        val track = currentTrackForFallback
                        if (isAuthOrForbidden && track != null) {
                            // A stale error from the previous item while the new track is still resolving.
                            if (currentStreamCandidates.isEmpty() && isLoadingStream) return
                            val recovery = PlaybackService.musicRecovery.next(httpCode, failedCand?.clientName, fallbackStartMs)
                            if (recovery != null) {
                                failedCand?.clientName?.let { cn ->
                                    ytm.markClientFailed(cn)
                                    failedClientsForCurrentTrack.add(YtmClient.baseClientName(cn))
                                }
                                if (failedCand?.clientName?.startsWith("TVHTML5") == true) tvDecipherer.invalidate()
                                if (!isLoggedIn()) ytm.invalidateGuestPoToken()
                                currentPlayUsedCache = false
                                streamPrefetchCache.invalidate(track.videoId)
                                val retryReqId = playRequestId.get()
                                isLoadingStream = true
                                updatePlayPauseIconInPlace()
                                android.util.Log.i("StreamRecovery", "music attempt " + recovery.number + " HTTP " + httpCode + " excluded=" + recovery.excludedClients)
                                playJob?.cancel()
                                playJob = lifecycleScope.launch {
                                    var fresh = ytm.resolveStreamCandidates(track.videoId, forceProbe = true, excludedClients = recovery.excludedClients).getOrNull().orEmpty()
                                    if (fresh.isEmpty() && recovery.number == 1 && isLoggedIn() && playRequestId.get() == retryReqId) {
                                        fresh = ytm.resolveStreamCandidates(track.videoId, forceProbe = true).getOrNull().orEmpty()
                                    }
                                    if (playRequestId.get() != retryReqId) return@launch
                                    if (fresh.isNotEmpty()) {
                                        streamPrefetchCache.put(track.videoId, fresh)
                                        currentStreamCandidates = fresh
                                        currentCandidateIndex = 0
                                        prepareAndPlayCandidate(track, fresh[0], startPositionMs = recovery.resumePosMs)
                                    } else {
                                        isLoadingStream = false
                                        isSwitchingTrack = false
                                        isPlaying = false
                                        VpnLogBuffer.append("Playback error HTTP " + httpCode)
                                        showUserError(PlaybackService.describePlaybackError(error, httpCode, error.errorCodeName, isLoggedIn()), fromPlayback = true)
                                        updatePlayPauseIconInPlace()
                                    }
                                }
                                return
                            }
                            isLoadingStream = false
                            isSwitchingTrack = false
                            isPlaying = false
                            VpnLogBuffer.append("Playback error HTTP " + httpCode + (failedCand?.let { " (" + it.clientName + ")" } ?: ""))
                            showUserError(PlaybackService.describePlaybackError(error, httpCode, error.errorCodeName, isLoggedIn()), fromPlayback = true)
                            updatePlayPauseIconInPlace()
                            return
                        }
                        // Try another verified format from the current list first (e.g. second TVHTML5 itag=140/250/774
                        // when itag=251 hits a transient CDN 403); once a client has no remaining candidates, exclude it
                        // and re-resolve via the remaining Innertube clients.
                        var nextIdx = currentCandidateIndex + 1
                        while (nextIdx < currentStreamCandidates.size &&
                            YtmClient.baseClientName(currentStreamCandidates[nextIdx].clientName) in failedClientsForCurrentTrack
                        ) {
                            nextIdx++
                        }
                        val failedBase = failedCand?.clientName?.let { YtmClient.baseClientName(it) }
                        val nextSameClient = nextIdx < currentStreamCandidates.size &&
                            failedBase != null &&
                            YtmClient.baseClientName(currentStreamCandidates[nextIdx].clientName) == failedBase
                        if (isAuthOrForbidden && !nextSameClient) {
                            failedCand?.clientName?.let { cn ->
                                ytm.markClientFailed(cn)
                                failedClientsForCurrentTrack.add(YtmClient.baseClientName(cn))
                            }
                            if (failedCand?.clientName == "TVHTML5") {
                                tvDecipherer.invalidate()
                            }
                            currentTrackForFallback?.videoId?.let { streamPrefetchCache.invalidate(it) }
                        }
                        if (track != null && nextIdx < currentStreamCandidates.size) {
                            currentCandidateIndex = nextIdx
                            val nextCand = currentStreamCandidates[nextIdx]
                            prepareAndPlayCandidate(track, nextCand, startPositionMs = fallbackStartMs)
                            return
                        }
                        // Re-resolve using remaining non-excluded Innertube clients (or once fresh if cache was stale)
                        val remainingClients = YtmClient.orderedStreamClients(
                            lastWorking = ytm.lastWorkingClient,
                            hasTvAuth = prefs.ytmOAuthToken.isNotBlank(),
                            excludedClients = failedClientsForCurrentTrack
                        )
                        if (track != null && (currentPlayUsedCache || (isAuthOrForbidden && remainingClients.isNotEmpty()))) {
                            currentPlayUsedCache = false
                            streamPrefetchCache.invalidate(track.videoId)
                            val excludedSnapshot = failedClientsForCurrentTrack.toSet()
                            val retryReqId = playRequestId.get()
                            playJob?.cancel()
                            playJob = lifecycleScope.launch {
                                val fresh = ytm.resolveStreamCandidates(
                                    track.videoId,
                                    forceProbe = true,
                                    excludedClients = excludedSnapshot
                                ).getOrNull().orEmpty()
                                if (playRequestId.get() != retryReqId) return@launch
                                if (fresh.isNotEmpty()) {
                                    streamPrefetchCache.put(track.videoId, fresh)
                                    currentStreamCandidates = fresh
                                    currentCandidateIndex = 0
                                    prepareAndPlayCandidate(track, fresh[0], startPositionMs = fallbackStartMs)
                                } else {
                                    isLoadingStream = false
                                    isSwitchingTrack = false
                                    isPlaying = false
                                    val detail = if (httpCode != null) {
                                        "HTTP " + httpCode + (failedCand?.let { " (" + it.clientName + ")" } ?: "")
                                    } else {
                                        error.errorCodeName + (failedCand?.let { " (" + it.clientName + ")" } ?: "")
                                    }
                                    VpnLogBuffer.append("Playback error " + detail)
                                    showUserError(PlaybackService.describePlaybackError(error, httpCode, error.errorCodeName, isLoggedIn()), fromPlayback = true)
                                    updatePlayPauseIconInPlace()
                                }
                            }
                            return
                        }
                        isLoadingStream = false
                        isSwitchingTrack = false
                        isPlaying = false
                        val detail = if (httpCode != null) {
                            "HTTP " + httpCode + (failedCand?.let { " (" + it.clientName + ")" } ?: "")
                        } else {
                            error.errorCodeName + (failedCand?.let { " (" + it.clientName + ")" } ?: "")
                        }
                        VpnLogBuffer.append("Playback error " + detail)
                        showUserError(PlaybackService.describePlaybackError(error, httpCode, error.errorCodeName, isLoggedIn()), fromPlayback = true)
                        updatePlayPauseIconInPlace()
                    }

                    override fun onPlaybackStateChanged(state: Int) {
                        if (PlaybackModeCoordinator.activeMode != PlaybackMode.MUSIC) return
                        if (state == Player.STATE_READY) {
                            isSwitchingTrack = false
                            isLoadingStream = false
                            ensureWaveAutoStarted(ctrl)
                        } else if (state == Player.STATE_ENDED && !isSwitchingTrack) {
                            isLoadingStream = false
                            if (queueManager.repeatMode == RepeatMode.ONE) {
                                ctrl.seekTo(0)
                                ctrl.play()
                            } else {
                                if (trackWave.active) {
                                    queueManager.currentTrack?.let { ended ->
                                        trackWave.onPositiveListen(ended, 1L, 1L, completed = true, liked = false)
                                    }
                                }
                                playNextTrack(fromUser = false)
                            }
                        }
                        updatePlayPauseIconInPlace()
                    }
                })
                pendingMediaItem?.let { pending ->
                    pendingMediaItem = null
                    if (PlaybackModeCoordinator.activeMode == PlaybackMode.MUSIC) {
                        ctrl.setMediaItem(pending)
                        ctrl.prepare()
                        if (!userPausedMusic) {
                            ctrl.play()
                        }
                    }
                }
                updatePlayPauseIconInPlace()
            } catch (_: Exception) {}
        }, ContextCompat.getMainExecutor(this))
    }

    private fun startWifiConfigServer(): WifiConfigServer {
        stopWifiConfigServer()
        val gen = ++wifiServerGen
        val server = WifiConfigServer(
            port = 8787,
            onVlessReceived = { payload ->
                runOnUiThread {
                    if (!isDestroyed && !isFinishing && wifiServerGen == gen && wifiServer != null) {
                        importVlessInput(payload)
                    }
                }
            },
            onCookiesReceived = { cookies ->
                runOnUiThread {
                    if (!isDestroyed && !isFinishing && wifiServerGen == gen && wifiServer != null) {
                        importCookiesText(cookies)
                    }
                }
            }
        )
        server.start()
        wifiServer = server
        return server
    }

    private fun stopWifiConfigServer(expectedServer: WifiConfigServer? = null) {
        if (expectedServer != null && wifiServer !== expectedServer) return
        wifiServerGen++
        wifiServer?.stop()
        wifiServer = null
    }

    private fun showWifiQrDialog() {
        wifiQrDialog?.dismiss()
        val server = startWifiConfigServer()
        val wifiUrl = server.getLocalUrl()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(18), dp(14), dp(18), dp(10))
            setBackgroundColor(currentSkin.surface)
        }
        box.addView(ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(220), dp(220))
            setImageBitmap(QrGenerator.generate(wifiUrl, 400))
        })
        box.addView(TextView(this).apply {
            text = wifiUrl
            setTextColor(currentSkin.accent)
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12.5f))
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(6))
        })
        box.addView(TextView(this).apply {
            text = "Отсканируйте QR телефоном в той же сети Wi-Fi, чтобы отправить vless://, подписку или cookies.txt. Сервер автоматически выключится при закрытии окна."
            setTextColor(currentSkin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
            gravity = Gravity.CENTER
        })
        val dlg = AlertDialog.Builder(this)
            .setTitle("Передача с телефона по Wi-Fi")
            .setView(box)
            .setNegativeButton("Закрыть") { d, _ -> d.dismiss() }
            .create()
        dlg.setOnDismissListener {
            if (wifiQrDialog === dlg) wifiQrDialog = null
            stopWifiConfigServer(expectedServer = server)
        }
        wifiQrDialog = dlg
        dlg.show()
    }

    private fun runAutoStartSequence() {
        val startReqId = playRequestId.get()
        val authGenAtStart = authSessionGeneration.get()
        lifecycleScope.launch {
            if (!XrayManager.isRunning && hasAnyConfiguredVpn()) {
                ensureVpnReadyIfNeeded()
                if (XrayManager.isRunning) {
                    delay(500)
                }
            }
            if (hasUserTakenOverPlayback(startReqId)) return@launch
            if (queueManager.isEmpty) {
                val remoteFetch = if (prefs.ytmOAuthToken.isNotBlank() || prefs.ytmCookies.isNotBlank()) {
                    ytm.getLibraryDetailed("FEmusic_liked_videos").getOrNull()
                } else null
                val remoteLiked = remoteFetch?.items.orEmpty()
                if (remoteLiked.isNotEmpty() && authGenAtStart == authSessionGeneration.get() &&
                    !hasUserTakenOverPlayback(startReqId)
                ) {
                    // #23: a partial fetch never wipes the cached likes.
                    val merged = ru.charikov.ytmcar.player.LibraryCachePolicy.mergeLikedCache(
                        prefs.likedTracks, remoteLiked, remoteFetch?.complete == true
                    ) { it.videoId }
                    libraryTracks = merged
                    libraryByTab["Понравившиеся"] = merged
                    prefs.likedTracks = merged
                    ratingStore.syncLikedTracks(merged)
                }
                if (hasUserTakenOverPlayback(startReqId) || queueManager.isNotEmpty) return@launch
                val liked = if (prefs.likedTracks.isNotEmpty()) prefs.likedTracks else remoteLiked
                if (liked.isNotEmpty()) {
                    queueManager.setQueueAndSelect(liked, 0)
                    prefs.savedQueue = queueManager.tracks
                } else {
                    val res = ytm.search("synthwave night drive", "Треки")
                    if (hasUserTakenOverPlayback(startReqId) || queueManager.isNotEmpty) return@launch
                    res.getOrNull()?.take(15)?.let { found ->
                        if (found.isNotEmpty()) {
                            queueManager.setQueueAndSelect(found, 0)
                            // #24: autostart search fallback is a search queue, not «Мои треки».
                            queueOrigin = ru.charikov.ytmcar.player.QueueOrigin.SEARCH
                            prefs.savedQueue = queueManager.tracks
                        }
                    }
                }
            } else if (prefs.likedTracks.size <= 200 && (prefs.ytmOAuthToken.isNotBlank() || prefs.ytmCookies.isNotBlank())) {
                refreshFullLikedLibraryQuietly()
            }
            if (hasUserTakenOverPlayback(startReqId)) return@launch
            if (queueManager.isNotEmpty) {
                playTrackAt(queueManager.currentIndex.coerceAtLeast(0), keepWave = playlistReturn.mode != MusicSourceMode.LIBRARY)
            }
        }
    }

    private fun hasUserTakenOverPlayback(startReqId: Long): Boolean {
        return PlaybackModeCoordinator.activeMode == PlaybackMode.VIDEO ||
            activeTab == "video" ||
            isPlaying ||
            isLoadingStream ||
            playRequestId.get() != startReqId ||
            // #16: a manual pause is an explicit user decision, even at queue index 0.
            userPausedMusic
    }

    /**
     * #23: applies a library fetch to the local liked cache. A PARTIAL fetch (a continuation page
     * failed, page cap hit, non-paginated fallback) never deletes cached likes; only a COMPLETE
     * fetch replaces the cache and re-syncs ratings. Returns the resulting cached list.
     */
    private fun applyLikedLibraryFetch(fetch: ru.charikov.ytmcar.ytm.LibraryFetch?): List<YtmTrack> {
        val items = fetch?.items.orEmpty()
        if (items.isEmpty()) return prefs.likedTracks
        val merged = ru.charikov.ytmcar.player.LibraryCachePolicy.mergeLikedCache(
            prefs.likedTracks, items, fetch?.complete == true
        ) { it.videoId }
        libraryTracks = merged
        libraryByTab["Понравившиеся"] = merged
        prefs.likedTracks = merged
        ratingStore.syncLikedTracks(merged)
        return merged
    }

    private fun applySkinColorsSmoothly(newSkin: CarSkin, animate: Boolean) {
        currentSkin = newSkin
        if (animate && currentBgColor != newSkin.bg) {
            bgAnimator?.cancel()
            val startCol = currentBgColor
            val endCol = newSkin.bg
            bgAnimator = ValueAnimator.ofArgb(startCol, endCol).apply {
                duration = 300L
                addUpdateListener { anim ->
                    val c = anim.animatedValue as Int
                    currentBgColor = c
                    rootLayout.setBackgroundColor(c)
                    window.statusBarColor = c
                    window.navigationBarColor = c
                }
                start()
            }
        } else {
            bgAnimator?.cancel()
            currentBgColor = newSkin.bg
            rootLayout.setBackgroundColor(newSkin.bg)
            window.statusBarColor = newSkin.bg
            window.navigationBarColor = newSkin.bg
        }
        renderBottomNav()
        updatePlayerThemeInPlace()
    }

    private fun renderAll() {
        val baseSkin = SkinRepository.byIndex(prefs.skinIndex)
        val computed = SkinRepository.dynamicFromBitmap(baseSkin, currentCoverBitmap)
        applySkinColorsSmoothly(computed, animate = false)
        renderContent(animate = false)
    }

    private fun switchTab(tabId: String, force: Boolean = false) {
        hideKeyboard()
        if (!force && activeTab == tabId) return
        if (activeTab == "video" && tabId != "video") {
            setVideoFullscreenMode(false)
        }
        if (::videoTabController.isInitialized &&
            ru.charikov.ytmcar.video.VideoTabLeaveRules.shouldUnloadVideoForMusicTab(
                fromTab = activeTab,
                toTab = tabId,
                activeModeIsVideo = PlaybackModeCoordinator.activeMode == PlaybackMode.VIDEO
            )
        ) {
            videoTabController.unloadVideoForMusicTab()
            preserveMusicResumeAfterVideo()
        }
        if (activeTab != tabId) dismissErrorBanner()
        if (tabId != "settings") reloginOffered = false
        activeTab = tabId
        renderBottomNav()
        if (tabId == "library") {
            loadLibraryTab(animate = true)
        } else {
            if (tabId == "video" && ::videoTabController.isInitialized) {
                videoTabController.ensureInitialLoad()
            }
            renderContent(animate = true)
            if (tabId == "video" && ::videoTabController.isInitialized) {
                videoTabController.onVideoTabShown()
            }
        }
    }

    private fun refreshTabPreserveScroll(targetTab: String) {
        if (activeTab != targetTab) return
        val existingScroll = contentContainer.getChildAt(0) as? ScrollView
        val savedY = existingScroll?.scrollY ?: 0
        if (targetTab == "library") rememberLibraryScroll()
        if (targetTab == "queue") rememberQueueScroll()
        renderContent(animate = false)
        val newScroll = contentContainer.getChildAt(0) as? ScrollView
        if (newScroll != null && savedY > 0) {
            newScroll.post { newScroll.scrollTo(0, savedY) }
        }
    }

    private fun renderBottomNav() {
        bottomNav.removeAllViews()
        bottomNav.setBackgroundColor(currentSkin.surface)
        val items = listOf(
            Triple("player", "Музыка", R.drawable.ic_ios_music),
            Triple("video", "Видео", R.drawable.ic_ios_video),
            Triple("search", "Поиск", R.drawable.ic_ios_search),
            Triple("library", "Медиатека", R.drawable.ic_ios_library),
            Triple("queue", "Очередь", R.drawable.ic_ios_queue),
            Triple("settings", "Настройки", R.drawable.ic_ios_settings)
        )
        for ((id, title, iconRes) in items) {
            val active = activeTab == id
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(2), dp(4), dp(2), dp(4))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                val iv = ImageView(context).apply {
                    setImageResource(iconRes)
                    imageTintList = ColorStateList.valueOf(if (active) currentSkin.accent else currentSkin.textMuted)
                    layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                    }
                }
                val tv = TextView(context).apply {
                    text = title
                    gravity = Gravity.CENTER_HORIZONTAL
                    setTextColor(if (active) currentSkin.accent else currentSkin.textMuted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(9.5f))
                    setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
                    setPadding(0, dp(3), 0, 0)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                }
                addView(iv)
                addView(tv)
                setOnClickListener { switchTab(id) }
            }
            bottomNav.addView(item)
        }
    }

    private fun renderContent(animate: Boolean = false) {
        contentContainer.removeAllViews()
        playerViews = null
        settingsAuthCard = null
        quickJsDiagnosticText = null
        val view = when (activeTab) {
            "video" -> videoTabController.buildView()
            "search" -> buildSearchView()
            "library" -> buildLibraryView()
            "queue" -> buildQueueView()
            "settings" -> buildSettingsView()
            else -> buildPlayerView()
        }
        contentContainer.addView(view)
        errorBannerView?.let { banner ->
            (banner.parent as? ViewGroup)?.removeView(banner)
            contentContainer.addView(banner)
        }
        if (animate) {
            view.alpha = 0f
            view.animate().alpha(1f).setDuration(150L).start()
        }
    }

    // ==================== 1. PLAYER TAB ====================
    private fun shouldShowPauseNow(): Boolean {
        if (PlaybackModeCoordinator.activeMode != PlaybackMode.MUSIC) return false
        // #11: a Play that is waiting for VPN is an active start intent, so the button shows Pause
        // and the next tap cancels it instead of starting another Play.
        if (isWaitingVpnForPlay) return true
        // #11-C: an explicit Pause wins over the technical loading state.
        if (userPausedMusic) return false
        val ctrl = mediaController
        val pwr = ctrl?.playWhenReady ?: isPlaying
        val state = ctrl?.playbackState ?: if (isPlaying) Player.STATE_READY else Player.STATE_IDLE
        return PlayerUiRules.shouldShowPauseIcon(
            isLoadingStream = isLoadingStream,
            playWhenReady = pwr,
            playbackState = state
        )
    }

    private fun buildPlayerView(): View {
        val landscape = isLandscapeNow()
        lastRenderedPlayerLandscape = landscape
        return if (landscape) buildLandscapePlayerView() else buildPortraitPlayerView()
    }

    private fun createSharedSeekBar(): SeekBar {
        return SeekBar(this).apply {
            progressTintList = ColorStateList.valueOf(currentSkin.accent)
            thumbTintList = ColorStateList.valueOf(currentSkin.accent)
            progressBackgroundTintList = ColorStateList.valueOf(currentSkin.surface2)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val posMs = seekController.onUserProgressChanged(progress.toLong())
                        playerViews?.elapsedView?.text = formatMs(posMs)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {
                    seekController.onStartTracking()
                }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    if (PlaybackModeCoordinator.activeMode != PlaybackMode.MUSIC) return
                    val targetMs = sb?.progress?.toLong() ?: return
                    val pinned = seekController.onStopTracking(targetMs, SystemClock.elapsedRealtime())
                    playerViews?.elapsedView?.text = formatMs(pinned)
                    pendingMusicResume.clear()
                    restoredPositionMs = 0L
                    mediaController?.seekTo(pinned)
                }
            })
        }
    }

    private fun createSpeedBadgeView(): TextView {
        return TextView(this).apply {
            text = lastSpeedText
            setTextColor(currentSkin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(10.5f))
            typeface = Typeface.MONOSPACE
            alpha = if (lastSpeedActive) 0.88f else 0.50f
            setPadding(dp(6), dp(2), dp(6), dp(2))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply {
                marginEnd = dp(10)
                bottomMargin = dp(2)
            }
        }
    }

    private fun buildLandscapePlayerView(): View {
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val totalWidthPx = if (contentContainer.width > 0) contentContainer.width else resources.displayMetrics.widthPixels
        val totalWidthDp = (totalWidthPx / density).toInt()
        val rightColWidthDp = (totalWidthDp * 0.57f).toInt()

        val smallBtnDp: Int
        val midBtnDp: Int
        val playBtnDp: Int
        val gapDp: Int
        val seekInsetDp: Int
        when {
            rightColWidthDp < 360 -> {
                smallBtnDp = 32; midBtnDp = 38; playBtnDp = 48; gapDp = 4; seekInsetDp = 36
            }
            rightColWidthDp < 470 -> {
                smallBtnDp = 40; midBtnDp = 46; playBtnDp = 56; gapDp = 6; seekInsetDp = 42
            }
            else -> {
                smallBtnDp = 48; midBtnDp = 54; playBtnDp = 64; gapDp = 10; seekInsetDp = 48
            }
        }

        val track = queueManager.currentTrack
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }

        // Left Column (~43% width): Big crisp 1:1 square album cover
        val leftCol = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.43f)
            setPadding(dp(4), dp(4), dp(8), dp(4))
        }
        val cover = SquareImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER)
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = cardBg(currentSkin.surface2, currentSkin.border, currentSkin.radiusDp)
            outlineProvider = ViewOutlineProvider.BACKGROUND
            clipToOutline = true
        }
        applyCoverBitmapToView(cover, currentCoverBitmap, animate = false)
        attachCoverGestures(cover)
        leftCol.addView(cover)
        outer.addView(leftCol)

        // Right Column (~57% width): Title/Artist + SeekBar + Controls + Compact Up Next
        val rightCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.57f)
            setPadding(dp(14), dp(4), dp(4), dp(2))
        }
        // Upper block (title..controls) takes remaining height; «Далее в очереди» keeps its full card height.
        val rightTop = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        val tvTitle = TextView(this).apply {
            text = track?.title ?: "Выберите трек в поиске"
            setTextColor(currentSkin.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(if (rightColWidthDp < 360) 17f else 21f))
            setTypeface(null, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val tvArtist = TextView(this).apply {
            text = formatTrackSubtitle(track)
            setTextColor(currentSkin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(if (rightColWidthDp < 360) 12.5f else 14f))
            setPadding(0, dp(3), 0, dp(6))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val guestLoginBtn = if (GuestMode.showPlayerLoginButton(prefs.ytmOAuthToken, prefs.ytmCookies)) createPlayerLoginBtn() else null
        if (guestLoginBtn != null) {
            val titleRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            titleCol.addView(tvTitle)
            titleCol.addView(tvArtist)
            titleRow.addView(titleCol)
            titleRow.addView(spaceH(10))
            titleRow.addView(guestLoginBtn)
            rightTop.addView(titleRow)
        } else {
            rightTop.addView(tvTitle)
            rightTop.addView(tvArtist)
        }

        // Seek bar with generous ~10 mm horizontal inset
        val seekWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(seekInsetDp), dp(8), dp(seekInsetDp), dp(4))
        }
        val seek = createSharedSeekBar()
        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(2), dp(4), 0)
        }
        val tvPos = TextView(this).apply {
            text = formatMs(seekController.lastDisplayedPosMs)
            setTextColor(currentSkin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(11.5f))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvDur = TextView(this).apply {
            text = if (track != null && track.durationSec > 0) formatSec(track.durationSec) else "0:00"
            setTextColor(currentSkin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(11.5f))
            gravity = Gravity.END
        }
        timeRow.addView(tvPos)
        timeRow.addView(tvDur)
        seekWrap.addView(seek)
        seekWrap.addView(timeRow)
        rightTop.addView(seekWrap)

        // Transport controls row
        val ctrlsResult = buildTransportControlsRow(smallBtnDp, midBtnDp, playBtnDp, gapDp)
        ctrlsResult.row.setPadding(0, dp(6), 0, dp(10))
        rightTop.addView(ctrlsResult.row)

        // Compact Up Next strip at bottom of right column
        val nextHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(6))
        }
        val upNextTitle = TextView(this).apply {
            text = "Далее в очереди"
            setTextColor(currentSkin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        nextHeader.addView(upNextTitle)
        nextHeader.addView(compactEqIconBtn())
        nextHeader.addView(spaceH(5))
        nextHeader.addView(buildModeSwitcher())
        nextHeader.addView(spaceH(5))
        nextHeader.addView(actionBtn("Очередь", false, R.drawable.ic_ios_queue) {
            switchTab("queue")
        })
        rightCol.addView(rightTop)
        rightCol.addView(nextHeader)

        val upNextContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            minimumHeight = dp(UpNextQueuePolicy.CARD_MIN_HEIGHT_DP)
            setPadding(0, 0, 0, dp(16))
        }
        rightCol.addView(upNextContainer)
        outer.addView(rightCol)

        playerViews = PlayerViews(
            coverView = cover,
            titleView = tvTitle,
            artistView = tvArtist,
            seekBar = seek,
            elapsedView = tvPos,
            durationView = tvDur,
            playPauseBtn = ctrlsResult.playBtn,
            playPauseIcon = ctrlsResult.playIcon,
            likeBtn = ctrlsResult.likeBtn,
            likeIcon = ctrlsResult.likeIcon,
            dislikeBtn = ctrlsResult.dislikeBtn,
            dislikeIcon = ctrlsResult.dislikeIcon,
            shuffleBtn = ctrlsResult.shuffleBtn,
            shuffleIcon = ctrlsResult.shuffleIcon,
            repeatBtn = ctrlsResult.repeatBtn,
            repeatIcon = ctrlsResult.repeatIcon,
            prevBtn = ctrlsResult.prevBtn,
            prevIcon = ctrlsResult.prevIcon,
            nextBtn = ctrlsResult.nextBtn,
            nextIcon = ctrlsResult.nextIcon,
            upNextHeaderTitle = upNextTitle,
            upNextContainer = upNextContainer,
            speedView = createSpeedBadgeView(),
            btnSizeSmallDp = smallBtnDp,
            btnSizeMidDp = midBtnDp,
            btnSizePlayDp = playBtnDp
        )
        playerViews?.loginBtn = guestLoginBtn
        syncSeekBarInitialState()
        updatePlayPauseIconInPlace()
        updatePlayerControlsInPlace()
        updatePlayerUpNextInPlace()
        val wrap = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        wrap.addView(outer)
        wrap.addView(playerViews!!.speedView)
        return wrap
    }

    private fun buildPortraitPlayerView(): View {
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(12))
        }

        val track = queueManager.currentTrack
        val guestLoginBtn = if (GuestMode.showPlayerLoginButton(prefs.ytmOAuthToken, prefs.ytmCookies)) createPlayerLoginBtn() else null
        if (guestLoginBtn != null) {
            guestLoginBtn.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.END
                bottomMargin = dp(10)
            }
            root.addView(guestLoginBtn)
        }
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val cover = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(136), dp(136))
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = cardBg(currentSkin.surface2, currentSkin.border, currentSkin.radiusDp)
            outlineProvider = ViewOutlineProvider.BACKGROUND
            clipToOutline = true
        }
        applyCoverBitmapToView(cover, currentCoverBitmap, animate = false)
        attachCoverGestures(cover)
        val meta = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvTitle = TextView(this).apply {
            text = track?.title ?: "Выберите трек в поиске"
            setTextColor(currentSkin.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(20f))
            setTypeface(null, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val tvArtist = TextView(this).apply {
            text = formatTrackSubtitle(track)
            setTextColor(currentSkin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(14f))
            setPadding(0, dp(4), 0, dp(8))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        meta.addView(tvTitle)
        meta.addView(tvArtist)
        topRow.addView(cover)
        topRow.addView(meta)
        root.addView(topRow)

        // Seek bar with >= 10 mm horizontal inset on both left and right sides (56dp each side)
        val seekWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(56), dp(18), dp(56), dp(6))
        }
        val seek = createSharedSeekBar()
        val timeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), dp(2), dp(4), 0)
        }
        val tvPos = TextView(this).apply {
            text = formatMs(seekController.lastDisplayedPosMs)
            setTextColor(currentSkin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvDur = TextView(this).apply {
            text = if (track != null && track.durationSec > 0) formatSec(track.durationSec) else "0:00"
            setTextColor(currentSkin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
            gravity = Gravity.END
        }
        timeRow.addView(tvPos)
        timeRow.addView(tvDur)
        seekWrap.addView(seek)
        seekWrap.addView(timeRow)
        root.addView(seekWrap)

        // Transport controls with crisp iOS icons
        val ctrlsResult = buildTransportControlsRow(48, 54, 64, 8)
        ctrlsResult.row.setPadding(0, dp(10), 0, dp(14))
        root.addView(ctrlsResult.row)

        // Up Next strip
        val nextHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(8))
        }
        val upNextTitle = TextView(this).apply {
            text = "Далее в очереди"
            setTextColor(currentSkin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(13f))
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        nextHeader.addView(upNextTitle)
        nextHeader.addView(compactEqIconBtn())
        nextHeader.addView(spaceH(5))
        nextHeader.addView(buildModeSwitcher())
        nextHeader.addView(spaceH(5))
        nextHeader.addView(actionBtn("Очередь", false, R.drawable.ic_ios_queue) {
            switchTab("queue")
        })
        root.addView(nextHeader)

        val upNextContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            minimumHeight = dp(UpNextQueuePolicy.CARD_MIN_HEIGHT_DP)
        }
        root.addView(upNextContainer)

        playerViews = PlayerViews(
            coverView = cover,
            titleView = tvTitle,
            artistView = tvArtist,
            seekBar = seek,
            elapsedView = tvPos,
            durationView = tvDur,
            playPauseBtn = ctrlsResult.playBtn,
            playPauseIcon = ctrlsResult.playIcon,
            likeBtn = ctrlsResult.likeBtn,
            likeIcon = ctrlsResult.likeIcon,
            dislikeBtn = ctrlsResult.dislikeBtn,
            dislikeIcon = ctrlsResult.dislikeIcon,
            shuffleBtn = ctrlsResult.shuffleBtn,
            shuffleIcon = ctrlsResult.shuffleIcon,
            repeatBtn = ctrlsResult.repeatBtn,
            repeatIcon = ctrlsResult.repeatIcon,
            prevBtn = ctrlsResult.prevBtn,
            prevIcon = ctrlsResult.prevIcon,
            nextBtn = ctrlsResult.nextBtn,
            nextIcon = ctrlsResult.nextIcon,
            upNextHeaderTitle = upNextTitle,
            upNextContainer = upNextContainer,
            speedView = createSpeedBadgeView(),
            btnSizeSmallDp = 48,
            btnSizeMidDp = 54,
            btnSizePlayDp = 64
        )
        playerViews?.loginBtn = guestLoginBtn
        syncSeekBarInitialState()
        updatePlayPauseIconInPlace()
        updatePlayerControlsInPlace()
        updatePlayerUpNextInPlace()

        scroll.addView(root)
        val wrap = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        wrap.addView(scroll)
        wrap.addView(playerViews!!.speedView)
        return wrap
    }

    private class TransportControlsBundle(
        val row: LinearLayout,
        val likeBtn: FrameLayout, val likeIcon: ImageView,
        val shuffleBtn: FrameLayout, val shuffleIcon: ImageView,
        val prevBtn: FrameLayout, val prevIcon: ImageView,
        val playBtn: FrameLayout, val playIcon: ImageView,
        val nextBtn: FrameLayout, val nextIcon: ImageView,
        val repeatBtn: FrameLayout, val repeatIcon: ImageView,
        val dislikeBtn: FrameLayout, val dislikeIcon: ImageView
    )

    private fun createIconBtnPair(iconRes: Int, active: Boolean, sizeDp: Int, onClick: () -> Unit): Pair<FrameLayout, ImageView> {
        val box = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
            background = cardBg(
                if (active) blendAlpha(currentSkin.accent, 44) else currentSkin.surface2,
                if (active) currentSkin.accent else currentSkin.border,
                sizeDp / 2
            )
            setOnClickListener { onClick() }
        }
        val iconSize = (sizeDp * 0.46f).toInt().coerceAtLeast(16)
        val iv = ImageView(this).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(if (active) currentSkin.accent else currentSkin.text)
            layoutParams = FrameLayout.LayoutParams(dp(iconSize), dp(iconSize), Gravity.CENTER)
        }
        box.addView(iv)
        return box to iv
    }

    private fun createPrimaryPlayBtnPair(iconRes: Int, sizeDp: Int, onClick: () -> Unit): Pair<FrameLayout, ImageView> {
        val box = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
            background = cardBg(currentSkin.accent, currentSkin.accent, sizeDp / 2)
            setOnClickListener { onClick() }
        }
        val iconSize = (sizeDp * 0.44f).toInt().coerceAtLeast(20)
        val iv = ImageView(this).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            layoutParams = FrameLayout.LayoutParams(dp(iconSize), dp(iconSize), Gravity.CENTER)
        }
        box.addView(iv)
        return box to iv
    }

    private fun buildTransportControlsRow(smallDp: Int, midDp: Int, playDp: Int, gapDp: Int): TransportControlsBundle {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val (likeBtn, likeIcon) = createIconBtnPair(R.drawable.ic_ios_like, false, smallDp) { toggleLikeCurrent() }
        val (shuffleBtn, shuffleIcon) = createIconBtnPair(R.drawable.ic_ios_shuffle, queueManager.shuffle, smallDp) {
            val on = queueManager.toggleShuffle()
            updatePlayerControlsInPlace()
            showBottomHint(ru.charikov.ytmcar.player.PlayerControlHints.shuffleHint(on))
        }
        val (prevBtn, prevIcon) = createIconBtnPair(R.drawable.ic_ios_prev, false, midDp) { playPrevTrack() }
        val (playBtn, playIcon) = createPrimaryPlayBtnPair(
            if (shouldShowPauseNow()) R.drawable.ic_ios_pause else R.drawable.ic_ios_play,
            playDp
        ) { togglePlayPause() }
        val (nextBtn, nextIcon) = createIconBtnPair(R.drawable.ic_ios_next, false, midDp) { playNextTrack() }
        val (repeatBtn, repeatIcon) = createIconBtnPair(R.drawable.ic_ios_repeat, queueManager.repeatMode != RepeatMode.OFF, smallDp) {
            val mode = queueManager.cycleRepeatMode()
            updatePlayerControlsInPlace()
            showBottomHint(ru.charikov.ytmcar.player.PlayerControlHints.repeatHint(mode))
        }
        val (dislikeBtn, dislikeIcon) = createIconBtnPair(R.drawable.ic_ios_dislike, false, smallDp) { toggleDislikeCurrent() }

        row.addView(likeBtn)
        row.addView(spaceH(gapDp))
        row.addView(shuffleBtn)
        row.addView(spaceH(gapDp))
        row.addView(prevBtn)
        row.addView(spaceH(gapDp + 2))
        row.addView(playBtn)
        row.addView(spaceH(gapDp + 2))
        row.addView(nextBtn)
        row.addView(spaceH(gapDp))
        row.addView(repeatBtn)
        row.addView(spaceH(gapDp))
        row.addView(dislikeBtn)

        return TransportControlsBundle(
            row = row,
            likeBtn = likeBtn, likeIcon = likeIcon,
            shuffleBtn = shuffleBtn, shuffleIcon = shuffleIcon,
            prevBtn = prevBtn, prevIcon = prevIcon,
            playBtn = playBtn, playIcon = playIcon,
            nextBtn = nextBtn, nextIcon = nextIcon,
            repeatBtn = repeatBtn, repeatIcon = repeatIcon,
            dislikeBtn = dislikeBtn, dislikeIcon = dislikeIcon
        )
    }

    private fun formatTrackSubtitle(track: YtmTrack?): String {
        return if (track != null) {
            listOf(track.artist, track.album).filter { it.isNotBlank() }.joinToString(" · ")
        } else {
            "YouTube Music без Google-сервисов"
        }
    }

    private var lastNonMusicSkipVideoId: String = ""

    /**
     * Layer 4 runtime guard: in «Волна» / «Новинки», once ExoPlayer knows the real duration,
     * silently skip (and drop) any item longer than 10 minutes, and items whose metadata is
     * obviously non-music. Also covers queues restored from older versions.
     */
    private fun maybeSkipNonMusicInGeneratedMode(ctrl: androidx.media3.session.MediaController?) {
        if (ctrl == null || PlaybackModeCoordinator.activeMode != PlaybackMode.MUSIC) return
        val mode = playlistReturn.mode
        val generated = mode == MusicSourceMode.TRACK_WAVE || mode == MusicSourceMode.NEW_RELEASES
        if (!generated) return
        val track = queueManager.currentTrack ?: return
        if (track.videoId == lastNonMusicSkipVideoId) return
        val realDur = ctrl.duration
        val tooLong = MusicOnlyFilter.shouldSkipForRealDuration(true, realDur) ||
            (track.durationSec > MusicOnlyFilter.MAX_MUSIC_DURATION_SEC)
        val metaBad = !MusicOnlyFilter.isMusicTrack(track) && (track.durationSec > 0 || track.musicVideoType.isNotBlank() || MusicOnlyFilter.looksNonMusic(track))
        if (!tooLong && !metaBad) return
        lastNonMusicSkipVideoId = track.videoId
        if (trackWave.active) trackWave.excludeTrackWithoutArtistPenalty(track)
        val hadNext = queueManager.currentIndex < queueManager.size - 1
        val nextTrack = queueManager.removeCurrentAndAdvance()
        prefs.savedQueue = queueManager.tracks
        if (nextTrack != null && hadNext) {
            playTrackAt(queueManager.currentIndex, keepWave = true)
        } else if (mode == MusicSourceMode.TRACK_WAVE) {
            waveAdvanceAfterRefill = true
            maybeRefillTrackWave(force = true)
        } else if (nextTrack != null) {
            playTrackAt(queueManager.currentIndex, keepWave = true)
        }
        if (activeTab == "player") updatePlayerUpNextInPlace()
    }

    private fun rememberMusicPlaybackIfActive(ctrl: androidx.media3.session.MediaController?) {
        if (PlaybackModeCoordinator.activeMode != PlaybackMode.MUSIC || ctrl == null) return
        val track = queueManager.currentTrack ?: return
        // #15: Never record position from ExoPlayer when it still holds a different track/video.
        val mediaId = ctrl.currentMediaItem?.mediaId
        if (mediaId.isNullOrBlank() || mediaId != track.videoId) return
        val pos = ctrl.currentPosition
        val dur = ctrl.duration
        if (pos < 0L && dur <= 0L) return
        val sameTrack = lastMusicTrackId == track.videoId
        if (pos > 0L) {
            lastMusicPositionMs = pos
        } else if (pos == 0L) {
            // A resume seek reports 0 while the stream is still loading. Do not wipe the saved second.
            val holdingResume = sameTrack && lastMusicPositionMs > 0L &&
                (isLoadingStream || ctrl.playbackState != Player.STATE_READY)
            if (!holdingResume) lastMusicPositionMs = 0L
        }
        lastMusicTrackId = track.videoId
        if (dur > 0L) {
            lastMusicDurationMs = dur
            if (track.durationSec <= 0) {
                queueManager.updateCurrentDurationSec(((dur + 500L) / 1000L).toInt().coerceAtLeast(1))
            }
        } else if (track.durationSec > 0 && lastMusicDurationMs <= 0L) {
            lastMusicDurationMs = track.durationSec * 1000L
        }
    }

    private fun preserveMusicResumeAfterVideo() {
        val track = queueManager.currentTrack ?: return
        val resume = ru.charikov.ytmcar.video.MusicPlaybackMemory.pendingResumeMs(
            trackVideoId = track.videoId,
            lastMusicTrackId = lastMusicTrackId,
            lastMusicPositionMs = lastMusicPositionMs
        )
        if (resume > 0L) {
            pendingMusicResume.set(track.videoId, resume)
            restoredPositionMs = resume
            lastValidMusicPositionMs = resume
        }
    }

    private fun syncSeekBarInitialState() {
        val pv = playerViews ?: return
        val ctrl = mediaController
        val track = queueManager.currentTrack
        val musicOwnsPlayer = PlaybackModeCoordinator.activeMode == PlaybackMode.MUSIC
        val durMs: Long
        val posMs: Long
        if (musicOwnsPlayer) {
            durMs = ru.charikov.ytmcar.video.MusicDurationRules.displayedDurationMs(
                activeModeIsMusic = true,
                playerDurationMs = ctrl?.duration ?: 0L,
                trackDurationSec = track?.durationSec ?: 0
            )
            posMs = if (ctrl != null) {
                seekController.resolveDisplayedPosition(
                    reportedPosMs = ctrl.currentPosition,
                    isReady = ctrl.playbackState == Player.STATE_READY,
                    nowMs = SystemClock.elapsedRealtime()
                ) ?: seekController.lastDisplayedPosMs
            } else {
                seekController.lastDisplayedPosMs
            }
        } else {
            val savedPos = when {
                track != null && track.videoId == lastMusicTrackId -> lastMusicPositionMs
                restoredPositionMs > 0L && pendingMusicResume.isPending -> restoredPositionMs
                pendingMusicResume.isPending -> pendingMusicResume.positionMs
                else -> 0L
            }
            durMs = ru.charikov.ytmcar.video.MusicPlaybackMemory.displayedDurationMs(
                trackDurationSec = track?.durationSec ?: 0,
                trackVideoId = track?.videoId,
                lastMusicTrackId = lastMusicTrackId ?: pendingMusicResume.videoId,
                lastMusicDurationMs = lastMusicDurationMs
            )
            posMs = if (track != null && track.videoId == lastMusicTrackId) {
                ru.charikov.ytmcar.video.MusicPlaybackMemory.displayedPositionMs(
                    trackVideoId = track.videoId,
                    lastMusicTrackId = lastMusicTrackId,
                    lastMusicPositionMs = savedPos,
                    durationMs = durMs
                )
            } else if (savedPos > 0L && (pendingMusicResume.isPending || restoredPositionMs > 0L)) {
                savedPos
            } else {
                0L
            }
        }
        val display = ru.charikov.ytmcar.video.MusicPlaybackMemory.seekDisplay(posMs, if (durMs > 1L || !musicOwnsPlayer) durMs else durMs)
        // Unknown duration must not fill the seekbar: max stays 1000 and progress stays 0.
        if (!musicOwnsPlayer && durMs <= 0L) {
            pv.seekBar.max = 1000
            pv.seekBar.progress = 0
            pv.elapsedView.text = "0:00"
            pv.durationView.text = "0:00"
        } else if (durMs <= 1L) {
            pv.seekBar.max = 1000
            pv.seekBar.progress = 0
            pv.elapsedView.text = "0:00"
            pv.durationView.text = "0:00"
        } else {
            pv.seekBar.max = display.seekMax
            pv.seekBar.progress = display.seekProgress
            pv.elapsedView.text = formatMs(display.positionMs)
            pv.durationView.text = if (display.durationMs > 0L) formatMs(display.durationMs) else "0:00"
        }
    }

    private fun updatePlayPauseIconInPlace() {
        val pv = playerViews ?: return
        val targetRes = if (shouldShowPauseNow()) R.drawable.ic_ios_pause else R.drawable.ic_ios_play
        if (pv.lastPlayPauseIconRes != targetRes) {
            pv.lastPlayPauseIconRes = targetRes
            pv.playPauseIcon.setImageResource(targetRes)
        }
    }

    private fun updatePlayerControlsInPlace() {
        val pv = playerViews ?: return
        val track = queueManager.currentTrack
        val isLiked = track != null && ratingStore.isLiked(track.videoId)
        val isDisliked = track != null && ratingStore.isDisliked(track.videoId)
        val shuffleOn = queueManager.shuffle
        val repeatMode = queueManager.repeatMode
        val repeatOn = repeatMode != RepeatMode.OFF

        styleIconBtnInPlace(pv.likeBtn, pv.likeIcon, if (isLiked) R.drawable.ic_ios_like_fill else R.drawable.ic_ios_like, isLiked, pv.btnSizeSmallDp)
        styleIconBtnInPlace(pv.dislikeBtn, pv.dislikeIcon, if (isDisliked) R.drawable.ic_ios_dislike_fill else R.drawable.ic_ios_dislike, isDisliked, pv.btnSizeSmallDp)
        styleIconBtnInPlace(pv.shuffleBtn, pv.shuffleIcon, R.drawable.ic_ios_shuffle, shuffleOn, pv.btnSizeSmallDp)
        styleRepeatBtnInPlace(pv.repeatBtn, pv.repeatIcon, repeatMode, pv.btnSizeSmallDp)
        styleIconBtnInPlace(pv.prevBtn, pv.prevIcon, R.drawable.ic_ios_prev, false, pv.btnSizeMidDp)
        styleIconBtnInPlace(pv.nextBtn, pv.nextIcon, R.drawable.ic_ios_next, false, pv.btnSizeMidDp)
        pv.playPauseBtn.background = cardBg(currentSkin.accent, currentSkin.accent, pv.btnSizePlayDp / 2)
    }

    private fun styleIconBtnInPlace(box: FrameLayout, icon: ImageView, iconRes: Int, active: Boolean, sizeDp: Int) {
        box.background = cardBg(
            if (active) blendAlpha(currentSkin.accent, 44) else currentSkin.surface2,
            if (active) currentSkin.accent else currentSkin.border,
            sizeDp / 2
        )
        icon.setImageResource(iconRes)
        icon.imageTintList = ColorStateList.valueOf(if (active) currentSkin.accent else currentSkin.text)
    }

    private fun updatePlayerTrackInPlace(track: YtmTrack?) {
        val pv = playerViews ?: return
        pv.titleView.text = track?.title ?: "Выберите трек в поиске"
        pv.artistView.text = formatTrackSubtitle(track)
        val durMs = if (track != null && track.durationSec > 0) track.durationSec * 1000L else 1L
        pv.seekBar.max = durMs.toInt()
        pv.seekBar.progress = 0
        pv.elapsedView.text = "0:00"
        pv.durationView.text = if (durMs > 1L) formatMs(durMs) else "0:00"
        updatePlayPauseIconInPlace()
        updatePlayerControlsInPlace()
        updatePlayerUpNextInPlace()
        refreshModeSwitcherHighlight()
    }

    private fun updatePlayerThemeInPlace() {
        val pv = playerViews ?: return
        pv.titleView.setTextColor(currentSkin.text)
        pv.artistView.setTextColor(currentSkin.textMuted)
        pv.elapsedView.setTextColor(currentSkin.textMuted)
        pv.durationView.setTextColor(currentSkin.textMuted)
        pv.upNextHeaderTitle.setTextColor(currentSkin.textMuted)
        pv.seekBar.progressTintList = ColorStateList.valueOf(currentSkin.accent)
        pv.seekBar.thumbTintList = ColorStateList.valueOf(currentSkin.accent)
        pv.seekBar.progressBackgroundTintList = ColorStateList.valueOf(currentSkin.surface2)
        pv.coverView.background = cardBg(currentSkin.surface2, currentSkin.border, currentSkin.radiusDp)
        pv.loginBtn?.background = cardBg(currentSkin.accent, currentSkin.accent, 12)
        updatePlayerControlsInPlace()
        updatePlayerUpNextInPlace()
    }

    private inner class UpNextAdapter : RecyclerView.Adapter<UpNextAdapter.Holder>() {
        private var items: List<Pair<Int, YtmTrack>> = emptyList()

        inner class Holder(
            val card: LinearLayout,
            val titleTv: TextView,
            val artistTv: TextView
        ) : RecyclerView.ViewHolder(card)

        fun submitItems(newItems: List<Pair<Int, YtmTrack>>) {
            val oldSize = items.size
            val prefixSame = oldSize > 0 && newItems.size > oldSize &&
                (0 until oldSize).all { items[it].first == newItems[it].first && items[it].second.videoId == newItems[it].second.videoId }
            items = newItems
            if (prefixSame) {
                notifyItemRangeInserted(oldSize, newItems.size - oldSize)
            } else {
                notifyDataSetChanged()
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val titleTv = TextView(parent.context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12.5f))
                setTypeface(null, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val artistTv = TextView(parent.context).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(11f))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val card = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(8), dp(12), dp(8))
                layoutParams = RecyclerView.LayoutParams(dp(170), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(8)
                }
                minimumHeight = dp(UpNextQueuePolicy.CARD_MIN_HEIGHT_DP)
                addView(titleTv)
                addView(artistTv)
            }
            return Holder(card, titleTv, artistTv)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val (idx, t) = items[position]
            val isCurrent = idx == queueManager.currentIndex
            holder.card.background = if (isCurrent) {
                cardBg(currentSkin.surface2, currentSkin.accent, currentSkin.radiusDp)
            } else {
                cardBg(currentSkin.surface, currentSkin.border, currentSkin.radiusDp)
            }
            holder.titleTv.text = t.title
            holder.titleTv.setTextColor(currentSkin.text)
            holder.artistTv.text = t.artist
            holder.artistTv.setTextColor(currentSkin.textMuted)
            holder.card.setOnClickListener {
                playTrackAt(idx, keepWave = playlistReturn.mode != MusicSourceMode.LIBRARY)
            }
        }
    }

    private fun triggerUpNextLazyLoadIfNeeded() {
        if (upNextLazyLoading || queueManager.isEmpty) return
        when (playlistReturn.mode) {
            MusicSourceMode.TRACK_WAVE -> {
                maybeRefillTrackWave(force = true)
            }
            MusicSourceMode.LIBRARY -> {
                lazyLoadMoreLibraryQueue()
            }
            MusicSourceMode.NEW_RELEASES -> Unit // Full New Releases mix is already in queue
        }
    }

    /** The user's own tracks for «Мои треки»: liked music plus any loaded library tab lists. */
    private fun ownLibraryTracks(): List<YtmTrack> {
        val out = ArrayList<YtmTrack>()
        val seen = HashSet<String>()
        for (t in prefs.likedTracks + libraryTracks) {
            if (t.videoId.isNotBlank() && seen.add(t.videoId)) out.add(t)
        }
        return out
    }

    /**
     * «Мои треки» right-scroll: NEVER append external YouTube autoradio.
     * Only append more of the user's own tracks (Liked Music / current library) not yet in the queue.
     */
    private fun lazyLoadMoreLibraryQueue() {
        if (playlistReturn.mode != MusicSourceMode.LIBRARY) return
        // #24: Search / History / Playlist / Unknown queues share LIBRARY mode but must not gain liked tracks.
        if (!ru.charikov.ytmcar.player.PlaylistReturnState.shouldLazyAppendLikedTracks(playlistReturn.mode, queueOrigin)) return
        val more = UpNextQueuePolicy.ownTracksToAppend(queueManager.tracks, ownLibraryTracks())
        if (more.isEmpty()) return
        val added = queueManager.appendAutoradio(more)
        if (added > 0) {
            prefs.savedQueue = queueManager.tracks
            if (activeTab == "player") {
                updatePlayerUpNextInPlace()
            } else if (activeTab == "queue") {
                refreshTabPreserveScroll("queue")
            }
        }
    }

    private fun updatePlayerUpNextInPlace() {
        val pv = playerViews ?: return
        if (guestMyTracksCard && !isLoggedIn()) {
            pv.upNextRecycler = null
            pv.upNextAdapter = null
            pv.lastUpNextTrackId = null
            pv.upNextContainer.removeAllViews()
            pv.upNextContainer.addView(buildGuestMyTracksCard())
            return
        }
        val qTracks = queueManager.tracks
        val curIdx = queueManager.currentIndex.coerceAtLeast(0)
        val upcoming = UpNextQueuePolicy.fullQueueSlice(qTracks)
        val curTrackId = queueManager.currentTrack?.videoId

        if (upcoming.isNotEmpty()) {
            var rv = pv.upNextRecycler
            var adapter = pv.upNextAdapter
            if (rv == null || adapter == null || rv.parent !== pv.upNextContainer) {
                pv.upNextContainer.removeAllViews()
                adapter = UpNextAdapter()
                val lm = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
                rv = RecyclerView(this).apply {
                    layoutManager = lm
                    this.adapter = adapter
                    isHorizontalScrollBarEnabled = false
                    overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    minimumHeight = dp(UpNextQueuePolicy.CARD_MIN_HEIGHT_DP)
                    addOnScrollListener(object : RecyclerView.OnScrollListener() {
                        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                            if (dx <= 0) return
                            val total = adapter.itemCount
                            val lastVis = lm.findLastVisibleItemPosition()
                            if (UpNextQueuePolicy.shouldTriggerLazyLoad(lastVis, total, upNextLazyLoading)) {
                                triggerUpNextLazyLoadIfNeeded()
                            }
                        }
                    })
                }
                pv.upNextRecycler = rv
                pv.upNextAdapter = adapter
                pv.upNextContainer.addView(rv)
            }
            val trackChanged = curTrackId != pv.lastUpNextTrackId
            pv.lastUpNextTrackId = curTrackId
            adapter.submitItems(upcoming)
            if (trackChanged) {
                // Bring the active track into view (with following tracks to its right),
                // while earlier tracks stay reachable by scrolling left.
                val target = curIdx.coerceIn(0, (upcoming.size - 1).coerceAtLeast(0))
                (rv.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(target, 0)
                    ?: rv.scrollToPosition(target)
            }
            // If only a few tracks remain in LIBRARY/WAVE, proactively fetch more so user can swipe right infinitely
            if (upcoming.size <= UpNextQueuePolicy.LAZY_LOAD_THRESHOLD_ITEMS) {
                triggerUpNextLazyLoadIfNeeded()
            }
        } else {
            pv.upNextRecycler = null
            pv.upNextAdapter = null
            pv.lastUpNextTrackId = curTrackId
            pv.upNextContainer.removeAllViews()
            pv.upNextContainer.addView(TextView(this).apply {
                text = if (queueManager.size <= 1 && !isLoggedIn()) {
                    GuestMode.GUEST_PLAYER_HINT
                } else if (queueManager.size <= 1) {
                    "Откройте «Поиск», чтобы найти музыку в YouTube Music, или настройте VLESS в «Настройках»."
                } else {
                    "Загрузка следующих треков…"
                }
                setTextColor(currentSkin.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12.5f))
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = cardBg(currentSkin.surface, currentSkin.border, currentSkin.radiusDp)
            })
            if (queueManager.size >= 1) {
                triggerUpNextLazyLoadIfNeeded()
            }
        }
    }

    private fun applyCoverBitmapToView(iv: ImageView, bmp: Bitmap?, animate: Boolean) {
        if (bmp != null) {
            iv.setPadding(0, 0, 0, 0)
            iv.imageTintList = null
            val nextDrawable = BitmapDrawable(resources, bmp).apply {
                setFilterBitmap(true)
                isFilterBitmap = true
            }
            val prevBase = when (val d = iv.drawable) {
                is TransitionDrawable -> if (d.numberOfLayers > 0) d.getDrawable(d.numberOfLayers - 1) else null
                else -> d
            }
            if (animate && prevBase is BitmapDrawable) {
                val td = TransitionDrawable(arrayOf(prevBase, nextDrawable)).apply {
                    isCrossFadeEnabled = true
                }
                iv.setImageDrawable(td)
                td.startTransition(200)
            } else {
                iv.setImageDrawable(nextDrawable)
                if (animate) {
                    iv.alpha = 0.25f
                    iv.animate().alpha(1f).setDuration(200L).start()
                }
            }
        } else {
            val pad = dp(34)
            iv.setPadding(pad, pad, pad, pad)
            iv.setImageResource(R.drawable.ic_ios_music)
            iv.imageTintList = ColorStateList.valueOf(currentSkin.accent)
        }
    }

    // ==================== 2. SEARCH TAB ====================
    private fun buildSearchView(): View {
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val input = EditText(this).apply {
            hint = "Трек, исполнитель, альбом"
            setText(searchQuery)
            setTextColor(currentSkin.text)
            setHintTextColor(currentSkin.textMuted)
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = cardBg(currentSkin.surface, currentSkin.border, currentSkin.radiusDp)
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
            setOnEditorActionListener { _, actionId, event ->
                val isEnter = event != null && event.keyCode == android.view.KeyEvent.KEYCODE_ENTER && event.action == android.view.KeyEvent.ACTION_DOWN
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE || isEnter) {
                    hideKeyboard(this)
                    performSearch(text.toString())
                    true
                } else false
            }
        }
        val btnSearch = iosIconBtn(R.drawable.ic_ios_search, true, 48) {
            hideKeyboard(input)
            performSearch(input.text.toString())
        }
        val btnMic = iosIconBtn(R.drawable.ic_ios_mic, false, 48) {
            launchVoiceSearch()
        }
        val inputWrap = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
        }
        input.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        input.setPadding(dp(14), dp(10), dp(46), dp(10))
        val clearBtn = ImageView(this).apply {
            setImageResource(R.drawable.ic_search_clear)
            imageTintList = ColorStateList.valueOf(currentSkin.textMuted)
            contentDescription = "Очистить"
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = FrameLayout.LayoutParams(dp(44), dp(44), Gravity.END or Gravity.CENTER_VERTICAL)
            visibility = if (input.text.isNullOrEmpty()) View.GONE else View.VISIBLE
            setOnClickListener {
                input.setText("")
                input.requestFocus()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            }
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                clearBtn.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
            }
        })
        input.setOnClickListener {
            input.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
        inputWrap.addView(input)
        inputWrap.addView(clearBtn)
        bar.addView(inputWrap)
        bar.addView(spaceH(8))
        bar.addView(btnSearch)
        bar.addView(spaceH(6))
        bar.addView(btnMic)
        root.addView(bar)

        // Filter chips
        val filters = listOf("Все", "Треки", "Альбомы", "Плейлисты", "Исполнители")
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            setPadding(dp(2), dp(10), dp(12), dp(8))
        }
        val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (f in filters) {
            chipRow.addView(chipBtn(f, f == searchFilter) {
                searchFilter = f
                if (searchQuery.isNotBlank()) performSearch(searchQuery) else renderContent()
            })
            chipRow.addView(spaceH(6))
        }
        chipScroll.addView(chipRow)
        root.addView(chipScroll)

        // Recent search history
        if (searchQuery.isBlank() && prefs.searchHistory.isNotEmpty()) {
            val histScroll = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                setPadding(0, 0, 0, dp(10))
            }
            val histRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (h in prefs.searchHistory) {
                histRow.addView(chipBtn(h, false) {
                    searchQuery = h
                    performSearch(h)
                })
                histRow.addView(spaceH(6))
            }
            histScroll.addView(histRow)
            root.addView(histScroll)
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = cardBg(currentSkin.surface, currentSkin.border, currentSkin.radiusDp)
        }
        val sErr = searchError
        if (sErr != null && searchResults.isEmpty()) {
            root.addView(buildErrorCard(sErr, onRetry = {
                performSearch(searchQuery)
                renderContent(animate = false)
            }))
            scroll.addView(root)
            return scroll
        } else if (searchResults.isEmpty()) {
            card.addView(TextView(this).apply {
                text = if (searchQuery.isBlank()) "Введите запрос для поиска в YouTube Music"
                else if (searchInFlight) "Ищем…" else "Ничего не найдено"
                setTextColor(currentSkin.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(14f))
                setPadding(dp(8), dp(12), dp(8), dp(12))
            })
        } else {
            searchResults.forEachIndexed { idx, t ->
                card.addView(trackRowView(t, false) {
                    queueManager.setQueueAndSelect(searchResults, idx)
                    queueOrigin = ru.charikov.ytmcar.player.QueueOrigin.SEARCH
                    prefs.savedQueue = queueManager.tracks
                    playTrackAt(idx)
                    switchTab("player")
                })
            }
        }
        root.addView(card)
        scroll.addView(root)
        return scroll
    }

    // ==================== 3. LIBRARY TAB ====================
    private var libraryRecycler: RecyclerView? = null
    /** #30: tab that actually owns [libraryRecycler], independent of the currently selected chip. */
    private var libraryScrollOwnerTab: String? = null
    private val libraryScrollByTab = HashMap<String, android.os.Parcelable?>()

    private fun rememberLibraryScroll() {
        val rv = libraryRecycler ?: return
        val owner = libraryScrollOwnerTab ?: return
        // #30: store under the tab that owns the RecyclerView, never under a newly selected tab.
        libraryScrollByTab[owner] = rv.layoutManager?.onSaveInstanceState()
    }

    // #27: virtualized «Медиатека» list. Rows are created only for visible items, so 1,356+
    // liked tracks render instantly on weak Android 9 head units.
    private inner class LibraryTrackAdapter(
        private val items: List<YtmTrack>,
        private val onClick: (Int, YtmTrack) -> Unit
    ) : RecyclerView.Adapter<LibraryTrackAdapter.VH>() {
        inner class VH(
            val row: LinearLayout,
            val title: TextView,
            val artist: TextView,
            val duration: TextView
        ) : RecyclerView.ViewHolder(row)

        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long {
            val id = items[position].videoId
            return if (id.isBlank()) position.toLong() else (id.hashCode().toLong() shl 20) xor position.toLong()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val textCol = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val title = TextView(this@MainActivity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(14f))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val artist = TextView(this@MainActivity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(title)
            textCol.addView(artist)
            row.addView(textCol)
            val duration = TextView(this@MainActivity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
                setPadding(dp(8), 0, 0, 0)
            }
            row.addView(duration)
            return VH(row, title, artist, duration)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val t = items[position]
            val active = false
            holder.row.background = if (active) cardBg(blendAlpha(currentSkin.accent, 36), currentSkin.accent, 10) else null
            holder.title.text = t.title
            holder.title.setTextColor(if (active) currentSkin.accent else currentSkin.text)
            holder.title.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            holder.artist.text = t.artist.ifBlank { "YouTube Music" }
            holder.artist.setTextColor(currentSkin.textMuted)
            if (t.durationSec > 0) {
                holder.duration.visibility = View.VISIBLE
                holder.duration.text = formatSec(t.durationSec)
            } else {
                holder.duration.visibility = View.GONE
            }
            holder.duration.setTextColor(currentSkin.textMuted)
            holder.row.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onClick(pos, items[pos])
            }
        }
    }

    private fun libraryRecyclerView(items: List<YtmTrack>, onClick: (Int, YtmTrack) -> Unit): RecyclerView {
        val rv = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = LibraryTrackAdapter(items, onClick)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            clipToPadding = false
            background = cardBg(currentSkin.surface, currentSkin.border, currentSkin.radiusDp)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            itemAnimator = null
            setHasFixedSize(true)
        }
        libraryScrollByTab[libraryTab]?.let { st -> rv.layoutManager?.onRestoreInstanceState(st) }
        libraryRecycler = rv
        libraryScrollOwnerTab = libraryTab
        return rv
    }

    private fun buildLibraryView(): View {
        rememberLibraryScroll()
        libraryRecycler = null
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val tabs = listOf("Понравившиеся", "Плейлисты", "История", "Новинки")
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(10))
        }
        for (t in tabs) {
            chipRow.addView(chipBtn(t, t == libraryTab) {
                // #30: save the old sub-tab scroll BEFORE libraryTab changes.
                rememberLibraryScroll()
                libraryTab = t
                loadLibraryTab()
            })
            chipRow.addView(spaceH(6))
        }
        root.addView(chipRow)

        if (libraryTab == "Новинки") {
            root.addView(buildNewReleasesLibraryBlock())
            return root
        }
        if (GuestMode.libraryTabNeedsLogin(libraryTab, isLoggedIn())) {
            root.addView(buildErrorCard(UserFacingError(
                ErrorKind.LOGIN_REQUIRED, GuestMode.libraryLoginMessage(libraryTab),
                UserFacingErrors.LOGIN_HINT + ". Без входа доступны «Новинки».", requiresLogin = true
            )))
            return root
        }

        val tabTracks = libraryByTab[libraryTab].orEmpty()
        val list = when (libraryTab) {
            "Понравившиеся" -> if (tabTracks.isNotEmpty()) tabTracks else prefs.likedTracks
            "История" -> if (tabTracks.isNotEmpty()) tabTracks else prefs.historyTracks
            else -> tabTracks
        }

        if (list.isEmpty()) {
            val libErr = libraryErrorByTab[libraryTab]
            if (libErr != null) {
                root.addView(buildErrorCard(libErr, onRetry = { loadLibraryTab() }))
                return root
            }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = cardBg(currentSkin.surface, currentSkin.border, currentSkin.radiusDp)
            }
            card.addView(TextView(this).apply {
                text = if (libraryLoadingTab == libraryTab) "Загружаем медиатеку…"
                else "Список пока пуст. Ставьте лайки трекам в плеере или найдите музыку в «Поиске»."
                setTextColor(currentSkin.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(13.5f))
                setPadding(dp(8), dp(12), dp(8), dp(12))
            })
            root.addView(card)
            return root
        }
        val sourceTab = libraryTab
        root.addView(libraryRecyclerView(list) { idx, _ ->
            queueManager.setQueueAndSelect(list, idx)
            queueOrigin = when (sourceTab) {
                "История" -> ru.charikov.ytmcar.player.QueueOrigin.HISTORY
                "Плейлисты" -> ru.charikov.ytmcar.player.QueueOrigin.PLAYLIST
                else -> ru.charikov.ytmcar.player.QueueOrigin.LIBRARY
            }
            prefs.savedQueue = queueManager.tracks
            if (queueOrigin == ru.charikov.ytmcar.player.QueueOrigin.LIBRARY) guestQueueAwaitingAccount = false
            playTrackAt(idx)
            switchTab("player")
        })
        return root
    }

    // ==================== 4. QUEUE TAB ====================
    private var queueRecycler: RecyclerView? = null
    private var queueScrollState: android.os.Parcelable? = null

    private fun rememberQueueScroll() {
        val rv = queueRecycler ?: return
        queueScrollState = rv.layoutManager?.onSaveInstanceState()
    }

    // #27: virtualized «Очередь». Only visible rows are created, so 1,356+ tracks open instantly.
    private inner class QueueTrackAdapter(
        private val items: List<YtmTrack>,
        private val currentIndex: Int,
        private val onClick: (Int) -> Unit
    ) : RecyclerView.Adapter<QueueTrackAdapter.VH>() {
        inner class VH(
            val row: LinearLayout,
            val title: TextView,
            val artist: TextView,
            val duration: TextView
        ) : RecyclerView.ViewHolder(row)

        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long {
            val id = items[position].videoId
            return if (id.isBlank()) position.toLong() else (id.hashCode().toLong() shl 20) xor position.toLong()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val textCol = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val title = TextView(this@MainActivity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(14f))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val artist = TextView(this@MainActivity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(title)
            textCol.addView(artist)
            row.addView(textCol)
            val duration = TextView(this@MainActivity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
                setPadding(dp(8), 0, 0, 0)
            }
            row.addView(duration)
            return VH(row, title, artist, duration)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val t = items[position]
            val active = position == currentIndex
            holder.row.background = if (active) cardBg(blendAlpha(currentSkin.accent, 36), currentSkin.accent, 10) else null
            holder.title.text = t.title
            holder.title.setTextColor(if (active) currentSkin.accent else currentSkin.text)
            holder.title.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            holder.artist.text = t.artist.ifBlank { "YouTube Music" }
            holder.artist.setTextColor(currentSkin.textMuted)
            if (t.durationSec > 0) {
                holder.duration.visibility = View.VISIBLE
                holder.duration.text = formatSec(t.durationSec)
            } else {
                holder.duration.visibility = View.GONE
            }
            holder.duration.setTextColor(currentSkin.textMuted)
            holder.row.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onClick(pos)
            }
        }
    }

    private fun buildQueueView(): View {
        rememberQueueScroll()
        queueRecycler = null
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        val radioCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = cardBg(currentSkin.surface, currentSkin.border, currentSkin.radiusDp)
        }
        radioCard.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_ios_radio)
            imageTintList = ColorStateList.valueOf(currentSkin.accent)
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
        })
        radioCard.addView(TextView(this).apply {
            text = "Авторадио (похожие треки после конца очереди)"
            setTextColor(currentSkin.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(13.5f))
            setPadding(dp(10), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        radioCard.addView(Switch(this).apply {
            isChecked = prefs.autoradioEnabled
            setOnCheckedChangeListener { _, checked -> prefs.autoradioEnabled = checked }
        })
        root.addView(radioCard)
        root.addView(spaceV(10))

        if (queueManager.isEmpty) {
            val listCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = cardBg(currentSkin.surface, currentSkin.border, currentSkin.radiusDp)
            }
            listCard.addView(TextView(this).apply {
                text = "Очередь пуста"
                setTextColor(currentSkin.textMuted)
                setPadding(dp(8), dp(12), dp(8), dp(12))
            })
            root.addView(listCard)
            return root
        }

        val curIdx = queueManager.currentIndex
        val items = queueManager.tracks.toList()
        val rv = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = QueueTrackAdapter(items, curIdx) { idx ->
                playTrackAt(idx, keepWave = playlistReturn.mode != MusicSourceMode.LIBRARY)
                switchTab("player")
            }
            setPadding(dp(10), dp(10), dp(10), dp(10))
            clipToPadding = false
            background = cardBg(currentSkin.surface, currentSkin.border, currentSkin.radiusDp)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            itemAnimator = null
            setHasFixedSize(true)
        }
        queueScrollState?.let { st -> rv.layoutManager?.onRestoreInstanceState(st) }
        queueRecycler = rv
        root.addView(rv)
        return root
    }

    // ==================== 5. SETTINGS TAB ====================
    private var quickJsDiagnosticJob: Job? = null
    private var quickJsDiagnosticResult = "Локальная проверка не выполнялась"
    private var quickJsDiagnosticText: TextView? = null

    private fun shouldShowSetupWizardOnLaunch(): Boolean {
        if (prefs.setupWizardStep in 1..4) return true
        if (prefs.setupWizardStep != 0) return false
        return runCatching {
            @Suppress("DEPRECATION")
            val info = packageManager.getPackageInfo(packageName, 0)
            info.firstInstallTime == info.lastUpdateTime
        }.getOrDefault(false)
    }

    private fun showSetupWizard() {
        if (isDestroyed || isFinishing) return
        if (setupWizard?.isShowing == true) return
        if (setupWizard == null || prefs.setupWizardStep !in 1..4) {
            setupWizard = SetupWizard(
                activity = this,
                scope = lifecycleScope,
                initialStep = prefs.setupWizardStep.takeIf { it in 1..4 } ?: 1,
                callbacks = SetupWizard.Callbacks(
                    persist = { step, finished ->
                        prefs.setupWizardStep = if (finished) 5 else step
                        if (finished) refreshTabPreserveScroll("settings")
                    },
                    skinIndex = { prefs.skinIndex },
                    setSkin = { index -> prefs.skinIndex = index; renderAll() },
                    language = { prefs.videoAudioLanguage },
                    setLanguage = { prefs.videoAudioLanguage = it },
                    quality = { prefs.videoQuality },
                    setQuality = { prefs.videoQuality = it },
                    networkTransitioning = { isVpnTransitioning },
                    authState = {
                        WizardAuthPresentation.Snapshot(
                            oauth = SessionDiagnostics.oauthState(
                                prefs.ytmOAuthToken.isNotBlank(), prefs.ytmTokenExpiresAtMs, System.currentTimeMillis()
                            ),
                            hasCookies = prefs.ytmCookies.isNotBlank(),
                            phase = deviceAuthPhase,
                            serverConfirmed = deviceAuthConfirmedGeneration == authSessionGeneration.get(),
                            code = deviceSession?.let {
                                WizardAuthPresentation.Code(it.userCode, it.verificationUrl, deviceCodeDeadlineElapsedMs)
                            },
                            detail = deviceAuthStatus,
                            pollInFlight = deviceAuthPollInFlight
                        )
                    },
                    onVpnSettings = {
                        switchTab("settings", force = true)
                        (contentContainer.getChildAt(0) as? ScrollView)?.post {
                            (contentContainer.getChildAt(0) as? ScrollView)?.scrollTo(0, 0)
                        }
                    },
                    onRequestAuth = { startDeviceAuth() },
                    onCancelAuthAttempt = { cancelDeviceAuthAttempt() }
                )
            )
        }
        setupWizard?.show()
    }

    private fun wizardResumeButton(): View = actionBtn("Продолжить мастер настройки", true) { showSetupWizard() }

    private fun buildVideoLanguageSettingsCard(): View {
        val card = sectionCard("Видео")
        card.addView(actionBtn("Язык звука: " + prefs.videoAudioLanguage.label, false) {
            val choices = VideoAudioLanguage.entries
            AlertDialog.Builder(this)
                .setTitle("Язык звуковой дорожки видео")
                .setSingleChoiceItems(choices.map { it.label }.toTypedArray(),
                    choices.indexOf(prefs.videoAudioLanguage)) { dialog, which ->
                    prefs.videoAudioLanguage = choices[which]
                    dialog.dismiss()
                    refreshTabPreserveScroll("settings")
                    toast("Язык звука: " + prefs.videoAudioLanguage.label)
                }
                .setNegativeButton("Отмена", null)
                .show()
        })
        card.addView(TextView(this).apply {
            text = "Язык не зависит от настроек ГУ. Если нужной дорожки нет, используется оригинальная при наличии данных о ней. Применяется при открытии следующего ролика; музыку не меняет."
            setTextColor(currentSkin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
            setPadding(0, dp(8), 0, 0)
        })
        card.addView(spaceV(10))
        card.addView(actionBtn("Разрешение по умолчанию: " + prefs.videoQuality.shortLabel(), false) {
            val choices = VideoQuality.USER_CHOICES
            AlertDialog.Builder(this)
                .setTitle("Разрешение по умолчанию для видео")
                .setSingleChoiceItems(choices.map { it.recommendedLabel() }.toTypedArray(),
                    choices.indexOf(prefs.videoQuality)) { dialog, which ->
                    prefs.videoQuality = choices[which]
                    dialog.dismiss()
                    refreshTabPreserveScroll("settings")
                    toast("Разрешение видео: " + prefs.videoQuality.shortLabel())
                }
                .setNegativeButton("Отмена", null)
                .show()
        })
        card.addView(TextView(this).apply {
            text = "720p рекомендуется. Настройка применяется при открытии ролика; если разрешение недоступно, выбирается доступное."
            setTextColor(currentSkin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
            setPadding(0, dp(8), 0, 0)
        })
        return card
    }

    private fun buildSettingsView(): View {
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(16))
        }

        val setupCard = sectionCard("Первоначальная настройка")
        setupCard.addView(actionBtn(
            if (prefs.setupWizardStep in 1..4) "Продолжить мастер настройки" else "Открыть мастер настройки",
            false
        ) { showSetupWizard() })
        root.addView(setupCard)
        root.addView(spaceV(12))

        // 5.1 Built-in VPN Card (Explicit Protocol Selector + 2 Modes + Live Connection Log)
        val vlessCard = sectionCard("Встроенный VPN")
        val activeProtocol = prefs.vpnProtocol

        // Protocol selector segmented toggle: VLESS | AmneziaWG 3.1
        val protoRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnProtoVless = segmentBtn(VpnProtocol.VLESS.label, activeProtocol == VpnProtocol.VLESS) {
            if (prefs.vpnProtocol != VpnProtocol.VLESS) {
                if (XrayManager.isRunning && XrayManager.activeProfile?.isAwg() == true) {
                    stopVless()
                }
                prefs.vpnProtocol = VpnProtocol.VLESS
                VpnLogBuffer.append("Выбран протокол: VLESS")
                refreshTabPreserveScroll("settings")
            }
        }
        val btnProtoAwg = segmentBtn(VpnProtocol.AWG.label, activeProtocol == VpnProtocol.AWG) {
            if (prefs.vpnProtocol != VpnProtocol.AWG) {
                if (XrayManager.isRunning && XrayManager.activeProfile?.isAwg() != true) {
                    stopVless()
                }
                prefs.vpnProtocol = VpnProtocol.AWG
                VpnLogBuffer.append("Выбран протокол: AmneziaWG 3.1")
                refreshTabPreserveScroll("settings")
            }
        }
        protoRow.addView(btnProtoVless, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        protoRow.addView(spaceH(8))
        protoRow.addView(btnProtoAwg, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        vlessCard.addView(protoRow)
        vlessCard.addView(spaceV(10))

        val extSystemVpn = ExternalVpnDetector.isExternalSystemVpnActive(this)
        if (extSystemVpn) {
            vlessCard.addView(TextView(this).apply {
                text = if (externalSystemVpnBypassed) {
                    "Обнаружен системный VPN ГУ · YouTube доступен напрямую"
                } else {
                    "Обнаружен системный VPN ГУ"
                }
                setTextColor(currentSkin.accent)
                setTypeface(null, Typeface.BOLD)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12.5f))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            vlessCard.addView(spaceV(6))
        }

        val protoProfiles = prefs.profilesForProtocol(activeProtocol)
        val activeProf = prefs.activeProfileForProtocol(activeProtocol)
        val runningMatchesProtocol = XrayManager.isRunning &&
            (XrayManager.activeProfile?.isAwg() == (activeProtocol == VpnProtocol.AWG))
        val statusInfo = TextView(this).apply {
            val srv = activeProf?.let { "[" + it.protocolBadge() + "] " + it.name + " · " + it.summary() }
                ?: ("Сервер " + activeProtocol.label + " не добавлен")
            val statePrefix = when {
                isVpnTransitioning -> vpnTransitionLabel
                runningMatchesProtocol && vlessLatencyMs > 0L -> "Подключено · " + vlessLatencyMs + " мс"
                runningMatchesProtocol -> "Подключено"
                else -> vlessStatusText
            }
            text = statePrefix + " · " + srv
            setTextColor(if (runningMatchesProtocol) currentSkin.accent else currentSkin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(13f))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        vlessCard.addView(statusInfo)
        val vpnErr = vpnLastError
        if (vpnErr != null && !isVpnTransitioning && !XrayManager.isRunning) {
            vlessCard.addView(TextView(this).apply {
                text = vpnErr.message + "\n" + vpnErr.hint
                setTextColor(currentSkin.accent2)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
                setPadding(0, dp(4), 0, 0)
            })
        }
        vlessCard.addView(spaceV(8))

        val toggleLabel = when {
            isVpnTransitioning -> vpnTransitionLabel
            runningMatchesProtocol -> "Выключить"
            else -> "Включить"
        }
        // #08: while connecting, the button stays tappable as «Выключить» so a manual OFF always works.
        val connectingNow = isVpnTransitioning && vpnTransitionLabel != "Остановка…"
        val toggleVpnBtn = actionBtn(if (connectingNow) "Выключить" else toggleLabel, runningMatchesProtocol && !isVpnTransitioning, R.drawable.ic_ios_shield) {
            if (isVpnTransitioning && !connectingNow) return@actionBtn
            if (connectingNow || runningMatchesProtocol) {
                stopVless()
            } else if (activeProf != null) {
                lifecycleScope.launch { startVlessProfile(activeProf) }
            } else {
                showPasteVlessDialog(activeProtocol)
            }
        }.apply {
            isEnabled = !isVpnTransitioning || connectingNow
            alpha = if (isVpnTransitioning && !connectingNow) 0.65f else 1f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        vlessCard.addView(toggleVpnBtn)
        vlessCard.addView(spaceV(10))

        // Mode segmented buttons: ONLY 2 modes as requested
        val modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnAppOnly = segmentBtn(VlessMode.APP_ONLY.label, prefs.vlessMode == VlessMode.APP_ONLY) {
            prefs.vlessMode = VlessMode.APP_ONLY
            stopSystemVpnTunnel()
            refreshTabPreserveScroll("settings")
        }
        val btnSystem = segmentBtn(VlessMode.SYSTEM_VPN.label, prefs.vlessMode == VlessMode.SYSTEM_VPN) {
            prefs.vlessMode = VlessMode.SYSTEM_VPN
            if (XrayManager.isRunning) requestAndStartSystemVpn()
            refreshTabPreserveScroll("settings")
        }
        modeRow.addView(btnAppOnly, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        modeRow.addView(spaceH(8))
        modeRow.addView(btnSystem, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        vlessCard.addView(modeRow)
        vlessCard.addView(spaceV(6))
        vlessCard.addView(TextView(this).apply {
            text = if (prefs.vlessMode == VlessMode.APP_ONLY) {
                "Через " + activeProtocol.label + " идёт только трафик этого приложения. Остальные приложения ГУ работают напрямую."
            } else {
                "Системный VPN через Android VpnService + TUN: весь трафик головного устройства идёт через " + activeProtocol.label + "."
            }
            setTextColor(currentSkin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
        })
        vlessCard.addView(spaceV(10))

        // Protocol-specific import & server buttons with equal weights so ZERO buttons clip on narrow screens
        val importRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        if (activeProtocol == VpnProtocol.AWG) {
            importRow.addView(
                actionBtn("Вставить .conf", false, R.drawable.ic_ios_doc) { showPasteVlessDialog(VpnProtocol.AWG) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            importRow.addView(spaceH(6))
            importRow.addView(
                actionBtn("Файл .conf", false, R.drawable.ic_ios_folder) { vlessFilePicker.launch(arrayOf("*/*")) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
        } else {
            importRow.addView(
                actionBtn("Вставить vless://", false, R.drawable.ic_ios_doc) { showPasteVlessDialog(VpnProtocol.VLESS) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            importRow.addView(spaceH(6))
            importRow.addView(
                actionBtn("Файл JSON", false, R.drawable.ic_ios_folder) { vlessFilePicker.launch(arrayOf("*/*")) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            if (prefs.vlessSubscriptionUrl.isNotBlank()) {
                importRow.addView(spaceH(6))
                val refreshBtn = FrameLayout(this).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                    background = cardBg(currentSkin.surface2, currentSkin.border, currentSkin.radiusDp)
                    contentDescription = "Обновить подписку"
                    setOnClickListener { importVlessInput(prefs.vlessSubscriptionUrl) }
                }
                refreshBtn.addView(ImageView(this).apply {
                    setImageResource(R.drawable.ic_ios_refresh)
                    imageTintList = ColorStateList.valueOf(currentSkin.text)
                    layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
                })
                importRow.addView(refreshBtn)
            }
        }
        vlessCard.addView(importRow)

        if (protoProfiles.isNotEmpty()) {
            vlessCard.addView(spaceV(8))
            vlessCard.addView(
                actionBtn("Выбрать сервер " + activeProtocol.label + " (" + protoProfiles.size + ")", false, R.drawable.ic_ios_queue) {
                    showServerPickerDialog(protoProfiles, activeProtocol)
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }

        // Automatic backup VPN failover toggle (VLESS <-> AmneziaWG)
        vlessCard.addView(spaceV(10))
        val failoverRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        failoverRow.addView(TextView(this).apply {
            text = "Автопереключение на резервный VPN (VLESS ↔ AWG после 2 сбоев)"
            setTextColor(currentSkin.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12.5f))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(0, 0, dp(8), 0)
        })
        failoverRow.addView(Switch(this).apply {
            isChecked = prefs.vpnAutoFailover
            setOnCheckedChangeListener { _, checked -> prefs.vpnAutoFailover = checked }
        })
        vlessCard.addView(failoverRow)

        // Live Connection Log box inside VPN card
        vlessCard.addView(spaceV(12))
        val logHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        logHeader.addView(TextView(this).apply {
            text = "Лог подключения"
            setTextColor(currentSkin.text)
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12.5f))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        logHeader.addView(actionBtn("Копировать", false, R.drawable.ic_ios_doc) {
            val txt = VpnLogBuffer.asText()
            if (txt.isBlank()) {
                toast("Лог пуст")
            } else {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("VPN Log", txt))
                toast("Лог скопирован")
            }
        })
        logHeader.addView(spaceH(6))
        logHeader.addView(actionBtn("Очистить", false) {
            VpnLogBuffer.clear()
        })
        vlessCard.addView(logHeader)
        vlessCard.addView(spaceV(6))

        val logTv = TextView(this).apply {
            text = VpnLogBuffer.asText().ifBlank { "Лог пуст — нажмите «Включить» для подключения." }
            setTextColor(currentSkin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(10.5f))
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        val logScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(132))
            background = cardBg(currentSkin.surface2, currentSkin.border, currentSkin.radiusDp)
            isNestedScrollingEnabled = true
            addView(logTv)
            post { fullScroll(View.FOCUS_DOWN) }
        }
        vpnLogTextView = logTv
        vpnLogScrollView = logScroll
        VpnLogBuffer.onChanged = {
            runOnUiThread { updateVpnLogViewInPlace() }
        }
        vlessCard.addView(logScroll)

        // Wi-Fi QR transfer from phone (started on-demand with a fresh session token)
        vlessCard.addView(spaceV(12))
        val wifiBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = cardBg(currentSkin.surface2, currentSkin.border, currentSkin.radiusDp)
        }
        wifiBox.addView(TextView(this).apply {
            text = "Передача с телефона по Wi-Fi"
            setTextColor(currentSkin.text)
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(13.5f))
        })
        wifiBox.addView(TextView(this).apply {
            text = "Временный QR-сервер с одноразовым токеном для передачи vless://, подписки или cookies.txt. Включается только пока открыто окно QR."
            setTextColor(currentSkin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(11.5f))
            setPadding(0, dp(3), 0, dp(8))
        })
        wifiBox.addView(actionBtn("Открыть QR для передачи по Wi-Fi", false, R.drawable.ic_ios_qrcode) {
            showWifiQrDialog()
        })
        vlessCard.addView(wifiBox)
        if (prefs.setupWizardStep == 1) { vlessCard.addView(spaceV(8)); vlessCard.addView(wizardResumeButton()) }
        root.addView(vlessCard)
        root.addView(spaceV(12))

        // 5.2 Auto & Sound Card (including "Включать музыку при старте приложения")
        val autoCard = sectionCard("Авто и звук")
        val cbAutoStart = CheckBox(this).apply {
            text = "Включать музыку при старте приложения"
            isChecked = prefs.autoStartMusic
            setTextColor(currentSkin.text)
            buttonTintList = ColorStateList.valueOf(currentSkin.accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(14f))
            setOnCheckedChangeListener { _, checked -> prefs.autoStartMusic = checked }
        }
        autoCard.addView(cbAutoStart)
        autoCard.addView(TextView(this).apply {
            text = "При запуске приложение само включит VLESS, дождётся туннеля и автоматически запустит музыку."
            setTextColor(currentSkin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
            setPadding(dp(32), 0, 0, dp(10))
        })

        autoCard.addView(TextView(this).apply {
            text = "Кнопки на руле: активны через MediaSession и MediaButtonReceiver (как в Яндекс Музыке)."
            setTextColor(currentSkin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12.5f))
            setPadding(0, 0, 0, dp(10))
        })

        // UI Scale 85%-125%
        val scaleLabel = TextView(this).apply {
            text = "Масштаб интерфейса: " + prefs.uiScale + "%"
            setTextColor(currentSkin.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(13.5f))
        }
        val scaleBar = SeekBar(this).apply {
            max = 8 // 85..125 step 5
            progress = ((prefs.uiScale - 85) / 5).coerceIn(0, 8)
            progressTintList = ColorStateList.valueOf(currentSkin.accent)
            thumbTintList = ColorStateList.valueOf(currentSkin.accent)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = 85 + p * 5
                    scaleLabel.text = "Масштаб интерфейса: " + v + "%"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    val v = 85 + (sb?.progress ?: 3) * 5
                    prefs.uiScale = v
                    renderAll()
                }
            })
        }
        autoCard.addView(scaleLabel)
        autoCard.addView(scaleBar)
        root.addView(autoCard)
        root.addView(spaceV(12))

        // 5.2b Sound & Equalizer Card (Loudness, Navigator Focus, 5-band EQ)
        root.addView(buildSoundSettingsCard())
        root.addView(spaceV(12))

        root.addView(buildVideoLanguageSettingsCard())
        root.addView(spaceV(12))

        // 5.3 YouTube Music Account Card (Android TV Device Code + Cookies)
        val authCard = sectionCard("Аккаунт YouTube Music (без Google-сервисов)")
        val sess = deviceSession
        val hasOAuth = prefs.ytmOAuthToken.isNotBlank()
        val localOAuth = ru.charikov.ytmcar.ui.SessionDiagnostics.oauthState(
            hasOAuth, prefs.ytmTokenExpiresAtMs, System.currentTimeMillis()
        )

        if (hasOAuth) {
            authCard.addView(TextView(this).apply {
                text = when (localOAuth) {
                    ru.charikov.ytmcar.ui.SessionDiagnostics.OAuthState.EXPIRED -> "Аккаунт сохранён, срок действия токена истёк"
                    ru.charikov.ytmcar.ui.SessionDiagnostics.OAuthState.EXPIRY_UNKNOWN -> "Аккаунт сохранён, срок действия токена неизвестен"
                    else -> "Аккаунт сохранён (вход как Android TV); доступ проверяет YouTube"
                }
                setTextColor(currentSkin.accent)
                setTypeface(null, Typeface.BOLD)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(14f))
                setPadding(0, 0, 0, dp(8))
            })
            val loggedRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            loggedRow.addView(actionBtn("Выйти", false, R.drawable.ic_ios_refresh) {
                authSessionGeneration.incrementAndGet()
                devicePollJob?.cancel()
                deviceSession = null
                deviceAuthPhase = WizardAuthPresentation.Phase.IDLE
                deviceAuthConfirmedGeneration = null
                deviceCodeDeadlineElapsedMs = 0L
                deviceAuthPollInFlight = false
                prefs.ytmOAuthToken = ""
                prefs.ytmRefreshToken = ""
                prefs.ytmTokenExpiresAtMs = 0L
                deviceAuthStatus = "Выход выполнен"
                reloginOffered = false
                onAuthStateChanged()
                refreshTabPreserveScroll("settings")
            })
            if (reloginOffered || localOAuth != ru.charikov.ytmcar.ui.SessionDiagnostics.OAuthState.VALID_LOCALLY) {
                loggedRow.addView(spaceH(6))
                loggedRow.addView(actionBtn("Войти заново", true, R.drawable.ic_ios_qrcode) {
                    authSessionGeneration.incrementAndGet()
                    devicePollJob?.cancel()
                    deviceSession = null
                    deviceAuthPhase = WizardAuthPresentation.Phase.IDLE
                    deviceAuthConfirmedGeneration = null
                    deviceCodeDeadlineElapsedMs = 0L
                    deviceAuthPollInFlight = false
                    prefs.ytmOAuthToken = ""
                    prefs.ytmRefreshToken = ""
                    prefs.ytmTokenExpiresAtMs = 0L
                    reloginOffered = false
                    onAuthStateChanged()
                    startDeviceAuth()
                })
            }
            loggedRow.addView(spaceH(6))
            loggedRow.addView(actionBtn("cookies.txt", false, R.drawable.ic_ios_folder) {
                cookiesFilePicker.launch(arrayOf("*/*"))
            })
            loggedRow.addView(spaceH(6))
            loggedRow.addView(actionBtn("Вставить cookies", false, R.drawable.ic_ios_doc) { showPasteCookiesDialog() })
            authCard.addView(loggedRow)
        } else if (sess != null) {
            val qrTarget = WizardAuthPresentation.qrTarget(sess.verificationUrl, sess.userCode)
            val authRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            authRow.addView(ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(120), dp(120))
                val image = qrTarget?.let { runCatching { QrGenerator.generate(it, 320, 4) }.getOrNull() }
                setImageBitmap(image)
                visibility = if (image == null) View.GONE else View.VISIBLE
            })
            authRow.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(TextView(context).apply {
                    text = sess.userCode
                    setTextColor(currentSkin.accent)
                    setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(21f))
                    setPadding(0, 0, 0, dp(4))
                })
                addView(TextView(context).apply {
                    text = "1. Отсканируйте QR или откройте google.com/device\n2. Введите код: " + sess.userCode + "\n3. Подтвердите вход на телефоне"
                    setTextColor(currentSkin.text)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
                    setPadding(0, 0, 0, dp(4))
                })
                addView(TextView(context).apply {
                    text = "Статус: " + deviceAuthStatus
                    setTextColor(currentSkin.textMuted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(11.5f))
                })
            })
            authCard.addView(authRow)
            authCard.addView(spaceV(10))
            val tvBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            tvBtns.addView(actionBtn("Обновить код", false, R.drawable.ic_ios_refresh) { startDeviceAuth() })
            tvBtns.addView(spaceH(6))
            tvBtns.addView(actionBtn("cookies.txt", false, R.drawable.ic_ios_folder) {
                cookiesFilePicker.launch(arrayOf("*/*"))
            })
            tvBtns.addView(spaceH(6))
            tvBtns.addView(actionBtn("Вставить cookies", false, R.drawable.ic_ios_doc) { showPasteCookiesDialog() })
            authCard.addView(tvBtns)
        } else {
            authCard.addView(TextView(this).apply {
                text = "Вход как Android TV (без Google-сервисов). Нажмите «Получить код», после этого появятся код и QR для подтверждения с телефона."
                setTextColor(currentSkin.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12.5f))
                setPadding(0, 0, 0, dp(6))
            })
            if (deviceAuthStatus.isNotBlank() && deviceAuthStatus != "Не подключено") {
                authCard.addView(TextView(this).apply {
                    text = deviceAuthStatus
                    setTextColor(currentSkin.accent2)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
                    setPadding(0, 0, 0, dp(8))
                })
            }
            val tvBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            tvBtns.addView(actionBtn("Получить код", true, R.drawable.ic_ios_qrcode) { startDeviceAuth() })
            tvBtns.addView(spaceH(6))
            tvBtns.addView(actionBtn("cookies.txt", false, R.drawable.ic_ios_folder) {
                cookiesFilePicker.launch(arrayOf("*/*"))
            })
            tvBtns.addView(spaceH(6))
            tvBtns.addView(actionBtn("Вставить cookies", false, R.drawable.ic_ios_doc) { showPasteCookiesDialog() })
            authCard.addView(tvBtns)
        }
        if (prefs.ytmCookies.isNotBlank()) {
            authCard.addView(TextView(this).apply {
                text = "Cookies загружены (SAPISID активен для лайков и медиатеки)"
                setTextColor(currentSkin.accent)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
                setPadding(0, dp(6), 0, 0)
            })
        }
        if (prefs.setupWizardStep == 4) { authCard.addView(spaceV(8)); authCard.addView(wizardResumeButton()) }
        settingsAuthCard = authCard
        root.addView(authCard)
        root.addView(spaceV(12))

        // Device-only diagnostics: the QuickJS check runs fixed local scripts, not media or network code.
        val compatibilityCard = sectionCard("Совместимость Android")
        val webViewPackage = try {
            android.webkit.WebView.getCurrentWebViewPackage()
        } catch (_: RuntimeException) {
            null
        } catch (_: LinkageError) {
            null
        }
        val webViewVersion = webViewPackage?.versionName ?: "не определяется"
        compatibilityCard.addView(TextView(this).apply {
            text = "Android " + android.os.Build.VERSION.RELEASE + " (API " +
                android.os.Build.VERSION.SDK_INT + ")\nWebView: " + webViewVersion
            setTextColor(currentSkin.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
        })
        val compatibilityResult = TextView(this).apply {
            text = quickJsDiagnosticResult
            setTextColor(currentSkin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
            setPadding(0, dp(6), 0, dp(6))
        }
        quickJsDiagnosticText = compatibilityResult
        compatibilityCard.addView(compatibilityResult)
        compatibilityCard.addView(actionBtn("Проверить QuickJS", false, R.drawable.ic_ios_refresh) {
            if (quickJsDiagnosticJob?.isActive == true) {
                toast("Проверка уже выполняется")
                return@actionBtn
            }
            quickJsDiagnosticResult = "Проверка выполняется…"
            compatibilityResult.text = quickJsDiagnosticResult
            quickJsDiagnosticJob = lifecycleScope.launch {
                val result = withContext(Dispatchers.Default) {
                    ru.charikov.ytmcar.ui.QuickJsDiagnostics.runOfflineCheck()
                }
                quickJsDiagnosticResult = result
                quickJsDiagnosticText?.takeIf { it.isAttachedToWindow }?.text = result
                toast(result)
            }
        })
        root.addView(compatibilityCard)
        root.addView(spaceV(12))

        // 5.4 All 20 Car Skins Grid
        val skinsCard = sectionCard("Скины (20 тем для авто)")
        val cols = if (resources.displayMetrics.widthPixels >= 1200) 4 else 2
        val skins = SkinRepository.skins
        var i = 0
        while (i < skins.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 0, 0, dp(8))
            }
            for (c in 0 until cols) {
                val idx = i + c
                if (idx < skins.size) {
                    val sk = skins[idx]
                    val selected = idx == prefs.skinIndex
                    val tile = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(10), dp(8), dp(10), dp(8))
                        background = cardBg(sk.bg, if (selected) sk.accent else sk.border, sk.radiusDp, if (selected) 3 else 1)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (c > 0) marginStart = dp(8)
                        }
                        addView(TextView(context).apply {
                            text = (idx + 1).toString() + ". " + sk.name
                            setTextColor(sk.text)
                            setTypeface(null, Typeface.BOLD)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12.5f))
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        })
                        addView(TextView(context).apply {
                            text = sk.desc
                            setTextColor(sk.textMuted)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(10.5f))
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        })
                        val bar = View(context).apply {
                            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4)).apply {
                                topMargin = dp(6)
                            }
                            setBackgroundColor(sk.accent)
                        }
                        addView(bar)
                        setOnClickListener {
                            prefs.skinIndex = idx
                            renderAll()
                        }
                    }
                    row.addView(tile)
                } else {
                    row.addView(View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                    })
                }
            }
            skinsCard.addView(row)
            i += cols
        }
        root.addView(skinsCard)

        scroll.addView(root)
        return scroll
    }


    private fun waveOrReleaseBtn(iconRes: Int, label: String, active: Boolean, onClick: () -> Unit): View {
        val btn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = cardBg(
                if (active) blendAlpha(currentSkin.accent, 48) else currentSkin.surface2,
                if (active) currentSkin.accent else currentSkin.border,
                10
            )
            contentDescription = label
            setOnClickListener { onClick() }
        }
        btn.addView(ImageView(this).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(if (active) currentSkin.accent else currentSkin.text)
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
        })
        val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        if (widthDp >= 520f) {
            btn.addView(spaceH(5))
            btn.addView(TextView(this).apply {
                text = label
                setTextColor(if (active) currentSkin.accent else currentSkin.text)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12.5f))
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
            })
        }
        if (iconRes == R.drawable.ic_ios_wave) waveButton = btn
        return btn
    }

    private var waveAutoStartReqId: Long = -1L
    private var waveAutoStartPauseGen: Long = 0L

    private fun ensureWaveAutoStarted(ctrl: Player) {
        val req = waveAutoStartReqId
        if (req < 0L) return
        val selected = queueManager.currentTrack?.videoId
        val hasTrack = selected != null && ctrl.currentMediaItem?.mediaId == selected
        if (!hasTrack && req == playRequestId.get()) return
        waveAutoStartReqId = -1L
        if (ru.charikov.ytmcar.player.WaveAutoStartPolicy.shouldForceStart(
                waveActive = playlistReturn.mode == MusicSourceMode.TRACK_WAVE,
                sameRequest = req == playRequestId.get(),
                playerHasTrack = hasTrack,
                playWhenReady = ctrl.playWhenReady,
                externalPauseSinceTap = PlaybackService.externalPauseGeneration != waveAutoStartPauseGen,
                userPaused = userPausedMusic,
                focusPaused = PlaybackService.isTechnicalFocusPause()
            )) {
            playControllerDirectly(ctrl)
        }
    }

    private fun startTrackWave() {
        dismissGuestMyTracksCard()
        if (playlistReturn.mode == MusicSourceMode.TRACK_WAVE) {
            returnToLibraryPlaylist()
            return
        }
        val currentSeed = queueManager.currentTrack
        if (currentSeed == null && isLoggedIn()) {
            toast("Сначала включите трек")
            return
        }
        toast(if (currentSeed != null) "Волна по треку…" else "Запускаем волну…")
        val initialSession = currentSeed?.let { trackWave.startSession(it) }
        val seedReqId = playRequestId.get()
        val switchGen = ++modeSwitchGeneration
        waveJob?.cancel()
        waveRefillJob?.cancel()
        newReleasesPlayJob?.cancel()
        waveJob = lifecycleScope.launch {
            ensureVpnReadyIfNeeded()
            var seedError: Throwable? = null
            val seed = currentSeed ?: run {
                val cached = GuestMode.pickWaveSeed(NewReleasesMixer.slice(newReleasesRepo.cachedIfFresh() ?: newReleaseBuckets, NewReleaseSlice.ALL))
                cached ?: run {
                    val q = GuestMode.PUBLIC_WAVE_SEED_QUERIES.random()
                    val found = ytm.search(q, "Треки")
                    seedError = found.exceptionOrNull()
                    GuestMode.pickWaveSeed(found.getOrNull().orEmpty())
                }
            }
            if (switchGen != modeSwitchGeneration) return@launch
            if (currentSeed == null && playRequestId.get() != seedReqId) return@launch
            if (seed == null) {
                showUserError(UserFacingErrors.from(seedError, ErrorContext.MUSIC, isLoggedIn()))
                return@launch
            }
            val session = initialSession ?: trackWave.startSession(seed)
            val radio = ytm.getTrackRadio(seed.videoId)
            val batch = radio.getOrNull()
            if (switchGen != modeSwitchGeneration) return@launch
            if (!trackWave.isCurrentSession(session)) return@launch
            if (batch == null || batch.tracks.isEmpty()) {
                showUserError(UserFacingErrors.from(radio.exceptionOrNull(), ErrorContext.MUSIC, isLoggedIn()))
                trackWave.deactivate()
                if (activeTab == "player") renderContent(animate = false)
                return@launch
            }
            trackWave.continuation = batch.continuation
            val filtered = trackWave.filterBatch(batch.tracks, seed)
            if (filtered.isEmpty()) {
                showUserError(UserFacingError(ErrorKind.UNKNOWN, "Похожие треки не найдены", "Выберите другой трек и снова нажмите «Волна»"))
                trackWave.deactivate()
                return@launch
            }
            if (playlistReturn.mode == MusicSourceMode.LIBRARY) queueOriginBeforeGenerated = queueOrigin
            playlistReturn.enterGeneratedMode(MusicSourceMode.TRACK_WAVE, queueManager.tracks, queueManager.currentIndex)
            queueOrigin = ru.charikov.ytmcar.player.QueueOrigin.WAVE
            queueManager.setQueueAndSelect(filtered, 0)
            prefs.savedQueue = queueManager.tracks
            prefs.lastTrackIndex = 0
            waveAdvanceAfterRefill = false
            playTrackAt(0, keepWave = true)
            waveAutoStartReqId = playRequestId.get()
            waveAutoStartPauseGen = PlaybackService.externalPauseGeneration
            if (activeTab == "player") renderContent(animate = false)
            refreshModeSwitcherHighlight()
            toast("Волна по треку")
        }
    }

    private fun returnToLibraryPlaylist() {
        modeSwitchGeneration++
        newReleasesLoading = false
        trackWave.deactivate()
        waveJob?.cancel()
        waveRefillJob?.cancel()
        val rawResult = playlistReturn.toggleOffToNextLibraryTrack(prefs.likedTracks)
        // #24: read the saved origin BEFORE any filtering. Only a proven «Мои треки» queue
        // drops external tracks; Search / History / Playlist / Unknown stay intact.
        val returningOrigin = queueOriginBeforeGenerated
        val result = ru.charikov.ytmcar.player.PlaylistReturnState.restoreSavedQueueForOrigin(
            rawResult, returningOrigin, ownLibraryTracks()
        ) { queue, own -> playlistReturn.keepOnlyOwnTracks(queue, own) }
        if (result.queue.isEmpty()) {
            if (isLoggedIn()) showBottomHint("Возврат к вашему плейлисту")
            else showBottomHint("Режим выключен")
            if (activeTab == "player") renderContent(animate = false)
            return
        }
        queueManager.setQueueAndSelect(result.queue, result.playIndex)
        queueOrigin = if (result.usedLikedFallback) ru.charikov.ytmcar.player.QueueOrigin.LIBRARY else returningOrigin
        prefs.savedQueue = queueManager.tracks
        prefs.lastTrackIndex = result.playIndex
        playTrackAt(result.playIndex, keepWave = true)
        showBottomHint("Возврат к вашему плейлисту")
        switchTab("player")
        if (activeTab == "player") renderContent(animate = false)
        refreshModeSwitcherHighlight()
    }

    private fun maybeRefillTrackWave(force: Boolean = false) {
        if (!force && !trackWave.shouldAutoRefill(queueManager.size, queueManager.currentIndex)) return
        if (!trackWave.active) return
        if (waveRefillJob?.isActive == true) return
        val session = trackWave.sessionId
        val epoch = currentMusicEpoch
        waveRefillJob = lifecycleScope.launch {
            val cont = trackWave.continuation
            var batch = if (!cont.isNullOrBlank()) ytm.getTrackRadio(trackWave.driftSeedVideoId(), cont).getOrNull() else null
            if (batch == null || batch.tracks.isEmpty()) {
                batch = ytm.getTrackRadio(trackWave.driftSeedVideoId()).getOrNull()
            }
            if (!trackWave.isCurrentSession(session)) return@launch
            if (PlaybackModeCoordinator.activeMode == PlaybackMode.MUSIC &&
                !PlaybackModeCoordinator.isCurrent(epoch, PlaybackMode.MUSIC) &&
                currentMusicEpoch != epoch
            ) {
                // A newer music session started; still allow refill if wave session is current.
            }
            if (batch == null) return@launch
            if (!batch.continuation.isNullOrBlank()) trackWave.continuation = batch.continuation
            else trackWave.continuation = null
            val recent = queueManager.tracks.takeLast(4).map { it.artist }
            val filtered = trackWave.filterBatch(batch.tracks, null, recent)
            val added = queueManager.appendAutoradio(filtered)
            if (added > 0 && waveAdvanceAfterRefill && queueManager.currentIndex < queueManager.size - 1) {
                waveAdvanceAfterRefill = false
                queueManager.next(fromUser = false)
                playTrackAt(queueManager.currentIndex, keepWave = true)
            }
            if (added > 0) {
                prefs.savedQueue = queueManager.tracks
                if (activeTab == "player") updatePlayerUpNextInPlace()
                else if (activeTab == "queue") refreshTabPreserveScroll("queue")
            }
        }
    }

    private fun startNewReleasesMix() {
        dismissGuestMyTracksCard()
        if (playlistReturn.mode == MusicSourceMode.NEW_RELEASES) {
            returnToLibraryPlaylist()
            return
        }
        toast("Загружаем новинки…")
        ensureNewReleasesLoaded(playAfter = true)
    }

    private fun ensureNewReleasesLoaded(playAfter: Boolean) {
        if (newReleasesLoading && !playAfter) return
        val switchGen = if (playAfter) ++modeSwitchGeneration else modeSwitchGeneration
        if (playAfter) waveJob?.cancel()
        newReleasesLoading = true
        val nrJob = lifecycleScope.launch {
            try {
            ensureVpnReadyIfNeeded()
            var loadError: Throwable? = null
            val buckets = try {
                newReleasesRepo.load()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                loadError = e
                NewReleaseBuckets()
            }
            newReleasesLoading = false
            if (playAfter && switchGen != modeSwitchGeneration) return@launch
            newReleaseBuckets = buckets
            val emptyBuckets = buckets.personal.isEmpty() && buckets.usGlobal.isEmpty() && buckets.europe.isEmpty() && buckets.russia.isEmpty()
            newReleasesError = if (emptyBuckets) UserFacingErrors.from(loadError ?: newReleasesRepo.lastError, ErrorContext.MUSIC, isLoggedIn()) else null
            if (activeTab == "library" && libraryTab == "Новинки") {
                refreshTabPreserveScroll("library")
            }
            if (!playAfter) return@launch
            val mix = NewReleasesMixer.slice(buckets, NewReleaseSlice.ALL, prefs.likedTracks)
            if (mix.isEmpty()) {
                showUserError(newReleasesError ?: UserFacingErrors.from(null, ErrorContext.MUSIC, isLoggedIn()))
                return@launch
            }
            trackWave.deactivate()
            if (playlistReturn.mode == MusicSourceMode.LIBRARY) queueOriginBeforeGenerated = queueOrigin
            playlistReturn.enterGeneratedMode(MusicSourceMode.NEW_RELEASES, queueManager.tracks, queueManager.currentIndex)
            queueOrigin = ru.charikov.ytmcar.player.QueueOrigin.NEW_RELEASES
            queueManager.setQueueAndSelect(mix, 0)
            prefs.savedQueue = queueManager.tracks
            playTrackAt(0, keepWave = true)
            switchTab("player")
            if (activeTab == "player") renderContent(animate = false)
            refreshModeSwitcherHighlight()
            } finally {
                newReleasesLoading = false
            }
        }
        if (playAfter) newReleasesPlayJob = nrJob
    }

    private fun buildNewReleasesLibraryBlock(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val chips = listOf(
            "Все" to NewReleaseSlice.ALL,
            "Под мой вкус" to NewReleaseSlice.PERSONAL,
            "США и мир" to NewReleaseSlice.US_GLOBAL,
            "Европа" to NewReleaseSlice.EUROPE,
            "Россия" to NewReleaseSlice.RUSSIA
        )
        val scrollChips = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(8))
        }
        for ((label, slice) in chips) {
            row.addView(chipBtn(label, slice == newReleaseSlice) {
                newReleaseSlice = slice
                renderContent(animate = false)
            })
            row.addView(spaceH(6))
        }
        scrollChips.addView(row)
        col.addView(scrollChips)

        val list = NewReleasesMixer.slice(newReleaseBuckets, newReleaseSlice, prefs.likedTracks)
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        actions.addView(actionBtn("Слушать всё", true) {
            if (list.isEmpty()) {
                showUserError(newReleasesError ?: UserFacingError(ErrorKind.UNKNOWN, "Новинки пока недоступны", "Подождите окончания загрузки или выберите другой раздел новинок"))
            } else {
                trackWave.deactivate()
                if (playlistReturn.mode == MusicSourceMode.LIBRARY) queueOriginBeforeGenerated = queueOrigin
            playlistReturn.enterGeneratedMode(MusicSourceMode.NEW_RELEASES, queueManager.tracks, queueManager.currentIndex)
            queueOrigin = ru.charikov.ytmcar.player.QueueOrigin.NEW_RELEASES
                queueManager.setQueueAndSelect(list, 0)
                prefs.savedQueue = queueManager.tracks
                playTrackAt(0, keepWave = true)
                switchTab("player")
            }
        })
        col.addView(actions)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = cardBg(currentSkin.surface, currentSkin.border, currentSkin.radiusDp)
        }
        val allBucketsEmpty = newReleaseBuckets.personal.isEmpty() &&
            newReleaseBuckets.usGlobal.isEmpty() &&
            newReleaseBuckets.europe.isEmpty() &&
            newReleaseBuckets.russia.isEmpty()
        val nrErr = newReleasesError
        if (list.isEmpty() && allBucketsEmpty && !newReleasesLoading && nrErr != null) {
            col.addView(buildErrorCard(nrErr, onRetry = {
                newReleasesError = null
                ensureNewReleasesLoaded(playAfter = false)
                refreshTabPreserveScroll("library")
            }))
            return col
        }
        if (list.isEmpty() && !isLoggedIn() && !allBucketsEmpty && newReleaseSlice == NewReleaseSlice.PERSONAL) {
            col.addView(buildErrorCard(UserFacingError(
                ErrorKind.LOGIN_REQUIRED, GuestMode.libraryLoginMessage("Под мой вкус"),
                UserFacingErrors.LOGIN_HINT, requiresLogin = true
            )))
            return col
        }
        if (list.isEmpty()) {
            card.addView(TextView(this).apply {
                text = when {
                    newReleasesLoading -> "Загружаем новинки…"
                    !allBucketsEmpty && newReleaseSlice == NewReleaseSlice.PERSONAL -> "Пока нет персональных новинок — ставьте лайки трекам"
                    !allBucketsEmpty -> "В этом разделе новинок пока нет"
                    else -> "Новинки пока не загружены"
                }
                setTextColor(currentSkin.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(13.5f))
                setPadding(dp(8), dp(12), dp(8), dp(12))
            })
            if (allBucketsEmpty && !newReleasesLoading) ensureNewReleasesLoaded(playAfter = false)
        } else {
            col.addView(libraryRecyclerView(list) { idx, _ ->
                trackWave.deactivate()
                if (playlistReturn.mode == MusicSourceMode.LIBRARY) queueOriginBeforeGenerated = queueOrigin
                playlistReturn.enterGeneratedMode(MusicSourceMode.NEW_RELEASES, queueManager.tracks, queueManager.currentIndex)
                queueOrigin = ru.charikov.ytmcar.player.QueueOrigin.NEW_RELEASES
                queueManager.setQueueAndSelect(list, idx)
                prefs.savedQueue = queueManager.tracks
                playTrackAt(idx, keepWave = true)
                switchTab("player")
            })
            return col
        }
        col.addView(card)
        return col
    }

    // ==================== PLAYBACK & ACTIONS ====================

    private fun restorePlaybackSession() {
        val snap = ru.charikov.ytmcar.player.SessionRestoreCodec.decode(prefs.sessionRestoreJson) ?: return
        if (!snap.isValid) return
        val snapQueue = snap.queue.map { it.toTrack() }
        val cachedLiked = prefs.likedTracks
        // #24: expand to the full liked cache ONLY when the saved queue genuinely came from «Мои треки».
        val hydrateLiked = ru.charikov.ytmcar.player.SessionQueueRestorePolicy.shouldHydrateFullLikedLibrary(
            sourceMode = snap.sourceMode,
            origin = snap.queueOrigin,
            snapshotIds = snapQueue.map { it.videoId },
            likedIds = cachedLiked.map { it.videoId }
        )
        queueOrigin = snap.queueOrigin ?: when (snap.sourceMode) {
            MusicSourceMode.TRACK_WAVE -> ru.charikov.ytmcar.player.QueueOrigin.WAVE
            MusicSourceMode.NEW_RELEASES -> ru.charikov.ytmcar.player.QueueOrigin.NEW_RELEASES
            // Legacy v2.20 snapshot: become LIBRARY only if the hydration check proved it.
            else -> if (hydrateLiked) ru.charikov.ytmcar.player.QueueOrigin.LIBRARY
            else ru.charikov.ytmcar.player.QueueOrigin.UNKNOWN
        }
        // #24: restore the pre-generated origin (Search / History / Playlist) instead of forcing LIBRARY.
        queueOriginBeforeGenerated = snap.queueOriginBeforeGenerated
            ?: if (snap.sourceMode != MusicSourceMode.LIBRARY) {
                ru.charikov.ytmcar.player.QueueOrigin.UNKNOWN
            } else {
                ru.charikov.ytmcar.player.QueueOrigin.LIBRARY
            }
        if (hydrateLiked) {
            val restoredId = snapQueue.getOrNull(snap.currentIndex)?.videoId
            val fullIdx = if (restoredId != null) cachedLiked.indexOfFirst { it.videoId == restoredId } else -1
            if (fullIdx >= 0) {
                queueManager.restoreSavedQueue(cachedLiked, fullIdx)
            } else {
                queueManager.restoreSavedQueue(snapQueue, snap.currentIndex)
            }
        } else {
            queueManager.restoreSavedQueue(snapQueue, snap.currentIndex)
        }
        playlistReturn.restoreSession(
            snap.sourceMode,
            snap.savedLibraryQueue.map { it.toTrack() },
            snap.savedLibraryIndex
        )
        if (snap.sourceMode == MusicSourceMode.TRACK_WAVE) {
            queueManager.currentTrack?.let { trackWave.startSession(it) }
        }
        sessionRestored = true
        restoredPositionMs = snap.positionMs.coerceAtLeast(0L)
        lastValidMusicPositionMs = restoredPositionMs
        lastValidMusicTrackId = queueManager.currentTrack?.videoId
        val track = queueManager.currentTrack
        if (track != null) pendingMusicResume.set(track.videoId, restoredPositionMs)
        prefs.savedQueue = queueManager.tracks
        prefs.lastTrackIndex = queueManager.currentIndex
    }

    private fun currentMusicPositionForSave(
        expectedTrackId: String? = queueManager.currentTrack?.videoId
    ): Long {
        val ctrl = mediaController
        // #10: only trust the player position when the player actually holds the expected track.
        val playerHoldsExpected = !expectedTrackId.isNullOrBlank() &&
            ctrl?.currentMediaItem?.mediaId == expectedTrackId
        if (PlaybackModeCoordinator.activeMode == PlaybackMode.MUSIC && ctrl != null && ctrl.mediaItemCount > 0 && playerHoldsExpected) {
            val pos = ctrl.currentPosition
            if (pos > 0L) {
                lastValidMusicPositionMs = pos
                lastValidMusicTrackId = expectedTrackId
                return pos
            }
            // A genuine start-of-track position is fine unless we are still waiting to resume.
            if (!pendingMusicResume.isPending) {
                lastValidMusicPositionMs = pos.coerceAtLeast(0L)
                lastValidMusicTrackId = expectedTrackId
                return lastValidMusicPositionMs
            }
        }
        if (pendingMusicResume.isPending && pendingMusicResume.videoId == expectedTrackId) {
            return pendingMusicResume.positionMs.coerceAtLeast(0L)
        }
        // Fallback position is only valid for the same track it was recorded for.
        if (expectedTrackId != null && lastValidMusicTrackId == expectedTrackId) {
            return lastValidMusicPositionMs.coerceAtLeast(0L)
        }
        if (expectedTrackId != null && lastMusicTrackId == expectedTrackId) {
            return lastMusicPositionMs.coerceAtLeast(0L)
        }
        return 0L
    }

    private fun savePlaybackSession() {
        if (queueManager.isEmpty) return
        val snap = ru.charikov.ytmcar.player.SessionRestoreCodec.build(
            mode = playlistReturn.mode,
            queue = queueManager.tracks,
            currentIndex = queueManager.currentIndex.coerceAtLeast(0),
            positionMs = currentMusicPositionForSave(),
            savedLibraryQueue = playlistReturn.savedQueueSnapshot,
            savedLibraryIndex = playlistReturn.savedIndexSnapshot,
            nowMs = System.currentTimeMillis(),
            queueOrigin = queueOrigin,
            queueOriginBeforeGenerated = queueOriginBeforeGenerated
        )
        if (!snap.isValid) return
        prefs.sessionRestoreJson = ru.charikov.ytmcar.player.SessionRestoreCodec.encode(snap)
        lastSessionSaveMs = SystemClock.elapsedRealtime()
    }

    private fun maybePeriodicSessionSave() {
        if (PlaybackModeCoordinator.activeMode != PlaybackMode.MUSIC || !isPlaying) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastSessionSaveMs < 10_000L) return
        savePlaybackSession()
    }

    private fun attachCoverGestures(cover: View) {
        val density = resources.displayMetrics.density
        var downX = 0f
        var downY = 0f
        var downAt = 0L
        var maxMove = 0f
        var tracker: android.view.VelocityTracker? = null
        cover.isClickable = true
        cover.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = e.x
                    downY = e.y
                    downAt = SystemClock.elapsedRealtime()
                    maxMove = 0f
                    tracker?.recycle()
                    tracker = android.view.VelocityTracker.obtain()
                    tracker?.addMovement(e)
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(e)
                    val dx = e.x - downX
                    val dy = e.y - downY
                    maxMove = maxOf(maxMove, kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat())
                    if (kotlin.math.abs(dx) > kotlin.math.abs(dy) * ru.charikov.ytmcar.player.CoverGesturePolicy.HORIZONTAL_DOMINANCE) {
                        v.translationX = ru.charikov.ytmcar.player.CoverGesturePolicy.feedbackTranslationDp(dx / density) * density
                    }
                    true
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    tracker?.addMovement(e)
                    tracker?.computeCurrentVelocity(1000)
                    val vx = (tracker?.xVelocity ?: 0f) / density
                    tracker?.recycle()
                    tracker = null
                    v.animate().translationX(0f).setDuration(180L).start()
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    if (e.actionMasked == android.view.MotionEvent.ACTION_UP) {
                        val action = ru.charikov.ytmcar.player.CoverGesturePolicy.classify(
                            dxDp = (e.x - downX) / density,
                            dyDp = (e.y - downY) / density,
                            velocityXDpPerS = vx,
                            durationMs = SystemClock.elapsedRealtime() - downAt,
                            maxMoveDp = maxMove / density
                        )
                        when (action) {
                            ru.charikov.ytmcar.player.CoverGestureAction.NEXT -> playNextTrack()
                            ru.charikov.ytmcar.player.CoverGestureAction.PREV -> playPrevTrack()
                            ru.charikov.ytmcar.player.CoverGestureAction.TOGGLE_PLAY_PAUSE -> {
                                v.performClick()
                                togglePlayPause()
                            }
                            ru.charikov.ytmcar.player.CoverGestureAction.NONE -> Unit
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun playTrackAt(index: Int, keepWave: Boolean = false) {
        hideKeyboard()
        // #10: persist the outgoing track's position under its own ID BEFORE the queue moves to B.
        val outgoingTrack = queueManager.currentTrack
        val incomingTrack = queueManager.tracks.getOrNull(index)
        if (outgoingTrack != null && incomingTrack != null && outgoingTrack.videoId != incomingTrack.videoId &&
            PlaybackModeCoordinator.activeMode == PlaybackMode.MUSIC
        ) {
            val outPos = currentMusicPositionForSave(outgoingTrack.videoId)
            if (outPos > 0L) {
                lastMusicTrackId = outgoingTrack.videoId
                lastMusicPositionMs = outPos
            }
        }
        val track = queueManager.selectIndex(index) ?: return
        userPausedMusic = false
        guestMyTracksCard = false
        if (errorBannerFromPlayback) dismissErrorBanner()
        PlaybackService.clearExternalPauseSuppression()
        val resumeStartMs = pendingMusicResume.consumeFor(track.videoId)
        musicStartPositionMs = resumeStartMs.coerceAtLeast(0L)
        if (resumeStartMs > 0L) restoredPositionMs = 0L
        if (!keepWave) {
            if (trackWave.active) {
                trackWave.deactivate()
                waveJob?.cancel()
                waveRefillJob?.cancel()
            }
            playlistReturn.resetToLibrary()
            refreshModeSwitcherHighlight()
        }
        // #24: keep the real queue provenance (Search / History / Playlist) — only generated modes map here.
        if (playlistReturn.mode == MusicSourceMode.TRACK_WAVE) {
            queueOrigin = ru.charikov.ytmcar.player.QueueOrigin.WAVE
        } else if (playlistReturn.mode == MusicSourceMode.NEW_RELEASES) {
            queueOrigin = ru.charikov.ytmcar.player.QueueOrigin.NEW_RELEASES
        }
        if (keepWave) trackWave.markPlayed(track)
        // #15: Clear previous track's recovery position so it cannot leak onto the new track.
        if (musicRecoveryTrackId != track.videoId) {
            musicRecoveryPosMs = 0L
            musicRecoveryTrackId = null
        }
        musicNeedsRecovery = false
        val epoch = PlaybackModeCoordinator.beginMusicSession(track.videoId)
        currentMusicEpoch = epoch
        val reqId = playRequestId.incrementAndGet()
        isSwitchingTrack = true
        isLoadingStream = true
        seekController.onTrackSwitched()
        prefs.lastTrackIndex = queueManager.currentIndex

        val hist = prefs.historyTracks.toMutableList()
        hist.removeAll { it.videoId == track.videoId }
        hist.add(0, track)
        prefs.historyTracks = hist.take(50)

        playJob?.cancel()
        coverLoadJob?.cancel()
        // Keep Pause icon steady (isLoadingStream = true) while pausing previous track
        val previousCtrl = mediaController
        if (ru.charikov.ytmcar.player.WaveAutoStartPolicy.expectsInternalPauseEvent(
                PlaybackService.exoPlayerInstance?.playWhenReady, previousCtrl?.playWhenReady)) {
            ignoreInternalPauseIntent = true
        }
        pauseMusicPlayerInternally(previousCtrl)
        isPlaying = false
        currentTrackForFallback = track
        currentStreamCandidates = emptyList()
        currentCandidateIndex = 0
        failedClientsForCurrentTrack.clear()
        PlaybackService.musicRecovery.reset()

        // Update UI in-place without destroying active ScrollViews
        if (activeTab == "player") {
            if (playerViews != null) {
                updatePlayerTrackInPlace(track)
            } else {
                renderContent(animate = false)
            }
        } else if (activeTab == "queue") {
            refreshTabPreserveScroll("queue")
        }
        savePlaybackSession()
        loadCoverForCurrent(reqId)

        val cachedCandidates = streamPrefetchCache.get(track.videoId)
        if (cachedCandidates != null && cachedCandidates.isNotEmpty() && (XrayManager.isRunning || !hasAnyConfiguredVpn())) {
            // 0 ms cache hit! Start ExoPlayer immediately without waiting for network resolve
            currentPlayUsedCache = true
            currentStreamCandidates = cachedCandidates
            currentCandidateIndex = 0
            prepareAndPlayCandidate(track, cachedCandidates[0], startPositionMs = resumeStartMs)
            prefetchNeighbors(index, reqId)
            maybeFetchAutoradioAsync(track, reqId)
            return
        }

        currentPlayUsedCache = false
        playJob = lifecycleScope.launch {
            val thisPlayJob = coroutineContext[Job]
            try {
            ensureVpnReadyIfNeeded()
            if (playRequestId.get() != reqId) return@launch
            val candRes = ytm.resolveStreamCandidates(track.videoId)
            if (playRequestId.get() != reqId) return@launch
            val candidates = candRes.getOrNull().orEmpty()
            if (candidates.isEmpty()) {
                isSwitchingTrack = false
                isLoadingStream = false
                isPlaying = false
                showUserError(UserFacingErrors.from(candRes.exceptionOrNull(), ErrorContext.STREAM, isLoggedIn()), fromPlayback = true)
                updatePlayPauseIconInPlace()
                return@launch
            }
            streamPrefetchCache.put(track.videoId, candidates)
            currentPlayUsedCache = true
            currentStreamCandidates = candidates
            currentCandidateIndex = 0
            prepareAndPlayCandidate(track, candidates[0], startPositionMs = resumeStartMs)
            prefetchNeighbors(index, reqId)
            maybeFetchAutoradioAsync(track, reqId)
            } finally {
                // #29: if this play job is cancelled while it is still the active one,
                // never leave the UI stuck in an endless loading state.
                if (!isActive && playJob === thisPlayJob) {
                    isLoadingStream = false
                    isSwitchingTrack = false
                    updatePlayPauseIconInPlace()
                }
            }
        }
    }

    private fun maybeFetchAutoradioAsync(track: YtmTrack, reqId: Long) {
        if (trackWave.active) return
        // «Мои треки» must stay the user's own tracks: no external autoradio appends.
        if (playlistReturn.mode == MusicSourceMode.LIBRARY) return
        if (!queueManager.shouldFetchAutoradio(prefs.autoradioEnabled)) return
        val modeAtLaunch = playlistReturn.mode
        lifecycleScope.launch {
            ytm.getNextQueue(track.videoId).getOrNull()?.let { rawMore ->
                val more = ModeSwitcherRules.filterAutoradioForMode(modeAtLaunch, rawMore)
                if (playRequestId.get() != reqId || playlistReturn.mode != modeAtLaunch) return@let
                val added = queueManager.appendAutoradio(more)
                if (added > 0) {
                    prefs.savedQueue = queueManager.tracks
                    if (activeTab == "player") {
                        updatePlayerUpNextInPlace()
                    } else if (activeTab == "queue") {
                        refreshTabPreserveScroll("queue")
                    }
                }
            }
        }
    }

    private fun prefetchNeighbors(currentIndex: Int, reqId: Long) {
        prefetchJob?.cancel()
        val snapshot = queueManager.tracks
        val targets = StreamPrefetchCache.prefetchTargets(snapshot.size, currentIndex)
        if (targets.isEmpty()) return
        prefetchJob = lifecycleScope.launch(Dispatchers.IO) {
            // Brief yield so active track's audio stream gets full bandwidth first
            delay(350L)
            for (targetIdx in targets) {
                if (playRequestId.get() != reqId) return@launch
                val t = snapshot.getOrNull(targetIdx) ?: continue
                // 1. Pre-resolve audio stream URL into StreamPrefetchCache
                if (streamPrefetchCache.get(t.videoId) == null) {
                    val skipGuest = targetIdx != targets.first() && !isLoggedIn()
                    val res = if (skipGuest) null else ytm.resolveStreamCandidates(t.videoId, prefetch = true).getOrNull()
                    if (playRequestId.get() != reqId) return@launch
                    if (!res.isNullOrEmpty()) {
                        streamPrefetchCache.put(t.videoId, res)
                    }
                }
                // 2. Pre-download HD cover into LruCache
                val cKey = coverCacheKey(t)
                if (coverCache.get(cKey) == null) {
                    val cands = CoverUrlUpgrader.buildHdCoverCandidates(t.thumbnailUrl, t.videoId)
                    for (cand in cands) {
                        if (playRequestId.get() != reqId) return@launch
                        val decoded = fetchCoverBitmap(cand) ?: continue
                        if (CoverUrlUpgrader.isAcceptableCover(decoded.width, decoded.height)) {
                            coverCache.put(cKey, cropSquareCover(decoded, cand))
                            break
                        }
                    }
                }
            }
        }
    }

    private fun prepareAndPlayCandidate(track: YtmTrack, cand: StreamCandidate, startPositionMs: Long = 0L) {
        val epoch = currentMusicEpoch
        if (!PlaybackModeCoordinator.isCurrent(epoch, PlaybackMode.MUSIC)) return
        // #11: an in-flight track switch must not start sound after the user paused.
        // Still prepare the resolved stream; PlaybackService holds it paused.
        if (userPausedMusic) {
            isLoadingStream = false
            isSwitchingTrack = false
            isPlaying = false
            musicNeedsRecovery = false
            updatePlayPauseIconInPlace()
            if (!PlaybackService.shouldPreparePausedMusic()) {
                return
            }
        }
        val started = PlaybackService.playMusicStream(
            epoch = epoch,
            trackId = track.videoId,
            audioUrl = cand.url,
            title = track.title,
            artist = track.artist,
            album = track.album,
            artworkUrl = track.thumbnailUrl,
            userAgent = cand.userAgent,
            startPositionMs = startPositionMs,
            loudnessDb = cand.loudnessDb,
            requiresChunkedRange = cand.requiresChunkedRange,
            isHls = cand.isHls
        )
        if (!started && PlaybackModeCoordinator.isCurrent(epoch, PlaybackMode.MUSIC)) {
            PlaybackService.setActiveUserAgent(cand.userAgent)
            val meta = MediaMetadata.Builder()
                .setTitle(track.title)
                .setArtist(track.artist)
                .setAlbumTitle(track.album)
                .apply {
                    if (track.thumbnailUrl.isNotBlank()) setArtworkUri(Uri.parse(track.thumbnailUrl))
                }
                .build()
            val item = MediaItem.Builder()
                .setMediaId(track.videoId)
                .setUri(cand.url)
                .apply { if (ru.charikov.ytmcar.ytm.HlsSupport.isHls(cand.url, cand.isHls)) setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8) }
                .setMediaMetadata(meta)
                .build()
            val ctrl = mediaController
            if (ctrl != null) {
                ctrl.setMediaItem(item, startPositionMs.coerceAtLeast(0L))
                ctrl.prepare()
                if (!userPausedMusic && !PlaybackService.shouldSuppressMusicAutoPlay(epoch)) {
                    ctrl.play()
                } else {
                    ctrl.pause()
                }
            } else {
                pendingMediaItem = item
            }
        }
    }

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

    /** Play issued by the Activity itself; must not be re-routed as an external Play. */
    private fun playControllerDirectly(ctrl: Player) {
        PlaybackService.directPlayFromApp = true
        try {
            ctrl.play()
        } finally {
            PlaybackService.directPlayFromApp = false
        }
    }

    /** Programmatic pause that must not be treated as a steering-wheel / headset Pause. */
    private fun pauseMusicPlayerInternally(controller: Player?) {
        val exo = PlaybackService.exoPlayerInstance
        if (exo != null) {
            exo.pause()
        } else {
            controller?.pause()
        }
    }

    private fun togglePlayPause() {
        if (queueManager.isEmpty && !isLoggedIn() && !shouldShowPauseNow()) {
            if (newReleasesPlayJob?.isActive != true) {
                dismissGuestMyTracksCard()
                toast("Загружаем новинки…")
                ensureNewReleasesLoaded(playAfter = true)
            }
            return
        }
        if (PlaybackModeCoordinator.activeMode != PlaybackMode.MUSIC) {
            if (queueManager.isNotEmpty) playTrackAt(queueManager.currentIndex.coerceAtLeast(0), keepWave = playlistReturn.mode != MusicSourceMode.LIBRARY)
            return
        }
        val ctrl = mediaController
        if (ctrl == null) {
            if (queueManager.isNotEmpty) playTrackAt(queueManager.currentIndex.coerceAtLeast(0), keepWave = playlistReturn.mode != MusicSourceMode.LIBRARY)
            return
        }
        if (shouldShowPauseNow()) {
            playJob?.cancel()
            isLoadingStream = false
            isSwitchingTrack = false
            // #11: explicit pause cancels any pending network recovery auto-resume.
            userPausedMusic = true
            musicNeedsRecovery = false
            // #11: second tap while waiting for VPN cancels the pending Play.
            isWaitingVpnForPlay = false
            vpnPlayRequestGen++
            ctrl.pause()
            isPlaying = false
            updatePlayPauseIconInPlace()
            savePlaybackSession()
        } else if (ctrl.mediaItemCount > 0) {
            userPausedMusic = false
            PlaybackService.clearExternalPauseSuppression()
            if (!XrayManager.isRunning && hasAnyConfiguredVpn()) {
                isWaitingVpnForPlay = true
                val reqGen = ++vpnPlayRequestGen
                val epochAtRequest = currentMusicEpoch
                updatePlayPauseIconInPlace()
                ensureVpnReadyIfNeeded {
                    if (reqGen != vpnPlayRequestGen) return@ensureVpnReadyIfNeeded
                    isWaitingVpnForPlay = false
                    // #11: a pause that happened while VPN was starting must win.
                    if (userPausedMusic) return@ensureVpnReadyIfNeeded
                    if (PlaybackModeCoordinator.activeMode != PlaybackMode.MUSIC) {
                        updatePlayPauseIconInPlace()
                        return@ensureVpnReadyIfNeeded
                    }
                    if (epochAtRequest != currentMusicEpoch) {
                        updatePlayPauseIconInPlace()
                        return@ensureVpnReadyIfNeeded
                    }
                    ctrl.play()
                    isPlaying = true
                    updatePlayPauseIconInPlace()
                }
            } else {
                ctrl.play()
                isPlaying = true
                updatePlayPauseIconInPlace()
            }
        } else if (queueManager.isNotEmpty) {
            playTrackAt(
                queueManager.currentIndex.coerceAtLeast(0),
                keepWave = ModeSwitcherRules.shouldKeepGeneratedModeOnPlay(playlistReturn.mode)
            )
        }
    }

    private fun playNextTrack(fromUser: Boolean = true, penalizeArtist: Boolean = true) {
        if (queueManager.isEmpty) return
        val now = System.currentTimeMillis()
        if (fromUser && now - lastNavTriggerMs < 250L) return
        lastNavTriggerMs = now

        if (queueManager.size == 1) {
            val cur = queueManager.currentTrack ?: return
            if (!ModeSwitcherRules.shouldFetchAutoradioForSingleTrack(playlistReturn.mode)) {
                // «Мои треки» never appends autoradio: replay the single library track with no network call.
                playTrackAt(0, keepWave = false)
                return
            }
            val reqId = playRequestId.incrementAndGet()
            playJob?.cancel()
            playJob = lifecycleScope.launch {
                val more = ModeSwitcherRules.filterAutoradioForMode(
                    playlistReturn.mode,
                    ytm.getNextQueue(cur.videoId).getOrNull().orEmpty()
                ).filter { it.videoId != cur.videoId }
                if (playRequestId.get() != reqId) return@launch
                if (more.isNotEmpty()) {
                    val batch = if (trackWave.active) trackWave.filterBatch(more, cur) else more
                    queueManager.appendAutoradio(batch)
                    prefs.savedQueue = queueManager.tracks
                    playTrackAt(1, keepWave = playlistReturn.mode != MusicSourceMode.LIBRARY)
                } else {
                    playTrackAt(0, keepWave = playlistReturn.mode != MusicSourceMode.LIBRARY)
                }
            }
            return
        }
        val leaving = queueManager.currentTrack
        val posMs = mediaController?.currentPosition ?: 0L
        if (fromUser && penalizeArtist && trackWave.active && leaving != null) {
            trackWave.onUserSkip(leaving, posMs)
        } else if (trackWave.active && leaving != null) {
            val dur = (mediaController?.duration ?: 0L).coerceAtLeast(0L)
            trackWave.onPositiveListen(leaving, posMs, dur, completed = !fromUser, liked = false)
        }
        if (trackWave.active && queueManager.currentIndex >= queueManager.size - 1) {
            waveAdvanceAfterRefill = true
            maybeRefillTrackWave()
            return
        }
        queueManager.next(fromUser = fromUser) ?: return
        playTrackAt(queueManager.currentIndex, keepWave = playlistReturn.mode != MusicSourceMode.LIBRARY)
        maybeRefillTrackWave()
    }

    private fun playPrevTrack(forcePrevious: Boolean = false) {
        if (queueManager.isEmpty) return
        val now = System.currentTimeMillis()
        if (now - lastNavTriggerMs < 250L) return
        lastNavTriggerMs = now

        // forcePrevious: the wheel policy already decided to go to the previous track.
        val posMs = if (forcePrevious) 0L else mediaController?.currentPosition ?: 0L
        when (val action = queueManager.prev(posMs)) {
            is PrevAction.None -> Unit
            is PrevAction.SeekToStart -> {
                seekController.onStopTracking(0L, SystemClock.elapsedRealtime())
                playerViews?.let { pv ->
                    pv.seekBar.progress = 0
                    pv.elapsedView.text = "0:00"
                }
                mediaController?.seekTo(0)
            }
            is PrevAction.SwitchTrack -> playTrackAt(action.index, keepWave = playlistReturn.mode != MusicSourceMode.LIBRARY)
        }
    }

    private fun toggleLikeCurrent() {
        val track = queueManager.currentTrack ?: return
        if (!isLoggedIn()) {
            showUserError(UserFacingError(
                ErrorKind.LOGIN_REQUIRED, "Чтобы ставить лайки, войдите в аккаунт YouTube",
                UserFacingErrors.LOGIN_HINT, requiresLogin = true
            ))
            return
        }
        val prevLikedList = prefs.likedTracks
        val (prevRating, nextRating) = ratingStore.toggleLike(track.videoId)
        val updated = prevLikedList.toMutableList()
        if (nextRating == TrackRating.LIKED) {
            updated.removeAll { it.videoId == track.videoId }
            updated.add(0, track)
            if (trackWave.active) {
                trackWave.onPositiveListen(track, 0L, 0L, completed = false, liked = true)
            }
        } else {
            updated.removeAll { it.videoId == track.videoId }
        }
        prefs.likedTracks = updated
        updatePlayerControlsInPlace()

        if (prefs.ytmCookies.isBlank() && prefs.ytmOAuthToken.isBlank()) {
            toast("Сохранено локально (войдите в YTM для синхронизации)")
            return
        }
        lifecycleScope.launch {
            val res = ytm.setTrackRating(track.videoId, nextRating)
            if (res.getOrNull() != true) {
                ratingStore.setRating(track.videoId, prevRating)
                prefs.likedTracks = prevLikedList
                updatePlayerControlsInPlace()
                showUserError(UserFacingErrors.from(res.exceptionOrNull(), ErrorContext.LIBRARY, isLoggedIn()))
            }
        }
    }

    private fun toggleDislikeCurrent() {
        val track = queueManager.currentTrack ?: return
        val (prevRating, _) = ratingStore.markDisliked(track.videoId)
        val updated = prefs.likedTracks.toMutableList()
        if (updated.removeAll { it.videoId == track.videoId }) {
            prefs.likedTracks = updated
        }
        // Exclude this exact videoId from repeating in the wave session WITHOUT banning/penalizing its artist.
        trackWave.excludeTrackWithoutArtistPenalty(track)
        updatePlayerControlsInPlace()
        // Immediately skip to the next track without triggering artist skip penalty.
        playNextTrack(fromUser = true, penalizeArtist = false)

        if (prefs.ytmCookies.isBlank() && prefs.ytmOAuthToken.isBlank()) {
            toast("Трек пропущен")
            return
        }
        lifecycleScope.launch {
            val res = ytm.setTrackRating(track.videoId, TrackRating.DISLIKED)
            if (res.getOrNull() != true) {
                ratingStore.setRating(track.videoId, prevRating)
                showUserError(UserFacingErrors.from(res.exceptionOrNull(), ErrorContext.LIBRARY, isLoggedIn()))
            }
        }
    }

    private fun coverCacheKey(track: YtmTrack): String =
        track.videoId.ifBlank { track.thumbnailUrl }

    private fun applyLoadedCover(bmp: Bitmap?) {
        currentCoverBitmap = bmp
        playerViews?.let { applyCoverBitmapToView(it.coverView, bmp, animate = true) }
        val baseSkin = SkinRepository.byIndex(prefs.skinIndex)
        if (baseSkin.id == "dynamic") {
            val nextSkin = SkinRepository.dynamicFromBitmap(baseSkin, bmp)
            applySkinColorsSmoothly(nextSkin, animate = true)
        }
    }

    private fun loadCoverForCurrent(expectedReqId: Long = playRequestId.get()) {
        coverLoadJob?.cancel()
        val track = queueManager.currentTrack
        if (track == null) {
            currentCoverBitmap = null
            playerViews?.let { applyCoverBitmapToView(it.coverView, null, animate = false) }
            return
        }
        val cacheKey = coverCacheKey(track)
        val cached = coverCache.get(cacheKey)
        if (cached != null && !cached.isRecycled) {
            applyLoadedCover(cached)
            return
        }
        val candidates = CoverUrlUpgrader.buildHdCoverCandidates(track.thumbnailUrl, track.videoId)
        if (candidates.isEmpty()) {
            currentCoverBitmap = null
            playerViews?.let { applyCoverBitmapToView(it.coverView, null, animate = false) }
            return
        }
        coverLoadJob = lifecycleScope.launch(Dispatchers.IO) {
            var best: Bitmap? = null
            var fallback: Bitmap? = null
            for (cand in candidates) {
                if (playRequestId.get() != expectedReqId) return@launch
                val decoded = fetchCoverBitmap(cand) ?: continue
                if (CoverUrlUpgrader.isAcceptableCover(decoded.width, decoded.height)) {
                    best = cropSquareCover(decoded, cand)
                    break
                }
                // Small placeholder (e.g. 120x90 grey maxresdefault stub): keep only as last resort
                if (fallback == null || decoded.width * decoded.height > fallback.width * fallback.height) {
                    fallback = cropSquareCover(decoded, cand)
                }
            }
            val result = best ?: fallback
            if (result != null && best != null) {
                coverCache.put(cacheKey, result)
            }
            withContext(Dispatchers.Main) {
                if (playRequestId.get() == expectedReqId && result != null) {
                    applyLoadedCover(result)
                }
            }
        }
    }

    private fun fetchCoverBitmap(url: String): Bitmap? {
        return try {
            val req = Request.Builder().url(url).build()
            ytm.buildHttpClient().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body?.bytes() ?: return null
                if (bytes.isEmpty()) return null
                val opts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inScaled = false
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun isDarkPixel(c: Int): Boolean =
        Color.red(c) <= 24 && Color.green(c) <= 24 && Color.blue(c) <= 24

    private fun rowIsMostlyBlack(bmp: Bitmap, y: Int): Boolean {
        val w = bmp.width
        val step = (w / 64).coerceAtLeast(1)
        var dark = 0
        var total = 0
        var x = 0
        while (x < w) {
            if (isDarkPixel(bmp.getPixel(x, y))) dark++
            total++
            x += step
        }
        return total > 0 && dark * 100 >= total * 92
    }

    private fun colIsMostlyBlack(bmp: Bitmap, x: Int): Boolean {
        val h = bmp.height
        val step = (h / 64).coerceAtLeast(1)
        var dark = 0
        var total = 0
        var y = 0
        while (y < h) {
            if (isDarkPixel(bmp.getPixel(x, y))) dark++
            total++
            y += step
        }
        return total > 0 && dark * 100 >= total * 92
    }

    /**
     * Preserves full resolution (never downscales). Only trims letterbox/pillarbox
     * black bars when they are actually present; native 1:1 covers (e.g. 1080x1080
     * from googleusercontent) are returned untouched.
     */
    private fun cropSquareCover(src: Bitmap, url: String): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return src
        if (w == h) return src
        return try {
            var top = 0
            var bottom = h - 1
            var left = 0
            var right = w - 1
            if (w > h) {
                while (top < bottom && rowIsMostlyBlack(src, top)) top++
                while (bottom > top && rowIsMostlyBlack(src, bottom)) bottom--
            } else {
                while (left < right && colIsMostlyBlack(src, left)) left++
                while (right > left && colIsMostlyBlack(src, right)) right--
            }
            val cw = right - left + 1
            val ch = bottom - top + 1
            // Only treat as letterbox if a meaningful bar (>= 4% of the side) was removed
            val removedV = h - ch
            val removedH = w - cw
            val barsFound = removedV >= (h * 0.04f) || removedH >= (w * 0.04f)
            if (!barsFound || cw <= 0 || ch <= 0) return src
            if (top == 0 && left == 0 && cw == w && ch == h) return src
            Bitmap.createBitmap(src, left, top, cw, ch)
        } catch (_: Exception) {
            src
        }
    }

    private fun hideKeyboard(target: View? = null) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        val focused = target ?: currentFocus
        if (focused != null) {
            focused.clearFocus()
            imm.hideSoftInputFromWindow(focused.windowToken, 0)
        } else {
            window?.decorView?.windowToken?.let { imm.hideSoftInputFromWindow(it, 0) }
        }
    }

    private fun performSearch(query: String) {
        hideKeyboard()
        val q = query.trim()
        if (q.isEmpty()) return
        searchQuery = q
        prefs.searchHistory = listOf(q) + prefs.searchHistory
        toast("Поиск: " + q)
        searchJob?.cancel()
        searchError = null
        searchInFlight = true
        searchJob = lifecycleScope.launch {
            ensureVpnReadyIfNeeded()
            val res = ytm.search(q, searchFilter)
            searchInFlight = false
            res.onSuccess { list ->
                searchResults = list
                if (activeTab == "search") renderContent(animate = false)
            }.onFailure { err ->
                val ue = UserFacingErrors.from(err, ErrorContext.SEARCH, isLoggedIn())
                searchError = ue
                searchResults = emptyList()
                if (activeTab == "search") renderContent(animate = false) else showUserError(ue)
            }
        }
    }

    private fun loadLibraryAndPlay(autoPlay: Boolean) {
        val startReqId = playRequestId.get()
        val authGenAtStart = authSessionGeneration.get()
        val startedEmpty = queueManager.isEmpty
        lifecycleScope.launch {
            val fetch = ytm.getLibraryDetailed("FEmusic_liked_videos").getOrNull()
            val list = fetch?.items.orEmpty()
            // #16: an account switch while the fetch was in flight invalidates the result entirely.
            if (authGenAtStart != authSessionGeneration.get()) return@launch
            if (list.isNotEmpty()) {
                // #16: never overwrite cache/ratings after the user took over playback.
                val tookOverForCache = hasUserTakenOverPlayback(startReqId)
                val cached = if (tookOverForCache) prefs.likedTracks else applyLikedLibraryFetch(fetch)
                // #21/#16: Never overwrite the user's active queue/mode if they already started playback,
                // paused, restored a queue (even paused at index 0), or switched tabs/modes.
                val userTookOver = tookOverForCache ||
                    playlistReturn.mode != MusicSourceMode.LIBRARY ||
                    queueOrigin != ru.charikov.ytmcar.player.QueueOrigin.LIBRARY ||
                    (!startedEmpty && queueManager.isNotEmpty)
                if (userTookOver) {
                    if (activeTab == "library") refreshTabPreserveScroll("library")
                    return@launch
                }
                val queue = if (cached.isNotEmpty()) cached else list
                queueManager.setQueueAndSelect(queue, 0)
                queueOrigin = ru.charikov.ytmcar.player.QueueOrigin.LIBRARY
                prefs.savedQueue = queueManager.tracks
                prefs.lastTrackIndex = 0
                if (autoPlay) {
                    playTrackAt(0)
                    switchTab("player")
                } else {
                    loadCoverForCurrent(playRequestId.incrementAndGet())
                    if (activeTab == "player") {
                        updatePlayerTrackInPlace(queueManager.currentTrack)
                    } else if (activeTab == "library") {
                        refreshTabPreserveScroll("library")
                    }
                }
            } else {
                val libFailure = fetch?.error
                if (libFailure != null) {
                    val ue = UserFacingErrors.from(libFailure, ErrorContext.LIBRARY, isLoggedIn())
                    libraryErrorByTab["Понравившиеся"] = ue
                    if (ue.requiresLogin || autoPlay) showUserError(ue)
                } else if (autoPlay && !hasUserTakenOverPlayback(startReqId)) {
                    toast("Медиатека пуста — выберите трек в Поиске")
                }
            }
        }
    }

    private fun refreshFullLikedLibraryQuietly() {
        val refreshGen = libraryRefreshGeneration.incrementAndGet()
        val authGenAtStart = authSessionGeneration.get()
        val startReqId = playRequestId.get()
        lifecycleScope.launch {
            val fetch = ytm.getLibraryDetailed("FEmusic_liked_videos").getOrNull()
            // #16: stale refresh (newer refresh started) or account changed -> drop.
            if (refreshGen != libraryRefreshGeneration.get()) return@launch
            if (authGenAtStart != authSessionGeneration.get()) return@launch
            val list = fetch?.items.orEmpty()
            if (list.isNotEmpty()) {
                applyLikedLibraryFetch(fetch)
                if (activeTab == "library" && libraryTab == "Понравившиеся") {
                    refreshTabPreserveScroll("library")
                }
            }
        }
    }

    private fun loadLibraryTab(animate: Boolean = false) {
        val targetTab = libraryTab
        libraryErrorByTab.remove(targetTab)
        val canLoad = targetTab != "Новинки" && isLoggedIn()
        libraryLoadingTab = if (canLoad) targetTab else null
        renderContent(animate = animate)
        if (targetTab == "Новинки") {
            newReleasesError = null
            ensureNewReleasesLoaded(playAfter = false)
            return
        }
        if (prefs.ytmCookies.isBlank() && prefs.ytmOAuthToken.isBlank()) return
        val browseId = when (targetTab) {
            "Понравившиеся" -> "FEmusic_liked_videos"
            "Плейлисты" -> "FEmusic_liked_playlists"
            else -> "FEmusic_history"
        }
        lifecycleScope.launch {
            val authGenAtStart = authSessionGeneration.get()
            val libRes = ytm.getLibraryDetailed(browseId)
            if (authGenAtStart != authSessionGeneration.get()) return@launch
            if (libraryLoadingTab == targetTab) libraryLoadingTab = null
            val libFailure = libRes.exceptionOrNull() ?: libRes.getOrNull()?.error
            if (libRes.getOrNull()?.items.isNullOrEmpty()) {
                if (libFailure != null) libraryErrorByTab[targetTab] = UserFacingErrors.from(libFailure, ErrorContext.LIBRARY, isLoggedIn())
                if (activeTab == "library" && libraryTab == targetTab) {
                    val shown = libraryByTab[targetTab].orEmpty().ifEmpty {
                        when (targetTab) {
                            "Понравившиеся" -> prefs.likedTracks
                            "История" -> prefs.historyTracks
                            else -> emptyList()
                        }
                    }
                    if (shown.isEmpty()) refreshTabPreserveScroll("library")
                    else libraryErrorByTab[targetTab]?.takeIf { it.requiresLogin }?.let { showUserError(it) }
                }
            }
            libRes.onSuccess { fetch ->
                if (authGenAtStart != authSessionGeneration.get()) return@onSuccess
                val list = fetch.items
                if (list.isNotEmpty()) {
                    if (targetTab == "Понравившиеся") {
                        applyLikedLibraryFetch(fetch)
                    } else {
                        libraryByTab[targetTab] = list
                    }
                    if (activeTab == "library" && libraryTab == targetTab) {
                        refreshTabPreserveScroll("library")
                    }
                }
            }
        }
    }

    private fun launchVoiceSearch() {
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Назовите трек или исполнителя")
            }
            voiceSearchLauncher.launch(intent)
        } catch (_: Exception) {
            showUserError(UserFacingError(ErrorKind.UNKNOWN, "Голосовой поиск недоступен на этом устройстве", "Введите запрос с клавиатуры в поле поиска"))
        }
    }

    // ==================== VLESS / AWG ACTIONS & AUTO-RECOVERY ====================
    private fun activeConfiguredVpnProfile(): VlessProfile? {
        return prefs.activeProfileForProtocol(prefs.vpnProtocol)
            ?: prefs.activeProfileForProtocol(VpnProtocol.VLESS)
            ?: prefs.activeProfileForProtocol(VpnProtocol.AWG)
    }

    private fun hasAnyConfiguredVpn(): Boolean = activeConfiguredVpnProfile() != null

    /**
     * Ensures built-in VPN is started if configured, while respecting an active external
     * head-unit system VPN when YouTube is already reachable through it directly.
     * Serialized with [vpnStartMutex] so concurrent play/video/search calls wait cleanly.
     */
    private suspend fun ensureVpnReadyIfNeeded(): Boolean {
        val intentGen = vpnIntentGeneration.get()
        return vpnStartMutex.withLock {
        if (intentGen != vpnIntentGeneration.get()) return@withLock XrayManager.isRunning
        if (XrayManager.isRunning) return@withLock true
        val profile = activeConfiguredVpnProfile()
        val extVpn = ExternalVpnDetector.isExternalSystemVpnActive(this)
        var extDirectOk = false
        if (extVpn && profile != null) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastExternalProbeAtMs < 15_000L) {
                extDirectOk = lastExternalProbeOk
            } else {
                val probe = YouTubeReachabilityProbe.probeDirect(YouTubeReachabilityProbe.DIRECT_TIMEOUT_MS)
                lastExternalProbeAtMs = now
                lastExternalProbeOk = probe.reachable
                extDirectOk = probe.reachable
                if (!probe.reachable) {
                    VpnLogBuffer.append("Системный VPN ГУ не открывает YouTube (" + (probe.errorReason ?: "таймаут") + ") — запускаем встроенный VPN")
                }
            }
        }
        when (AutoVpnPolicy.decide(
            builtinRunning = XrayManager.isRunning,
            hasSavedConfig = profile != null,
            externalSystemVpnActive = extVpn,
            externalDirectYouTubeReachable = extDirectOk
        )) {
            AutoVpnAction.USE_EXISTING_BUILTIN -> true
            AutoVpnAction.NO_CONFIG_DIRECT -> true
            AutoVpnAction.BYPASS_EXTERNAL_VPN -> {
                if (!externalSystemVpnBypassed) {
                    VpnLogBuffer.append("✓ YouTube доступен через системный VPN ГУ")
                }
                externalSystemVpnBypassed = true
                refreshTabPreserveScroll("settings")
                true
            }
            AutoVpnAction.START_BUILTIN_VPN -> {
                externalSystemVpnBypassed = false
                val target = profile ?: return@withLock true
                VpnLogBuffer.append("[AutoVPN] Автозапуск " + target.protocolBadge() + ": " + target.name)
                startVlessProfileLocked(target, silent = true, intentGen = intentGen)
            }
        }
        }
    }

    private fun ensureVpnReadyIfNeeded(onReady: () -> Unit) {
        lifecycleScope.launch {
            ensureVpnReadyIfNeeded()
            onReady()
        }
    }

    private suspend fun startVlessProfile(profile: VlessProfile, silent: Boolean = false): Boolean {
        val intentGen = vpnIntentGeneration.get()
        vpnConnectJob = coroutineContext[Job]
        return vpnStartMutex.withLock {
            // #08: a manual OFF happened while this start was waiting -> do not start.
            if (intentGen != vpnIntentGeneration.get()) return@withLock false
            startVlessProfileLocked(profile, silent, intentGen)
        }
    }

    private suspend fun startVlessProfileLocked(profile: VlessProfile, silent: Boolean = false, intentGen: Long = vpnIntentGeneration.get()): Boolean {
        if (intentGen != vpnIntentGeneration.get()) return false
        isVpnTransitioning = true
        vpnTransitionLabel = "Подключение…"
        prefs.vpnWasEnabled = true
        externalSystemVpnBypassed = false
        vlessStatusText = if (silent) "Переподключение…" else "Подключение…"
        refreshTabPreserveScroll("settings")
        return try {
            val ok = startAndProbeProfile(profile, silent)
            if (intentGen != vpnIntentGeneration.get()) {
                // #08: user turned VPN off while connecting; make sure nothing stays up.
                stopSystemVpnTunnel()
                XrayManager.stop()
                prefs.vpnWasEnabled = false
                vlessStatusText = "Выкл"
                vpnLastError = null
                return false
            }
            ok
        } finally {
            isVpnTransitioning = false
            refreshTabPreserveScroll("settings")
        }
    }

    private suspend fun startAndProbeProfile(profile: VlessProfile, silent: Boolean): Boolean {
        var connected = false
        try {
            connected = startAndProbeProfileBody(profile, silent)
        } finally {
            // If this coroutine is cancelled (e.g. MainActivity destroyed mid server switch) or
            // ended without a connection while the engine is dead, never leave the system TUN
            // routing 0.0.0.0/0 into a dead local proxy.
            if (!connected && !XrayManager.isRunning &&
                SystemVpnService.shouldStopTunnelOnXrayFailure(SystemVpnService.isSystemVpnActive)
            ) {
                withContext(NonCancellable) { stopSystemVpnTunnel() }
            }
        }
        return connected
    }

    private suspend fun startAndProbeProfileBody(profile: VlessProfile, silent: Boolean): Boolean {
        val proto = if (profile.isAwg()) VpnProtocol.AWG else VpnProtocol.VLESS
        // Drop the system TUN BEFORE the engine start stops the old engine (as handleNetworkRecovered
        // does), so even if this Activity is destroyed mid-switch the TUN is already gone.
        // It is re-established below only after the new engine starts and the probe succeeds.
        if (SystemVpnService.isSystemVpnActive) {
            stopSystemVpnTunnel()
        }
        val intentAtStart = vpnIntentGeneration.get()
        val res = XrayManager.start(this, profile, prefs.vlessMode.label)
        var connected = false
        res.onSuccess {
            val probe = YouTubeReachabilityProbe.probeViaLocalProxy(
                port = XrayManager.HTTP_PORT,
                timeoutMs = YouTubeReachabilityProbe.PROXY_TIMEOUT_MS
            )
            if (probe.reachable) {
                vpnFailover.recordSuccess()
                vpnLastError = null
                vlessLatencyMs = probe.latencyMs
                vlessStatusText = "Подключено · " + probe.latencyMs + " мс"
                VpnLogBuffer.append("✓ YouTube доступен через туннель (" + probe.latencyMs + " мс)")
                if (prefs.vlessMode == VlessMode.SYSTEM_VPN) {
                    requestAndStartSystemVpn()
                }
                if (!silent) toast(profile.protocolBadge() + " подключён (" + probe.latencyMs + " мс)")
                connected = true
            } else {
                val reason = probe.errorReason ?: "таймаут"
                VpnLogBuffer.append("✗ Прокси открыт, но YouTube не отвечает: " + reason)
                XrayManager.stop(silent = true)
                // R2-F1: never leave the system TUN routing 0.0.0.0/0 into a dead 127.0.0.1:10808.
                if (SystemVpnService.shouldStopTunnelOnXrayFailure(SystemVpnService.isSystemVpnActive)) {
                    stopSystemVpnTunnel()
                }
                vlessLatencyMs = 0
                vlessStatusText = "Нет доступа к YouTube"
                val ue = UserFacingErrors.fromMessage("reachability " + reason, ErrorContext.VPN_CONNECT)
                vpnLastError = ue
                connected = handleVpnFailureForFailover(proto, silent, fromReachabilityProbe = true)
                if (!silent && !connected && intentAtStart == vpnIntentGeneration.get()) showUserError(ue)
            }
        }.onFailure { err ->
            // R2-F1: Xray failed to start -> tear down any active system TUN as well.
            if (SystemVpnService.shouldStopTunnelOnXrayFailure(SystemVpnService.isSystemVpnActive)) {
                stopSystemVpnTunnel()
            }
            vlessLatencyMs = 0
            vlessStatusText = "Ошибка"
            val ue = UserFacingErrors.from(err, ErrorContext.VPN_CONNECT)
            vpnLastError = ue
            connected = handleVpnFailureForFailover(proto, silent, fromReachabilityProbe = false)
            if (!silent && !connected && intentAtStart == vpnIntentGeneration.get()) showUserError(ue)
        }
        refreshTabPreserveScroll("settings")
        return connected
    }

    private suspend fun handleVpnFailureForFailover(
        failedProtocol: VpnProtocol,
        silent: Boolean,
        fromReachabilityProbe: Boolean = false
    ): Boolean {
        val vlessList = prefs.profilesForProtocol(VpnProtocol.VLESS)
        val awgList = prefs.profilesForProtocol(VpnProtocol.AWG)
        val curVlessIdx = prefs.selectedVlessIndex.coerceIn(0, (vlessList.size - 1).coerceAtLeast(0))
        val decision = if (fromReachabilityProbe) {
            vpnFailover.recordReachabilityFailure(
                activeProtocol = failedProtocol,
                hasVlessConfig = vlessList.isNotEmpty(),
                hasAwgConfig = awgList.isNotEmpty(),
                failoverEnabled = prefs.vpnAutoFailover,
                nowMs = System.currentTimeMillis(),
                vlessServerCount = vlessList.size,
                currentVlessIndex = curVlessIdx
            )
        } else {
            vpnFailover.recordFailure(
                activeProtocol = failedProtocol,
                hasVlessConfig = vlessList.isNotEmpty(),
                hasAwgConfig = awgList.isNotEmpty(),
                failoverEnabled = prefs.vpnAutoFailover,
                nowMs = System.currentTimeMillis(),
                vlessServerCount = vlessList.size,
                currentVlessIndex = curVlessIdx
            )
        }
        when (decision) {
            is FailoverDecision.RetrySame -> {
                val canFailover = (failedProtocol == VpnProtocol.VLESS && vlessList.size > 1) || (vlessList.isNotEmpty() && awgList.isNotEmpty())
                if (canFailover && prefs.vpnAutoFailover) {
                    VpnLogBuffer.append("[Failover] Сбой " + failedProtocol.label + " (попытка " + decision.attempt + "/2)")
                }
                return false
            }
            is FailoverDecision.SwitchVlessServer -> {
                val nextProfile = vlessList.getOrNull(decision.nextIndex) ?: return false
                prefs.selectedVlessIndex = decision.nextIndex
                prefs.selectedProfileIndex = decision.nextIndex
                VpnLogBuffer.append("[Failover] Переключение на VLESS сервер " + (decision.nextIndex + 1) + "/" + vlessList.size + " (" + nextProfile.name + ")")
                refreshTabPreserveScroll("settings")
                if (!silent) toast("VLESS: " + nextProfile.name)
                return startAndProbeProfile(nextProfile, silent = true)
            }
            is FailoverDecision.SwitchTo -> {
                val backupProfile = prefs.activeProfileForProtocol(decision.backup) ?: return false
                VpnLogBuffer.append("[Failover] Переключаемся на резервный " + decision.backup.label + " (" + backupProfile.name + ")")
                prefs.vpnProtocol = decision.backup
                refreshTabPreserveScroll("settings")
                if (!silent) toast("Резервный VPN: " + decision.backup.label)
                return startAndProbeProfile(backupProfile, silent = true)
            }
            is FailoverDecision.Cooldown -> {
                VpnLogBuffer.append("[Failover] Все серверы VPN недоступны — пауза 30 сек перед повтором")
                return false
            }
        }
    }

    private fun handleNetworkRecovered(reason: String) {
        VpnLogBuffer.append("[Recovery] " + reason)
        recoveryJob?.cancel()
        recoveryJob = lifecycleScope.launch {
            if (XrayManager.isRunning || prefs.vpnWasEnabled) {
                val activeProfile = prefs.activeProfileForProtocol(prefs.vpnProtocol)
                if (activeProfile != null) {
                    VpnLogBuffer.append("[Recovery] Перезапуск " + activeProfile.protocolBadge() + ": " + activeProfile.name)
                    // R2-F1: drop the system TUN before tearing down Xray so traffic is not
                    // blackholed while reconnecting; it is re-established by startAndProbeProfile
                    // only after the probe succeeds (and stays down if reconnection fails).
                    stopSystemVpnTunnel()
                    XrayManager.stop()
                    delay(250L)
                    // #12: If the user manually turned VPN off during the 250 ms pause, do not re-enable it.
                    if (!prefs.vpnWasEnabled) return@launch
                    startVlessProfile(activeProfile, silent = true)
                }
            }
            delay(400L)
            recoverStalledPlaybackIfNeeded()
        }
    }

    private fun recoverStalledPlaybackIfNeeded() {
        when (PlaybackModeCoordinator.activeMode) {
            PlaybackMode.MUSIC -> {
                val track = queueManager.currentTrack ?: return
                val ctrl = mediaController
                val stalled = musicNeedsRecovery || ctrl == null || ctrl.playerError != null ||
                    ctrl.playbackState == Player.STATE_IDLE
                if (!stalled) return
                // #11: never auto-resume sound after the user explicitly paused.
                if (userPausedMusic) {
                    VpnLogBuffer.append("[Recovery] Музыка на паузе пользователем — автозапуск пропущен")
                    return
                }
                val savedRecoveryForTrack = if (musicRecoveryTrackId == track.videoId) musicRecoveryPosMs else 0L
                val playerPosForTrack = if (ctrl?.currentMediaItem?.mediaId == track.videoId) {
                    (ctrl.currentPosition).coerceAtLeast(0L)
                } else 0L
                val resumePos = savedRecoveryForTrack.coerceAtLeast(playerPosForTrack)
                VpnLogBuffer.append("[Recovery] Восстановление музыки с " + formatMs(resumePos))
                val epoch = currentMusicEpoch
                val reqId = playRequestId.incrementAndGet()
                streamPrefetchCache.invalidate(track.videoId)
                playJob?.cancel()
                playJob = lifecycleScope.launch {
                    val fresh = ytm.resolveStreamCandidates(track.videoId, forceProbe = true).getOrNull().orEmpty()
                    if (playRequestId.get() != reqId || !PlaybackModeCoordinator.isCurrent(epoch, PlaybackMode.MUSIC)) return@launch
                    if (userPausedMusic) return@launch
                    if (fresh.isNotEmpty()) {
                        musicNeedsRecovery = false
                        streamPrefetchCache.put(track.videoId, fresh)
                        currentStreamCandidates = fresh
                        currentCandidateIndex = 0
                        prepareAndPlayCandidate(track, fresh[0], startPositionMs = resumePos)
                    }
                }
            }
            PlaybackMode.VIDEO -> {
                if (::videoTabController.isInitialized && videoTabController.recoverAfterNetworkRestore()) {
                    VpnLogBuffer.append("[Recovery] Восстановление видео после смены сети")
                }
            }
            else -> Unit
        }
    }

    private fun stopVless() {
        // #12: Always cancel any pending network-recovery VPN restart and mark manual-off immediately.
        recoveryJob?.cancel()
        recoveryJob = null
        prefs.vpnWasEnabled = false
        // #08: manual OFF wins even mid-connect: invalidate in-flight starts and cancel the connect job.
        vpnIntentGeneration.incrementAndGet()
        val connectJob = vpnConnectJob
        vpnConnectJob = null
        if (connectJob != null && connectJob.isActive && connectJob !== lifecycleScope.coroutineContext[Job]) {
            connectJob.cancel()
        }
        isVpnTransitioning = true
        vpnTransitionLabel = "Остановка…"
        refreshTabPreserveScroll("settings")
        try {
            externalSystemVpnBypassed = false
            vpnFailover.recordSuccess()
            stopSystemVpnTunnel()
            XrayManager.stop()
            vlessLatencyMs = 0
            vlessStatusText = "Выкл"
            vpnLastError = null
        } finally {
            isVpnTransitioning = false
            refreshTabPreserveScroll("settings")
        }
    }

    // ==================== CAR AUDIO & EQUALIZER UI ====================
    private fun syncAudioSettingsToService() {
        PlaybackService.applyAudioSettings(
            loudnessOn = prefs.loudnessNormalizationEnabled,
            navMode = prefs.navigatorAudioMode,
            eqOn = prefs.eqEnabled,
            bandsMb = prefs.activeEqBandsMb()
        )
    }

    private fun compactEqIconBtn(): View {
        val active = prefs.eqEnabled
        val box = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            background = cardBg(
                if (active) blendAlpha(currentSkin.accent, 48) else currentSkin.surface2,
                if (active) currentSkin.accent else currentSkin.border,
                10
            )
            contentDescription = "Эквалайзер"
            setOnClickListener { showEqualizerDialog() }
        }
        box.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_ios_equalizer)
            imageTintList = ColorStateList.valueOf(if (active) currentSkin.accent else currentSkin.text)
            layoutParams = FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER)
        })
        return box
    }

    private fun showEqualizerDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(10))
            setBackgroundColor(currentSkin.surface)
        }
        container.addView(TextView(this).apply {
            text = "Звук и эквалайзер"
            setTextColor(currentSkin.text)
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(16f))
            setPadding(0, 0, 0, dp(10))
        })
        buildEqualizerControlsInto(container, includeLoudness = true, includeNavigator = false) {
            if (activeTab == "player") renderContent(animate = false)
            else if (activeTab == "settings") refreshTabPreserveScroll("settings")
        }
        val scroll = ScrollView(this).apply { addView(container) }
        AlertDialog.Builder(this)
            .setView(scroll)
            .setPositiveButton("Готово") { d, _ -> d.dismiss() }
            .show()
    }

    private fun buildSoundSettingsCard(): View {
        val card = sectionCard("Звук")
        buildEqualizerControlsInto(card, includeLoudness = true, includeNavigator = true) {
            refreshTabPreserveScroll("settings")
        }
        return card
    }

    private fun buildEqualizerControlsInto(
        parent: LinearLayout,
        includeLoudness: Boolean,
        includeNavigator: Boolean,
        onStateChanged: () -> Unit
    ) {
        if (includeLoudness) {
            val loudRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(8))
            }
            loudRow.addView(TextView(this).apply {
                text = "Выравнивание громкости"
                setTextColor(currentSkin.text)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(13.5f))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            loudRow.addView(Switch(this).apply {
                isChecked = prefs.loudnessNormalizationEnabled
                setOnCheckedChangeListener { _, checked ->
                    prefs.loudnessNormalizationEnabled = checked
                    syncAudioSettingsToService()
                }
            })
            parent.addView(loudRow)
        }

        if (includeNavigator) {
            parent.addView(TextView(this).apply {
                text = "Подсказки навигатора (Audio Focus)"
                setTextColor(currentSkin.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
                setPadding(0, dp(2), 0, dp(6))
            })
            val navRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val modes = listOf(NavigatorAudioMode.IGNORE, NavigatorAudioMode.DUCK, NavigatorAudioMode.PAUSE)
            modes.forEachIndexed { idx, mode ->
                if (idx > 0) navRow.addView(spaceH(6))
                navRow.addView(
                    segmentBtn(mode.label, prefs.navigatorAudioMode == mode) {
                        prefs.navigatorAudioMode = mode
                        syncAudioSettingsToService()
                        onStateChanged()
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                )
            }
            parent.addView(navRow)
            parent.addView(spaceV(10))
        }

        val eqRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        eqRow.addView(TextView(this).apply {
            text = "5-полосный эквалайзер"
            setTextColor(currentSkin.text)
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(13.5f))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        eqRow.addView(Switch(this).apply {
            isChecked = prefs.eqEnabled
            setOnCheckedChangeListener { _, checked ->
                prefs.eqEnabled = checked
                syncAudioSettingsToService()
                onStateChanged()
            }
        })
        parent.addView(eqRow)

        val activePreset = EqPreset.fromId(prefs.eqPresetId)
        val activeBands = prefs.activeEqBandsMb().toMutableList()
        val sliderViews = ArrayList<Pair<SeekBar, TextView>>()

        val chipScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(8))
        }
        val chipViews = ArrayList<Pair<EqPreset, TextView>>()
        fun stylePresetChips(selectedId: String) {
            for ((preset, tv) in chipViews) {
                val sel = preset.id == selectedId
                tv.setTextColor(if (sel) Color.WHITE else currentSkin.text)
                tv.typeface = if (sel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                tv.background = pillBg(
                    fill = if (sel) currentSkin.accent else currentSkin.surface2,
                    stroke = if (sel) currentSkin.accent else currentSkin.border
                )
            }
        }
        for (preset in EqPreset.entries) {
            val tv = chipBtn(preset.label, preset.id == activePreset.id) {
                prefs.eqPresetId = preset.id
                prefs.eqEnabled = true
                val newBands = if (preset == EqPreset.CUSTOM) prefs.eqCustomBandsMb else preset.bandsMb
                for (i in 0 until 5) {
                    activeBands[i] = newBands[i]
                    sliderViews.getOrNull(i)?.let { (sb, lbl) ->
                        sb.progress = ((newBands[i] - EqPreset.MIN_MB) / 100).coerceIn(0, 24)
                        lbl.text = formatEqDb(newBands[i])
                    }
                }
                stylePresetChips(preset.id)
                syncAudioSettingsToService()
            } as TextView
            chipViews.add(preset to tv)
            chipRow.addView(tv)
            chipRow.addView(spaceH(6))
        }
        chipScroll.addView(chipRow)
        parent.addView(chipScroll)

        for (bandIdx in 0 until 5) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(2), 0, dp(2))
            }
            row.addView(TextView(this).apply {
                text = EqPreset.BAND_LABELS[bandIdx]
                setTextColor(currentSkin.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(11.5f))
                layoutParams = LinearLayout.LayoutParams(dp(56), ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            val dbTv = TextView(this).apply {
                text = formatEqDb(activeBands[bandIdx])
                setTextColor(currentSkin.text)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(11.5f))
                typeface = Typeface.MONOSPACE
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val sb = SeekBar(this).apply {
                max = 24
                progress = ((activeBands[bandIdx] - EqPreset.MIN_MB) / 100).coerceIn(0, 24)
                progressTintList = ColorStateList.valueOf(currentSkin.accent)
                thumbTintList = ColorStateList.valueOf(currentSkin.accent)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, prog: Int, fromUser: Boolean) {
                        if (!fromUser) return
                        val mb = EqPreset.MIN_MB + prog * 100
                        activeBands[bandIdx] = mb
                        dbTv.text = formatEqDb(mb)
                        prefs.eqPresetId = EqPreset.CUSTOM.id
                        prefs.eqCustomBandsMb = activeBands.toList()
                        prefs.eqEnabled = true
                        stylePresetChips(EqPreset.CUSTOM.id)
                        syncAudioSettingsToService()
                    }
                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) {}
                })
            }
            sliderViews.add(sb to dbTv)
            row.addView(sb)
            row.addView(dbTv)
            parent.addView(row)
        }
    }

    private fun formatEqDb(mb: Int): String {
        val db = mb / 100
        return if (db > 0) "+" + db + " дБ" else "" + db + " дБ"
    }

    private fun requestAndStartSystemVpn() {
        val prep = VpnService.prepare(this)
        if (prep != null) {
            pendingSystemVpnStart = true
            vpnPermissionLauncher.launch(prep)
        } else {
            startSystemVpnTunnel()
        }
    }

    private fun startSystemVpnTunnel() {
        val i = Intent(this, SystemVpnService::class.java).setAction(SystemVpnService.ACTION_START)
        ContextCompat.startForegroundService(this, i)
    }

    private fun stopSystemVpnTunnel() {
        if (SystemVpnService.isSystemVpnActive) {
            val i = Intent(this, SystemVpnService::class.java).setAction(SystemVpnService.ACTION_STOP)
            startService(i)
        }
    }

    private fun importVlessInput(raw: String) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return
        if (AwgConfigParser.isAwgConfig(trimmed)) {
            val awgProfile = AwgConfigParser.toProfile(trimmed)
            if (awgProfile == null) {
                showUserError(UserFacingErrors.vpnImport("awg"))
                return
            }
            val existingVless = prefs.vlessProfiles.filter { !it.isAwg() }
            val awgList = prefs.vlessProfiles.filter { it.isAwg() }.toMutableList()
            val existingIdx = awgList.indexOfFirst { it.address == awgProfile.address && it.port == awgProfile.port }
            val awgSelectIdx = if (existingIdx >= 0) {
                awgList[existingIdx] = awgProfile
                existingIdx
            } else {
                awgList.add(0, awgProfile)
                0
            }
            if (XrayManager.isRunning && XrayManager.activeProfile?.isAwg() != true) {
                stopVless()
            }
            prefs.vlessProfiles = existingVless + awgList
            prefs.selectedAwgIndex = awgSelectIdx
            prefs.vpnProtocol = VpnProtocol.AWG
            VpnLogBuffer.append("Импортирован " + awgProfile.protocolBadge() + ": " + awgProfile.address + ":" + awgProfile.port)
            toast("Добавлен " + awgProfile.protocolBadge() + ": " + awgProfile.address + ":" + awgProfile.port)
            refreshTabPreserveScroll("settings")
            return
        }
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            prefs.vlessSubscriptionUrl = trimmed
            toast("Загружаю подписку...")
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val req = Request.Builder()
                        .url(trimmed)
                        .header("User-Agent", "Happ/2.0")
                        .build()
                    ytm.buildHttpClient(useProxy = false).newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        val parsed = VlessParser.parsePayload(body)
                        withContext(Dispatchers.Main) {
                            applyImportedProfiles(parsed)
                        }
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    withContext(Dispatchers.Main) {
                        showUserError(UserFacingErrors.vpnImport("subscription " + e.javaClass.simpleName + " " + e.message.orEmpty()))
                    }
                }
            }
        } else {
            applyImportedProfiles(VlessParser.parsePayload(trimmed))
        }
    }

    private fun applyImportedProfiles(parsed: List<VlessProfile>) {
        if (parsed.isEmpty()) {
            showUserError(UserFacingErrors.vpnImport())
            return
        }
        val existingAwg = prefs.vlessProfiles.filter { it.isAwg() }
        if (XrayManager.isRunning && XrayManager.activeProfile?.isAwg() == true) {
            stopVless()
        }
        prefs.vlessProfiles = parsed + existingAwg
        prefs.selectedVlessIndex = 0
        prefs.vpnProtocol = VpnProtocol.VLESS
        VpnLogBuffer.append("Импортировано VLESS-серверов: " + parsed.size)
        toast("Загружено VLESS-серверов: " + parsed.size)
        refreshTabPreserveScroll("settings")
    }

    private fun importCookiesText(raw: String) {
        val norm = CookieAuthManager.normalizeCookies(raw)
        if (CookieAuthManager.extractSapisid(norm) == null) {
            showUserError(UserFacingErrors.fromMessage("cookies", ErrorContext.COOKIES))
            return
        }
        val wasGuest = !isLoggedIn()
        prefs.ytmCookies = norm
        onAuthStateChanged(wasGuest)
        toast("Cookies сохранены")
        loadLibraryAndPlay(autoPlay = false)
        refreshTabPreserveScroll("settings")
    }

    private fun cancelDeviceAuthAttempt() {
        if (devicePollJob?.isActive == true || deviceSession != null ||
            deviceAuthPhase == WizardAuthPresentation.Phase.REQUESTING ||
            deviceAuthPhase == WizardAuthPresentation.Phase.WAITING) {
            authSessionGeneration.incrementAndGet()
            devicePollJob?.cancel()
            devicePollJob = null
            deviceSession = null
            deviceCodeDeadlineElapsedMs = 0L
            deviceAuthPollInFlight = false
            deviceAuthConfirmedGeneration = null
            deviceAuthPhase = WizardAuthPresentation.Phase.IDLE
            deviceAuthStatus = "Вход отложен"
            refreshTabPreserveScroll("settings")
        }
    }

    private fun startDeviceAuth() {
        val generation = authSessionGeneration.incrementAndGet()
        devicePollJob?.cancel()
        deviceSession = null
        deviceCodeDeadlineElapsedMs = 0L
        deviceAuthPollInFlight = false
        deviceAuthConfirmedGeneration = null
        deviceAuthPhase = WizardAuthPresentation.Phase.REQUESTING
        deviceAuthStatus = "Запрашиваю код..."
        refreshTabPreserveScroll("settings")
        devicePollJob = lifecycleScope.launch {
            fun fail(message: String) {
                if (generation != authSessionGeneration.get()) return
                deviceAuthStatus = message
                deviceAuthPhase = WizardAuthPresentation.Phase.FAILED
                deviceSession = null
                deviceCodeDeadlineElapsedMs = 0L
                deviceAuthPollInFlight = false
                refreshTabPreserveScroll("settings")
            }
            val codeRes = DeviceAuthManager.requestDeviceCode(ytm.buildHttpClient())
            if (generation != authSessionGeneration.get()) return@launch
            val session = codeRes.getOrNull()
            if (session == null) {
                fail(UserFacingErrors.from(codeRes.exceptionOrNull(), ErrorContext.OAUTH).fullText)
                return@launch
            }
            val deadline = WizardAuthPresentation.codeDeadline(SystemClock.elapsedRealtime(), session.expiresInSec)
            if (deadline == null || WizardAuthPresentation.qrTarget(session.verificationUrl, session.userCode) == null) {
                fail("Получен недействительный код или адрес подтверждения. Получите новый код.")
                return@launch
            }
            deviceSession = session
            deviceCodeDeadlineElapsedMs = deadline
            deviceAuthPhase = WizardAuthPresentation.Phase.WAITING
            deviceAuthStatus = "Ожидаю подтверждения на " + session.verificationUrl
            refreshTabPreserveScroll("settings")

            while (SystemClock.elapsedRealtime() < deadline) {
                // Preserve the server polling interval. Never request another token for an expired code.
                delay(minOf(session.intervalSec.coerceAtLeast(5) * 1000L,
                    (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)))
                if (generation != authSessionGeneration.get()) return@launch
                if (SystemClock.elapsedRealtime() >= deadline) break
                deviceAuthPollInFlight = true
                val poll = try {
                    DeviceAuthManager.pollToken(ytm.buildHttpClient(), session)
                } finally {
                    if (generation == authSessionGeneration.get()) deviceAuthPollInFlight = false
                }
                if (generation != authSessionGeneration.get()) return@launch
                val tok = poll.getOrNull()
                if (tok != null) {
                    val expiry = WizardAuthPresentation.validTokenExpiry(
                        System.currentTimeMillis(), tok.accessToken.isNotBlank(), tok.expiresInSec
                    )
                    if (expiry == null) {
                        fail("Сервер не выдал действующий токен. Получите новый код.")
                        return@launch
                    }
                    val wasGuest = !isLoggedIn()
                    val confirmedGeneration = authSessionGeneration.incrementAndGet()
                    prefs.ytmOAuthToken = tok.accessToken
                    prefs.ytmRefreshToken = tok.refreshToken
                    prefs.ytmTokenExpiresAtMs = expiry
                    prefs.ytmOAuthClientId = session.clientId
                    prefs.ytmOAuthClientSecret = session.clientSecret
                    deviceSession = null
                    deviceCodeDeadlineElapsedMs = 0L
                    deviceAuthConfirmedGeneration = confirmedGeneration
                    deviceAuthPhase = WizardAuthPresentation.Phase.CONFIRMED
                    deviceAuthStatus = "Подключено"
                    onAuthStateChanged(wasGuest)
                    toast("Аккаунт YouTube подключён")
                    loadLibraryAndPlay(autoPlay = false)
                    refreshTabPreserveScroll("settings")
                    return@launch
                }
                val errMsg = poll.exceptionOrNull()?.message.orEmpty()
                if (errMsg.contains("slow_down", ignoreCase = true)) {
                    delay(minOf(5000L, (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)))
                } else if (!errMsg.contains("pending", ignoreCase = true)) {
                    fail(UserFacingErrors.from(poll.exceptionOrNull(), ErrorContext.OAUTH).fullText)
                    return@launch
                }
            }
            fail(UserFacingErrors.fromMessage("expired_token", ErrorContext.OAUTH).fullText)
        }
    }

    private val authSessionGeneration = AtomicLong(0L)

    private suspend fun refreshOAuthIfNeeded(): String? {
        val current = prefs.ytmOAuthToken.trim()
        if (current.isEmpty()) return null
        if (System.currentTimeMillis() + 60_000L < prefs.ytmTokenExpiresAtMs) return current
        val gen = authSessionGeneration.get()
        val refresh = prefs.ytmRefreshToken.trim()
        val cid = prefs.ytmOAuthClientId.trim()
        val sec = prefs.ytmOAuthClientSecret.trim()
        if (refresh.isEmpty() || cid.isEmpty()) return current
        val res = DeviceAuthManager.refreshAccessToken(ytm.buildHttpClient(), refresh, cid, sec)
        val fresh = res.getOrNull() ?: return current
        // Discard a refresh that finished after «Выйти» (or a new sign-in): never resurrect the old account.
        if (!ru.charikov.ytmcar.ytm.OAuthRefreshGuard.shouldCommitRefreshedToken(
                gen, authSessionGeneration.get(), refresh, prefs.ytmRefreshToken
            )
        ) {
            return null
        }
        prefs.ytmOAuthToken = fresh.accessToken
        prefs.ytmTokenExpiresAtMs = System.currentTimeMillis() + fresh.expiresInSec * 1000L
        return fresh.accessToken
    }

    private fun updateVpnLogViewInPlace() {
        val tv = vpnLogTextView ?: return
        val sc = vpnLogScrollView
        tv.text = VpnLogBuffer.asText().ifBlank { "Лог пуст — нажмите «Включить» для подключения." }
        sc?.post { sc.fullScroll(View.FOCUS_DOWN) }
    }

    private fun showPasteVlessDialog(protocol: VpnProtocol = prefs.vpnProtocol) {
        val isAwg = protocol == VpnProtocol.AWG
        val input = EditText(this).apply {
            hint = if (isAwg) {
                "[Interface]... (вставьте конфиг AmneziaWG .conf)"
            } else {
                "vless://... или https://подписка или Xray JSON"
            }
            if (!isAwg && prefs.vlessSubscriptionUrl.isNotBlank()) {
                setText(prefs.vlessSubscriptionUrl)
            }
            minLines = if (isAwg) 5 else 3
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        }
        AlertDialog.Builder(this)
            .setTitle(if (isAwg) "Импорт AmneziaWG 3.1 (.conf)" else "Импорт VLESS")
            .setView(input)
            .setPositiveButton("Импортировать") { _, _ -> importVlessInput(input.text.toString()) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showPasteCookiesDialog() {
        val input = EditText(this).apply {
            hint = "Вставьте cookies (Netscape или Cookie header)"
            minLines = 4
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        }
        AlertDialog.Builder(this)
            .setTitle("Импорт cookies YouTube Music")
            .setView(input)
            .setPositiveButton("Сохранить") { _, _ -> importCookiesText(input.text.toString()) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showServerPickerDialog(profiles: List<VlessProfile>, protocol: VpnProtocol = prefs.vpnProtocol) {
        val curIdx = prefs.selectedIndexForProtocol(protocol)
        val labels = profiles.mapIndexed { i, p ->
            (if (i == curIdx) "✓ " else "") + "[" + p.protocolBadge() + "] " + p.name + " (" + p.address + ":" + p.port + ")"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Выбор сервера " + protocol.label)
            .setItems(labels) { _, which ->
                prefs.setSelectedIndexForProtocol(which, protocol)
                if (XrayManager.isRunning) {
                    lifecycleScope.launch { startVlessProfile(profiles[which]) }
                } else {
                    refreshTabPreserveScroll("settings")
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun readTextFromUri(uri: Uri): String? {
        return try {
            contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        } catch (_: Exception) {
            null
        }
    }

    // ==================== UI HELPERS ====================
    private fun sectionCard(title: String): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = cardBg(currentSkin.surface, currentSkin.border, currentSkin.radiusDp)
        }
        card.addView(TextView(this).apply {
            text = title
            setTextColor(currentSkin.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(15f))
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(8))
        })
        return card
    }

    private fun trackRowView(t: YtmTrack, active: Boolean, onClick: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = if (active) cardBg(blendAlpha(currentSkin.accent, 36), currentSkin.accent, 10) else null
            setOnClickListener { onClick() }
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(this).apply {
            text = t.title
            setTextColor(if (active) currentSkin.accent else currentSkin.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(14f))
            typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        textCol.addView(TextView(this).apply {
            text = t.artist.ifBlank { "YouTube Music" }
            setTextColor(currentSkin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        row.addView(textCol)
        if (t.durationSec > 0) {
            row.addView(TextView(this).apply {
                text = formatSec(t.durationSec)
                setTextColor(currentSkin.textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
                setPadding(dp(8), 0, 0, 0)
            })
        }
        return row
    }

    private fun actionBtn(label: String, primary: Boolean, iconRes: Int = 0, onClick: () -> Unit): View {
        val btn = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = cardBg(
                if (primary) currentSkin.accent else currentSkin.surface2,
                if (primary) currentSkin.accent else currentSkin.border,
                10
            )
            setOnClickListener { onClick() }
        }
        if (iconRes != 0) {
            btn.addView(ImageView(this).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(if (primary) Color.WHITE else currentSkin.text)
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
            })
            btn.addView(spaceH(6))
        }
        btn.addView(TextView(this).apply {
            text = label
            setTextColor(if (primary) Color.WHITE else currentSkin.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(13f))
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        return btn
    }

    private fun segmentBtn(label: String, active: Boolean, onClick: () -> Unit): View {
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(if (active) Color.WHITE else currentSkin.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12.5f))
            typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = cardBg(
                if (active) currentSkin.accent else currentSkin.surface2,
                if (active) currentSkin.accent else currentSkin.border,
                10
            )
            setOnClickListener { onClick() }
        }
    }

    private fun chipBtn(label: String, active: Boolean, onClick: () -> Unit): View {
        return TextView(this).apply {
            text = label
            setTextColor(if (active) Color.WHITE else currentSkin.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12.5f))
            typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = pillBg(
                fill = if (active) currentSkin.accent else currentSkin.surface2,
                stroke = if (active) currentSkin.accent else currentSkin.border
            )
            setOnClickListener { onClick() }
        }
    }

    private fun iosIconBtn(iconRes: Int, active: Boolean, sizeDp: Int, onClick: () -> Unit): View {
        val box = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
            background = cardBg(
                if (active) blendAlpha(currentSkin.accent, 44) else currentSkin.surface2,
                if (active) currentSkin.accent else currentSkin.border,
                sizeDp / 2
            )
            setOnClickListener { onClick() }
        }
        val iconSize = (sizeDp * 0.46f).toInt().coerceAtLeast(18)
        box.addView(ImageView(this).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(if (active) currentSkin.accent else currentSkin.text)
            layoutParams = FrameLayout.LayoutParams(dp(iconSize), dp(iconSize), Gravity.CENTER)
        })
        return box
    }

    private fun iosPrimaryPlayBtn(iconRes: Int, onClick: () -> Unit): View {
        val box = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
            background = cardBg(currentSkin.accent, currentSkin.accent, 32)
            setOnClickListener { onClick() }
        }
        box.addView(ImageView(this).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            layoutParams = FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER)
        })
        return box
    }

    private fun cardBg(fill: Int, stroke: Int, radiusDp: Number, strokeDp: Int = 1): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fill)
            setStroke(dp(strokeDp), stroke)
            cornerRadius = (radiusDp.toFloat() * resources.displayMetrics.density)
        }
    }

    private fun pillBg(fill: Int, stroke: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fill)
            setStroke(dp(1), stroke)
            cornerRadius = dp(999).toFloat()
        }
    }

    private fun blendAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun spScaled(base: Float): Float = base * (prefs.uiScale / 100f)

    private fun spaceH(wDp: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(wDp), 1)
    }

    private fun spaceV(hDp: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(hDp))
    }

    private fun formatMs(ms: Long): String = formatSec((ms / 1000L).toInt().coerceAtLeast(0))

    private fun formatSec(sec: Int): String {
        val m = sec / 60
        val s = sec % 60
        return String.format("%d:%02d", m, s)
    }


    private var bottomHintView: TextView? = null
    private val hideBottomHint = Runnable {
        bottomHintView?.let { v ->
            v.animate().cancel()
            (v.parent as? ViewGroup)?.removeView(v)
        }
        bottomHintView = null
    }

    /** ~2 s bottom banner. A new tap replaces the previous banner immediately. */
    private fun showBottomHint(message: String) {
        if (!::contentContainer.isInitialized) return
        if (message.isBlank()) {
            uiHandler.removeCallbacks(hideBottomHint)
            bottomHintView?.let { old ->
                old.animate().cancel()
                old.visibility = View.GONE
                (old.parent as? ViewGroup)?.removeView(old)
            }
            bottomHintView = null
            return
        }
        uiHandler.removeCallbacks(hideBottomHint)
        bottomHintView?.let { old ->
            old.animate().cancel()
            (old.parent as? ViewGroup)?.removeView(old)
        }
        val tv = TextView(this).apply {
            text = message
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(15f))
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = cardBg(Color.argb(235, 28, 28, 34), currentSkin.accent, 18)
            elevation = dp(8).toFloat()
        }
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply { bottomMargin = dp(14) }
        contentContainer.addView(tv, lp)
        bottomHintView = tv
        uiHandler.postDelayed(hideBottomHint, 2000L)
    }

    private fun styleRepeatBtnInPlace(box: FrameLayout, icon: ImageView, mode: RepeatMode, sizeDp: Int) {
        val active = mode != RepeatMode.OFF
        box.background = cardBg(
            if (active) currentSkin.accent else currentSkin.surface2,
            if (active) currentSkin.accent else currentSkin.border,
            sizeDp / 2
        )
        icon.setImageResource(if (mode == RepeatMode.ONE) R.drawable.ic_ios_repeat_one else R.drawable.ic_ios_repeat)
        icon.imageTintList = ColorStateList.valueOf(if (active) Color.WHITE else currentSkin.text)
        val existing = box.findViewWithTag<TextView>("repeatOneBadge")
        if (mode == RepeatMode.ONE) {
            val badge = existing ?: TextView(this).apply {
                tag = "repeatOneBadge"
                text = "1"
                setTextColor(currentSkin.accent)
                setTypeface(null, Typeface.BOLD)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                gravity = Gravity.CENTER
                background = cardBg(Color.WHITE, Color.WHITE, 8)
                layoutParams = FrameLayout.LayoutParams(dp(14), dp(14), Gravity.TOP or Gravity.END)
            }
            if (existing == null) box.addView(badge)
            badge.visibility = View.VISIBLE
        } else if (existing != null) {
            existing.visibility = View.GONE
        }
    }

    private fun buildModeSwitcher(): View {
        val hl = ru.charikov.ytmcar.player.ModeSwitcherRules.highlight(playlistReturn.mode)
        val group = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg(currentSkin.surface2, currentSkin.border, 12)
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        fun segment(label: String, active: Boolean, onClick: () -> Unit): TextView {
            return TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(11.5f))
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(8), dp(7), dp(8), dp(7))
                setTextColor(if (active) Color.WHITE else currentSkin.textMuted)
                background = if (active) cardBg(currentSkin.accent, currentSkin.accent, 10) else null
                contentDescription = label
                setOnClickListener { onClick() }
            }
        }
        val guestCard = guestMyTracksCard && !isLoggedIn()
        modeSegmentMyTracks = segment("Мои треки", GuestMode.myTracksHighlighted(playlistReturn.mode, isLoggedIn(), guestCard)) { onMyTracksSegmentTapped() }
        modeSegmentWave = segment("Волна", hl.waveHighlighted && !guestCard) { startTrackWave() }
        modeSegmentNewReleases = segment("Новинки", hl.newReleasesHighlighted && !guestCard) { startNewReleasesMix() }
        group.addView(modeSegmentMyTracks)
        group.addView(modeSegmentWave)
        group.addView(modeSegmentNewReleases)
        return group
    }

    /** Re-applies the mode highlight from playlistReturn.mode to the currently attached segments. */
    private fun refreshModeSwitcherHighlight() {
        val hl = ru.charikov.ytmcar.player.ModeSwitcherRules.highlight(playlistReturn.mode)
        fun style(tv: TextView?, active: Boolean) {
            if (tv == null || !tv.isAttachedToWindow) return
            tv.setTextColor(if (active) Color.WHITE else currentSkin.textMuted)
            tv.background = if (active) cardBg(currentSkin.accent, currentSkin.accent, 10) else null
        }
        val guestCard = guestMyTracksCard && !isLoggedIn()
        style(modeSegmentMyTracks, GuestMode.myTracksHighlighted(playlistReturn.mode, isLoggedIn(), guestCard))
        style(modeSegmentWave, hl.waveHighlighted && !guestCard)
        style(modeSegmentNewReleases, hl.newReleasesHighlighted && !guestCard)
    }

    private fun onMyTracksSegmentTapped() {
        if (!isLoggedIn()) {
            guestMyTracksCard = !guestMyTracksCard
            updatePlayerUpNextInPlace()
            refreshModeSwitcherHighlight()
            return
        }
        if (guestQueueAwaitingAccount) {
            openAccountTracksAfterGuest()
            return
        }
        if (ru.charikov.ytmcar.player.ModeSwitcherRules.myTracksTapReturnsToLibrary(playlistReturn.mode)) {
            returnToLibraryPlaylist()
        } else {
            showBottomHint("Играют ваши треки")
        }
    }

    // ==================== v2.26 GUEST MODE & FRIENDLY ERRORS ====================

    private var guestMyTracksCard: Boolean = false
    private var newReleasesPlayJob: Job? = null
    private var guestQueueAwaitingAccount: Boolean
        get() = prefs.guestQueueAwaitingAccount
        set(v) { prefs.guestQueueAwaitingAccount = v }
    private var settingsAuthCard: View? = null
    private var reloginOffered: Boolean = false
    private var errorBannerView: View? = null
    private var errorBannerFromPlayback: Boolean = false
    private val hideErrorBanner = Runnable { dismissErrorBanner() }
    private var searchError: UserFacingError? = null
    private var searchInFlight: Boolean = false
    private var searchJob: Job? = null
    private val libraryErrorByTab = HashMap<String, UserFacingError>()
    private var libraryLoadingTab: String? = null
    private var newReleasesError: UserFacingError? = null
    private var vpnLastError: UserFacingError? = null

    private fun isLoggedIn(): Boolean = GuestMode.isLoggedIn(prefs.ytmOAuthToken, prefs.ytmCookies)

    private fun dismissGuestMyTracksCard() {
        if (!guestMyTracksCard) return
        guestMyTracksCard = false
        updatePlayerUpNextInPlace()
        refreshModeSwitcherHighlight()
    }

    private fun onAuthStateChanged(wasGuest: Boolean = false) {
        VpnLogBuffer.append("Auth changed: " + ru.charikov.ytmcar.ui.SessionDiagnostics.storedState(
            prefs.ytmOAuthToken.isNotBlank(), prefs.ytmTokenExpiresAtMs, System.currentTimeMillis(),
            prefs.ytmCookies.isNotBlank()
        ))
        if (!isLoggedIn()) guestQueueAwaitingAccount = false
        else if (wasGuest) guestQueueAwaitingAccount = queueManager.isNotEmpty
        guestMyTracksCard = false
        prefetchJob?.cancel()
        streamPrefetchCache.clear()
        ytm.lastWorkingClient = null
        if (isLoggedIn()) poTokenProvider?.invalidate()
        libraryErrorByTab.clear()
        libraryLoadingTab = null
        dismissErrorBanner()
        val loggedIn = isLoggedIn()
        if (!loggedIn && libraryTab != GuestMode.LIBRARY_NEW_RELEASES) libraryTab = GuestMode.initialLibraryTab(false)
        if (loggedIn && libraryTab == GuestMode.LIBRARY_NEW_RELEASES) libraryTab = GuestMode.initialLibraryTab(true)
        if (::videoTabController.isInitialized) videoTabController.onAuthChanged()
        if (activeTab == "player") renderContent(animate = false)
        else if (activeTab == "library") loadLibraryTab()
    }

    /** After signing in from guest mode, «Мои треки» opens the account's liked library. */
    private fun openAccountTracksAfterGuest() {
        val gen = ++modeSwitchGeneration
        val authGen = authSessionGeneration.get()
        val reqAtStart = playRequestId.get()
        waveJob?.cancel()
        toast("Загружаем ваши треки…")
        lifecycleScope.launch {
            var tracks = prefs.likedTracks
            if (tracks.isEmpty()) {
                ensureVpnReadyIfNeeded()
                val res = ytm.getLibraryDetailed("FEmusic_liked_videos")
                if (gen != modeSwitchGeneration || authGen != authSessionGeneration.get()) return@launch
                if (reqAtStart != playRequestId.get() || PlaybackModeCoordinator.activeMode == PlaybackMode.VIDEO) return@launch
                val fetch = res.getOrNull()
                if (fetch == null || fetch.items.isEmpty()) {
                    val failure = res.exceptionOrNull() ?: fetch?.error
                    if (failure != null) showUserError(UserFacingErrors.from(failure, ErrorContext.LIBRARY, isLoggedIn()))
                    else toast("Медиатека пуста — выберите трек в Поиске")
                    return@launch
                }
                tracks = applyLikedLibraryFetch(fetch)
            }
            guestQueueAwaitingAccount = false
            trackWave.deactivate()
            waveRefillJob?.cancel()
            playlistReturn.resetToLibrary()
            queueManager.setQueueAndSelect(tracks, 0)
            queueOrigin = ru.charikov.ytmcar.player.QueueOrigin.LIBRARY
            prefs.savedQueue = queueManager.tracks
            playTrackAt(0)
            if (activeTab == "player") renderContent(animate = false)
        }
    }

    private fun openLoginSettings() {
        val route = GuestMode.loginRoute(prefs.ytmOAuthToken.isNotBlank())
        dismissErrorBanner()
        reloginOffered = route.offerRelogin
        switchTab(route.tab, force = true)
        if (!route.focusLoginBlock) return
        val scroll = contentContainer.getChildAt(0) as? ScrollView ?: return
        val card = settingsAuthCard ?: return
        card.background = cardBg(currentSkin.surface, currentSkin.accent, currentSkin.radiusDp, 2)
        scroll.post {
            if (activeTab != "settings" || contentContainer.getChildAt(0) !== scroll) return@post
            scroll.scrollTo(0, (card.top - dp(8)).coerceAtLeast(0))
        }
    }

    private fun createPlayerLoginBtn(): TextView = TextView(this).apply {
        text = UserFacingErrors.LOGIN_CTA
        contentDescription = UserFacingErrors.LOGIN_CTA
        setTextColor(Color.WHITE)
        typeface = Typeface.DEFAULT_BOLD
        setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(13f))
        maxLines = 1
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(9), dp(14), dp(9))
        background = cardBg(currentSkin.accent, currentSkin.accent, 12)
        setOnClickListener { openLoginSettings() }
    }

    private fun buildGuestMyTracksCard(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(10), dp(8))
            background = cardBg(currentSkin.surface, currentSkin.accent, currentSkin.radiusDp)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        row.addView(TextView(this).apply {
            text = GuestMode.MY_TRACKS_MESSAGE
            setTextColor(currentSkin.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(13f))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(spaceH(10))
        row.addView(actionBtn(UserFacingErrors.LOGIN_CTA, true) { openLoginSettings() })
        return row
    }

    private fun buildErrorCard(err: UserFacingError, onRetry: (() -> Unit)? = null): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = cardBg(currentSkin.surface, currentSkin.border, currentSkin.radiusDp)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        card.addView(TextView(this).apply {
            text = err.message
            setTextColor(currentSkin.text)
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(16f))
            gravity = Gravity.CENTER
        })
        card.addView(TextView(this).apply {
            text = err.hint
            setTextColor(currentSkin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(13f))
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(12))
        })
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        if (err.requiresLogin) {
            actions.addView(actionBtn(UserFacingErrors.LOGIN_CTA, true) { openLoginSettings() })
            if (onRetry != null) actions.addView(spaceH(10))
        }
        if (onRetry != null) actions.addView(actionBtn("Повторить", !err.requiresLogin) { onRetry() })
        card.addView(actions)
        return card
    }

    private fun dismissErrorBanner() {
        uiHandler.removeCallbacks(hideErrorBanner)
        errorBannerView?.let { (it.parent as? ViewGroup)?.removeView(it) }
        errorBannerView = null
        errorBannerFromPlayback = false
    }

    private fun showUserError(err: UserFacingError, fromPlayback: Boolean = false) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread { showUserError(err, fromPlayback) }
            return
        }
        if (isDestroyed || isFinishing || !::contentContainer.isInitialized) return
        dismissErrorBanner()
        val banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(10), dp(10))
            background = cardBg(currentSkin.surface2, currentSkin.accent2, 14)
            elevation = dp(10).toFloat()
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { setMargins(dp(16), 0, dp(16), dp(12)) }
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply {
            text = err.message
            setTextColor(currentSkin.text)
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(14f))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        texts.addView(TextView(this).apply {
            text = err.hint
            setTextColor(currentSkin.textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, spScaled(12f))
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        })
        banner.addView(texts)
        if (err.requiresLogin) {
            banner.addView(spaceH(10))
            banner.addView(actionBtn(UserFacingErrors.LOGIN_CTA, true) { openLoginSettings() })
        }
        banner.addView(spaceH(8))
        banner.addView(actionBtn("✕", false) { dismissErrorBanner() }.apply { contentDescription = "Закрыть" })
        contentContainer.addView(banner)
        errorBannerView = banner
        errorBannerFromPlayback = fromPlayback
        uiHandler.postDelayed(hideErrorBanner, if (err.requiresLogin) 12_000L else 7_000L)
    }

    private fun toast(msg: String) {
        runOnUiThread {
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }
}
