package com.duocinema

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import com.duocinema.cast.CompanionControlCommand
import com.duocinema.cast.CompanionDiscovery
import com.duocinema.cast.DlnaController
import com.duocinema.cast.HdmiPresentationHelper
import com.duocinema.cast.LanOnlyCleartextPolicy
import com.duocinema.cast.LiveBurnInTranscoder
import com.duocinema.cast.LiveTsStreamHub
import com.duocinema.cast.NetworkUtils
import com.duocinema.cast.ProjectorTimelineHudState
import com.duocinema.catalog.StremioAddonClient
import com.duocinema.data.CinemaPreferences
import com.duocinema.data.WatchHistoryEntry
import com.duocinema.data.WatchHistoryRepository
import com.duocinema.data.WatchHistoryStore
import com.duocinema.domain.model.CastMode
import com.duocinema.domain.model.SubtitleCue
import com.duocinema.player.AudioTrackSelector
import com.duocinema.player.CinemaPlayerManager
import com.duocinema.subtitles.SubtitleSearchEngine
import com.duocinema.subtitles.SubtitleTranslator
import com.duocinema.subtitles.TextAnchorMatch
import com.duocinema.torrent.DebridResolver
import com.duocinema.torrent.LocalMediaServer
import com.duocinema.torrent.TorrentStreamEngine
import com.duocinema.ui.ActiveSessionState
import com.duocinema.ui.ProjectorCastUiState
import com.duocinema.ui.ReceiverUiState
import com.duocinema.ui.SubtitleSyncStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

class CinemaApp : Application() {

    lateinit var preferences: CinemaPreferences
        private set

    lateinit var watchHistory: WatchHistoryRepository
        private set

    lateinit var sharedHttpClient: OkHttpClient
        private set

    lateinit var stremioAddonClient: StremioAddonClient
        private set

    lateinit var torrentStreamEngine: TorrentStreamEngine
        private set

    lateinit var debridResolver: DebridResolver
        private set

    lateinit var localMediaServer: LocalMediaServer
        private set

    val liveTsStreamHub: LiveTsStreamHub = LiveTsStreamHub()

    lateinit var subtitleSearchEngine: SubtitleSearchEngine
        private set

    lateinit var subtitleTranslator: SubtitleTranslator
        private set

    lateinit var dlnaController: DlnaController
        private set

    lateinit var companionDiscovery: CompanionDiscovery
        private set

    lateinit var playerManager: CinemaPlayerManager
        private set

    lateinit var hdmiPresentationHelper: HdmiPresentationHelper
        private set

    lateinit var liveBurnInTranscoder: LiveBurnInTranscoder
        private set

    // Process-scoped playback & cast state so swiping MainActivity away from Recents NEVER kills an active stream!
    val sessionState = MutableStateFlow(ActiveSessionState())
    val castState = MutableStateFlow(ProjectorCastUiState())
    val receiverState = MutableStateFlow(ReceiverUiState())
    val liveEmbeddedZhTranslation = MutableStateFlow<Pair<String, String>?>(null)

    val streamingScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    var playJob: Job? = null
    var subtitleJob: Job? = null
    var audioSyncJob: Job? = null
    var swarmWatchdogJob: Job? = null
    var delayedPrefixScanJob: Job? = null
    var publishSubsJob: Job? = null
    var companionPollJob: Job? = null

    @Volatile
    var exactEmbeddedLocked: Boolean = false

    @Volatile
    var firstEmbeddedAnchor: TextAnchorMatch? = null

    @Volatile
    var twoPointDriftSolved: Boolean = false

    @Volatile
    var userManuallyAdjustedSubOffset: Boolean = false

    @Volatile
    var rawUnwarpedEnCues: List<SubtitleCue> = emptyList()

    @Volatile
    var rawUnwarpedZhCues: List<SubtitleCue> = emptyList()

    val liveEmbeddedAnchorBuffer = ArrayList<SubtitleCue>(64)

    @Volatile
    var projectorHudVisibleUntilMs: Long = 0L

