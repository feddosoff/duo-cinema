package com.duocinema.ui

import android.app.Application
import android.util.LruCache
import androidx.activity.ComponentActivity
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.duocinema.CinemaApp
import com.duocinema.cast.CompanionControlCommand
import com.duocinema.cast.ExternalDisplayInfo
import com.duocinema.cast.LiveBurnInTranscoder
import com.duocinema.cast.NetworkUtils
import com.duocinema.cast.ProjectorTimelineHudState
import com.duocinema.catalog.PublicDomainCatalog
import com.duocinema.catalog.StremioAddonClient
import com.duocinema.data.AppSettings
import com.duocinema.data.AudioPriority
import com.duocinema.data.WatchHistoryEntry
import com.duocinema.data.WatchHistoryStore
import com.duocinema.domain.model.CastMode
import com.duocinema.domain.model.MovieItem
import com.duocinema.domain.model.ProjectorDevice
import com.duocinema.domain.model.SubtitleCue
import com.duocinema.domain.model.SubtitleSource
import com.duocinema.domain.model.SubtitleTrack
import com.duocinema.domain.model.SupportedLanguages
import com.duocinema.domain.model.TorrentCandidate
import com.duocinema.player.AudioTrackCandidate
import com.duocinema.player.AudioTrackSelector
import com.duocinema.player.CinemaPlayerState
import com.duocinema.service.CinemaStreamingService
import com.duocinema.subtitles.AudioVadSyncEngine
import com.duocinema.subtitles.BilingualCueSplitter
import com.duocinema.subtitles.ContainerSubtitleExtractor
import com.duocinema.subtitles.DualSubtitleMerger
import com.duocinema.subtitles.ExactTextAnchorSync
import com.duocinema.subtitles.MovieHashCalculator
import com.duocinema.subtitles.SemanticFansubAligner
import com.duocinema.subtitles.SubtitleConsensusPicker
import com.duocinema.subtitles.SubtitleParser
import com.duocinema.subtitles.SubtitleSearchEngine
import com.duocinema.subtitles.SubtitleSyncEngine
import com.duocinema.subtitles.SubtitleTimingStabilizer
import com.duocinema.subtitles.TextAnchorMatch
import com.duocinema.torrent.CompanionStatePayload
import com.duocinema.torrent.LocalMediaServer
import com.duocinema.torrent.TorrentScorer
import com.duocinema.torrent.TorrentStreamState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import kotlin.math.abs

enum class SubtitleSyncStatus(
    val labelEn: String,
    val labelRu: String,
    val labelZh: String
) {
    IDLE("Idle", "Ожидание", "等待中"),
    SEARCHING("Searching subs…", "Поиск субтитров…", "正在搜索字幕…"),
    EMBEDDED("Embedded (0 ms)", "Встроенные (0 мс)", "内封同步 (0 ms)"),
    HASH_MATCHED("Hash matched", "По хэшу (точно)", "哈希精确匹配"),
    BILINGUAL_MATCHED("Bilingual (0 ms)", "Двуязычные (0 мс)", "原生双语 (0 ms)"),
    AUDIO_SYNCED("Audio synced", "По звуку фильма", "音轨对齐"),
    AUTO_SYNCED("Auto-synced", "Автосинхронизация", "自动对齐"),
    TRANSLATED("Synced translation", "Синхронный перевод", "同步翻译"),
    MANUAL("Manual", "Выбрано вручную", "手动选择"),
    NOT_FOUND("No subtitles found", "Сабы не найдены", "未找到字幕");

    fun labelFor(langCode: String): String = when (langCode) {
        "ru" -> labelRu
        "zh" -> labelZh
        else -> labelEn
    }
}

data class SearchUiState(
    val query: String = "",
    val isSearching: Boolean = false,
    val movies: List<MovieItem> = emptyList(),
    val error: String? = null,
    val hasSearched: Boolean = false
)

data class ActiveSessionState(
    val movie: MovieItem? = null,
    val candidate: TorrentCandidate? = null,
    val streamUrl: String? = null,
    val directRemoteUrl: String? = null,
    val streamTransportLabel: String = "P2P",
    val isBufferingStream: Boolean = false,
    val streamError: String? = null,
    val enTracks: List<SubtitleTrack> = emptyList(),
    val zhTracks: List<SubtitleTrack> = emptyList(),
    val selectedEnTrackId: String? = null,
    val selectedZhTrackId: String? = null,
    val enCues: List<SubtitleCue> = emptyList(),
    val zhCues: List<SubtitleCue> = emptyList(),
    val syncStatus: SubtitleSyncStatus = SubtitleSyncStatus.IDLE,
    val syncConfidence: Double? = null,
    val syncDetail: String = "",
    val isTranslating: Boolean = false,
    val movieHash: String? = null,
    val appliedFpsRate: Double = 1.0,
    val detectedSubFps: Double? = null,
    val audioSyncLiveNote: String = ""
)

data class ProjectorCastUiState(
    val activeMode: CastMode = CastMode.PHONE_LOCAL,
    val dlnaDevices: List<ProjectorDevice> = emptyList(),
    val companionDevices: List<ProjectorDevice> = emptyList(),
    val isScanningDlna: Boolean = false,
    val isScanningCompanion: Boolean = false,
    val connectedDevice: ProjectorDevice? = null,
    val castStatusMessage: String? = null,
    val webTvUrl: String = "http://127.0.0.1:8765/tv",
    val remotePositionMs: Long = 0L,
    val remoteIsPlaying: Boolean = false,
    val remoteSubtitleOffsetMs: Long = 0L,
    val dlnaBurnInSubtitles: Boolean = true,
    val dlnaPrefer1080p: Boolean = true,
    val isLiveBurnInActive: Boolean = false
)

data class ReceiverUiState(
    val isActive: Boolean = false,
    val localIp: String = "127.0.0.1",
    val port: Int = LocalMediaServer.DEFAULT_PORT,
    val currentTitle: String = "",
    val streamUrl: String? = null,
    val enCues: List<SubtitleCue> = emptyList(),
    val zhCues: List<SubtitleCue> = emptyList(),
    val lastCommandSummary: String? = null,
    val isLoadingSubs: Boolean = false
)

data class ActiveCueDisplay(
    val enText: String? = null,
    val zhText: String? = null
)

class CinemaViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as CinemaApp
    private val preferences = app.preferences
    private val watchHistoryRepo = app.watchHistory
    private val httpClient: OkHttpClient = app.sharedHttpClient
    private val stremioAddonClient = app.stremioAddonClient
    private val torrentStreamEngine = app.torrentStreamEngine
    private val debridResolver = app.debridResolver
    private val localMediaServer = app.localMediaServer
    private val subtitleSearchEngine = app.subtitleSearchEngine
    private val subtitleTranslator = app.subtitleTranslator
    private val dlnaController = app.dlnaController
    private val companionDiscovery = app.companionDiscovery
    val playerManager = app.playerManager
    val hdmiPresentationHelper = app.hdmiPresentationHelper
    private val liveTsStreamHub = app.liveTsStreamHub
    private val liveBurnInTranscoder = app.liveBurnInTranscoder
    private val streamingScope = app.streamingScope

    val settings: StateFlow<AppSettings> = preferences.settings
    val watchHistory: StateFlow<List<WatchHistoryEntry>> = watchHistoryRepo.history
    val playerState: StateFlow<CinemaPlayerState> = playerManager.playerState
    val torrentState: StateFlow<TorrentStreamState> = torrentStreamEngine.state
    val audioTracks: StateFlow<List<AudioTrackCandidate>> = playerManager.audioTracks
    val externalDisplays: StateFlow<List<ExternalDisplayInfo>> = hdmiPresentationHelper.externalDisplays
    val activeHdmiDisplay: StateFlow<ExternalDisplayInfo?> = hdmiPresentationHelper.activeDisplay

    private val _searchState = MutableStateFlow(SearchUiState())
    val searchState: StateFlow<SearchUiState> = _searchState.asStateFlow()

    // Backed by process-lived CinemaApp StateFlows so swiping MainActivity away from Recents keeps streaming alive
    // and reopening from the notification restores the exact active movie & projector remote!
    private val _session = app.sessionState
    val session: StateFlow<ActiveSessionState> = _session.asStateFlow()

    private val _castState = app.castState
    val castState: StateFlow<ProjectorCastUiState> = _castState.asStateFlow()

    private val _receiverState = app.receiverState
    val receiverState: StateFlow<ReceiverUiState> = _receiverState.asStateFlow()

    private val _cacheSizeBytes = MutableStateFlow(torrentStreamEngine.getCacheSizeBytes())
    val cacheSizeBytes: StateFlow<Long> = _cacheSizeBytes.asStateFlow()

    private val _liveEmbeddedZhTranslation = app.liveEmbeddedZhTranslation
    private val embeddedZhTranslationCache = LruCache<String, String>(120)

    val activePhoneCues: StateFlow<ActiveCueDisplay> = combine(
        playerManager.playerState,
        _session,
        playerManager.liveEmbeddedCueText,
        playerManager.liveEmbeddedLanguage,
        _liveEmbeddedZhTranslation
    ) { pState, sess, liveEmbText, liveEmbLang, liveZhPair ->
        val externalEn = AudioTrackSelector.findActiveCueText(
            sess.enCues,
            pState.positionMs,
            pState.subtitleOffsetMs
        )
        val externalZh = AudioTrackSelector.findActiveCueText(
            sess.zhCues,
            pState.positionMs,
            pState.subtitleOffsetMs + pState.zhExtraOffsetMs
        )
        val curSettings = settings.value
        val primaryLang = curSettings.primarySubtitleLang
        val secondaryLang = curSettings.secondarySubtitleLang
        val embEn = if (liveEmbLang == primaryLang) liveEmbText else null
        val embZh = if (liveEmbLang == secondaryLang) liveEmbText else null

        // Once a full (non-forced) embedded primary track has emitted cues AND our session has NOT locked/grafted
        // a unified dual timeline onto the container, prefer live embedded primary over an unaligned external track.
        val hasVerifiedEmbeddedEnStream = liveEmbLang == primaryLang &&
            (embEn != null || playerManager.observedEmbeddedCues.value[primaryLang]?.isNotEmpty() == true)
        val unifiedContainerAligned = exactEmbeddedLocked ||
            sess.syncStatus == SubtitleSyncStatus.HASH_MATCHED ||
            (sess.syncStatus == SubtitleSyncStatus.EMBEDDED && sess.enCues.isNotEmpty())
        val preferLiveEmbEn = hasVerifiedEmbeddedEnStream && !unifiedContainerAligned
        val finalEn = if (preferLiveEmbEn) embEn else (externalEn ?: embEn)
        val fallbackLiveZh = if (externalZh == null && embZh == null && finalEn != null && liveZhPair?.first == finalEn) {
            liveZhPair.second
        } else {
            null
        }
        val finalZh = externalZh ?: embZh ?: fallbackLiveZh

        hdmiPresentationHelper.updateSubtitles(
            enText = finalEn,
            zhText = finalZh,
            fontSizeSp = settings.value.subtitleFontSizeSp,
            offsetMs = pState.subtitleOffsetMs
        )
        ActiveCueDisplay(enText = finalEn, zhText = finalZh)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ActiveCueDisplay())

    val activeReceiverCues: StateFlow<ActiveCueDisplay> = combine(
        playerManager.playerState,
        _receiverState,
        playerManager.liveEmbeddedCueText,
        playerManager.liveEmbeddedLanguage
    ) { pState, recv, liveEmbText, liveEmbLang ->
        val curSettings = settings.value
        val en = AudioTrackSelector.findActiveCueText(recv.enCues, pState.positionMs, pState.subtitleOffsetMs)
            ?: if (liveEmbLang == curSettings.primarySubtitleLang) liveEmbText else null
        val zh = AudioTrackSelector.findActiveCueText(recv.zhCues, pState.positionMs, pState.subtitleOffsetMs)
            ?: if (liveEmbLang == curSettings.secondarySubtitleLang) liveEmbText else null
        ActiveCueDisplay(enText = en, zhText = zh)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ActiveCueDisplay())

    private var searchJob: Job? = null
    private var receiverLoopsJob: Job? = null
    private var liveEmbeddedTranslateJob: Job? = null
    private var streamSessionCounter: Long = 0L
    private var liveCastSessionCounter: Long = 0L

    private var playJob: Job?
        get() = app.playJob
        set(value) { app.playJob = value }
    private var subtitleJob: Job?
        get() = app.subtitleJob
        set(value) { app.subtitleJob = value }
    private var audioSyncJob: Job?
        get() = app.audioSyncJob
        set(value) { app.audioSyncJob = value }
    private var swarmWatchdogJob: Job?
        get() = app.swarmWatchdogJob
        set(value) { app.swarmWatchdogJob = value }
    private var companionPollJob: Job?
        get() = app.companionPollJob
        set(value) { app.companionPollJob = value }
    private var publishSubsJob: Job?
        get() = app.publishSubsJob
        set(value) { app.publishSubsJob = value }
    private var delayedPrefixScanJob: Job?
        get() = app.delayedPrefixScanJob
        set(value) { app.delayedPrefixScanJob = value }

    private var exactEmbeddedLocked: Boolean
        get() = app.exactEmbeddedLocked
        set(value) { app.exactEmbeddedLocked = value }
    private var firstEmbeddedAnchor: TextAnchorMatch?
        get() = app.firstEmbeddedAnchor
        set(value) { app.firstEmbeddedAnchor = value }
    private var twoPointDriftSolved: Boolean
        get() = app.twoPointDriftSolved
        set(value) { app.twoPointDriftSolved = value }
    private var userManuallyAdjustedSubOffset: Boolean
        get() = app.userManuallyAdjustedSubOffset
        set(value) { app.userManuallyAdjustedSubOffset = value }
    private var rawUnwarpedEnCues: List<SubtitleCue>
        get() = app.rawUnwarpedEnCues
        set(value) { app.rawUnwarpedEnCues = value }
    private var rawUnwarpedZhCues: List<SubtitleCue>
        get() = app.rawUnwarpedZhCues
        set(value) { app.rawUnwarpedZhCues = value }
    private val liveEmbeddedAnchorBuffer: ArrayList<SubtitleCue>
        get() = app.liveEmbeddedAnchorBuffer
    private val enrichedMovieIds = mutableSetOf<String>()

    init {
        observeReceiverMode()
        observeCompanionCommands()
        observeLiveEmbeddedFallbackTranslation()
        observeLiveEmbeddedExactSync()
        observeLateVideoFpsCalibration()
    }

    fun getSharedHttpClient(): OkHttpClient = httpClient

    private fun triggerProjectorHud(durationMs: Long = 3_800L) = app.triggerProjectorHud(durationMs)

    fun onPlayerSeekTo(positionMs: Long) = app.seekPlaybackFromAnywhere(positionMs)

    fun onPlayerSeekBy(deltaMs: Long) = app.seekPlaybackByFromAnywhere(deltaMs)

    fun onPlayerTogglePlayPause() = app.togglePlayPauseFromAnywhere()

    private fun observeReceiverMode() {
        viewModelScope.launch {
            settings.collect { appSettings ->
                playerManager.setPreferredAudioLang(appSettings.preferredAudioLang)
                playerManager.setPreferredSubtitleLanguages(
                    appSettings.primarySubtitleLang,
                    appSettings.secondarySubtitleLang
                )
                if (appSettings.isReceiverMode) {
                    startReceiverModeLoops()
                } else {
                    stopReceiverModeLoops()
                }
            }
        }
    }

    /**
     * Locks external subtitle timing to the exact millisecond of the MKV's embedded subtitle stream:
     * - Anchor #1 (first spoken sentence): snaps exact millisecond `offsetMs` immediately.
     * - Anchor #2 (>= 3 minutes later): detects any linear FPS drift (e.g. 25fps PAL vs 23.976fps) and solves `(rate, offset)`!
     */
    private fun observeLiveEmbeddedExactSync() {
        viewModelScope.launch {
            playerManager.liveEmbeddedCueText.collect { liveText ->
                try {
                    if (twoPointDriftSolved || liveText.isNullOrBlank() || settings.value.isReceiverMode) return@collect
                    if (userManuallyAdjustedSubOffset) return@collect
                    if (!playerManager.liveEmbeddedIsFreshTransition.value) return@collect

                    val sess = _session.value
                    if (sess.syncStatus == SubtitleSyncStatus.HASH_MATCHED) return@collect

                    val lang = playerManager.liveEmbeddedLanguage.value
                    val secLang = settings.value.secondarySubtitleLang
                    val currentRef = when (lang) {
                        secLang -> sess.zhCues
                        else -> sess.enCues
                    }
                    val unwarpedRef = when (lang) {
                        secLang -> rawUnwarpedZhCues.ifEmpty { sess.zhCues }
                        else -> rawUnwarpedEnCues.ifEmpty { sess.enCues }
                    }
                    if (unwarpedRef.isEmpty()) return@collect

                    val livePosMs = playerManager.liveEmbeddedCueStartMs.value
                    synchronized(liveEmbeddedAnchorBuffer) {
                        if (liveEmbeddedAnchorBuffer.lastOrNull()?.let { it.startMs == livePosMs && it.text == liveText } != true) {
                            if (liveEmbeddedAnchorBuffer.size >= 64) {
                                liveEmbeddedAnchorBuffer.removeAt(0)
                            }
                            liveEmbeddedAnchorBuffer.add(
                                SubtitleCue(
                                    index = liveEmbeddedAnchorBuffer.size + 1,
                                    startMs = livePosMs,
                                    endMs = livePosMs + 2_000L,
                                    text = liveText
                                )
                            )
                        }
                    }

                    // Tier 1: Multi-cue RANSAC semantic lock (immune to generic 3-word phrase false positives!)
                    val bufferedAnchors = synchronized(liveEmbeddedAnchorBuffer) { liveEmbeddedAnchorBuffer.toList() }
                    if (bufferedAnchors.size >= 2) {
                        val multiSol = withContext(Dispatchers.Default) {
                            SemanticFansubAligner.solveSemanticTransform(bufferedAnchors, unwarpedRef)
                        }
                        if (multiSol != null && (multiSol.inlierCount >= 3 || !exactEmbeddedLocked)) {
                            exactEmbeddedLocked = true
                            audioSyncJob?.cancel()
                            if (multiSol.inlierCount >= 3 &&
                                (bufferedAnchors.last().startMs - bufferedAnchors.first().startMs) >= 180_000L
                            ) {
                                twoPointDriftSolved = true
                            }
                            // Always rebuild directly from `rawUnwarped*` and reset live offset to 0ms so we NEVER double-shift!
                            if (rawUnwarpedEnCues.isNotEmpty() || rawUnwarpedZhCues.isNotEmpty()) {
                                val calibratedEn = if (rawUnwarpedEnCues.isNotEmpty()) {
                                    SubtitleTimingStabilizer.stabilizeReadability(
                                        SubtitleSyncEngine.applySync(rawUnwarpedEnCues, multiSol.baseOffsetMs, multiSol.rate),
                                        minDisplayMs = 900L
                                    )
                                } else sess.enCues
                                val rawCalibratedZh = if (rawUnwarpedZhCues.isNotEmpty()) {
                                    SubtitleSyncEngine.applySync(rawUnwarpedZhCues, multiSol.baseOffsetMs, multiSol.rate)
                                } else sess.zhCues
                                val calibratedZh = if (calibratedEn.isNotEmpty() && rawCalibratedZh.isNotEmpty()) {
                                    SubtitleTimingStabilizer.alignPiecewiseAndSnapSecondaryToAnchor(
                                        calibratedEn,
                                        rawCalibratedZh,
                                        minDisplayMs = 1_150L
                                    )
                                } else {
                                    SubtitleTimingStabilizer.stabilizeReadability(rawCalibratedZh, minDisplayMs = 1_150L)
                                }
                                playerManager.setSubtitleOffset(0L)
                                applySubtitlesToSessionAndServer(
                                    selectedEnId = sess.selectedEnTrackId,
                                    selectedZhId = sess.selectedZhTrackId,
                                    enCues = calibratedEn,
                                    zhCues = calibratedZh,
                                    status = SubtitleSyncStatus.EMBEDDED,
                                    confidence = multiSol.confidence,
                                    detail = String.format(
                                        Locale.US,
                                        "Сцепка фансаба с контейнером (%d реплик, FPS×%.4f, %+d мс)",
                                        multiSol.inlierCount,
                                        multiSol.rate,
                                        multiSol.baseOffsetMs
                                    ),
                                    appliedFpsRate = multiSol.rate
                                )
                            } else {
                                playerManager.setSubtitleOffset(multiSol.baseOffsetMs)
                                publishMergedSubtitlesToServer()
                                _session.value = _session.value.copy(
                                    syncStatus = SubtitleSyncStatus.EMBEDDED,
                                    syncConfidence = multiSol.confidence,
                                    syncDetail = String.format(
                                        Locale.US,
                                        "Сцепка фансаба с контейнером: %+d мс (%d реплик)",
                                        multiSol.baseOffsetMs,
                                        multiSol.inlierCount
                                    )
                                )
                            }
                            return@collect
                        }
                    }

                    // Tier 2: Hardened single long distinctive sentence fallback (>= 5 words, high specificity)
                    val prevAnchor = firstEmbeddedAnchor
                    if (prevAnchor != null && abs(livePosMs - prevAnchor.livePosMs) < 180_000L) {
                        return@collect
                    }

                    // Match against CURRENT session cues on Tier 2 so `match.offsetMs` is strictly residual (never double-shifts!)
                    val tier2Ref = currentRef.ifEmpty { unwarpedRef }
                    val match = withContext(Dispatchers.Default) {
                        ExactTextAnchorSync.findExactOffsetFromLiveCue(liveText, livePosMs, tier2Ref)
                    } ?: return@collect

                    if (prevAnchor == null) {
                        firstEmbeddedAnchor = match
                        exactEmbeddedLocked = true
                        audioSyncJob?.cancel()
                        playerManager.setSubtitleOffset(match.offsetMs)
                        publishMergedSubtitlesToServer()
                        _session.value = _session.value.copy(
                            syncStatus = SubtitleSyncStatus.EMBEDDED,
                            syncConfidence = match.similarity,
                            syncDetail = String.format(
                                Locale.US,
                                "Точная сцепка с контейнером: %+d мс (совпадение %d%%)",
                                match.offsetMs,
                                (match.similarity * 100).toInt()
                            )
                        )
                    } else if (match.similarity >= 0.72 && prevAnchor.similarity >= 0.72) {
                        val solution = ExactTextAnchorSync.solveTwoPointLinearDrift(prevAnchor, match)
                        if (solution != null) {
                            twoPointDriftSolved = true
                            if (solution.rate != 1.0 && (rawUnwarpedEnCues.isNotEmpty() || rawUnwarpedZhCues.isNotEmpty())) {
                                val calibratedEn = if (rawUnwarpedEnCues.isNotEmpty()) {
                                    SubtitleSyncEngine.applySync(rawUnwarpedEnCues, solution.baseOffsetMs, solution.rate)
                                } else sess.enCues
                                val calibratedZh = if (rawUnwarpedZhCues.isNotEmpty()) {
                                    SubtitleSyncEngine.applySync(rawUnwarpedZhCues, solution.baseOffsetMs, solution.rate)
                                } else sess.zhCues
                                playerManager.setSubtitleOffset(0L)
                                applySubtitlesToSessionAndServer(
                                    selectedEnId = sess.selectedEnTrackId,
                                    selectedZhId = sess.selectedZhTrackId,
                                    enCues = calibratedEn,
                                    zhCues = calibratedZh,
                                    status = SubtitleSyncStatus.EMBEDDED,
                                    confidence = match.similarity,
                                    detail = String.format(
                                        Locale.US,
                                        "2-точечная калибровка FPS×%.4f, сдвиг %+d мс",
                                        solution.rate,
                                        solution.baseOffsetMs
                                    ),
                                    appliedFpsRate = solution.rate
                                )
                            } else {
                                playerManager.setSubtitleOffset(solution.baseOffsetMs)
                                publishMergedSubtitlesToServer()
                                _session.value = _session.value.copy(
                                    syncStatus = SubtitleSyncStatus.EMBEDDED,
                                    syncConfidence = match.similarity,
                                    syncDetail = String.format(
                                        Locale.US,
                                        "2-точечная сцепка с контейнером: %+d мс",
                                        solution.baseOffsetMs
                                    )
                                )
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Never allow subtitle anchor inspection to interrupt playback
                }
            }
        }
    }

    /**
     * Safety net when a heavy 4K/HDR stream finishes decoding its first 14 video frames AFTER initial subtitle
     * resolution: if the newly measured hardware video FPS reveals an explicit PAL 25 <-> Cinema 23.976 mismatch
     * with the loaded subtitle's declared FPS, automatically apply the exact analytical framerate stretch!
     */
    private fun observeLateVideoFpsCalibration() {
        viewModelScope.launch {
            playerManager.playerState
                .map { it.videoFrameRate }
                .distinctUntilChanged { a, b -> abs(a - b) < 0.005f }
                .collect { vFps ->
                    try {
                        if (vFps <= 10f || settings.value.isReceiverMode) return@collect
                        if (userManuallyAdjustedSubOffset || exactEmbeddedLocked || twoPointDriftSolved) return@collect

                        val sess = _session.value
                        if (sess.syncStatus == SubtitleSyncStatus.HASH_MATCHED ||
                            sess.syncStatus == SubtitleSyncStatus.EMBEDDED ||
                            abs(sess.appliedFpsRate - 1.0) > 0.002
                        ) {
                            return@collect
                        }
                        val subFps = sess.detectedSubFps ?: return@collect
                        val analyticalRate = SubtitleSyncEngine.computeAnalyticalFpsRate(subFps, vFps) ?: return@collect
                        if (rawUnwarpedEnCues.isEmpty() && rawUnwarpedZhCues.isEmpty()) return@collect

                        val stretchedEn = withContext(Dispatchers.Default) {
                            if (rawUnwarpedEnCues.isNotEmpty()) {
                                SubtitleSyncEngine.applySync(rawUnwarpedEnCues, 0L, analyticalRate)
                            } else sess.enCues
                        }
                        val stretchedZh = withContext(Dispatchers.Default) {
                            if (rawUnwarpedZhCues.isNotEmpty()) {
                                SubtitleSyncEngine.applySync(rawUnwarpedZhCues, 0L, analyticalRate)
                            } else sess.zhCues
                        }

                        applySubtitlesToSessionAndServer(
                            selectedEnId = sess.selectedEnTrackId,
                            selectedZhId = sess.selectedZhTrackId,
                            enCues = stretchedEn,
                            zhCues = stretchedZh,
                            status = sess.syncStatus,
                            confidence = sess.syncConfidence,
                            detail = formatAutoFpsCalibrationDetail(sess.syncDetail, subFps, vFps, analyticalRate),
                            appliedFpsRate = analyticalRate,
                            detectedSubFps = subFps
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        // Never allow background FPS calibration to crash playback
                    }
                }
        }
    }

    private fun observeLiveEmbeddedFallbackTranslation() {
        viewModelScope.launch {
            combine(
                playerManager.liveEmbeddedCueText,
                playerManager.liveEmbeddedLanguage,
                _session
            ) { text, lang, sess -> Triple(text, lang, sess) }
                .collect { (text, lang, sess) ->
                    val curSettings = settings.value
                    val primaryLang = curSettings.primarySubtitleLang
                    val secondaryLang = curSettings.secondarySubtitleLang
                    if (lang == primaryLang && !text.isNullOrBlank() && sess.zhCues.isEmpty() && !curSettings.isReceiverMode) {
                        val cached = embeddedZhTranslationCache.get(text)
                        if (cached != null) {
                            _liveEmbeddedZhTranslation.value = text to cached
                        } else {
                            liveEmbeddedTranslateJob?.cancel()
                            liveEmbeddedTranslateJob = viewModelScope.launch(Dispatchers.IO) {
                                val key = "${sess.movie?.id ?: "emb"}_${primaryLang}_${secondaryLang}_${text.hashCode()}"
                                val translated = subtitleTranslator.translateCues(
                                    cues = listOf(SubtitleCue(1, 0L, 1000L, text)),
                                    sourceLang = primaryLang,
                                    targetLang = secondaryLang,
                                    cacheKey = key
                                ).firstOrNull()?.text
                                if (!translated.isNullOrBlank() && translated != text) {
                                    embeddedZhTranslationCache.put(text, translated)
                                    _liveEmbeddedZhTranslation.value = text to translated
                                }
                            }
                        }
                    }
                }
        }
    }

    // region Search, Stremio Add-ons & Local Media

    val demoCatalogMovies: List<MovieItem> = PublicDomainCatalog.DEMO_MOVIES

    private val _addonStatusMessage = MutableStateFlow<String?>(null)
    val addonStatusMessage: StateFlow<String?> = _addonStatusMessage.asStateFlow()

    fun addStremioAddon(rawUrl: String) {
        val normalized = StremioAddonClient.normalizeManifestUrl(rawUrl)
        if (normalized == null) {
            _addonStatusMessage.value = "Invalid manifest URL (expected https://.../manifest.json)"
            return
        }
        viewModelScope.launch {
            _addonStatusMessage.value = "Validating add-on manifest…"
            val manifest = stremioAddonClient.fetchManifest(normalized)
            if (manifest == null) {
                _addonStatusMessage.value = "Could not load Stremio manifest from $normalized"
            } else {
                preferences.addInstalledAddonUrl(manifest.manifestUrl)
                _addonStatusMessage.value = "Added: ${manifest.name} (v${manifest.version})"
            }
        }
    }

    fun removeStremioAddon(manifestUrl: String) {
        preferences.removeInstalledAddonUrl(manifestUrl)
        _addonStatusMessage.value = null
    }

    fun playLocalVideoUri(uri: android.net.Uri, displayName: String) {
        val cleanName = displayName.substringBeforeLast('.').ifBlank { "Local Video" }
        val (title, year) = StremioAddonClient.extractCleanMovieTitleAndYear(cleanName)
        val uriStr = uri.toString()
        val candidate = TorrentCandidate(
            id = "local_uri_${abs(uriStr.hashCode())}",
            title = displayName,
            magnetUri = uriStr,
            infoHash = "local_${abs(uriStr.hashCode())}",
            source = "Local File",
            seeders = 999,
            leechers = 0,
            sizeBytes = 0L,
            quality = StremioAddonClient.extractQuality(displayName)
        )
        val movie = MovieItem(
            id = candidate.id,
            title = title.ifBlank { cleanName },
            year = year,
            candidates = listOf(candidate),
            bestCandidate = candidate
        )
        playCandidate(movie, candidate)
    }

    fun importLocalSubtitleBytes(slot: String, bytes: ByteArray, fileName: String) {
        viewModelScope.launch {
            val formatHint = fileName.substringAfterLast('.', "srt").lowercase(Locale.ROOT)
            val cues = withContext(Dispatchers.Default) {
                SubtitleParser.parse(bytes, formatHint)
            }
            if (cues.isEmpty()) return@launch
            val cur = _session.value
            val nextEn = if (slot == "primary") SubtitleTimingStabilizer.stabilizeReadability(cues, 900L) else cur.enCues
            val nextZh = if (slot == "secondary") {
                if (nextEn.isNotEmpty()) {
                    SubtitleTimingStabilizer.alignPiecewiseAndSnapSecondaryToAnchor(nextEn, cues, 1_150L)
                } else {
                    SubtitleTimingStabilizer.stabilizeReadability(cues, 1_150L)
                }
            } else cur.zhCues
            applySubtitlesToSessionAndServer(
                selectedEnId = if (slot == "primary") "local_sub_a" else cur.selectedEnTrackId,
                selectedZhId = if (slot == "secondary") "local_sub_b" else cur.selectedZhTrackId,
                enCues = nextEn,
                zhCues = nextZh,
                status = SubtitleSyncStatus.MANUAL,
                confidence = 1.0,
                detail = "Local subtitle loaded: $fileName"
            )
        }
    }

    fun onQueryChanged(query: String) {
        _searchState.value = _searchState.value.copy(query = query, error = null)
    }

    fun searchMovies(customQuery: String? = null) {
        val raw = (customQuery ?: _searchState.value.query).trim()
        if (raw.isEmpty()) {
            _searchState.value = _searchState.value.copy(error = "Enter a title, video URL, or magnet link")
            return
        }
        _searchState.value = _searchState.value.copy(query = raw, isSearching = true, error = null)
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            val result = runCatching {
                if (isDirectTorrentUrl(raw)) {
                    val bytes = downloadBytes(raw) ?: error("Failed to download .torrent file")
                    playTorrentBytes(bytes, raw.substringAfterLast('/').substringBefore('?').ifBlank { "Torrent" })
                    return@runCatching emptyList<MovieItem>()
                }
                stremioAddonClient.searchAcrossAddons(raw, settings.value.installedAddonUrls)
            }
            result.onSuccess { movies ->
                if (!isDirectTorrentUrl(raw)) {
                    _searchState.value = _searchState.value.copy(
                        isSearching = false,
                        movies = movies,
                        hasSearched = true,
                        error = if (movies.isEmpty()) {
                            if (settings.value.installedAddonUrls.isEmpty()) {
                                "No matches in built-in demo catalog. Add a Stremio Add-on in Settings or open a local video / direct URL."
                            } else {
                                "No results for \"$raw\""
                            }
                        } else null
                    )
                } else {
                    _searchState.value = _searchState.value.copy(isSearching = false)
                }
            }.onFailure { err ->
                _searchState.value = _searchState.value.copy(
                    isSearching = false,
                    hasSearched = true,
                    error = err.localizedMessage ?: "Search failed"
                )
            }
        }
    }

    fun launchDirectInput(rawInput: String, onNavigateToPlayer: () -> Unit) {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return
        when {
            trimmed.startsWith("magnet:?", ignoreCase = true) -> {
                val candidate = StremioAddonClient.parseMagnetUri(trimmed)
                if (candidate == null) {
                    _searchState.value = _searchState.value.copy(error = "Invalid magnet link")
                    return
                }
                val movie = MovieItem(
                    id = candidate.infoHash,
                    title = candidate.title,
                    candidates = listOf(candidate),
                    bestCandidate = candidate
                )
                playCandidate(movie, candidate)
                onNavigateToPlayer()
            }
            trimmed.endsWith("/manifest.json", ignoreCase = true) || trimmed.startsWith("stremio://", ignoreCase = true) -> {
                addStremioAddon(trimmed)
            }
            isDirectTorrentUrl(trimmed) -> {
                viewModelScope.launch {
                    _searchState.value = _searchState.value.copy(isSearching = true, error = null)
                    val bytes = downloadBytes(trimmed)
                    _searchState.value = _searchState.value.copy(isSearching = false)
                    if (bytes == null || bytes.isEmpty()) {
                        _searchState.value = _searchState.value.copy(error = "Failed to download .torrent file")
                    } else {
                        playTorrentBytes(bytes, trimmed.substringAfterLast('/').substringBefore('?'))
                        onNavigateToPlayer()
                    }
                }
            }
            trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true) -> {
                val rawName = trimmed.substringAfterLast('/').substringBefore('?').ifBlank { "Network Stream" }
                val (cleanTitle, year) = StremioAddonClient.extractCleanMovieTitleAndYear(rawName)
                val candidate = TorrentCandidate(
                    id = "url_${abs(trimmed.hashCode())}",
                    title = rawName,
                    magnetUri = trimmed,
                    infoHash = "url_${abs(trimmed.hashCode())}",
                    source = "Direct URL",
                    seeders = 999,
                    leechers = 0,
                    sizeBytes = 0L,
                    quality = StremioAddonClient.extractQuality(rawName)
                )
                val movie = MovieItem(
                    id = candidate.id,
                    title = cleanTitle.ifBlank { rawName },
                    year = year,
                    candidates = listOf(candidate),
                    bestCandidate = candidate
                )
                playCandidate(movie, candidate)
                onNavigateToPlayer()
            }
            else -> searchMovies(trimmed)
        }
    }

    fun enrichMovieCandidates(movie: MovieItem) {
        val imdbId = movie.imdbId ?: return
        val addons = settings.value.installedAddonUrls
        if (addons.isEmpty() || !enrichedMovieIds.add(movie.id)) return
        viewModelScope.launch {
            val extra = stremioAddonClient.fetchStreamsForImdb(imdbId, addons)
            if (extra.isEmpty()) return@launch
            val currentList = _searchState.value.movies
            val updatedList = currentList.map { item ->
                if (item.id != movie.id) {
                    item
                } else {
                    val existingHashes = item.candidates.mapTo(HashSet()) { it.infoHash.lowercase() }
                    val merged = TorrentScorer.rank(
                        item.candidates + extra.filter { it.infoHash.lowercase() !in existingHashes }
                    )
                    item.copy(candidates = merged, bestCandidate = merged.firstOrNull())
                }
            }
            _searchState.value = _searchState.value.copy(movies = updatedList)
        }
    }

    // endregion

    // region Playback & Subtitles Pipeline

    fun playBest(movie: MovieItem) {
        val best = movie.bestCandidate ?: TorrentScorer.pickBest(movie.candidates) ?: return
        playCandidate(movie, best)
    }

    fun playCandidate(movie: MovieItem, candidate: TorrentCandidate, explicitResumePositionMs: Long? = null) {
        startPlaybackPipeline(
            movie = movie,
            candidate = candidate,
            torrentBytes = null,
            explicitResumePositionMs = explicitResumePositionMs
        )
    }

    fun resumeFromHistory(entry: WatchHistoryEntry) {
        val magnet = entry.magnetUri.takeIf { it.isNotBlank() }
            ?: entry.infoHash.takeIf { it.length == 40 }?.let { StremioAddonClient.buildMagnetUri(it, entry.torrentTitle.ifBlank { entry.title }) }
            ?: run {
                searchMovies(entry.title)
                return
            }
        val candidate = TorrentCandidate(
            id = "hist_${entry.infoHash.take(12).ifBlank { entry.id }}",
            title = entry.torrentTitle.ifBlank { entry.title },
            magnetUri = magnet,
            infoHash = entry.infoHash,
            source = "История",
            seeders = 25,
            leechers = 0,
            sizeBytes = entry.sizeBytes,
            quality = entry.quality
        )
        val movie = MovieItem(
            id = entry.imdbId ?: entry.id,
            title = entry.title,
            year = entry.year,
            imdbId = entry.imdbId,
            posterUrl = entry.posterUrl,
            candidates = listOf(candidate),
            bestCandidate = candidate
        )
        playCandidate(
            movie = movie,
            candidate = candidate,
            explicitResumePositionMs = if (entry.shouldAutoResume) entry.positionMs else 0L
        )
    }

    fun removeHistoryEntry(entryId: String) = watchHistoryRepo.removeEntry(entryId)

    fun clearWatchHistory() = watchHistoryRepo.clearAll()

    fun nudgeSubtitleFontSize(deltaSp: Float) {
        val next = (settings.value.subtitleFontSizeSp + deltaSp).coerceIn(14f, 36f)
        preferences.setSubtitleFontSizeSp(next)
        if (_castState.value.isLiveBurnInActive) triggerProjectorHud(2_500L)
    }

    fun tryNextCandidate(): Boolean {
        val currentSession = _session.value
        val movie = currentSession.movie ?: return false
        val candidates = movie.candidates
        if (candidates.size <= 1) return false
        val currentIdx = candidates.indexOfFirst { it.id == currentSession.candidate?.id }
        val next = candidates[(currentIdx + 1) % candidates.size]
        playCandidate(movie, next)
        return true
    }

    fun playTorrentBytes(bytes: ByteArray, fileName: String) {
        val parsedTi = runCatching { org.libtorrent4j.TorrentInfo.bdecode(bytes) }.getOrNull()
        val realTorrentName = parsedTi?.let { runCatching { it.name() }.getOrNull() }?.takeIf { it.isNotBlank() }
        val realHash = parsedTi?.let { runCatching { it.infoHash().toHex().lowercase() }.getOrNull() }
            ?.takeIf { it.length == 40 }
        val totalBytes = parsedTi?.let { runCatching { it.totalSize() }.getOrNull() } ?: 0L

        val cleanTitle = realTorrentName
            ?: fileName.removeSuffix(".torrent").ifBlank { "Локальный торрент" }
        val hashId = realHash ?: "local_${abs(fileName.hashCode())}"
        val dummyCandidate = TorrentCandidate(
            id = "local_${hashId.take(12)}",
            title = cleanTitle,
            magnetUri = if (realHash != null) StremioAddonClient.buildMagnetUri(realHash, cleanTitle) else "",
            infoHash = hashId,
            source = ".torrent",
            seeders = 10,
            leechers = 0,
            sizeBytes = totalBytes
        )
        val (displayMovieTitle, parsedYear) = StremioAddonClient.extractCleanMovieTitleAndYear(cleanTitle)
        val movie = MovieItem(
            id = dummyCandidate.id,
            title = displayMovieTitle.ifBlank { cleanTitle },
            year = parsedYear,
            candidates = listOf(dummyCandidate),
            bestCandidate = dummyCandidate
        )
        startPlaybackPipeline(movie = movie, candidate = dummyCandidate, torrentBytes = bytes)
    }

    private fun startPlaybackPipeline(
        movie: MovieItem,
        candidate: TorrentCandidate,
        torrentBytes: ByteArray?,
        explicitResumePositionMs: Long? = null
    ) {
        app.saveCurrentWatchProgressNow()
        val savedResume = watchHistoryRepo.findResumeEntry(movie.imdbId, candidate.infoHash, movie.title)
        val targetResumeMs = explicitResumePositionMs ?: savedResume?.positionMs ?: 0L
        val targetSavedSubOffsetMs = savedResume?.subtitleOffsetMs ?: 0L

        playJob?.cancel()
        subtitleJob?.cancel()
        audioSyncJob?.cancel()
        swarmWatchdogJob?.cancel()
        delayedPrefixScanJob?.cancel()
        stopLiveBurnInSession()
        exactEmbeddedLocked = false
        firstEmbeddedAnchor = null
        twoPointDriftSolved = false
        userManuallyAdjustedSubOffset = false
        rawUnwarpedEnCues = emptyList()
        rawUnwarpedZhCues = emptyList()
        synchronized(liveEmbeddedAnchorBuffer) { liveEmbeddedAnchorBuffer.clear() }
        _liveEmbeddedZhTranslation.value = null
        playerManager.stopAndClearError()

        val lanIp = NetworkUtils.getLocalLanIpAddress()
        _castState.value = _castState.value.copy(
            webTvUrl = "http://$lanIp:${LocalMediaServer.DEFAULT_PORT}${localMediaServer.pathPrefix()}/tv"
        )

        _session.value = ActiveSessionState(
            movie = movie,
            candidate = candidate,
            isBufferingStream = true,
            syncStatus = SubtitleSyncStatus.SEARCHING,
            syncDetail = "Preparing video & dual subtitles…"
        )

        playJob = streamingScope.launch {
            val maxCacheBytes = settings.value.maxCacheGb.toLong() * 1024L * 1024L * 1024L
            withContext(Dispatchers.IO) {
                torrentStreamEngine.cleanupCache(maxCacheBytes)
            }
            refreshCacheSize()

            CinemaStreamingService.start(app, movie.title)
            localMediaServer.start()
            localMediaServer.updateSubtitles("", "", "")

            // Direct HTTP/HTTPS stream (Public Domain demo, Stremio HTTP stream) or Local Device File (`content://` / `file://`)
            val directMediaUri = candidate.magnetUri.trim()
            val isDirectPlayback = torrentBytes == null && (
                directMediaUri.startsWith("http://", ignoreCase = true) ||
                    directMediaUri.startsWith("https://", ignoreCase = true) ||
                    directMediaUri.startsWith("content://", ignoreCase = true) ||
                    directMediaUri.startsWith("file://", ignoreCase = true)
                )
            if (isDirectPlayback) {
                val isRemoteHttp = directMediaUri.startsWith("http://", ignoreCase = true) ||
                    directMediaUri.startsWith("https://", ignoreCase = true)
                _session.value = _session.value.copy(
                    streamUrl = directMediaUri,
                    directRemoteUrl = if (isRemoteHttp) directMediaUri else null,
                    streamTransportLabel = if (isRemoteHttp) candidate.source else "Local",
                    isBufferingStream = false,
                    streamError = null
                )
                playerManager.openMedia(directMediaUri, autoPlay = true, resetTrackSelection = true)
                scheduleAutoResumeIfNeeded(targetResumeMs, targetSavedSubOffsetMs)
                subtitleJob = launch {
                    runSubtitlePipelineSafely(movie, candidate)
                }
                return@launch
            }

            // Fast path: if user configured Real-Debrid or TorBox token, try instant HTTPS CDN stream first
            val curSettings = settings.value
            val hasDebrid = curSettings.realDebridToken.isNotBlank() || curSettings.torBoxToken.isNotBlank()
            if (torrentBytes == null && hasDebrid && candidate.magnetUri.isNotBlank()) {
                _session.value = _session.value.copy(
                    syncDetail = "Resolving direct HTTPS stream (Debrid)…"
                )
                val debrid = debridResolver.resolveDirectStream(
                    magnetUri = StremioAddonClient.enrichMagnetUri(candidate.magnetUri),
                    realDebridToken = curSettings.realDebridToken,
                    torBoxToken = curSettings.torBoxToken
                )
                if (debrid != null) {
                    _session.value = _session.value.copy(
                        streamUrl = debrid.directUrl,
                        directRemoteUrl = debrid.directUrl,
                        streamTransportLabel = debrid.providerName,
                        isBufferingStream = false,
                        streamError = null
                    )
                    playerManager.openMedia(debrid.directUrl, autoPlay = true, resetTrackSelection = true)
                    scheduleAutoResumeIfNeeded(targetResumeMs, targetSavedSubOffsetMs)
                    subtitleJob = launch {
                        runSubtitlePipelineSafely(movie, candidate)
                    }
                    return@launch
                }
            }

            // Auto-Failover Watchdog: if top P2P candidate stays completely dead (0 peers & 0 B/s) for 18s,
            // automatically hop to the next ranked torrent candidate without waiting 45s!
            if (torrentBytes == null && movie.candidates.size > 1) {
                swarmWatchdogJob = launch {
                    delay(18_000L)
                    val st = torrentStreamEngine.state.value
                    if (!st.isReady && st.peers == 0 && st.downloadRateBytesPerSec == 0 &&
                        _session.value.candidate?.id == candidate.id
                    ) {
                        val nextIdx = (movie.candidates.indexOfFirst { it.id == candidate.id } + 1) % movie.candidates.size
                        val nextCand = movie.candidates[nextIdx]
                        _session.value = _session.value.copy(
                            syncDetail = "Раздача без отклика — автопереключение на ${nextCand.title.take(32)}…"
                        )
                        playCandidate(movie, nextCand)
                    }
                }
            }

            val streamResult = if (torrentBytes != null) {
                torrentStreamEngine.startStreamFromTorrentBytes(torrentBytes)
            } else {
                torrentStreamEngine.startStream(candidate.magnetUri)
            }
            swarmWatchdogJob?.cancel()

            if (streamResult.error != null) {
                _session.value = _session.value.copy(
                    isBufferingStream = false,
                    streamError = streamResult.error
                )
                return@launch
            }

            streamSessionCounter += 1L
            val serverPort = localMediaServer.boundPort()
            val localStreamUrl = "http://127.0.0.1:$serverPort${localMediaServer.pathPrefix()}/stream?sid=$streamSessionCounter"
            _session.value = _session.value.copy(
                streamUrl = localStreamUrl,
                directRemoteUrl = null,
                streamTransportLabel = "P2P",
                isBufferingStream = false,
                streamError = null
            )

            playerManager.openMedia(localStreamUrl, autoPlay = true, resetTrackSelection = true)
            scheduleAutoResumeIfNeeded(targetResumeMs, targetSavedSubOffsetMs)
            refreshCacheSize()

            subtitleJob = launch {
                runSubtitlePipelineSafely(movie, candidate)
            }
        }
    }

    private fun scheduleAutoResumeIfNeeded(resumePosMs: Long, savedSubOffsetMs: Long) {
        if (resumePosMs < 15_000L) return
        streamingScope.launch {
            val deadline = System.currentTimeMillis() + 25_000L
            while (System.currentTimeMillis() < deadline && isActive) {
                val ps = playerManager.playerState.value
                if (ps.error != null) return@launch
                if (ps.isReady && ps.durationMs > 0L) {
                    if (resumePosMs < (ps.durationMs * 0.96).toLong()) {
                        torrentStreamEngine.notifyExplicitUserSeek()
                        playerManager.seekTo(resumePosMs)
                        if (savedSubOffsetMs != 0L && !userManuallyAdjustedSubOffset) {
                            playerManager.setSubtitleOffset(savedSubOffsetMs)
                        }
                    }
                    return@launch
                }
                delay(250L)
            }
        }
    }

    private suspend fun runSubtitlePipelineSafely(movie: MovieItem, candidate: TorrentCandidate) {
        try {
            resolveAndSyncSubtitles(movie, candidate)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Throwable) {
            _session.value = _session.value.copy(
                isTranslating = false,
                syncDetail = "Субтитры: ${e.javaClass.simpleName}"
            )
        }
    }

    private suspend fun resolveAndSyncSubtitles(movie: MovieItem, candidate: TorrentCandidate) {
        _session.value = _session.value.copy(
            syncStatus = SubtitleSyncStatus.SEARCHING,
            syncDetail = "Вычисляем OpenSubtitles moviehash и читаем встроенные дорожки…"
        )

        // If user launched a raw `magnet:` or `.torrent` file without IMDb ID, resolve IMDb metadata in parallel!
        val effectiveMovie = if (movie.imdbId.isNullOrBlank()) {
            val resolved = stremioAddonClient.resolveImdbMetadataForRawTitle(candidate.title.ifBlank { movie.title })
            if (resolved != null && !resolved.imdbId.isNullOrBlank()) {
                val upgraded = movie.copy(
                    imdbId = resolved.imdbId,
                    title = resolved.title.ifBlank { movie.title },
                    year = movie.year ?: resolved.year,
                    posterUrl = movie.posterUrl ?: resolved.posterUrl
                )
                _session.value = _session.value.copy(movie = upgraded)
                upgraded
            } else {
                movie
            }
        } else {
            movie
        }

        // Wait briefly for first & last 64KB chunks (if peers are fast) + Media3 embedded track scan
        var movieHash: String? = null
        var fileSize: Long? = null
        val waitDeadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < waitDeadline && currentCoroutineContext().isActive) {
            val info = torrentStreamEngine.getActiveFileInfo()
            if (info != null) {
                fileSize = info.second
                val chunk = MovieHashCalculator.HASH_CHUNK_SIZE.coerceAtMost(info.second.toInt().coerceAtLeast(1))
                val tailOffset = (info.second - chunk).coerceAtLeast(0L)
                torrentStreamEngine.prioritizeByteRange(0L, chunk)
                torrentStreamEngine.prioritizeByteRange(tailOffset, chunk)
                if (torrentStreamEngine.hasByteRange(0L, chunk) &&
                    torrentStreamEngine.hasByteRange(tailOffset, chunk)
                ) {
                    movieHash = withContext(Dispatchers.IO) {
                        MovieHashCalculator.computeHash(info.second) { offset, len ->
                            torrentStreamEngine.readActiveFileRange(offset, len)
                        }
                    }
                    if (movieHash != null) break
                }
            }
            if (playerManager.embeddedSubtitleTracks.value.isNotEmpty() && System.currentTimeMillis() > waitDeadline - 7_000L) {
                break
            }
            delay(450)
        }

        // Wait up to 5.5s for ExoPlayer to reach STATE_READY and measure real hardware video FPS (14 rendered frames ~0.5s)
        // so PAL 25.000fps vs Cinema 23.976fps and real runtime duration are known BEFORE ranking/stretching subtitles!
        val playerReadyDeadline = System.currentTimeMillis() + 5_500L
        while (System.currentTimeMillis() < playerReadyDeadline && currentCoroutineContext().isActive) {
            val ps = playerManager.playerState.value
            if (ps.error != null) break
            if (ps.isReady && ps.videoFrameRate > 10f && ps.durationMs > 0L) break
            if (_castState.value.activeMode != CastMode.PHONE_LOCAL && ps.durationMs > 0L) break
            delay(250L)
        }

        val pSnap = playerManager.playerState.value
        val videoFps = pSnap.videoFrameRate.takeIf { it > 10f }
        val videoDurationMs = pSnap.durationMs

        val primaryLang = settings.value.primarySubtitleLang
        val secondaryLang = settings.value.secondarySubtitleLang
        val isEnZhPair = primaryLang == "en" && secondaryLang == "zh"

        val embeddedAll = playerManager.embeddedSubtitleTracks.value
        val embeddedEn = embeddedAll.filter { it.language == primaryLang }
        val embeddedZh = embeddedAll.filter { it.language == secondaryLang }

        // Harvest 100% Frame-Accurate Ground-Truth Subtitles directly from the media container/folder:
        val bundledTracks = withContext(Dispatchers.IO) {
            ContainerSubtitleExtractor.parseBundledSidecarFiles(torrentStreamEngine.getReadyBundledSubtitleFiles())
        }
        val extractedPrefixTracks = withContext(Dispatchers.IO) {
            val info = torrentStreamEngine.getActiveFileInfo()
            val prefixBytes = torrentStreamEngine.getContiguousVerifiedPrefixBytes()
            if (info != null && prefixBytes >= 512 * 1024L) {
                ContainerSubtitleExtractor.extractEmbeddedPrefixTracks(
                    videoFile = info.first,
                    verifiedPrefixBytes = prefixBytes,
                    totalFileBytes = info.second
                )
            } else emptyList()
        }

        val bundledEnTrack = bundledTracks.firstOrNull { it.language == primaryLang && !it.isForced && it.cues.size >= 80 }
            ?: bundledTracks.firstOrNull { it.language == primaryLang && it.cues.size >= 30 }
        val bundledZhTrack = bundledTracks.firstOrNull { it.language == secondaryLang && it.isBilingualHint && !it.isForced }
            ?: bundledTracks.firstOrNull { it.language == secondaryLang && !it.isForced }
            ?: bundledTracks.firstOrNull { it.language == secondaryLang }
        val extractedEnTrack = extractedPrefixTracks.firstOrNull { it.language == primaryLang && !it.isForced && it.cues.size >= 3 }
            ?: extractedPrefixTracks.firstOrNull { it.language == primaryLang && it.cues.size >= 3 }
        val extractedZhTrack = extractedPrefixTracks.firstOrNull { it.language == secondaryLang && !it.isForced && it.cues.size >= 3 }

        val groundTruthEnCues: List<SubtitleCue> = when {
            bundledEnTrack != null -> bundledEnTrack.cues
            extractedEnTrack != null -> extractedEnTrack.cues
            else -> emptyList()
        }
        val isFullGroundTruthEn = bundledEnTrack != null ||
            (extractedEnTrack != null && extractedEnTrack.movieHashMatched && extractedEnTrack.cues.size >= 120)

        val apiKeys = settings.value.toSubtitleApiKeys()
        val remoteTracks = subtitleSearchEngine.searchSubtitles(
            title = effectiveMovie.title,
            imdbId = effectiveMovie.imdbId,
            movieHash = movieHash,
            movieByteSize = fileSize,
            releaseName = candidate.title,
            videoFps = videoFps,
            languages = listOf(primaryLang, secondaryLang).distinct(),
            apiKeys = apiKeys
        )

        val enCandidates = (bundledTracks.filter { it.language == primaryLang } + embeddedEn + remoteTracks.filter { it.language == primaryLang }).distinctBy { it.id }
        val zhCandidates = (bundledTracks.filter { it.language == secondaryLang } + embeddedZh + remoteTracks.filter { it.language == secondaryLang }).distinctBy { it.id }

        _session.value = _session.value.copy(
            movieHash = movieHash,
            enTracks = enCandidates,
            zhTracks = zhCandidates
        )

        // Download diverse pool of candidates (up to 6 EN + 5 ZH, prioritizing native bilingual 中英 tracks!)
        val diverseEnToFetch = SubtitleSearchEngine.selectDiverseCandidatesForDownload(enCandidates, limit = 6)
        val diverseZhToFetch = SubtitleSearchEngine.selectDiverseCandidatesForDownload(zhCandidates, limit = 5)

        val parsedEnCandidates = coroutineScope {
            diverseEnToFetch
                .map { cand -> async(Dispatchers.IO) { subtitleSearchEngine.downloadAndParseTrack(cand, apiKeys) } }
                .awaitAll()
                .filter { it.cues.isNotEmpty() }
        }
        val parsedZhCandidates = coroutineScope {
            diverseZhToFetch
                .map { cand -> async(Dispatchers.IO) { subtitleSearchEngine.downloadAndParseTrack(cand, apiKeys) } }
                .awaitAll()
                .filter { it.cues.isNotEmpty() }
        }

        val fullEnPool = parsedEnCandidates.filter { it.cues.size >= 140 }.ifEmpty { parsedEnCandidates }
        val fullZhPool = parsedZhCandidates.filter { it.cues.size >= 140 }.ifEmpty { parsedZhCandidates }

        // Step 1: Split/clean all Chinese candidates (extracting pure ZH + pure EN from any bilingual 中英 file!)
        data class CleanedZhCandidate(
            val zhTrack: SubtitleTrack,
            val extractedEnCues: List<SubtitleCue>,
            val isBilingual: Boolean
        )
        val rawSplitZhItems: List<CleanedZhCandidate> = fullZhPool.map { zhTrack ->
            if (isEnZhPair) {
                val split = BilingualCueSplitter.splitOrCleanChineseTrack(zhTrack.cues)
                CleanedZhCandidate(
                    zhTrack = zhTrack.copy(
                        cues = split.zhCues,
                        isBilingualHint = zhTrack.isBilingualHint || split.isBilingualSource
                    ),
                    extractedEnCues = split.enCues,
                    isBilingual = split.isBilingualSource
                )
            } else {
                CleanedZhCandidate(
                    zhTrack = zhTrack.copy(cues = BilingualCueSplitter.filterDialogueOnlyForSync(zhTrack.cues)),
                    extractedEnCues = emptyList(),
                    isBilingual = false
                )
            }
        }

        // Propagate discovered `isBilingual` flags back into `_session.value.zhTracks` so the UI badge shows `中英 (EN+ZH)`!
        if (rawSplitZhItems.any { it.isBilingual }) {
            val biIds = rawSplitZhItems.filter { it.isBilingual }.mapTo(HashSet()) { it.zhTrack.id }
            _session.value = _session.value.copy(
                zhTracks = _session.value.zhTracks.map { if (it.id in biIds) it.copy(isBilingualHint = true) else it }
            )
        }

        // Step 2: Establish the multi-track English Consensus Timeline first (across up to 6 diverse EN tracks!)
        val initialRankedEn = withContext(Dispatchers.Default) {
            SubtitleConsensusPicker.rankCandidatesByConsensus(
                pool = fullEnPool,
                torrentRelease = candidate.title,
                videoFps = videoFps,
                videoDurationMs = videoDurationMs
            )
        }
        val consensusEnReferenceCues = initialRankedEn.firstOrNull()?.track?.cues

        // Step 3: Rank Chinese & Bilingual candidates against BOTH videoFps AND the English consensus timeline!
        // This guarantees a well-timed bilingual file (e.g. 02:21.48 matching 8 EN releases) ALWAYS beats an
        // off-timed bilingual upload (e.g. 02:10.48 shifted -11s early)!
        val cleanedZhPool: List<CleanedZhCandidate> = if (rawSplitZhItems.isNotEmpty()) {
            val rankedZhOrder = withContext(Dispatchers.Default) {
                SubtitleConsensusPicker.rankCandidatesByConsensus(
                    pool = rawSplitZhItems.map { it.zhTrack },
                    torrentRelease = candidate.title,
                    videoFps = videoFps,
                    videoDurationMs = videoDurationMs,
                    extraReferenceCues = consensusEnReferenceCues
                )
            }.map { it.track.id }
            rawSplitZhItems.sortedBy { item -> rankedZhOrder.indexOf(item.zhTrack.id).let { if (it < 0) 999 else it } }
        } else {
            emptyList()
        }

        val bestBilingual = cleanedZhPool.firstOrNull {
            it.isBilingual && it.extractedEnCues.size >= 140 &&
                !SubtitleConsensusPicker.isExplicitFpsMismatch(it.zhTrack.fps, candidate.title, videoFps)
        } ?: cleanedZhPool.firstOrNull { it.isBilingual && it.extractedEnCues.size >= 140 }

        // Re-rank English pool including the winning bilingual track's English lines as extra consensus vote
        val rankedEnPool = if (bestBilingual != null) {
            withContext(Dispatchers.Default) {
                SubtitleConsensusPicker.rankCandidatesByConsensus(
                    pool = fullEnPool,
                    torrentRelease = candidate.title,
                    videoFps = videoFps,
                    videoDurationMs = videoDurationMs,
                    extraReferenceCues = bestBilingual.extractedEnCues
                )
            }
        } else {
            initialRankedEn
        }

        var downloadedEn: SubtitleTrack? = rankedEnPool.firstOrNull()?.track
        var downloadedZh: SubtitleTrack? = cleanedZhPool.firstOrNull()?.zhTrack

        var bilingualPairUsed = false
        var bilingualExtractedEn: List<SubtitleCue> = emptyList()
        var bilingualUnwarpedEn: List<SubtitleCue> = emptyList()
        var bilingualUnwarpedZh: List<SubtitleCue> = emptyList()
        var resolvedFpsRate = 1.0
        var resolvedSubFps: Double? = downloadedEn?.fps ?: downloadedZh?.fps
        var bilingualSyncSummary = "Извлечено из единого двуязычного 中英 файла (0 мс между EN и ZH)"
        var semanticContainerGrafted = false
        var missingExtendedCutEnCues: List<SubtitleCue> = emptyList()

        // HYBRID PRIORITY #1: Semantic Fansub Grafting onto Frame-Exact Container / Bundled Ground Truth!
        // Preserves 100% of human fansubber jokes/nuances while snapping timestamps to exact 0 ms video truth!
        if (groundTruthEnCues.size >= 3 && bestBilingual != null) {
            val grafted = withContext(Dispatchers.Default) {
                SemanticFansubAligner.alignAndGraftBilingualFansub(
                    groundTruthEn = groundTruthEnCues,
                    fansubEn = bestBilingual.extractedEnCues,
                    fansubZh = bestBilingual.zhTrack.cues,
                    isFullGroundTruth = isFullGroundTruthEn
                )
            }
            if (grafted != null) {
                exactEmbeddedLocked = true
                if (isFullGroundTruthEn) twoPointDriftSolved = true
                semanticContainerGrafted = true
                bilingualPairUsed = true
                bilingualExtractedEn = grafted.enCues
                downloadedZh = bestBilingual.zhTrack.copy(cues = grafted.zhCues, movieHashMatched = true)
                bilingualUnwarpedEn = bestBilingual.extractedEnCues
                bilingualUnwarpedZh = bestBilingual.zhTrack.cues
                resolvedFpsRate = grafted.transform.rate
                resolvedSubFps = bestBilingual.zhTrack.fps
                missingExtendedCutEnCues = grafted.missingTruthEnCues
                bilingualSyncSummary = String.format(
                    Locale.US,
                    "Живой 中英 фансаб на таймингах контейнера (%d якорей, %+d мс, FPS×%.4f)",
                    grafted.transform.inlierCount,
                    grafted.transform.baseOffsetMs,
                    grafted.transform.rate
                )
            }
        }

        if (!semanticContainerGrafted && bestBilingual != null && downloadedEn?.movieHashMatched != true) {
            val origBiZhTrack = bestBilingual.zhTrack
            val origBiEnCues = bestBilingual.extractedEnCues
            resolvedSubFps = origBiZhTrack.fps

            var workingBiZhTrack = origBiZhTrack
            var workingBiEnCues = origBiEnCues
            var biRate = 1.0
            var biConstantOffsetMs = 0L

            // Step A: If the bilingual track ITSELF has an explicit FPS mismatch with the measured video framerate
            // (e.g. 23.976fps bilingual file on a 25.000fps PAL stream, or 25fps bilingual file on 23.976fps movie),
            // analytically stretch it to match the video stream's real framerate first!
            val biAnalyticalRate = SubtitleSyncEngine.computeAnalyticalFpsRate(origBiZhTrack.fps, videoFps)
            if (biAnalyticalRate != null) {
                biRate = biAnalyticalRate
                workingBiEnCues = SubtitleSyncEngine.applySync(origBiEnCues, 0L, biAnalyticalRate)
                workingBiZhTrack = origBiZhTrack.copy(
                    fps = videoFps?.toDouble() ?: origBiZhTrack.fps,
                    cues = SubtitleSyncEngine.applySync(origBiZhTrack.cues, 0L, biAnalyticalRate)
                )
            }

            // Step B: Sequential check (NOT `else if`!) so even after an FPS conversion (or at 1.0x), any studio-logo
            // intro offset (like Paramount+ +11s bumper vs BluRay) is cleanly aligned against the EN consensus cluster!
            if (downloadedEn != null &&
                SubtitleConsensusPicker.shouldWarpBilingualTrackToExternalEn(
                    bilingualZhTrack = workingBiZhTrack,
                    bilingualEnCues = workingBiEnCues,
                    rankedEnPool = rankedEnPool,
                    torrentRelease = candidate.title,
                    videoFps = videoFps
                )
            ) {
                val biSync = withContext(Dispatchers.Default) {
                    SubtitleSyncEngine.align(downloadedEn!!.cues, workingBiEnCues)
                }
                if (biSync.confidence >= 0.45 && (abs(biSync.offsetMs) >= 250L || biSync.rate != 1.0)) {
                    biRate *= biSync.rate
                    biConstantOffsetMs = biSync.offsetMs
                    workingBiEnCues = biSync.alignedCues
                    workingBiZhTrack = workingBiZhTrack.copy(
                        cues = SubtitleSyncEngine.applySync(workingBiZhTrack.cues, biSync.offsetMs, biSync.rate)
                    )
                }
            }

            // Store 1.0x base cues (including any constant studio-bumper shift, before FPS multiplication)
            val unwarpedBumperOffset = if (biRate != 0.0) (biConstantOffsetMs / biRate).toLong() else 0L
            bilingualUnwarpedEn = if (unwarpedBumperOffset != 0L) {
                SubtitleSyncEngine.applySync(origBiEnCues, unwarpedBumperOffset, 1.0)
            } else origBiEnCues
            bilingualUnwarpedZh = if (unwarpedBumperOffset != 0L) {
                SubtitleSyncEngine.applySync(origBiZhTrack.cues, unwarpedBumperOffset, 1.0)
            } else origBiZhTrack.cues

            resolvedFpsRate = biRate
            if (abs(biRate - 1.0) > 0.001 || abs(biConstantOffsetMs) >= 250L) {
                bilingualSyncSummary = String.format(
                    Locale.US,
                    "Двуязычный 中英 файл (выровнен: %+d мс, FPS×%.4f)",
                    biConstantOffsetMs,
                    biRate
                )
            }

            downloadedZh = workingBiZhTrack
            bilingualExtractedEn = workingBiEnCues
            bilingualPairUsed = true
        }

        // Keep full (non-forced) embedded track active in ExoPlayer whenever available so ExactTextAnchorSync locks onto speech!
        val fullEmbeddedEn = embeddedEn.firstOrNull { !it.isForced } ?: embeddedEn.firstOrNull()
        val fullEmbeddedZh = embeddedZh.firstOrNull { !it.isForced } ?: embeddedZh.firstOrNull()
        if (fullEmbeddedEn != null) {
            playerManager.selectEmbeddedSubtitleTrack(fullEmbeddedEn.id)
        } else if (fullEmbeddedZh != null) {
            playerManager.selectEmbeddedSubtitleTrack(fullEmbeddedZh.id)
        }

        // If separate EN and ZH pools are used (no bilingual pair), pick the best consensus-ranked EN + best timing-matched ZH!
        var precomputedBestSync: com.duocinema.domain.model.SyncResult? = null
        var rawSeparateAnchorEn: List<SubtitleCue> = downloadedEn?.cues.orEmpty()
        var rawSeparateAnchorZh: List<SubtitleCue> = downloadedZh?.cues.orEmpty()
        if (!bilingualPairUsed && rankedEnPool.isNotEmpty() && cleanedZhPool.isNotEmpty()) {
            val normalizedEnTop = rankedEnPool.take(3).map { r ->
                val rate = if (!r.track.movieHashMatched) SubtitleSyncEngine.computeAnalyticalFpsRate(r.track.fps, videoFps) else null
                Triple(r.track, rate ?: 1.0, if (rate != null) r.track.copy(cues = SubtitleSyncEngine.applySync(r.track.cues, 0L, rate)) else r.track)
            }
            val normalizedZhTop = cleanedZhPool.take(3).map { c ->
                val rate = if (!c.zhTrack.movieHashMatched) SubtitleSyncEngine.computeAnalyticalFpsRate(c.zhTrack.fps, videoFps) else null
                Triple(c.zhTrack, rate ?: 1.0, if (rate != null) c.zhTrack.copy(cues = SubtitleSyncEngine.applySync(c.zhTrack.cues, 0L, rate)) else c.zhTrack)
            }

            var bestPairScore = -1.0
            for ((eIdx, enTriple) in normalizedEnTop.withIndex()) {
                val (origEnT, enAnalyticalRate, enT) = enTriple
                for ((zIdx, zhTriple) in normalizedZhTop.withIndex()) {
                    val (origZhT, zhAnalyticalRate, zhT) = zhTriple
                    val enAnchor = enT.movieHashMatched || !zhT.movieHashMatched
                    val sync = withContext(Dispatchers.Default) {
                        if (enAnchor) SubtitleSyncEngine.align(enT.cues, zhT.cues)
                        else SubtitleSyncEngine.align(zhT.cues, enT.cues)
                    }
                    val consensusRankBonus = (2 - eIdx).coerceAtLeast(0) * 0.08 + (1 - zIdx).coerceAtLeast(0) * 0.03
                    val hashBonus = (if (enT.movieHashMatched) 0.25 else 0.0) + (if (zhT.movieHashMatched) 0.25 else 0.0)
                    val fixedRateBonus = if (sync.rate == 1.0) 0.05 else 0.0
                    val pairScore = sync.confidence + consensusRankBonus + hashBonus + fixedRateBonus
                    if (pairScore > bestPairScore) {
                        bestPairScore = pairScore
                        downloadedEn = enT
                        downloadedZh = zhT
                        rawSeparateAnchorEn = origEnT.cues
                        rawSeparateAnchorZh = origZhT.cues
                        resolvedFpsRate = if (enAnchor) enAnalyticalRate else zhAnalyticalRate
                        resolvedSubFps = if (enAnchor) origEnT.fps else origZhT.fps
                        precomputedBestSync = sync
                    }
                }
            }
        } else if (!bilingualPairUsed && downloadedEn != null && !downloadedEn.movieHashMatched) {
            rawSeparateAnchorEn = downloadedEn!!.cues
            resolvedSubFps = downloadedEn!!.fps
            SubtitleSyncEngine.computeAnalyticalFpsRate(downloadedEn!!.fps, videoFps)?.let { rate ->
                resolvedFpsRate = rate
                downloadedEn = downloadedEn!!.copy(cues = SubtitleSyncEngine.applySync(downloadedEn!!.cues, 0L, rate))
            }
        } else if (!bilingualPairUsed && downloadedZh != null && !downloadedZh.movieHashMatched) {
            rawSeparateAnchorZh = downloadedZh!!.cues
            resolvedSubFps = downloadedZh!!.fps
            SubtitleSyncEngine.computeAnalyticalFpsRate(downloadedZh!!.fps, videoFps)?.let { rate ->
                resolvedFpsRate = rate
                downloadedZh = downloadedZh!!.copy(cues = SubtitleSyncEngine.applySync(downloadedZh!!.cues, 0L, rate))
            }
        }

        // HYBRID PRIORITY #2: Pure-Chinese Human Fansub + Ground-Truth EN (bundled/container) via Cross-Lingual CJK Anchors!
        // Translates just 8-10 distinctive container EN lines (< 400ms) to lock 100% of human Chinese fansub to 0 ms!
        var pureZhCrossLingualLocked = false
        var pureZhCrossLingualDetail = ""
        if (!semanticContainerGrafted && !bilingualPairUsed && groundTruthEnCues.size >= 8 && downloadedZh != null && downloadedZh!!.cues.size >= 80) {
            val anchorEnSample = withContext(Dispatchers.Default) {
                SemanticFansubAligner.pickDistinctiveAnchorsForCrossLingualSync(groundTruthEnCues, maxSamples = 10)
            }
            if (anchorEnSample.size >= 4) {
                val translatedAnchorsZh = runCatching {
                    subtitleTranslator.translateCues(
                        cues = anchorEnSample,
                        sourceLang = primaryLang,
                        targetLang = secondaryLang,
                        cacheKey = "${effectiveMovie.imdbId ?: candidate.infoHash}_${primaryLang}_${secondaryLang}_xlang"
                    )
                }.getOrDefault(emptyList())
                if (translatedAnchorsZh.size >= 4) {
                    val xSol = withContext(Dispatchers.Default) {
                        SemanticFansubAligner.solveSemanticTransform(
                            groundTruthCues = translatedAnchorsZh,
                            fansubRefCues = downloadedZh!!.cues,
                            inlierToleranceMs = 850L
                        )
                    }
                    if (xSol != null && xSol.inlierCount >= 3) {
                        exactEmbeddedLocked = true
                        if (isFullGroundTruthEn) twoPointDriftSolved = true
                        pureZhCrossLingualLocked = true
                        resolvedFpsRate = xSol.rate
                        val alignedPureZh = SubtitleSyncEngine.applySync(downloadedZh!!.cues, xSol.baseOffsetMs, xSol.rate)
                        downloadedZh = downloadedZh!!.copy(cues = alignedPureZh, movieHashMatched = true)
                        if (isFullGroundTruthEn) {
                            downloadedEn = SubtitleTrack(
                                id = bundledEnTrack?.id ?: extractedEnTrack?.id ?: "gt_en",
                                language = "en",
                                title = bundledEnTrack?.title ?: "Встроенные (EN)",
                                source = SubtitleSource.EMBEDDED,
                                cues = groundTruthEnCues,
                                isSynced = true,
                                movieHashMatched = true
                            )
                        } else if (downloadedEn != null) {
                            val enAnchorSol = withContext(Dispatchers.Default) {
                                SemanticFansubAligner.solveSemanticTransform(groundTruthEnCues, downloadedEn!!.cues)
                            }
                            if (enAnchorSol != null) {
                                downloadedEn = downloadedEn!!.copy(
                                    cues = SubtitleSyncEngine.applySync(downloadedEn!!.cues, enAnchorSol.baseOffsetMs, enAnchorSol.rate),
                                    movieHashMatched = true
                                )
                            }
                        }
                        pureZhCrossLingualDetail = String.format(
                            Locale.US,
                            "Живой ZH фансаб сцеплен по смыслу (%d якорей, %+d мс, FPS×%.4f)",
                            xSol.inlierCount,
                            xSol.baseOffsetMs,
                            xSol.rate
                        )
                    }
                }
            }
        }

        // If full bundled/extracted Ground-Truth EN exists and wasn't overridden, anchor external EN to it!
        if (!bilingualPairUsed && isFullGroundTruthEn && (downloadedEn == null || !downloadedEn!!.movieHashMatched)) {
            downloadedEn = bundledEnTrack ?: extractedEnTrack
        }

        val enCuesRaw = if (bilingualPairUsed) bilingualExtractedEn else downloadedEn?.cues.orEmpty()
        val zhCuesRaw = downloadedZh?.cues.orEmpty()

        val enAnchored = downloadedEn != null && (downloadedEn!!.movieHashMatched || downloadedEn!!.source == SubtitleSource.EMBEDDED)
        val zhAnchored = downloadedZh != null && (downloadedZh!!.movieHashMatched || downloadedZh!!.source == SubtitleSource.EMBEDDED)

        var finalEnCues = enCuesRaw
        var finalZhCues = zhCuesRaw
        var finalStatus = SubtitleSyncStatus.NOT_FOUND
        var finalConfidence: Double? = null
        var finalDetail = ""

        when {
            semanticContainerGrafted && finalEnCues.isNotEmpty() && finalZhCues.isNotEmpty() -> {
                finalStatus = SubtitleSyncStatus.EMBEDDED
                finalConfidence = 1.0
                finalDetail = bilingualSyncSummary
            }
            pureZhCrossLingualLocked && finalZhCues.isNotEmpty() -> {
                finalStatus = SubtitleSyncStatus.EMBEDDED
                finalConfidence = 0.96
                finalDetail = pureZhCrossLingualDetail
            }
            bundledZhTrack != null && bundledZhTrack.isBilingualHint && bundledZhTrack.cues.size >= 80 -> {
                val biSplit = BilingualCueSplitter.splitOrCleanChineseTrack(bundledZhTrack.cues)
                finalEnCues = biSplit.enCues.ifEmpty { bundledEnTrack?.cues.orEmpty() }
                finalZhCues = biSplit.zhCues
                exactEmbeddedLocked = true
                finalStatus = SubtitleSyncStatus.EMBEDDED
                finalConfidence = 1.0
                finalDetail = "Вложенные 中英 сабы из торрента (0 мс)"
            }
            embeddedEn.isNotEmpty() && embeddedZh.isNotEmpty() && extractedEnTrack == null && extractedZhTrack == null -> {
                finalStatus = SubtitleSyncStatus.EMBEDDED
                finalDetail = "Обе дорожки встроены в контейнер (0 мс)"
                playerManager.selectEmbeddedSubtitleTrack(embeddedEn.first().id)
            }
            bilingualPairUsed && finalEnCues.isNotEmpty() && finalZhCues.isNotEmpty() -> {
                finalStatus = if (zhAnchored) SubtitleSyncStatus.HASH_MATCHED else SubtitleSyncStatus.BILINGUAL_MATCHED
                finalConfidence = 1.0
                finalDetail = bilingualSyncSummary
            }
            enAnchored && zhAnchored -> {
                finalStatus = if (downloadedEn?.source == SubtitleSource.EMBEDDED || downloadedZh?.source == SubtitleSource.EMBEDDED) {
                    SubtitleSyncStatus.EMBEDDED
                } else {
                    SubtitleSyncStatus.HASH_MATCHED
                }
                finalDetail = "Точное совпадение EN + ZH по контейнеру/хэшу"
            }
            finalEnCues.isNotEmpty() && finalZhCues.isNotEmpty() -> {
                val anchorIsZh = zhAnchored && !enAnchored
                val syncResult = precomputedBestSync ?: withContext(Dispatchers.Default) {
                    if (anchorIsZh) SubtitleSyncEngine.align(finalZhCues, finalEnCues)
                    else SubtitleSyncEngine.align(finalEnCues, finalZhCues)
                }
                finalConfidence = syncResult.confidence
                if (syncResult.confidence >= 0.32) {
                    if (anchorIsZh) {
                        finalEnCues = syncResult.alignedCues
                    } else {
                        finalZhCues = syncResult.alignedCues
                    }
                    finalStatus = SubtitleSyncStatus.AUTO_SYNCED
                    finalDetail = String.format(
                        Locale.US,
                        "Сдвиг %d мс, FPS×%.4f, точность %d%%",
                        syncResult.offsetMs,
                        syncResult.rate,
                        (syncResult.confidence * 100).toInt()
                    )
                } else {
                    _session.value = _session.value.copy(isTranslating = true)
                    val cacheKey = "${effectiveMovie.imdbId ?: candidate.infoHash}_${primaryLang}_${secondaryLang}_auto"
                    val curPos = playerManager.playerState.value.positionMs
                    if (anchorIsZh) {
                        finalEnCues = subtitleTranslator.translateCues(
                            cues = finalZhCues,
                            sourceLang = secondaryLang,
                            targetLang = primaryLang,
                            cacheKey = cacheKey,
                            priorityPositionMs = curPos,
                            onPartialProgress = { partialEn ->
                                _session.value = _session.value.copy(enCues = partialEn, syncStatus = SubtitleSyncStatus.TRANSLATED)
                                publishMergedSubtitlesToServer()
                            }
                        )
                    } else {
                        finalZhCues = subtitleTranslator.translateCues(
                            cues = finalEnCues,
                            sourceLang = primaryLang,
                            targetLang = secondaryLang,
                            cacheKey = cacheKey,
                            priorityPositionMs = curPos,
                            onPartialProgress = { partialZh ->
                                _session.value = _session.value.copy(zhCues = partialZh, syncStatus = SubtitleSyncStatus.TRANSLATED)
                                publishMergedSubtitlesToServer()
                            }
                        )
                    }
                    finalStatus = SubtitleSyncStatus.TRANSLATED
                    finalDetail = "Cut mismatch — translated synced anchor (${primaryLang.uppercase()}↔${secondaryLang.uppercase()})"
                }
            }
            finalEnCues.isNotEmpty() && finalZhCues.isEmpty() -> {
                _session.value = _session.value.copy(enCues = finalEnCues, isTranslating = true)
                val cacheKey = "${effectiveMovie.imdbId ?: candidate.infoHash}_${primaryLang}_${secondaryLang}"
                val curPos = playerManager.playerState.value.positionMs
                finalZhCues = subtitleTranslator.translateCues(
                    cues = finalEnCues,
                    sourceLang = primaryLang,
                    targetLang = secondaryLang,
                    cacheKey = cacheKey,
                    priorityPositionMs = curPos,
                    onPartialProgress = { partialZh ->
                        _session.value = _session.value.copy(zhCues = partialZh, syncStatus = SubtitleSyncStatus.TRANSLATED)
                        publishMergedSubtitlesToServer()
                    }
                )
                finalStatus = SubtitleSyncStatus.TRANSLATED
                finalDetail = "${secondaryLang.uppercase()} translated from synced ${primaryLang.uppercase()}"
            }
            finalZhCues.isNotEmpty() && finalEnCues.isEmpty() -> {
                _session.value = _session.value.copy(zhCues = finalZhCues, isTranslating = true)
                val cacheKey = "${effectiveMovie.imdbId ?: candidate.infoHash}_${secondaryLang}_${primaryLang}"
                val curPos = playerManager.playerState.value.positionMs
                finalEnCues = subtitleTranslator.translateCues(
                    cues = finalZhCues,
                    sourceLang = secondaryLang,
                    targetLang = primaryLang,
                    cacheKey = cacheKey,
                    priorityPositionMs = curPos,
                    onPartialProgress = { partialEn ->
                        _session.value = _session.value.copy(enCues = partialEn, syncStatus = SubtitleSyncStatus.TRANSLATED)
                        publishMergedSubtitlesToServer()
                    }
                )
                finalStatus = SubtitleSyncStatus.TRANSLATED
                finalDetail = "${primaryLang.uppercase()} translated from synced ${secondaryLang.uppercase()}"
            }
            embeddedEn.isNotEmpty() -> {
                finalStatus = SubtitleSyncStatus.EMBEDDED
                finalDetail = "Используются встроенные EN субтитры (+ автоперевод строк ZH)"
                playerManager.selectEmbeddedSubtitleTrack(embeddedEn.first().id)
            }
            embeddedZh.isNotEmpty() -> {
                finalStatus = SubtitleSyncStatus.EMBEDDED
                finalDetail = "Используются встроенные ZH субтитры"
                playerManager.selectEmbeddedSubtitleTrack(embeddedZh.first().id)
            }
            else -> {
                finalStatus = SubtitleSyncStatus.NOT_FOUND
                finalDetail = "Сабы для этого релиза не найдены"
            }
        }

        // Universal Cue-Locked Stabilization (EN <-> ZH):
        // 1. Eliminates ~0.5-1.5s TV act-break local shifts & early-rushing Chinese fansub lines,
        // 2. Snaps Chinese cues smoothly onto matching English cue windows and merges rapid micro-fragments,
        // 3. Prevents chaotic overlapping stacks and extends ultra-brief flashes into free silence.
        if (finalStatus != SubtitleSyncStatus.TRANSLATED) {
            if (finalEnCues.isNotEmpty() && finalZhCues.isNotEmpty()) {
                val stabilizedPair = withContext(Dispatchers.Default) {
                    val cleanEn = SubtitleTimingStabilizer.stabilizeReadability(finalEnCues, minDisplayMs = 900L)
                    val lockedZh = SubtitleTimingStabilizer.alignPiecewiseAndSnapSecondaryToAnchor(
                        anchorEnCues = cleanEn,
                        secondaryZhCues = finalZhCues,
                        minDisplayMs = 1_150L
                    )
                    cleanEn to lockedZh
                }
                finalEnCues = stabilizedPair.first
                finalZhCues = stabilizedPair.second
            } else if (finalZhCues.isNotEmpty()) {
                finalZhCues = withContext(Dispatchers.Default) {
                    SubtitleTimingStabilizer.stabilizeReadability(finalZhCues, minDisplayMs = 1_150L)
                }
            } else if (finalEnCues.isNotEmpty()) {
                finalEnCues = withContext(Dispatchers.Default) {
                    SubtitleTimingStabilizer.stabilizeReadability(finalEnCues, minDisplayMs = 900L)
                }
            }
        }

        // Keep true 1.0x unwarped base cues aligned to the CURRENT constant offset (zero double-shift risk!)
        // so late FPS detection, 2-point container calibration, audio FPS solver, and manual speed toggles stay exact!
        if (abs(resolvedFpsRate - 1.0) > 0.001 && resolvedFpsRate > 0.0) {
            val invRate = 1.0 / resolvedFpsRate
            rawUnwarpedEnCues = if (finalEnCues.isNotEmpty()) SubtitleSyncEngine.applySync(finalEnCues, 0L, invRate) else rawSeparateAnchorEn
            rawUnwarpedZhCues = if (finalZhCues.isNotEmpty()) SubtitleSyncEngine.applySync(finalZhCues, 0L, invRate) else rawSeparateAnchorZh
        } else {
            rawUnwarpedEnCues = finalEnCues
            rawUnwarpedZhCues = finalZhCues
        }

        applySubtitlesToSessionAndServer(
            selectedEnId = downloadedEn?.id ?: embeddedEn.firstOrNull()?.id,
            selectedZhId = downloadedZh?.id ?: embeddedZh.firstOrNull()?.id,
            enCues = finalEnCues,
            zhCues = finalZhCues,
            status = finalStatus,
            confidence = finalConfidence,
            detail = finalDetail,
            appliedFpsRate = resolvedFpsRate,
            detectedSubFps = resolvedSubFps
        )

        // If an embedded cue was already spoken while remote subtitles were downloading, lock immediately!
        val alreadyObservedEmbLang = playerManager.liveEmbeddedLanguage.value
        val alreadyObservedList = alreadyObservedEmbLang?.let { playerManager.observedEmbeddedCues.value[it] }.orEmpty()
        val lastObservedEmbCue = alreadyObservedList.lastOrNull()
        if (!exactEmbeddedLocked && !enAnchored && !zhAnchored && lastObservedEmbCue != null) {
            val ref = if (alreadyObservedEmbLang == "zh") finalZhCues else finalEnCues
            val immediateMatch = withContext(Dispatchers.Default) {
                ExactTextAnchorSync.findExactOffsetFromLiveCue(lastObservedEmbCue.text, lastObservedEmbCue.startMs, ref)
            }
            if (immediateMatch != null) {
                firstEmbeddedAnchor = immediateMatch
                exactEmbeddedLocked = true
                playerManager.setSubtitleOffset(immediateMatch.offsetMs)
                publishMergedSubtitlesToServer()
                _session.value = _session.value.copy(
                    syncStatus = SubtitleSyncStatus.EMBEDDED,
                    syncConfidence = immediateMatch.similarity,
                    syncDetail = String.format(Locale.US, "Точная сцепка с контейнером: %+d мс", immediateMatch.offsetMs)
                )
            }
        }

        // Background gap-fill for any Extended-Cut scenes missing from a grafted human fansub (preserves 99% human fansub!)
        if (semanticContainerGrafted && missingExtendedCutEnCues.size in 1..90) {
            val missingSnapshot = missingExtendedCutEnCues
            val gapCacheKey = "${effectiveMovie.imdbId ?: candidate.infoHash}_${primaryLang}_${secondaryLang}_extcut_gaps"
            streamingScope.launch(Dispatchers.IO) {
                runCatching {
                    val gapTranslated = subtitleTranslator.translateCues(
                        cues = missingSnapshot,
                        sourceLang = primaryLang,
                        targetLang = secondaryLang,
                        cacheKey = gapCacheKey
                    )
                    if (gapTranslated.isNotEmpty()) {
                        val cur = _session.value
                        val mergedZh = (cur.zhCues + gapTranslated)
                            .sortedBy { it.startMs }
                            .mapIndexed { idx, c -> c.copy(index = idx + 1) }
                        _session.value = cur.copy(zhCues = mergedZh)
                        publishMergedSubtitlesToServer()
                    }
                }
            }
        }

        // Delayed +18s Container Prefix Re-Scan for MKVs with long silent studio/action intros:
        // once 60-150 MB of the MKV is cached on disk, extract 20+ embedded dialogue anchors and lock fansub to 0 ms!
        if (!exactEmbeddedLocked && !enAnchored && !zhAnchored && (finalEnCues.isNotEmpty() || finalZhCues.isNotEmpty())) {
            delayedPrefixScanJob?.cancel()
            delayedPrefixScanJob = streamingScope.launch {
                try {
                    delay(18_000L)
                    if (exactEmbeddedLocked || userManuallyAdjustedSubOffset) return@launch
                    val info = torrentStreamEngine.getActiveFileInfo() ?: return@launch
                    val prefixBytes = torrentStreamEngine.getContiguousVerifiedPrefixBytes()
                    if (prefixBytes < 4 * 1024 * 1024L) return@launch
                    val lateExtracted = withContext(Dispatchers.IO) {
                        ContainerSubtitleExtractor.extractEmbeddedPrefixTracks(info.first, prefixBytes, info.second)
                    }
                    val primaryLangCode = settings.value.primarySubtitleLang
                    val lateEn = lateExtracted.firstOrNull { it.language == primaryLangCode && !it.isForced && it.cues.size >= 3 }
                        ?: return@launch
                    val curSess = _session.value
                    val refEn = rawUnwarpedEnCues.ifEmpty { curSess.enCues }
                    if (refEn.isEmpty()) return@launch
                    val sol = withContext(Dispatchers.Default) {
                        SemanticFansubAligner.solveSemanticTransform(lateEn.cues, refEn)
                    } ?: return@launch
                    if (exactEmbeddedLocked || userManuallyAdjustedSubOffset) return@launch
                    exactEmbeddedLocked = true
                    audioSyncJob?.cancel()
                    val mappedEn = SubtitleSyncEngine.applySync(refEn, sol.baseOffsetMs, sol.rate)
                    val baseZh = rawUnwarpedZhCues.ifEmpty { curSess.zhCues }
                    val mappedZh = if (baseZh.isNotEmpty()) {
                        SubtitleSyncEngine.applySync(baseZh, sol.baseOffsetMs, sol.rate)
                    } else curSess.zhCues
                    playerManager.setSubtitleOffset(0L)
                    applySubtitlesToSessionAndServer(
                        selectedEnId = curSess.selectedEnTrackId,
                        selectedZhId = curSess.selectedZhTrackId,
                        enCues = mappedEn,
                        zhCues = mappedZh,
                        status = SubtitleSyncStatus.EMBEDDED,
                        confidence = sol.confidence,
                        detail = String.format(
                            Locale.US,
                            "Фансаб сцеплен с MKV-контейнером (%d якорей, %+d мс, FPS×%.4f)",
                            sol.inlierCount,
                            sol.baseOffsetMs,
                            sol.rate
                        ),
                        appliedFpsRate = sol.rate
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Non-fatal background refinement
                }
            }
        }

        // If external subtitles are NOT anchored by container/moviehash, automatically monitor & fine-tune
        // their timing against the movie's real decoded speech audio envelope (with 2-pass confirmation)!
        if (!enAnchored && !zhAnchored && !exactEmbeddedLocked && (finalEnCues.isNotEmpty() || finalZhCues.isNotEmpty())) {
            audioSyncJob?.cancel()
            audioSyncJob = streamingScope.launch {
                try {
                    autoSyncExternalSubtitlesToMovieAudio()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Never allow background speech sync to interrupt movie playback
                }
            }
        }
    }

    fun selectSubtitleTrack(language: String, track: SubtitleTrack) {
        viewModelScope.launch {
            val curSettings = settings.value
            val primaryLang = curSettings.primarySubtitleLang
            val secondaryLang = curSettings.secondarySubtitleLang
            val isPrimarySlot = language == "primary" || language.equals(primaryLang, ignoreCase = true) ||
                (language == "en" && primaryLang == "en")
            val primaryBadge = primaryLang.uppercase(Locale.ROOT)
            val secondaryBadge = secondaryLang.uppercase(Locale.ROOT)
            if (track.source == SubtitleSource.EMBEDDED) {
                playerManager.selectEmbeddedSubtitleTrack(track.id)
                if (isPrimarySlot) {
                    _session.value = _session.value.copy(
                        selectedEnTrackId = track.id,
                        enCues = emptyList(),
                        syncStatus = SubtitleSyncStatus.EMBEDDED,
                        syncDetail = "Embedded $primaryBadge: ${track.title}"
                    )
                } else {
                    _session.value = _session.value.copy(
                        selectedZhTrackId = track.id,
                        zhCues = emptyList(),
                        syncStatus = SubtitleSyncStatus.EMBEDDED,
                        syncDetail = "Embedded $secondaryBadge: ${track.title}"
                    )
                }
                publishMergedSubtitlesToServer()
                return@launch
            }

            _session.value = _session.value.copy(syncStatus = SubtitleSyncStatus.SEARCHING)
            val parsed = subtitleSearchEngine.downloadAndParseTrack(track, settings.value.toSubtitleApiKeys())
            if (parsed.cues.isEmpty()) {
                _session.value = _session.value.copy(
                    syncStatus = SubtitleSyncStatus.MANUAL,
                    syncDetail = "Could not load cues for ${track.title}"
                )
                return@launch
            }

            val current = _session.value
            val videoFps = playerManager.playerState.value.videoFrameRate.takeIf { it > 10f }
            val fpsStretch = if (!parsed.movieHashMatched) {
                SubtitleSyncEngine.computeAnalyticalFpsRate(parsed.fps, videoFps)
            } else null
            val normalizedCues = if (fpsStretch != null) {
                SubtitleSyncEngine.applySync(parsed.cues, 0L, fpsStretch)
            } else {
                parsed.cues
            }

            userManuallyAdjustedSubOffset = false
            playerManager.setSubtitleOffset(0L)

            var nextEn = current.enCues
            var nextZh = current.zhCues
            var nextDetail = "Selected: ${track.title}"
            var nextStatus = SubtitleSyncStatus.MANUAL

            if (isPrimarySlot) {
                nextEn = normalizedCues
                if (nextZh.isNotEmpty()) {
                    val sync = withContext(Dispatchers.Default) { SubtitleSyncEngine.align(nextEn, nextZh) }
                    if (sync.confidence >= 0.35) {
                        nextZh = sync.alignedCues
                        nextStatus = SubtitleSyncStatus.AUTO_SYNCED
                        nextDetail = "$secondaryBadge aligned to ${track.title} (${(sync.confidence * 100).toInt()}%)"
                    }
                }
            } else {
                val useBilingualZhSplit = primaryLang == "en" && secondaryLang == "zh"
                val split = if (useBilingualZhSplit) BilingualCueSplitter.splitOrCleanChineseTrack(normalizedCues) else null
                nextZh = split?.zhCues ?: normalizedCues
                if (split != null && split.isBilingualSource && split.enCues.isNotEmpty()) {
                    var biEn = split.enCues
                    var biZh = split.zhCues
                    if (current.enCues.size >= 140) {
                        val (_, fixedF1) = withContext(Dispatchers.Default) {
                            SubtitleSyncEngine.computeFixedRateBestOverlap(current.enCues, biEn, maxOffsetMs = 1_500L)
                        }
                        if (fixedF1 < 0.55) {
                            val sync = withContext(Dispatchers.Default) { SubtitleSyncEngine.align(current.enCues, biEn) }
                            if (sync.confidence >= 0.45 && (abs(sync.offsetMs) >= 300L || sync.rate != 1.0)) {
                                biEn = sync.alignedCues
                                biZh = SubtitleSyncEngine.applySync(biZh, sync.offsetMs, sync.rate)
                            }
                        }
                    }
                    nextEn = biEn
                    nextZh = biZh
                    nextStatus = SubtitleSyncStatus.BILINGUAL_MATCHED
                    nextDetail = "Bilingual EN + ZH track (0 ms drift)"
                } else if (nextEn.isNotEmpty()) {
                    val sync = withContext(Dispatchers.Default) { SubtitleSyncEngine.align(nextEn, nextZh) }
                    if (sync.confidence >= 0.32) {
                        nextZh = sync.alignedCues
                        nextStatus = SubtitleSyncStatus.AUTO_SYNCED
                        nextDetail = "$secondaryBadge aligned to $primaryBadge (${(sync.confidence * 100).toInt()}%)"
                    }
                }
            }

            if (nextEn.isNotEmpty() && nextZh.isNotEmpty()) {
                val stabilized = withContext(Dispatchers.Default) {
                    val cleanEn = SubtitleTimingStabilizer.stabilizeReadability(nextEn, minDisplayMs = 900L)
                    val lockedZh = SubtitleTimingStabilizer.alignPiecewiseAndSnapSecondaryToAnchor(
                        anchorEnCues = cleanEn,
                        secondaryZhCues = nextZh,
                        minDisplayMs = 1_150L
                    )
                    cleanEn to lockedZh
                }
                nextEn = stabilized.first
                nextZh = stabilized.second
            } else if (nextZh.isNotEmpty()) {
                nextZh = withContext(Dispatchers.Default) {
                    SubtitleTimingStabilizer.stabilizeReadability(nextZh, minDisplayMs = 1_150L)
                }
            } else if (nextEn.isNotEmpty()) {
                nextEn = withContext(Dispatchers.Default) {
                    SubtitleTimingStabilizer.stabilizeReadability(nextEn, minDisplayMs = 900L)
                }
            }

            val appliedTrackRate = fpsStretch ?: 1.0
            rawUnwarpedEnCues = if (appliedTrackRate != 1.0 && nextEn.isNotEmpty()) {
                SubtitleSyncEngine.applySync(nextEn, 0L, 1.0 / appliedTrackRate)
            } else nextEn
            rawUnwarpedZhCues = if (appliedTrackRate != 1.0 && nextZh.isNotEmpty()) {
                SubtitleSyncEngine.applySync(nextZh, 0L, 1.0 / appliedTrackRate)
            } else nextZh

            applySubtitlesToSessionAndServer(
                selectedEnId = if (isPrimarySlot) parsed.id else current.selectedEnTrackId,
                selectedZhId = if (!isPrimarySlot) parsed.id else current.selectedZhTrackId,
                enCues = nextEn,
                zhCues = nextZh,
                status = nextStatus,
                confidence = current.syncConfidence,
                detail = nextDetail,
                appliedFpsRate = appliedTrackRate,
                detectedSubFps = parsed.fps
            )
        }
    }

    fun triggerManualTranslationFallback() {
        val current = _session.value
        val sourceEn = current.enCues
        val sourceZh = current.zhCues
        if (sourceEn.isEmpty() && sourceZh.isEmpty()) return

        viewModelScope.launch {
            val curSettings = settings.value
            val primaryLang = curSettings.primarySubtitleLang
            val secondaryLang = curSettings.secondarySubtitleLang
            val pBadge = primaryLang.uppercase(Locale.ROOT)
            val sBadge = secondaryLang.uppercase(Locale.ROOT)
            _session.value = _session.value.copy(isTranslating = true, syncDetail = "Translating $pBadge ↔ $sBadge…")
            val keyBase = current.movie?.imdbId ?: current.candidate?.infoHash ?: "manual"
            if (sourceEn.isNotEmpty()) {
                val translatedSecondary = subtitleTranslator.translateCues(
                    sourceEn,
                    primaryLang,
                    secondaryLang,
                    "${keyBase}_${primaryLang}_${secondaryLang}_manual"
                )
                applySubtitlesToSessionAndServer(
                    selectedEnId = current.selectedEnTrackId,
                    selectedZhId = "translated_$secondaryLang",
                    enCues = sourceEn,
                    zhCues = translatedSecondary,
                    status = SubtitleSyncStatus.TRANSLATED,
                    confidence = 1.0,
                    detail = "100% synced translation $pBadge → $sBadge"
                )
            } else {
                val translatedPrimary = subtitleTranslator.translateCues(
                    sourceZh,
                    secondaryLang,
                    primaryLang,
                    "${keyBase}_${secondaryLang}_${primaryLang}_manual"
                )
                applySubtitlesToSessionAndServer(
                    selectedEnId = "translated_$primaryLang",
                    selectedZhId = current.selectedZhTrackId,
                    enCues = translatedPrimary,
                    zhCues = sourceZh,
                    status = SubtitleSyncStatus.TRANSLATED,
                    confidence = 1.0,
                    detail = "100% synced translation $sBadge → $pBadge"
                )
            }
        }
    }

    private suspend fun autoSyncExternalSubtitlesToMovieAudio() {
        // Patiently monitor up to ~12 minutes with strict 2-pass confirmation & anti-jump hysteresis:
        // - Works cleanly on quiet -35 dBFS 5.1 Hollywood mixes and stereo WEBRips alike,
        // - Requires >= 5 spoken dialogue cues inside observed audio + 2 consecutive agreeing passes (+-300ms & same rate),
        // - Once locked, NEVER jitters or jumps randomly; only updates later if >= 110s of speech proves a 25 <-> 23.976 FPS drift
        //   or a dramatically sharper dialogue scene (+0.14 confidence) improves an early weak lock.
        var attempts = 0
        var pendingCandidateOffsetMs: Long? = null
        var pendingCandidateRate: Double? = null
        var bestAppliedConfidence = 0.0
        var hasAppliedAudioLock = false

        while (attempts < 240 && currentCoroutineContext().isActive && !exactEmbeddedLocked) {
            delay(2_500L)
            attempts++
            if (exactEmbeddedLocked || userManuallyAdjustedSubOffset) return

            val bins = playerManager.snapshotVoiceActivityBins()
            if (bins.size < 150) {
                if (!hasAppliedAudioLock && bins.isNotEmpty()) {
                    _session.value = _session.value.copy(
                        audioSyncLiveNote = "Фоновый контроль речи: слушаем диалоги (${bins.size / 10}с / 15с)…"
                    )
                }
                continue
            }

            val sessSnap = _session.value
            val unwarpedRef = rawUnwarpedEnCues.ifEmpty { rawUnwarpedZhCues }
                .ifEmpty { sessSnap.enCues.ifEmpty { sessSnap.zhCues } }
            if (unwarpedRef.isEmpty()) return

            val currentRate = sessSnap.appliedFpsRate
            val estimate = withContext(Dispatchers.Default) {
                AudioVadSyncEngine.estimateOffsetAndRateAgainstAudio(
                    voiceEnergyByBin = bins,
                    rawUnwarpedCues = unwarpedRef,
                    baseRate = currentRate,
                    allowFpsRateSolve = true,
                    minObservedDialogueCues = 5
                )
            }
            if (estimate == null || estimate.confidence < 0.36) {
                if (!hasAppliedAudioLock) {
                    _session.value = _session.value.copy(
                        audioSyncLiveNote = "Слушаем речь актёров (${bins.size / 10}с звука, ждём отчётливый диалог)…"
                    )
                }
                continue
            }

            val prevPendingOffset = pendingCandidateOffsetMs
            val prevPendingRate = pendingCandidateRate
            val samePendingRate = prevPendingRate != null && abs(estimate.rate - prevPendingRate) < 0.002
            val confirmedByTwoPasses = prevPendingOffset != null &&
                samePendingRate &&
                abs(estimate.offsetMs - prevPendingOffset) <= 300L
            val ultraHighSingleLock = abs(estimate.rate - currentRate) < 0.002 &&
                estimate.confidence >= 0.60 &&
                estimate.matchedDialogueCues >= 8

            pendingCandidateOffsetMs = estimate.offsetMs
            pendingCandidateRate = estimate.rate

            if (!confirmedByTwoPasses && !ultraHighSingleLock) {
                continue
            }

            val rateChanged = abs(estimate.rate - currentRate) >= 0.005
            val currentOffset = playerManager.playerState.value.subtitleOffsetMs
            val resolvedOffset = if (abs(estimate.offsetMs) < 240L) 0L else estimate.offsetMs

            // Anti-jump hysteresis: once locked at the right framerate, don't nudge offset unless confidence jumps by >= +14%
            // and the shift differs by >= 450ms!
            if (hasAppliedAudioLock && !rateChanged) {
                if (estimate.confidence < bestAppliedConfidence + 0.14 || abs(resolvedOffset - currentOffset) < 450L) {
                    continue
                }
            }

            hasAppliedAudioLock = true
            bestAppliedConfidence = maxOf(bestAppliedConfidence, estimate.confidence)

            if (rateChanged && (rawUnwarpedEnCues.isNotEmpty() || rawUnwarpedZhCues.isNotEmpty())) {
                val nextEn = if (rawUnwarpedEnCues.isNotEmpty()) {
                    SubtitleSyncEngine.applySync(rawUnwarpedEnCues, 0L, estimate.rate)
                } else sessSnap.enCues
                val nextZh = if (rawUnwarpedZhCues.isNotEmpty()) {
                    SubtitleSyncEngine.applySync(rawUnwarpedZhCues, 0L, estimate.rate)
                } else sessSnap.zhCues
                playerManager.setSubtitleOffset(resolvedOffset)
                val note = String.format(
                    Locale.US,
                    "Подогнано по голосу: %+d мс, FPS×%.4f (%d реплик, %d%%)",
                    resolvedOffset,
                    estimate.rate,
                    estimate.matchedDialogueCues,
                    (estimate.confidence * 100).toInt()
                )
                applySubtitlesToSessionAndServer(
                    selectedEnId = sessSnap.selectedEnTrackId,
                    selectedZhId = sessSnap.selectedZhTrackId,
                    enCues = nextEn,
                    zhCues = nextZh,
                    status = SubtitleSyncStatus.AUDIO_SYNCED,
                    confidence = estimate.confidence,
                    detail = note,
                    appliedFpsRate = estimate.rate,
                    detectedSubFps = sessSnap.detectedSubFps
                )
                _session.value = _session.value.copy(audioSyncLiveNote = note)
                return
            }

            if (abs(resolvedOffset - currentOffset) >= 240L) {
                playerManager.setSubtitleOffset(resolvedOffset)
                publishMergedSubtitlesToServer()
                notifyCompanionSubtitlesReloadIfConnected()
            }
            val note = String.format(
                Locale.US,
                "Подогнано по голосу актёров: %+d мс (%d реплик, %dс звука, %d%%)",
                resolvedOffset,
                estimate.matchedDialogueCues,
                estimate.analyzedSeconds,
                (estimate.confidence * 100).toInt()
            )
            _session.value = _session.value.copy(
                syncStatus = if (resolvedOffset == 0L && sessSnap.syncStatus == SubtitleSyncStatus.BILINGUAL_MATCHED) {
                    SubtitleSyncStatus.BILINGUAL_MATCHED
                } else {
                    SubtitleSyncStatus.AUDIO_SYNCED
                },
                syncConfidence = estimate.confidence,
                syncDetail = note,
                audioSyncLiveNote = note
            )
            if (estimate.confidence >= 0.66 && bins.size >= 1_200) return
        }
    }

    fun triggerAudioSpeechAutoSync() {
        viewModelScope.launch {
            val bins = playerManager.snapshotVoiceActivityBins()
            val sessSnap = _session.value
            val unwarpedRef = rawUnwarpedEnCues.ifEmpty { rawUnwarpedZhCues }
                .ifEmpty { sessSnap.enCues.ifEmpty { sessSnap.zhCues } }
            if (unwarpedRef.isEmpty()) {
                _session.value = _session.value.copy(syncDetail = "Сначала выберите внешнюю дорожку субтитров")
                return@launch
            }
            if (bins.size < 140) {
                val msg = "Слушаем речь актёров (${bins.size / 10}с / 15с) — нажмите через пару секунд диалога"
                _session.value = _session.value.copy(syncDetail = msg, audioSyncLiveNote = msg)
                return@launch
            }
            val estimate = withContext(Dispatchers.Default) {
                AudioVadSyncEngine.estimateOffsetAndRateAgainstAudio(
                    voiceEnergyByBin = bins,
                    rawUnwarpedCues = unwarpedRef,
                    baseRate = sessSnap.appliedFpsRate,
                    allowFpsRateSolve = true
                )
            }
            if (estimate == null) {
                val msg = "Мало отчётливой речи на этом участке (${bins.size / 10}с) — проиграйте сцену с разговором 15с"
                _session.value = _session.value.copy(syncDetail = msg, audioSyncLiveNote = msg)
                return@launch
            }

            val rateChanged = abs(estimate.rate - sessSnap.appliedFpsRate) >= 0.005
            playerManager.setSubtitleOffset(estimate.offsetMs)
            val msg = String.format(
                Locale.US,
                "Подогнано по звуку: %+d мс, FPS×%.4f (точность %d%%)",
                estimate.offsetMs,
                estimate.rate,
                (estimate.confidence * 100).toInt()
            )
            if (rateChanged && (rawUnwarpedEnCues.isNotEmpty() || rawUnwarpedZhCues.isNotEmpty())) {
                val nextEn = if (rawUnwarpedEnCues.isNotEmpty()) {
                    SubtitleSyncEngine.applySync(rawUnwarpedEnCues, 0L, estimate.rate)
                } else sessSnap.enCues
                val nextZh = if (rawUnwarpedZhCues.isNotEmpty()) {
                    SubtitleSyncEngine.applySync(rawUnwarpedZhCues, 0L, estimate.rate)
                } else sessSnap.zhCues
                applySubtitlesToSessionAndServer(
                    selectedEnId = sessSnap.selectedEnTrackId,
                    selectedZhId = sessSnap.selectedZhTrackId,
                    enCues = nextEn,
                    zhCues = nextZh,
                    status = SubtitleSyncStatus.AUDIO_SYNCED,
                    confidence = estimate.confidence,
                    detail = msg,
                    appliedFpsRate = estimate.rate,
                    detectedSubFps = sessSnap.detectedSubFps
                )
                _session.value = _session.value.copy(audioSyncLiveNote = msg)
            } else {
                publishMergedSubtitlesToServer()
                notifyCompanionSubtitlesReloadIfConnected()
                _session.value = _session.value.copy(
                    syncStatus = SubtitleSyncStatus.AUDIO_SYNCED,
                    syncConfidence = estimate.confidence,
                    syncDetail = msg,
                    audioSyncLiveNote = msg
                )
            }
        }
    }

    /**
     * Manual 1-tap framerate speed calibration from pure 1.0x unwarped cues:
     * - `1.0`: native subtitle timestamps (no stretch)
     * - `RATE_25_TO_23976` (`1.042708`): slows rushing 25fps PAL subtitles onto a 23.976fps movie
     * - `RATE_23976_TO_25` (`0.959040`): speeds up lagging 23.976fps subtitles onto a 25fps PAL movie
     */
    fun applyManualFpsRate(targetRate: Double) {
        val sess = _session.value
        val baseEn = rawUnwarpedEnCues.ifEmpty {
            if (sess.appliedFpsRate != 1.0 && sess.enCues.isNotEmpty()) {
                SubtitleSyncEngine.applySync(sess.enCues, 0L, 1.0 / sess.appliedFpsRate)
            } else sess.enCues
        }
        val baseZh = rawUnwarpedZhCues.ifEmpty {
            if (sess.appliedFpsRate != 1.0 && sess.zhCues.isNotEmpty()) {
                SubtitleSyncEngine.applySync(sess.zhCues, 0L, 1.0 / sess.appliedFpsRate)
            } else sess.zhCues
        }
        if (baseEn.isEmpty() && baseZh.isEmpty()) return
        rawUnwarpedEnCues = baseEn
        rawUnwarpedZhCues = baseZh

        userManuallyAdjustedSubOffset = abs(targetRate - 1.0) > 0.001
        val nextEn = if (abs(targetRate - 1.0) < 0.0005) baseEn else SubtitleSyncEngine.applySync(baseEn, 0L, targetRate)
        val nextZh = if (abs(targetRate - 1.0) < 0.0005) baseZh else SubtitleSyncEngine.applySync(baseZh, 0L, targetRate)
        val label = when {
            abs(targetRate - SubtitleSyncEngine.RATE_25_TO_23976) < 0.003 -> "Замедлены 25→23.976 fps (×1.0427)"
            abs(targetRate - SubtitleSyncEngine.RATE_23976_TO_25) < 0.003 -> "Ускорены 23.976→25 fps (×0.9590)"
            else -> "Родная скорость 1.0× (без сжатия FPS)"
        }
        applySubtitlesToSessionAndServer(
            selectedEnId = sess.selectedEnTrackId,
            selectedZhId = sess.selectedZhTrackId,
            enCues = nextEn,
            zhCues = nextZh,
            status = SubtitleSyncStatus.MANUAL,
            confidence = sess.syncConfidence,
            detail = label,
            appliedFpsRate = targetRate,
            detectedSubFps = sess.detectedSubFps
        )
    }

    fun nudgeZhExtraOffset(deltaMs: Long) {
        playerManager.nudgeZhExtraOffset(deltaMs)
        if (_castState.value.isLiveBurnInActive) triggerProjectorHud(3_200L)
        publishMergedSubtitlesToServer()
        notifyCompanionSubtitlesReloadIfConnected()
    }

    fun resetZhExtraOffset() {
        playerManager.setZhExtraOffset(0L)
        if (_castState.value.isLiveBurnInActive) triggerProjectorHud(3_200L)
        publishMergedSubtitlesToServer()
        notifyCompanionSubtitlesReloadIfConnected()
    }

    fun resetSubtitleOffset() {
        userManuallyAdjustedSubOffset = false
        playerManager.setSubtitleOffset(0L)
        if (_castState.value.isLiveBurnInActive) triggerProjectorHud(3_200L)
        publishMergedSubtitlesToServer()
        val activeCast = _castState.value
        if (activeCast.activeMode == CastMode.COMPANION && activeCast.connectedDevice != null) {
            viewModelScope.launch {
                companionDiscovery.sendCommand(
                    activeCast.connectedDevice,
                    CompanionControlCommand(action = "sub_offset", subtitleOffsetMs = 0L)
                )
            }
        }
    }

    fun nudgeSubtitleOffset(deltaMs: Long) {
        userManuallyAdjustedSubOffset = true
        playerManager.nudgeSubtitleOffset(deltaMs)
        if (_castState.value.isLiveBurnInActive) triggerProjectorHud(3_200L)
        publishMergedSubtitlesToServer()
        val activeCast = _castState.value
        if (activeCast.activeMode == CastMode.COMPANION && activeCast.connectedDevice != null) {
            val newOffset = playerManager.playerState.value.subtitleOffsetMs
            viewModelScope.launch {
                companionDiscovery.sendCommand(
                    activeCast.connectedDevice,
                    CompanionControlCommand(action = "sub_offset", subtitleOffsetMs = newOffset)
                )
            }
        }
    }

    private fun applySubtitlesToSessionAndServer(
        selectedEnId: String?,
        selectedZhId: String?,
        enCues: List<SubtitleCue>,
        zhCues: List<SubtitleCue>,
        status: SubtitleSyncStatus,
        confidence: Double?,
        detail: String,
        appliedFpsRate: Double = _session.value.appliedFpsRate,
        detectedSubFps: Double? = _session.value.detectedSubFps
    ) {
        _session.value = _session.value.copy(
            selectedEnTrackId = selectedEnId,
            selectedZhTrackId = selectedZhId,
            enCues = enCues,
            zhCues = zhCues,
            syncStatus = status,
            syncConfidence = confidence,
            syncDetail = detail,
            isTranslating = false,
            appliedFpsRate = appliedFpsRate,
            detectedSubFps = detectedSubFps
        )
        publishMergedSubtitlesToServer()
        notifyCompanionSubtitlesReloadIfConnected()
    }

    private fun notifyCompanionSubtitlesReloadIfConnected() {
        val activeCast = _castState.value
        val device = activeCast.connectedDevice ?: return
        if (activeCast.activeMode != CastMode.COMPANION) return
        viewModelScope.launch {
            val lanIp = NetworkUtils.getLocalLanIpForPeer(device.host)
            val port = localMediaServer.boundPort()
            val prefix = localMediaServer.pathPrefix()
            companionDiscovery.sendCommand(
                device,
                CompanionControlCommand(
                    action = "reload_subs",
                    enSubUrl = "http://$lanIp:$port$prefix/subs/en.srt",
                    zhSubUrl = "http://$lanIp:$port$prefix/subs/zh.srt",
                    subtitleOffsetMs = 0L
                )
            )
        }
    }

    private fun publishMergedSubtitlesToServer() {
        publishSubsJob?.cancel()
        publishSubsJob = streamingScope.launch(Dispatchers.Default) {
            runCatching { publishMergedSubtitlesToServerNow() }
        }
    }

    private suspend fun publishMergedSubtitlesToServerNow() = withContext(Dispatchers.Default) {
        val current = _session.value
        val pState = playerManager.playerState.value
        val offset = pState.subtitleOffsetMs
        val zhOffset = offset + pState.zhExtraOffsetMs
        val shiftedEn = if (offset == 0L) current.enCues else SubtitleSyncEngine.applySync(current.enCues, offset, 1.0)
        val shiftedZh = if (zhOffset == 0L) current.zhCues else SubtitleSyncEngine.applySync(current.zhCues, zhOffset, 1.0)

        val frames = DualSubtitleMerger.merge(shiftedEn, shiftedZh)
        val dualSrt = DualSubtitleMerger.exportDualSrt(frames)
        val enSrt = DualSubtitleMerger.exportSingleSrt(shiftedEn)
        val zhSrt = DualSubtitleMerger.exportSingleSrt(shiftedZh)
        localMediaServer.updateSubtitles(dualSrt, enSrt, zhSrt)
    }

    // endregion

    // region Projector Casting (4 Modes)

    fun refreshWebTvUrl() {
        val lanIp = NetworkUtils.getLocalLanIpAddress()
        _castState.value = _castState.value.copy(
            webTvUrl = "http://$lanIp:${LocalMediaServer.DEFAULT_PORT}${localMediaServer.pathPrefix()}/tv"
        )
    }

    fun scanDlnaDevices() {
        viewModelScope.launch {
            _castState.value = _castState.value.copy(isScanningDlna = true, castStatusMessage = null)
            val prevHosts = _castState.value.dlnaDevices.map { it.host }.distinct()
            val discovered = dlnaController.discoverRenderers(knownHostsHint = prevHosts)
            // Prefer freshly discovered endpoints for the same (host, name) so ephemeral DLNA ports (e.g. 奇异果TV)
            // that change after a Stop/restart immediately replace stale endpoints instead of leaving dead entries!
            val merged = (discovered + _castState.value.dlnaDevices)
                .distinctBy { "${it.host}|${it.name.trim().lowercase(Locale.ROOT)}" }
                .distinctBy { "${it.host}:${it.port}" }
            _castState.value = _castState.value.copy(
                dlnaDevices = merged,
                isScanningDlna = false,
                castStatusMessage = if (merged.isEmpty()) "DLNA-устройства не откликнулись — можно ввести IP проектора вручную ниже" else null
            )
        }
    }

    fun connectManualDlnaIp(hostInput: String) {
        val clean = hostInput.trim()
        if (clean.isEmpty()) return
        val host = clean.substringBefore(':')
        val portHint = clean.substringAfter(':', "").toIntOrNull()
        viewModelScope.launch {
            _castState.value = _castState.value.copy(castStatusMessage = "Ищем DLNA-приёмники (奇异果TV / QuickShare) на $host…")
            val probedList = dlnaController.probeDirectRenderers(host, portHint)
            if (probedList.isEmpty()) {
                _castState.value = _castState.value.copy(
                    castStatusMessage = "На $host не найден DLNA/QuickShare (проверены UDP 1900 и порты ${portHint ?: "39620/38400/49152"})"
                )
            } else {
                val merged = (probedList + _castState.value.dlnaDevices)
                    .distinctBy { "${it.host}|${it.name.trim().lowercase(Locale.ROOT)}" }
                    .distinctBy { "${it.host}:${it.port}" }
                _castState.value = _castState.value.copy(dlnaDevices = merged)
                // Prefer 奇异果TV / WMP if multiple renderers found on the same projector IP
                val preferred = probedList.firstOrNull { !it.name.contains("QuickShare", ignoreCase = true) }
                    ?: probedList.first()
                castToDlna(preferred)
            }
        }
    }

    fun setDlnaBurnInSubtitles(enabled: Boolean) {
        _castState.value = _castState.value.copy(dlnaBurnInSubtitles = enabled)
    }

    fun setDlnaPrefer1080p(enabled: Boolean) {
        _castState.value = _castState.value.copy(dlnaPrefer1080p = enabled)
    }

    /**
     * Cleanly recovers from any ExoPlayer / MediaCodec / DLNA runtime error without requiring an app force-stop.
     */
    fun restartCurrentStream() {
        val sess = _session.value
        val savedPos = playerManager.playerState.value.positionMs
        val prevDevice = _castState.value.connectedDevice
        val wasCastingDlna = _castState.value.activeMode == CastMode.DLNA && prevDevice != null

        streamingScope.launch {
            app.stopLiveBurnInSession(reattachPhoneView = true)
            _session.value = _session.value.copy(streamError = null)
            val streamUrl = sess.streamUrl
            if (!streamUrl.isNullOrBlank()) {
                playerManager.stopAndClearError()
                playerManager.openMedia(streamUrl, autoPlay = true, resetTrackSelection = false)
                if (savedPos > 0L) {
                    playerManager.seekTo(savedPos)
                }
                if (wasCastingDlna && prevDevice != null) {
                    delay(450L)
                    castToDlna(prevDevice)
                }
            } else if (sess.movie != null && sess.candidate != null) {
                playCandidate(sess.movie, sess.candidate, explicitResumePositionMs = savedPos)
            }
        }
    }

    private fun stopLiveBurnInSession(reattachPhoneView: Boolean = true) =
        app.stopLiveBurnInSession(reattachPhoneView = reattachPhoneView)

    fun castToDlna(device: ProjectorDevice) {
        streamingScope.launch {
            val currentSession = _session.value
            if (currentSession.movie == null && currentSession.directRemoteUrl == null) {
                _castState.value = _castState.value.copy(
                    castStatusMessage = "Сначала включите фильм, а затем нажмите «Отправить» на ${device.name}"
                )
                return@launch
            }

            // If switching from another DLNA renderer (e.g. QuickShare -> 奇异果TV), stop the previous renderer cleanly
            val prevDevice = _castState.value.connectedDevice
            if (prevDevice != null && prevDevice.id != device.id && _castState.value.activeMode == CastMode.DLNA) {
                runCatching { dlnaController.stop(prevDevice) }
            }

            // Strict surface teardown FIRST (detach synchronously from MediaCodec BEFORE releasing Surface!)
            val willUseBurnIn = _castState.value.dlnaBurnInSubtitles
            stopLiveBurnInSession(reattachPhoneView = !willUseBurnIn)
            localMediaServer.start()

            // If P2P torrent is still fetching metadata or downloading its very first chunk, wait up to 25s
            // (skip for direct HTTP/HTTPS or local content:// playback which is immediately ready!)
            val isDirectOrLocalStream = currentSession.directRemoteUrl != null ||
                currentSession.streamUrl?.startsWith("content://", ignoreCase = true) == true ||
                currentSession.streamUrl?.startsWith("file://", ignoreCase = true) == true
            if (!isDirectOrLocalStream) {
                val readyDeadline = System.currentTimeMillis() + 25_000L
                while (System.currentTimeMillis() < readyDeadline && isActive) {
                    val info = torrentStreamEngine.getActiveFileInfo()
                    val firstChunkLen = info?.second?.coerceAtMost(64 * 1024L)?.toInt() ?: 0
                    val readyOnDisk = info != null &&
                        info.first.exists() &&
                        firstChunkLen > 0 &&
                        torrentStreamEngine.hasByteRange(0L, firstChunkLen) &&
                        info.first.length() >= firstChunkLen
                    if (readyOnDisk) break

                    _castState.value = _castState.value.copy(
                        castStatusMessage = "Ждём первые куски фильма перед отправкой на ${device.name}…"
                    )
                    delay(450L)
                }

                val finalInfo = torrentStreamEngine.getActiveFileInfo()
                if (finalInfo == null || !finalInfo.first.exists()) {
                    _castState.value = _castState.value.copy(
                        castStatusMessage = "Торрент ещё не скачал начало видео — дождитесь старта на телефоне и нажмите «Отправить»"
                    )
                    return@launch
                }
            }

            publishMergedSubtitlesToServerNow()
            val lanIp = NetworkUtils.getLocalLanIpForPeer(device.host)
            val port = localMediaServer.boundPort()
            val title = _session.value.movie?.title ?: "DuoCinema"

            // Mode A (Default): Hardware GPU Burn-In (`1080p/720p H.264 + AAC` MPEG-TS `/stream/live.ts`)
            // Guarantees dual EN+ZH subtitles on `奇异果TV投屏` / WMP AND prevents Rockchip `QuickShare` 4K/DDP5.1 crashes!
            if (_castState.value.dlnaBurnInSubtitles) {
                val prefer1080 = _castState.value.dlnaPrefer1080p
                val resLabel = if (prefer1080) "1080p" else "720p"
                _castState.value = _castState.value.copy(
                    castStatusMessage = "Готовим аппаратный поток $resLabel H.264 + AAC со вшитыми EN+ZH сабами для ${device.name}…"
                )
                val pSnap = playerManager.playerState.value
                val initW = pSnap.videoWidth.takeIf { it > 0 } ?: 1920
                val initH = pSnap.videoHeight.takeIf { it > 0 } ?: 1080
                liveBurnInTranscoder.updateVideoSize(initW, initH, pSnap.videoPixelAspect)

                val transcodeSurface = withContext(Dispatchers.IO) {
                    liveBurnInTranscoder.start(
                        initialVideoWidth = initW,
                        initialVideoHeight = initH,
                        initialPositionMs = pSnap.positionMs,
                        preferHighQuality1080p = prefer1080
                    )
                }

                if (transcodeSurface != null) {
                    playerManager.videoSizeTapListener = { w, h, par ->
                        liveBurnInTranscoder.updateVideoSize(w, h, par)
                    }
                    playerManager.videoFramePtsTapListener = { ptsUs ->
                        liveBurnInTranscoder.onVideoFrameAboutToRender(ptsUs)
                    }
                    playerManager.audioPcmTapListener = { slice, ptsUs, enc, sr, ch ->
                        liveBurnInTranscoder.onAudioPcmConsumed(slice, ptsUs, enc, sr, ch)
                    }
                    triggerProjectorHud(5_000L)
                    playerManager.attachTranscodeVideoSurface(
                        surface = transcodeSurface,
                        fallbackMediaUrl = _session.value.streamUrl,
                        resumePositionMs = pSnap.positionMs
                    )

                    // Wait up to 6.5s for the first H.264 IDR keyframe so byte 0 of `/stream/live.ts` is ready immediately!
                    val kfDeadline = System.currentTimeMillis() + 6_500L
                    while (!liveTsStreamHub.hasKeyframeReady() && System.currentTimeMillis() < kfDeadline && isActive) {
                        if (playerManager.playerState.value.error != null) break
                        delay(120L)
                    }

                    if (!liveTsStreamHub.hasKeyframeReady()) {
                        stopLiveBurnInSession(reattachPhoneView = true)
                        _castState.value = _castState.value.copy(
                            castStatusMessage = "Видеодекодер не успел выдать первый кадр — нажмите «Отправить» ещё раз"
                        )
                        return@launch
                    }

                    liveCastSessionCounter += 1L
                    val prefix = localMediaServer.pathPrefix()
                    val liveUrl = "http://$lanIp:$port$prefix/stream/live.ts?sid=$liveCastSessionCounter"
                    _castState.value = _castState.value.copy(
                        castStatusMessage = "Connecting to ${device.name} ($lanIp → ${device.host}, $resLabel dual burn-in)…"
                    )
                    var targetDevice = device
                    var burnResult = dlnaController.castMediaDetailed(
                        device = targetDevice,
                        title = title,
                        mediaUrl = liveUrl,
                        mimeType = "video/mp2t",
                        subtitleUrl = null,
                        durationMs = pSnap.durationMs
                    )
                    // Self-heal if renderer rotated its ephemeral UPnP port or controlUrl after a previous Stop!
                    if (!burnResult.success) {
                        _castState.value = _castState.value.copy(
                            castStatusMessage = "Reconnecting to ${device.name} (refreshing DLNA port)…"
                        )
                        val refreshed = dlnaController.discoverRenderers(knownHostsHint = listOf(device.host))
                        if (refreshed.isNotEmpty()) {
                            val updatedList = (refreshed + _castState.value.dlnaDevices)
                                .distinctBy { "${it.host}|${it.name.trim().lowercase(Locale.ROOT)}" }
                                .distinctBy { "${it.host}:${it.port}" }
                            _castState.value = _castState.value.copy(dlnaDevices = updatedList)
                            val freshMatch = refreshed.firstOrNull {
                                it.host == device.host && it.name.equals(device.name, ignoreCase = true)
                            } ?: refreshed.firstOrNull {
                                it.host == device.host && it.port == device.port
                            }
                            if (freshMatch != null) {
                                targetDevice = freshMatch
                                liveCastSessionCounter += 1L
                                val retryUrl = "http://$lanIp:$port$prefix/stream/live.ts?sid=$liveCastSessionCounter"
                                burnResult = dlnaController.castMediaDetailed(
                                    device = targetDevice,
                                    title = title,
                                    mediaUrl = retryUrl,
                                    mimeType = "video/mp2t",
                                    subtitleUrl = null,
                                    durationMs = pSnap.durationMs
                                )
                            }
                        }
                    }
                    if (burnResult.success) {
                        CinemaStreamingService.start(app, "$title → ${targetDevice.name}")
                        _castState.value = _castState.value.copy(
                            activeMode = CastMode.DLNA,
                            isLiveBurnInActive = true,
                            connectedDevice = targetDevice,
                            remoteIsPlaying = true,
                            castStatusMessage = "Casting $resLabel with burned-in dual subtitles to ${targetDevice.name}"
                        )
                        return@launch
                    } else {
                        stopLiveBurnInSession(reattachPhoneView = true)
                        _castState.value = _castState.value.copy(castStatusMessage = burnResult.message)
                        return@launch
                    }
                }
            }

            // Mode B (Raw file passthrough): sends original MKV/MP4 + external `.srt` headers
            val prefix = localMediaServer.pathPrefix()
            val rawExt = torrentStreamEngine.getActiveFileInfo()?.first?.extension?.lowercase().orEmpty()
            val safeExt = if (rawExt in setOf("mp4", "mkv", "webm", "avi", "mov", "m4v")) rawExt else "mkv"
            val mediaUrl = _session.value.directRemoteUrl ?: "http://$lanIp:$port$prefix/stream/movie.$safeExt"
            val subUrl = "http://$lanIp:$port$prefix/stream/movie.srt"
            val mime = when (safeExt) {
                "mp4", "m4v" -> "video/mp4"
                "webm" -> "video/webm"
                "avi" -> "video/x-msvideo"
                else -> "video/x-matroska"
            }

            _castState.value = _castState.value.copy(castStatusMessage = "Подключаюсь к ${device.name} ($lanIp → ${device.host})…")
            val rawDurationMs = playerManager.playerState.value.durationMs
            val result = dlnaController.castMediaDetailed(device, title, mediaUrl, mime, subUrl, durationMs = rawDurationMs)
            if (result.success) {
                // Stop local ExoPlayer completely so it closes its local HTTP connection and stops competing
                // with the projector for torrent pieces & Wi-Fi/disk I/O!
                playerManager.stopAndClearError()
                CinemaStreamingService.start(app, "$title → ${device.name}")
                _castState.value = _castState.value.copy(
                    activeMode = CastMode.DLNA,
                    isLiveBurnInActive = false,
                    connectedDevice = device,
                    remoteIsPlaying = true,
                    castStatusMessage = result.message
                )
            } else {
                _castState.value = _castState.value.copy(
                    castStatusMessage = result.message
                )
            }
        }
    }

    fun dlnaTogglePlayPause() {
        if (_castState.value.isLiveBurnInActive) {
            onPlayerTogglePlayPause()
            return
        }
        val dev = _castState.value.connectedDevice ?: return
        val currentlyPlaying = _castState.value.remoteIsPlaying
        viewModelScope.launch {
            val ok = if (currentlyPlaying) dlnaController.pause(dev) else dlnaController.play(dev)
            if (ok) {
                _castState.value = _castState.value.copy(remoteIsPlaying = !currentlyPlaying)
            }
        }
    }

    fun dlnaSeek(positionMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        if (_castState.value.isLiveBurnInActive) {
            onPlayerSeekTo(clamped)
            return
        }
        val dev = _castState.value.connectedDevice ?: return
        viewModelScope.launch {
            if (dlnaController.seek(dev, clamped)) {
                _castState.value = _castState.value.copy(remotePositionMs = clamped)
            }
        }
    }

    fun scanCompanionDevices() {
        viewModelScope.launch {
            _castState.value = _castState.value.copy(isScanningCompanion = true)
            val devices = companionDiscovery.discoverReceivers()
            _castState.value = _castState.value.copy(
                companionDevices = devices,
                isScanningCompanion = false
            )
        }
    }

    fun connectManualCompanionIp(hostInput: String) {
        val clean = hostInput.trim()
        if (clean.isEmpty()) return
        val host = clean.substringBefore(':')
        val port = clean.substringAfter(':', "").toIntOrNull() ?: LocalMediaServer.DEFAULT_PORT
        val manualDevice = ProjectorDevice(
            id = "manual_$host",
            name = "DuoCinema ($host)",
            host = host,
            port = port,
            mode = CastMode.COMPANION
        )
        castToCompanion(manualDevice)
    }

    fun castToCompanion(device: ProjectorDevice) {
        viewModelScope.launch {
            localMediaServer.start()
            publishMergedSubtitlesToServerNow()
            val lanIp = NetworkUtils.getLocalLanIpForPeer(device.host)
            val port = localMediaServer.boundPort()
            val prefix = localMediaServer.pathPrefix()
            val title = _session.value.movie?.title ?: "DuoCinema"
            val rawExt = torrentStreamEngine.getActiveFileInfo()?.first?.extension?.lowercase().orEmpty()
            val safeExt = if (rawExt in setOf("mp4", "mkv", "webm", "avi", "mov", "m4v")) rawExt else "mkv"

            val cmd = CompanionControlCommand(
                action = "load",
                streamUrl = _session.value.directRemoteUrl ?: "http://$lanIp:$port$prefix/stream/movie.$safeExt",
                enSubUrl = "http://$lanIp:$port$prefix/subs/en.srt",
                zhSubUrl = "http://$lanIp:$port$prefix/subs/zh.srt",
                title = title,
                positionMs = playerManager.playerState.value.positionMs,
                subtitleOffsetMs = 0L
            )

            _castState.value = _castState.value.copy(castStatusMessage = "Отправляю поток на ${device.name}…")
            val ok = companionDiscovery.sendCommand(device, cmd)
            if (ok) {
                playerManager.pause()
                CinemaStreamingService.start(app, "$title → ${device.name}")
                _castState.value = _castState.value.copy(
                    activeMode = CastMode.COMPANION,
                    connectedDevice = device,
                    remoteIsPlaying = true,
                    remoteSubtitleOffsetMs = 0L,
                    castStatusMessage = "Companion подключён к ${device.name}"
                )
                startCompanionStatePolling(device)
            } else {
                _castState.value = _castState.value.copy(
                    castStatusMessage = "No response from ${device.host}:${device.port}. Check Receiver Mode on TV."
                )
            }
        }
    }

    private fun startCompanionStatePolling(device: ProjectorDevice) {
        companionPollJob?.cancel()
        companionPollJob = viewModelScope.launch {
            while (isActive && _castState.value.activeMode == CastMode.COMPANION) {
                val remote = companionDiscovery.fetchState(device.host, device.port, device.sessionToken)
                if (remote != null) {
                    _castState.value = _castState.value.copy(
                        remotePositionMs = remote.positionMs,
                        remoteIsPlaying = remote.isPlaying,
                        remoteSubtitleOffsetMs = remote.subtitleOffsetMs
                    )
                }
                delay(1_000L)
            }
        }
    }

    fun companionTogglePlayPause() {
        val dev = _castState.value.connectedDevice ?: return
        val nextAction = if (_castState.value.remoteIsPlaying) "pause" else "play"
        viewModelScope.launch {
            if (companionDiscovery.sendCommand(dev, CompanionControlCommand(action = nextAction))) {
                _castState.value = _castState.value.copy(remoteIsPlaying = nextAction == "play")
            }
        }
    }

    fun companionSeek(positionMs: Long) {
        val dev = _castState.value.connectedDevice ?: return
        val clamped = positionMs.coerceAtLeast(0L)
        viewModelScope.launch {
            if (companionDiscovery.sendCommand(dev, CompanionControlCommand(action = "seek", positionMs = clamped))) {
                _castState.value = _castState.value.copy(remotePositionMs = clamped)
            }
        }
    }

    fun companionNudgeOffset(deltaMs: Long) {
        val dev = _castState.value.connectedDevice ?: return
        val nextOffset = (_castState.value.remoteSubtitleOffsetMs + deltaMs).coerceIn(-60_000L, 60_000L)
        viewModelScope.launch {
            if (companionDiscovery.sendCommand(dev, CompanionControlCommand(action = "sub_offset", subtitleOffsetMs = nextOffset))) {
                _castState.value = _castState.value.copy(remoteSubtitleOffsetMs = nextOffset)
            }
        }
    }

    fun startHdmiPresentation(activity: ComponentActivity, displayId: Int? = null): Boolean {
        val started = hdmiPresentationHelper.startPresentation(activity, displayId)
        if (started) {
            _castState.value = _castState.value.copy(
                activeMode = CastMode.HDMI_PRESENTATION,
                castStatusMessage = "Видео и двойные субтитры выведены по HDMI"
            )
        }
        return started
    }

    fun stopHdmiPresentation() {
        hdmiPresentationHelper.stopPresentation()
        _castState.value = _castState.value.copy(
            activeMode = CastMode.PHONE_LOCAL,
            castStatusMessage = null
        )
    }

    fun disconnectCast() {
        companionPollJob?.cancel()
        val prevMode = _castState.value.activeMode
        val prevDevice = _castState.value.connectedDevice
        val wasLiveBurnIn = _castState.value.isLiveBurnInActive
        stopLiveBurnInSession()
        if (prevMode == CastMode.DLNA && prevDevice != null) {
            viewModelScope.launch { runCatching { dlnaController.stop(prevDevice) } }
            if (!wasLiveBurnIn) {
                val resumeUrl = _session.value.streamUrl
                if (!resumeUrl.isNullOrBlank()) {
                    playerManager.openMedia(resumeUrl, autoPlay = true, resetTrackSelection = false)
                    val remotePos = _castState.value.remotePositionMs
                    if (remotePos > 0L) playerManager.seekTo(remotePos)
                }
            }
        }
        if (prevMode == CastMode.HDMI_PRESENTATION) {
            hdmiPresentationHelper.stopPresentation()
        }
        _castState.value = _castState.value.copy(
            activeMode = CastMode.PHONE_LOCAL,
            isLiveBurnInActive = false,
            connectedDevice = null,
            castStatusMessage = null
        )
    }

    /**
     * Ends active streaming/casting completely, saves current playback position to Watch History,
     * stops the foreground service, and immediately deletes all cached torrent video files!
     */
    fun finishStreamingAndClearCache() {
        app.stopAllBackgroundStreaming(purgeTorrentCache = true)
        runCatching { CinemaStreamingService.stop(app) }
        _cacheSizeBytes.value = 0L
        streamingScope.launch(Dispatchers.IO) {
            delay(350L)
            refreshCacheSize()
        }
    }

    // endregion

    // region Companion Receiver Mode

    private fun startReceiverModeLoops() {
        if (receiverLoopsJob?.isActive == true) return
        localMediaServer.start()
        val lanIp = NetworkUtils.getLocalLanIpAddress()
        _receiverState.value = _receiverState.value.copy(
            isActive = true,
            localIp = lanIp,
            port = LocalMediaServer.DEFAULT_PORT
        )

        receiverLoopsJob = viewModelScope.launch {
            // Beacon broadcaster
            launch {
                while (isActive) {
                    val s = settings.value
                    companionDiscovery.broadcastPresence(
                        deviceId = s.deviceId,
                        deviceName = s.deviceName,
                        serverPort = localMediaServer.boundPort().takeIf { it > 0 } ?: LocalMediaServer.DEFAULT_PORT,
                        sessionToken = localMediaServer.sessionToken
                    )
                    delay(2_000L)
                }
            }
            // State publisher
            launch {
                while (isActive) {
                    val pState = playerManager.playerState.value
                    val rState = _receiverState.value
                    localMediaServer.updateCompanionState(
                        CompanionStatePayload(
                            title = rState.currentTitle,
                            streamUrl = rState.streamUrl ?: "",
                            positionMs = pState.positionMs,
                            isPlaying = pState.isPlaying,
                            subtitleOffsetMs = pState.subtitleOffsetMs,
                            subtitleFontSizeSp = settings.value.subtitleFontSizeSp
                        )
                    )
                    delay(500L)
                }
            }
        }
    }

    private fun stopReceiverModeLoops() {
        receiverLoopsJob?.cancel()
        receiverLoopsJob = null
        _receiverState.value = _receiverState.value.copy(isActive = false)
    }

    private fun observeCompanionCommands() {
        viewModelScope.launch {
            app.incomingCompanionCommands.collect { cmd ->
                if (!settings.value.isReceiverMode) return@collect
                handleIncomingCompanionCommand(cmd)
            }
        }
    }

    private suspend fun handleIncomingCompanionCommand(cmd: CompanionControlCommand) {
        when (cmd.action) {
            "load" -> {
                val streamUrl = cmd.streamUrl ?: return
                val title = cmd.title ?: "Трансляция с телефона"
                _receiverState.value = _receiverState.value.copy(
                    currentTitle = title,
                    streamUrl = streamUrl,
                    isLoadingSubs = true,
                    lastCommandSummary = "Загрузка: $title"
                )
                playerManager.openMedia(streamUrl, autoPlay = true, resetTrackSelection = true)
                cmd.positionMs?.takeIf { it > 0L }?.let { playerManager.seekTo(it) }
                cmd.subtitleOffsetMs?.let { playerManager.setSubtitleOffset(it) }

                val enCues = cmd.enSubUrl?.let { fetchAndParseSubUrl(it) }.orEmpty()
                val zhCues = cmd.zhSubUrl?.let { fetchAndParseSubUrl(it) }.orEmpty()
                _receiverState.value = _receiverState.value.copy(
                    enCues = enCues,
                    zhCues = zhCues,
                    isLoadingSubs = false,
                    lastCommandSummary = "Воспроизведение: $title (EN:${enCues.size}, ZH:${zhCues.size})"
                )
            }
            "play" -> {
                playerManager.play()
                _receiverState.value = _receiverState.value.copy(lastCommandSummary = "Команда с телефона: Старт")
            }
            "pause" -> {
                playerManager.pause()
                _receiverState.value = _receiverState.value.copy(lastCommandSummary = "Команда с телефона: Пауза")
            }
            "seek" -> {
                cmd.positionMs?.let { pos ->
                    playerManager.seekTo(pos)
                    _receiverState.value = _receiverState.value.copy(
                        lastCommandSummary = "Перемотка: ${AudioTrackSelector.formatTimeMs(pos)}"
                    )
                }
            }
            "sub_offset" -> {
                cmd.subtitleOffsetMs?.let { offset ->
                    playerManager.setSubtitleOffset(offset)
                    _receiverState.value = _receiverState.value.copy(
                        lastCommandSummary = "Сдвиг субтитров: ${offset} мс"
                    )
                }
            }
            "reload_subs" -> {
                cmd.subtitleOffsetMs?.let { playerManager.setSubtitleOffset(it) }
                val enCues = cmd.enSubUrl?.let { fetchAndParseSubUrl(it) } ?: _receiverState.value.enCues
                val zhCues = cmd.zhSubUrl?.let { fetchAndParseSubUrl(it) } ?: _receiverState.value.zhCues
                _receiverState.value = _receiverState.value.copy(
                    enCues = enCues,
                    zhCues = zhCues,
                    lastCommandSummary = "Обновлены субтитры (EN:${enCues.size}, ZH:${zhCues.size})"
                )
            }
        }
    }

    private suspend fun fetchAndParseSubUrl(url: String): List<SubtitleCue> = withContext(Dispatchers.IO) {
        if (url.isBlank()) return@withContext emptyList()
        val bytes = downloadBytes(url) ?: return@withContext emptyList()
        SubtitleParser.parse(bytes, "srt")
    }

    // endregion

    // region Settings Actions

    fun setReceiverMode(enabled: Boolean) = preferences.setReceiverMode(enabled)
    fun setMaxCacheGb(gb: Int) = preferences.setMaxCacheGb(gb)
    fun setOpenSubtitlesApiKey(key: String) = preferences.setOpenSubtitlesApiKey(key)
    fun setSubDlApiKey(key: String) = preferences.setSubDlApiKey(key)
    fun setAssrtToken(token: String) = preferences.setAssrtToken(token)
    fun setRealDebridToken(token: String) = preferences.setRealDebridToken(token)
    fun setTorBoxToken(token: String) = preferences.setTorBoxToken(token)
    fun setAudioPriority(priority: AudioPriority) = preferences.setAudioPriority(priority)
    fun setPreferredAudioLang(langCode: String) = preferences.setPreferredAudioLang(langCode)
    fun setPrimarySubtitleLang(langCode: String) {
        preferences.setPrimarySubtitleLang(langCode)
        resyncSubtitlesIfActive()
    }
    fun setSecondarySubtitleLang(langCode: String) {
        preferences.setSecondarySubtitleLang(langCode)
        resyncSubtitlesIfActive()
    }
    fun swapSubtitleLanguages() {
        val s = settings.value
        preferences.setSubtitleLanguages(s.secondarySubtitleLang, s.primarySubtitleLang)
        resyncSubtitlesIfActive()
    }
    fun setUiLanguage(langCode: String) = preferences.setUiLanguage(langCode)
    fun setSubtitleFontSizeSp(size: Float) = preferences.setSubtitleFontSizeSp(size)
    fun setDeviceName(name: String) = preferences.setDeviceName(name)

    private fun resyncSubtitlesIfActive() {
        val sess = _session.value
        val movie = sess.movie ?: return
        val cand = sess.candidate ?: return
        subtitleJob?.cancel()
        subtitleJob = streamingScope.launch {
            runSubtitlePipelineSafely(movie, cand)
        }
    }

    fun clearTorrentCache() {
        viewModelScope.launch(Dispatchers.IO) {
            torrentStreamEngine.purgeAllCache()
            refreshCacheSize()
        }
    }

    fun refreshCacheSize() {
        _cacheSizeBytes.value = torrentStreamEngine.getCacheSizeBytes()
    }

    // endregion

    private suspend fun downloadBytes(url: String): ByteArray? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url(url).header("User-Agent", "DuoCinema/1.0").build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.bytes() else null
            }
        }.getOrNull()
    }

    private fun isDirectTorrentUrl(input: String): Boolean {
        val lower = input.lowercase()
        return (lower.startsWith("http://") || lower.startsWith("https://")) &&
            lower.substringBefore('?').endsWith(".torrent")
    }

    override fun onCleared() {
        // Only cancel UI-scoped search & receiver jobs; NEVER kill active projector streaming/transcoding/sync
        // so the user can freely minimize or swipe up MainActivity while the movie keeps playing on the TV!
        searchJob?.cancel()
        liveEmbeddedTranslateJob?.cancel()
        receiverLoopsJob?.cancel()
        super.onCleared()
    }

    companion object {
        /**
         * Safely appends an analytical FPS stretch note to an existing sync detail string without ever passing
         * unescaped `%` characters (e.g. `"84%"`) into `String.format(...)`.
         */
        internal fun formatAutoFpsCalibrationDetail(
            existingDetail: String,
            subFps: Double,
            videoFps: Float,
            analyticalRate: Double
        ): String {
            val fpsSuffix = String.format(
                Locale.US,
                "Авто-FPS %.3f→%.3f (×%.4f)",
                subFps,
                videoFps,
                analyticalRate
            )
            return if (existingDetail.isBlank()) fpsSuffix else "$existingDetail • $fpsSuffix"
        }
    }
}