    private val _incomingCompanionCommands = MutableSharedFlow<CompanionControlCommand>(extraBufferCapacity = 32)
    val incomingCompanionCommands: SharedFlow<CompanionControlCommand> = _incomingCompanionCommands.asSharedFlow()

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val json = Json { ignoreUnknownKeys = true }

    override fun onCreate() {
        super.onCreate()
        preferences = CinemaPreferences(this)
        watchHistory = WatchHistoryRepository(this)

        sharedHttpClient = OkHttpClient.Builder()
            .addInterceptor(LanOnlyCleartextPolicy.createOkHttpInterceptor())
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()

        val torrentCacheDir = File(cacheDir, "torrents").apply { mkdirs() }
        val subtitleCacheDir = File(cacheDir, "subtitles_cache").apply { mkdirs() }

        stremioAddonClient = StremioAddonClient(sharedHttpClient)
        torrentStreamEngine = TorrentStreamEngine(torrentCacheDir)
        debridResolver = DebridResolver(sharedHttpClient)
        localMediaServer = LocalMediaServer(
            streamEngine = torrentStreamEngine,
            port = LocalMediaServer.DEFAULT_PORT,
            onRemoteControlCommand = { rawBody ->
                runCatching {
                    val cmd = json.decodeFromString<CompanionControlCommand>(rawBody)
                    _incomingCompanionCommands.tryEmit(cmd)
                }
            },
            liveTsHub = liveTsStreamHub,
            requireToken = true
        )
        subtitleSearchEngine = SubtitleSearchEngine(sharedHttpClient)
        subtitleTranslator = SubtitleTranslator(subtitleCacheDir, sharedHttpClient)
        dlnaController = DlnaController(sharedHttpClient, appContext = this)
        companionDiscovery = CompanionDiscovery(sharedHttpClient, appContext = this)
        playerManager = CinemaPlayerManager(this)
        val initSettings = preferences.settings.value
        playerManager.setPreferredAudioLang(initSettings.preferredAudioLang)
        playerManager.setPreferredSubtitleLanguages(initSettings.primarySubtitleLang, initSettings.secondarySubtitleLang)
        hdmiPresentationHelper = HdmiPresentationHelper(this, playerManager)

        val lanIp = NetworkUtils.getLocalLanIpAddress()
        castState.value = ProjectorCastUiState(
            webTvUrl = "http://$lanIp:${LocalMediaServer.DEFAULT_PORT}${localMediaServer.pathPrefix()}/tv"
        )
        receiverState.value = ReceiverUiState(localIp = lanIp)

        liveBurnInTranscoder = LiveBurnInTranscoder(
            streamHub = liveTsStreamHub,
            subtitlesAtMediaTimeProvider = { mediaPtsMs -> resolveSubtitlesAtMediaTime(mediaPtsMs) },
            fontSizeSpProvider = { preferences.settings.value.subtitleFontSizeSp },
            timelineHudProvider = { mediaPtsMs -> buildProjectorHudIfVisible(mediaPtsMs) }
        )

        // Auto-save watch progress every 8s (survives backgrounding/swiping up, takes < 10 KB total!)
        streamingScope.launch {
            while (true) {
                delay(8_000L)
                saveCurrentWatchProgressNow()
            }
        }

        // Pre-warm DHT & listen sockets in background right at app launch so metadata arrives in ~1-2s!
        if (!preferences.settings.value.isReceiverMode) {
            appScope.launch {
                runCatching { torrentStreamEngine.startSession() }
            }
        }

        // Auto-rebind libtorrent sockets immediately whenever VPN (e.g. Hysteria2) or Wi-Fi changes
        runCatching {
            val cm = getSystemService(ConnectivityManager::class.java)
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    appScope.launch { torrentStreamEngine.onNetworkChanged() }
                }
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: android.net.NetworkCapabilities) {
                    // Do not spam reopen on minor signal RSSI updates
                }
                override fun onLost(network: Network) {
                    appScope.launch { torrentStreamEngine.onNetworkChanged() }
                }
            }
            cm?.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        }
    }

    fun triggerProjectorHud(durationMs: Long = 3_800L) {
        projectorHudVisibleUntilMs = System.currentTimeMillis() + durationMs
    }

    fun isStreamingOrCastingActive(): Boolean {
        val pState = playerManager.playerState.value
        val cast = castState.value
        val sess = sessionState.value
        // Never trap the user inside a broken error state upon reopening the app!
        if (pState.error != null && !liveBurnInTranscoder.isRunning()) return false
        return liveBurnInTranscoder.isRunning() ||
            cast.isLiveBurnInActive ||
            (cast.activeMode != CastMode.PHONE_LOCAL && cast.connectedDevice != null) ||
            (sess.streamUrl != null && (pState.isPlaying || pState.isReady))
    }

    fun resolveSubtitlesAtMediaTime(mediaPtsMs: Long): Pair<String?, String?> {
        val sess = sessionState.value
        val pState = playerManager.playerState.value
        val curSettings = preferences.settings.value
        val primaryLang = curSettings.primarySubtitleLang
        val secondaryLang = curSettings.secondarySubtitleLang

        val externalPrimary = AudioTrackSelector.findActiveCueText(
            sess.enCues,
            mediaPtsMs,
            pState.subtitleOffsetMs
        )
        val externalSecondary = AudioTrackSelector.findActiveCueText(
            sess.zhCues,
            mediaPtsMs,
            pState.subtitleOffsetMs + pState.zhExtraOffsetMs
        )
        val liveEmbLang = playerManager.liveEmbeddedLanguage.value
        val liveEmbText = playerManager.liveEmbeddedCueText.value
        val embPrimary = if (liveEmbLang == primaryLang) liveEmbText else null
        val embSecondary = if (liveEmbLang == secondaryLang) liveEmbText else null
        val liveZhPair = liveEmbeddedZhTranslation.value

        val unifiedContainerAligned = exactEmbeddedLocked ||
            sess.syncStatus == SubtitleSyncStatus.HASH_MATCHED ||
            (sess.syncStatus == SubtitleSyncStatus.EMBEDDED && sess.enCues.isNotEmpty())
        val hasVerifiedEmbeddedPrimary = liveEmbLang == primaryLang &&
            (embPrimary != null || playerManager.observedEmbeddedCues.value[primaryLang]?.isNotEmpty() == true)
        val finalPrimary = if (hasVerifiedEmbeddedPrimary && !unifiedContainerAligned) embPrimary else (externalPrimary ?: embPrimary)
        val fallbackLiveSecondary = if (externalSecondary == null && embSecondary == null && finalPrimary != null && liveZhPair?.first == finalPrimary) {
            liveZhPair.second
        } else null
        val finalSecondary = externalSecondary ?: embSecondary ?: fallbackLiveSecondary
        return finalPrimary to finalSecondary
    }

    fun buildProjectorHudIfVisible(mediaPtsMs: Long): ProjectorTimelineHudState? {
        val pState = playerManager.playerState.value
        val now = System.currentTimeMillis()
        val showHud = now < projectorHudVisibleUntilMs || (!pState.isPlaying && pState.durationMs > 0L)
        if (!showHud) return null
        val dur = pState.durationMs.takeIf { it > 0L } ?: return null
        val title = sessionState.value.movie?.title ?: "DuoCinema"
        val curSettings = preferences.settings.value
        val pBadge = curSettings.primarySubtitleLang.uppercase(Locale.ROOT)
        val sBadge = curSettings.secondarySubtitleLang.uppercase(Locale.ROOT)
        val offSec = pState.subtitleOffsetMs / 1000.0
        val zhOffSec = pState.zhExtraOffsetMs / 1000.0
        val syncLabel = when {
            pState.subtitleOffsetMs == 0L && pState.zhExtraOffsetMs == 0L -> "$pBadge+$sBadge"
            pState.zhExtraOffsetMs != 0L && pState.subtitleOffsetMs == 0L ->
                String.format(Locale.US, "%s %+.2fs", sBadge, zhOffSec)
            pState.zhExtraOffsetMs != 0L ->
                String.format(Locale.US, "%s %+.1fs • %s %+.2fs", pBadge, offSec, sBadge, offSec + zhOffSec)
            else -> String.format(Locale.US, "%s+%s (%+.1fs)", pBadge, sBadge, offSec)
        }
        return ProjectorTimelineHudState(
            title = title,
            positionMs = mediaPtsMs.coerceIn(0L, dur),
            durationMs = dur,
            isPlaying = pState.isPlaying,
            syncLabel = syncLabel
        )
    }

    /**
     * Strict teardown order: ALWAYS detach Surface from ExoPlayer MediaCodec synchronously FIRST,
     * and ONLY THEN release the Surface/EGL/MediaCodec encoder inside [liveBurnInTranscoder]!
     */
    fun stopLiveBurnInSession(reattachPhoneView: Boolean = true) {
        playerManager.audioPcmTapListener = null
        playerManager.videoFramePtsTapListener = null
        playerManager.videoSizeTapListener = null
        // Step 1: Detach surface from ExoPlayer synchronously BEFORE destroying SurfaceTexture/Surface!
        playerManager.detachTranscodeVideoSurfaceSync(reattachPhoneView = reattachPhoneView)
        // Step 2: Now safe to stop GL/encoder threads and release Surface!
        if (liveBurnInTranscoder.isRunning()) {
            liveBurnInTranscoder.stop()
        }
        if (castState.value.isLiveBurnInActive) {
            castState.value = castState.value.copy(isLiveBurnInActive = false)
        }
    }

    fun saveCurrentWatchProgressNow() {
        val sess = sessionState.value
        val movie = sess.movie ?: return
        val cand = sess.candidate ?: return
        if (preferences.settings.value.isReceiverMode) return

        val cast = castState.value
        val pState = playerManager.playerState.value
        val posMs = if ((cast.activeMode == CastMode.DLNA && !cast.isLiveBurnInActive) || cast.activeMode == CastMode.COMPANION) {
            cast.remotePositionMs
        } else {
            pState.positionMs
        }
        val durMs = pState.durationMs
        // Don't overwrite a saved mid-movie position with 0ms while the torrent is still buffering/starting!
        if (posMs < 3_000L && durMs <= 0L) return

        val entryId = WatchHistoryStore.canonicalKey(movie.imdbId, cand.infoHash, movie.title)
        val existingPos = watchHistory.history.value.firstOrNull { it.id == entryId }?.positionMs ?: 0L
        if (posMs < 5_000L && existingPos >= 15_000L && !pState.isReady) return

        watchHistory.recordProgress(
            WatchHistoryEntry(
                id = entryId,
                title = movie.title,
                year = movie.year,
                imdbId = movie.imdbId,
                posterUrl = movie.posterUrl,
                magnetUri = cand.magnetUri,
                infoHash = cand.infoHash,
                torrentTitle = cand.title,
                quality = cand.quality,
                sizeBytes = cand.sizeBytes,
                positionMs = posMs,
                durationMs = durMs,
                subtitleOffsetMs = pState.subtitleOffsetMs,
                lastWatchedEpochMs = System.currentTimeMillis()
            )
        )
    }

    fun seekPlaybackFromAnywhere(positionMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        val cast = castState.value
        if (cast.activeMode == CastMode.DLNA && !cast.isLiveBurnInActive && cast.connectedDevice != null) {
            streamingScope.launch {
                if (dlnaController.seek(cast.connectedDevice, clamped)) {
                    castState.value = castState.value.copy(remotePositionMs = clamped)
                    saveCurrentWatchProgressNow()
                }
            }
            return
        }
        if (cast.activeMode == CastMode.COMPANION && cast.connectedDevice != null) {
            streamingScope.launch {
                if (companionDiscovery.sendCommand(cast.connectedDevice, CompanionControlCommand(action = "seek", positionMs = clamped))) {
                    castState.value = castState.value.copy(remotePositionMs = clamped)
                    saveCurrentWatchProgressNow()
                }
            }
            return
        }
        torrentStreamEngine.notifyExplicitUserSeek()
        if (cast.isLiveBurnInActive) {
            liveBurnInTranscoder.onSeekOrDiscontinuity(clamped)
            triggerProjectorHud(4_000L)
        }
        playerManager.seekTo(clamped)
        saveCurrentWatchProgressNow()
    }

    fun seekPlaybackByFromAnywhere(deltaMs: Long) {
        val cast = castState.value
        val basePos = if ((cast.activeMode == CastMode.DLNA && !cast.isLiveBurnInActive) || cast.activeMode == CastMode.COMPANION) {
            cast.remotePositionMs
        } else {
            playerManager.playerState.value.positionMs
        }
        seekPlaybackFromAnywhere((basePos + deltaMs).coerceAtLeast(0L))
    }

    fun togglePlayPauseFromAnywhere() {
        val cast = castState.value
        if (cast.activeMode == CastMode.DLNA && !cast.isLiveBurnInActive && cast.connectedDevice != null) {
            val playing = cast.remoteIsPlaying
            streamingScope.launch {
                val ok = if (playing) dlnaController.pause(cast.connectedDevice) else dlnaController.play(cast.connectedDevice)
                if (ok) castState.value = castState.value.copy(remoteIsPlaying = !playing)
            }
            return
        }
        if (cast.activeMode == CastMode.COMPANION && cast.connectedDevice != null) {
            val next = if (cast.remoteIsPlaying) "pause" else "play"
            streamingScope.launch {
                if (companionDiscovery.sendCommand(cast.connectedDevice, CompanionControlCommand(action = next))) {
                    castState.value = castState.value.copy(remoteIsPlaying = next == "play")
                }
            }
            return
        }
        if (cast.isLiveBurnInActive) {
            triggerProjectorHud(3_800L)
        }
        playerManager.togglePlayPause()
    }

    /**
     * Explicit full shutdown: saves exact watch position to History, stops burn-in/DLNA/player/server/torrent,
     * and optionally purges all cached torrent video files so the phone frees 100% of disk space immediately!
     */
    fun stopAllBackgroundStreaming(purgeTorrentCache: Boolean = false) {
        saveCurrentWatchProgressNow()
        playJob?.cancel()
        subtitleJob?.cancel()
        audioSyncJob?.cancel()
        swarmWatchdogJob?.cancel()
        delayedPrefixScanJob?.cancel()
        publishSubsJob?.cancel()
        companionPollJob?.cancel()

        val prevCast = castState.value
        stopLiveBurnInSession(reattachPhoneView = false)
        if (prevCast.activeMode == CastMode.DLNA && prevCast.connectedDevice != null) {
            appScope.launch { runCatching { dlnaController.stop(prevCast.connectedDevice) } }
        }
        if (prevCast.activeMode == CastMode.HDMI_PRESENTATION) {
            hdmiPresentationHelper.stopPresentation()
        }
        playerManager.stopAndClearError()
        // Keep LocalMediaServer bound on :8765 (0% CPU when idle) to avoid TIME_WAIT / BindException when restarting cast!
        localMediaServer.updateSubtitles("", "", "")
        // Keep libtorrent DHT warm while cleanly dropping the active torrent and immediately freeing all disk cache!
        if (purgeTorrentCache) {
            torrentStreamEngine.purgeAllCache()
        } else {
            torrentStreamEngine.stopActiveTorrentOnly()
        }

        castState.value = castState.value.copy(
            activeMode = CastMode.PHONE_LOCAL,
            isLiveBurnInActive = false,
            connectedDevice = null,
            remoteIsPlaying = false,
            castStatusMessage = null
        )
        sessionState.value = ActiveSessionState()
    }

    override fun onTerminate() {
        runCatching {
            val cm = getSystemService(ConnectivityManager::class.java)
            networkCallback?.let { cm?.unregisterNetworkCallback(it) }
        }
        stopLiveBurnInSession()
        hdmiPresentationHelper.release()
        playerManager.release()
        localMediaServer.stop()
        torrentStreamEngine.stopSession()
        super.onTerminate()
    }
}
