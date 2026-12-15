package com.duocinema.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.View
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.duocinema.data.AudioPriority
import com.duocinema.domain.model.SubtitleCue
import com.duocinema.domain.model.SubtitleSource
import com.duocinema.domain.model.SubtitleTrack
import com.duocinema.domain.model.SupportedLanguages
import com.duocinema.subtitles.SubtitleSearchEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.max

data class CinemaPlayerState(
    val mediaUrl: String? = null,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val isReady: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val videoFrameRate: Float = 0f,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val videoPixelAspect: Float = 1f,
    val playbackSpeed: Float = 1.0f,
    val subtitleOffsetMs: Long = 0L,
    val zhExtraOffsetMs: Long = 0L,
    val error: String? = null
)

@OptIn(UnstableApi::class)
class CinemaPlayerManager(
    context: Context
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private val httpFactory = DefaultHttpDataSource.Factory()
        .setUserAgent("DuoCinema/1.0")
        .setConnectTimeoutMs(15_000)
        .setReadTimeoutMs(45_000)
        .setAllowCrossProtocolRedirects(true)

    private val loadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(
            /* minBufferMs = */ 15_000,
            /* maxBufferMs = */ 60_000,
            /* bufferForPlaybackMs = */ 1_500,
            /* bufferForPlaybackAfterRebufferMs = */ 3_000
        )
        .build()

    private val resilientLoadErrorPolicy = object : DefaultLoadErrorHandlingPolicy(8) {
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            val ex = loadErrorInfo.exception
            if (ex is HttpDataSource.InvalidResponseCodeException &&
                (ex.responseCode == 503 || ex.responseCode == 500 || ex.responseCode == 404)
            ) {
                return (loadErrorInfo.errorCount * 1_000L).coerceAtMost(4_000L)
            }
            if (ex is HttpDataSource.HttpDataSourceException) {
                return (loadErrorInfo.errorCount * 1_000L).coerceAtMost(4_000L)
            }
            return super.getRetryDelayMsFor(loadErrorInfo)
        }
    }

    val voiceActivityProcessor = VoiceActivityAudioProcessor()
    private val videoFpsDetector = VideoFpsDetector()

    @Volatile
    var audioPcmTapListener: ((java.nio.ByteBuffer, Long, Int, Int, Int) -> Unit)? = null

    @Volatile
    var videoFramePtsTapListener: ((Long) -> Unit)? = null

    @Volatile
    var videoSizeTapListener: ((Int, Int, Float) -> Unit)? = null

    @Volatile
    private var tapPcmEncoding: Int = C.ENCODING_INVALID

    @Volatile
    private var tapSampleRate: Int = 48_000

    @Volatile
    private var tapChannelCount: Int = 2

    private val renderersFactory = object : DefaultRenderersFactory(appContext) {
        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean
        ): AudioSink {
            val delegateSink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .build()
            return object : ForwardingAudioSink(delegateSink) {
                override fun configure(
                    inputFormat: Format,
                    specifiedBufferSize: Int,
                    outputChannels: IntArray?
                ) {
                    tapPcmEncoding = inputFormat.pcmEncoding
                    tapSampleRate = inputFormat.sampleRate
                    tapChannelCount = inputFormat.channelCount
                    voiceActivityProcessor.configureFormat(
                        sampleMimeType = inputFormat.sampleMimeType,
                        encoding = inputFormat.pcmEncoding,
                        sampleRate = inputFormat.sampleRate,
                        channels = inputFormat.channelCount
                    )
                    super.configure(inputFormat, specifiedBufferSize, outputChannels)
                }

                override fun handleBuffer(
                    buffer: java.nio.ByteBuffer,
                    presentationTimeUs: Long,
                    encodedAccessUnitCount: Int
                ): Boolean {
                    val hasRem = buffer.hasRemaining()
                    val vadSlice = if (hasRem && voiceActivityProcessor.isConfiguredPcm()) buffer.duplicate() else null
                    val liveAudioTap = audioPcmTapListener
                    val tapSlice = if (hasRem && liveAudioTap != null) buffer.duplicate() else null

                    val consumed = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
                    if (consumed && presentationTimeUs != C.TIME_UNSET) {
                        if (vadSlice != null) {
                            runCatching {
                                voiceActivityProcessor.onBufferConsumed(vadSlice, presentationTimeUs)
                            }
                        }
                        if (tapSlice != null && liveAudioTap != null) {
                            runCatching {
                                liveAudioTap.invoke(
                                    tapSlice,
                                    presentationTimeUs,
                                    tapPcmEncoding,
                                    tapSampleRate,
                                    tapChannelCount
                                )
                            }
                        }
                    }
                    return consumed
                }

                override fun handleDiscontinuity() {
                    voiceActivityProcessor.onDiscontinuity()
                    super.handleDiscontinuity()
                }

                override fun flush() {
                    voiceActivityProcessor.onDiscontinuity()
                    super.flush()
                }

                override fun reset() {
                    voiceActivityProcessor.onDiscontinuity()
                    super.reset()
                }
            }
        }
    }.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
        .setEnableDecoderFallback(true)

    val exoPlayer: ExoPlayer = ExoPlayer.Builder(appContext, renderersFactory)
        .setLoadControl(loadControl)
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .setHandleAudioBecomingNoisy(false)
        .setMediaSourceFactory(
            DefaultMediaSourceFactory(appContext)
                .setDataSourceFactory(httpFactory)
                .setLoadErrorHandlingPolicy(resilientLoadErrorPolicy)
        )
        .build()

    private val _playerState = MutableStateFlow(CinemaPlayerState())
    val playerState: StateFlow<CinemaPlayerState> = _playerState.asStateFlow()

    private val _audioTracks = MutableStateFlow<List<AudioTrackCandidate>>(emptyList())
    val audioTracks: StateFlow<List<AudioTrackCandidate>> = _audioTracks.asStateFlow()

    private val _embeddedSubtitleTracks = MutableStateFlow<List<SubtitleTrack>>(emptyList())
    val embeddedSubtitleTracks: StateFlow<List<SubtitleTrack>> = _embeddedSubtitleTracks.asStateFlow()

    private val _selectedEmbeddedTrackId = MutableStateFlow<String?>(null)
    val selectedEmbeddedTrackId: StateFlow<String?> = _selectedEmbeddedTrackId.asStateFlow()

    private val _liveEmbeddedCueText = MutableStateFlow<String?>(null)
    val liveEmbeddedCueText: StateFlow<String?> = _liveEmbeddedCueText.asStateFlow()

    private val _liveEmbeddedCueStartMs = MutableStateFlow(0L)
    val liveEmbeddedCueStartMs: StateFlow<Long> = _liveEmbeddedCueStartMs.asStateFlow()

    private val _liveEmbeddedIsFreshTransition = MutableStateFlow(false)
    val liveEmbeddedIsFreshTransition: StateFlow<Boolean> = _liveEmbeddedIsFreshTransition.asStateFlow()

    private val _liveEmbeddedLanguage = MutableStateFlow<String?>(null)
    val liveEmbeddedLanguage: StateFlow<String?> = _liveEmbeddedLanguage.asStateFlow()

    private val _observedEmbeddedCues = MutableStateFlow<Map<String, List<SubtitleCue>>>(emptyMap())
    val observedEmbeddedCues: StateFlow<Map<String, List<SubtitleCue>>> = _observedEmbeddedCues.asStateFlow()

    private var currentPriority: AudioPriority = AudioPriority.ORIGINAL
    private var preferredAudioLang: String = SupportedLanguages.AUDIO_ORIGINAL
    private var preferredPrimarySubLang: String = "en"
    private var preferredSecondarySubLang: String = "zh"
    private var hasAutoSelectedAudio = false
    private var hasAutoSelectedEmbeddedSub = false

    private val audioGroupRefs = mutableMapOf<String, Pair<Tracks.Group, Int>>()
    private val textGroupRefs = mutableMapOf<String, Triple<Tracks.Group, Int, SubtitleTrack>>()

    private var phonePlayerView: PlayerView? = null
    private var externalPlayerView: PlayerView? = null
    private var transcodeSurface: Surface? = null

    private var activeCueStartMs: Long? = null
    private var activeCueText: String? = null
    private var activeCueLang: String? = null
    private var lastSeekSystemTimeMs: Long = 0L

    private val positionTicker = object : Runnable {
        override fun run() {
            updatePositionSnapshot()
            mainHandler.postDelayed(this, POSITION_POLL_MS)
        }
    }

    private val listener = object : Player.Listener {
        override fun onTracksChanged(tracks: Tracks) {
            handleTracksChanged(tracks)
        }

        override fun onCues(cueGroup: CueGroup) {
            val text = cueGroup.cues
                .mapNotNull { it.text?.toString()?.trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n")
                .takeIf { it.isNotBlank() }

            val currentLang = _liveEmbeddedLanguage.value
            val posMs = exoPlayer.currentPosition.coerceAtLeast(0L)
            val isFreshTransition = (System.currentTimeMillis() - lastSeekSystemTimeMs) > 1_200L &&
                exoPlayer.isPlaying
            recordObservedCueTransition(currentLang, text, posMs)
            if (text != null) {
                _liveEmbeddedCueStartMs.value = posMs
                _liveEmbeddedIsFreshTransition.value = isFreshTransition
            }
            _liveEmbeddedCueText.value = text
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                _playerState.value = _playerState.value.copy(
                    videoWidth = videoSize.width,
                    videoHeight = videoSize.height,
                    videoPixelAspect = videoSize.pixelWidthHeightRatio
                )
                videoSizeTapListener?.invoke(
                    videoSize.width,
                    videoSize.height,
                    videoSize.pixelWidthHeightRatio
                )
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _playerState.value = _playerState.value.copy(isPlaying = isPlaying)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            _playerState.value = _playerState.value.copy(
                isBuffering = playbackState == Player.STATE_BUFFERING,
                isReady = playbackState == Player.STATE_READY,
                durationMs = exoPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: _playerState.value.durationMs
            )
        }

        override fun onPlayerError(error: PlaybackException) {
            val causeDetail = error.cause?.localizedMessage?.takeIf { it.isNotBlank() }
            val msg = if (causeDetail != null) {
                "${error.errorCodeName}: $causeDetail"
            } else {
                error.localizedMessage ?: "Ошибка воспроизведения (${error.errorCodeName})"
            }
            _playerState.value = _playerState.value.copy(
                isBuffering = false,
                error = msg
            )
        }
    }

    private val videoFrameMetadataListener = VideoFrameMetadataListener { presentationTimeUs, _, format, _ ->
        runCatching {
            videoFramePtsTapListener?.invoke(presentationTimeUs)
            val measured = videoFpsDetector.onFrameRendered(presentationTimeUs)
            if (measured != null) {
                runOnMain {
                    if (kotlin.math.abs(_playerState.value.videoFrameRate - measured) >= 0.005f) {
                        _playerState.value = _playerState.value.copy(videoFrameRate = measured)
                    }
                }
            } else if (videoFpsDetector.currentFps() <= 0f && format.frameRate in 12f..122f) {
                val snappedHeader = VideoFpsDetector.snapToStandardFps(format.frameRate.toDouble())
                runOnMain {
                    if (_playerState.value.videoFrameRate <= 0f) {
                        _playerState.value = _playerState.value.copy(videoFrameRate = snappedHeader)
                    }
                }
            }
        }
    }

    init {
        exoPlayer.addListener(listener)
        exoPlayer.setVideoFrameMetadataListener(videoFrameMetadataListener)
        mainHandler.post(positionTicker)
    }

    fun setAudioPriority(priority: AudioPriority) {
        currentPriority = priority
        preferredAudioLang = priority.langCode
    }

    fun setPreferredAudioLang(langCode: String) {
        preferredAudioLang = if (langCode.equals(SupportedLanguages.AUDIO_ORIGINAL, ignoreCase = true)) {
            SupportedLanguages.AUDIO_ORIGINAL
        } else {
            SupportedLanguages.normalize(langCode)
        }
    }

    fun setPreferredSubtitleLanguages(primaryLang: String, secondaryLang: String) {
        preferredPrimarySubLang = SupportedLanguages.normalize(primaryLang)
        preferredSecondarySubLang = SupportedLanguages.normalize(secondaryLang)
    }

    fun openMedia(url: String, autoPlay: Boolean = true, resetTrackSelection: Boolean = true) {
        runOnMain {
            if (resetTrackSelection) {
                hasAutoSelectedAudio = false
                hasAutoSelectedEmbeddedSub = false
                _audioTracks.value = emptyList()
                _embeddedSubtitleTracks.value = emptyList()
                _selectedEmbeddedTrackId.value = null
                _liveEmbeddedCueText.value = null
                _liveEmbeddedCueStartMs.value = 0L
                _liveEmbeddedIsFreshTransition.value = false
                _liveEmbeddedLanguage.value = null
                _observedEmbeddedCues.value = emptyMap()
                activeCueStartMs = null
                activeCueText = null
                activeCueLang = null
                lastSeekSystemTimeMs = 0L
                voiceActivityProcessor.clearHistory()
                videoFpsDetector.reset()

                exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                    .buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .build()
            }

            _playerState.value = _playerState.value.copy(
                mediaUrl = url,
                isBuffering = true,
                isReady = false,
                positionMs = 0L,
                durationMs = 0L,
                videoFrameRate = if (resetTrackSelection) 0f else _playerState.value.videoFrameRate,
                subtitleOffsetMs = if (resetTrackSelection) 0L else _playerState.value.subtitleOffsetMs,
                zhExtraOffsetMs = if (resetTrackSelection) 0L else _playerState.value.zhExtraOffsetMs,
                error = null
            )

            exoPlayer.setMediaItem(MediaItem.fromUri(url))
            exoPlayer.prepare()
            exoPlayer.playWhenReady = autoPlay
        }
    }

    fun attachPhonePlayerView(view: PlayerView?) {
        runOnMain {
            if (phonePlayerView === view) {
                if (transcodeSurface == null && externalPlayerView == null && view != null && view.player !== exoPlayer) {
                    configurePlayerView(view)
                    view.player = exoPlayer
                }
                return@runOnMain
            }
            // Never disturb ExoPlayer's active video surface while live GPU burn-in is streaming to the projector!
            if (phonePlayerView?.player === exoPlayer && transcodeSurface == null) {
                phonePlayerView?.player = null
            } else if (transcodeSurface != null) {
                phonePlayerView?.player = null
            }
            phonePlayerView = view
            if (view != null) {
                configurePlayerView(view)
                if (transcodeSurface == null && externalPlayerView == null) {
                    view.player = exoPlayer
                }
            }
        }
    }

    fun attachTranscodeVideoSurface(
        surface: Surface?,
        fallbackMediaUrl: String? = null,
        resumePositionMs: Long = 0L
    ) {
        runOnMain {
            if (surface != null) {
                phonePlayerView?.player = null
                externalPlayerView?.player = null
                transcodeSurface = surface

                // Self-heal ExoPlayer if a prior runtime/codec error or Raw-DLNA stop left it in STATE_IDLE!
                val needsRecover = exoPlayer.playerError != null ||
                    exoPlayer.playbackState == Player.STATE_IDLE ||
                    exoPlayer.mediaItemCount == 0
                if (needsRecover) {
                    val targetUrl = fallbackMediaUrl?.takeIf { it.isNotBlank() } ?: _playerState.value.mediaUrl
                    val targetPos = if (resumePositionMs > 0L) resumePositionMs else _playerState.value.positionMs
                    _playerState.value = _playerState.value.copy(error = null, isBuffering = true)
                    exoPlayer.stop()
                    exoPlayer.setVideoSurface(surface)
                    if (!targetUrl.isNullOrBlank()) {
                        exoPlayer.setMediaItem(MediaItem.fromUri(targetUrl))
                        if (targetPos > 0L) exoPlayer.seekTo(targetPos)
                        exoPlayer.prepare()
                    }
                } else {
                    _playerState.value = _playerState.value.copy(error = null)
                    exoPlayer.setVideoSurface(surface)
                }
                // Mute phone speaker while ForwardingAudioSink continues feeding 100% full-volume PCM to projector!
                exoPlayer.volume = 0f
                exoPlayer.playWhenReady = true
                exoPlayer.play()
            } else {
                detachTranscodeVideoSurfaceInternal(reattachPhoneView = true)
            }
        }
    }

    /**
     * MUST be called BEFORE `liveBurnInTranscoder.stop()` releases `decoderOutputSurface`!
     * Runs synchronously on the Main thread so MediaCodecVideoRenderer finishes detaching the surface
     * completely before EGL/SurfaceTexture destroys it (eliminates `The surface has been released`
     * and `detachSurface() is valid only at Executing states; currently at Released state`).
     */
    fun detachTranscodeVideoSurfaceSync(reattachPhoneView: Boolean = true) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            detachTranscodeVideoSurfaceInternal(reattachPhoneView)
        } else {
            val latch = java.util.concurrent.CountDownLatch(1)
            mainHandler.post {
                try {
                    detachTranscodeVideoSurfaceInternal(reattachPhoneView)
                } finally {
                    latch.countDown()
                }
            }
            runCatching { latch.await(1_500, java.util.concurrent.TimeUnit.MILLISECONDS) }
        }
    }

    private fun detachTranscodeVideoSurfaceInternal(reattachPhoneView: Boolean) {
        val prev = transcodeSurface
        transcodeSurface = null
        // Pause first so MediaCodec doesn't enqueue another frame while detaching
        runCatching { exoPlayer.pause() }
        // Clear video surface synchronously BEFORE caller releases the Surface/SurfaceTexture!
        runCatching {
            if (prev != null) {
                exoPlayer.clearVideoSurface(prev)
            } else {
                exoPlayer.clearVideoSurface()
            }
        }
        exoPlayer.volume = 1f
        if (reattachPhoneView) {
            val targetView = externalPlayerView ?: phonePlayerView
            if (targetView != null) {
                configurePlayerView(targetView)
                targetView.player = exoPlayer
            }
        }
    }

    fun attachExternalPlayerView(view: PlayerView?) {
        runOnMain {
            if (externalPlayerView === view) return@runOnMain
            externalPlayerView?.player = null
            externalPlayerView = view
            if (view != null) {
                phonePlayerView?.player = null
                configurePlayerView(view)
                view.player = exoPlayer
            } else {
                phonePlayerView?.let {
                    configurePlayerView(it)
                    it.player = exoPlayer
                }
            }
        }
    }

    private fun configurePlayerView(view: PlayerView) {
        view.useController = false
        view.subtitleView?.visibility = View.GONE
        view.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        view.keepScreenOn = true
    }

    fun stopAndClearError() = runOnMain {
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        _playerState.value = _playerState.value.copy(
            isPlaying = false,
            isBuffering = false,
            isReady = false,
            error = null
        )
    }

    fun play() = runOnMain {
        exoPlayer.playWhenReady = true
        exoPlayer.play()
    }

    fun pause() = runOnMain {
        exoPlayer.pause()
    }

    fun togglePlayPause() = runOnMain {
        if (exoPlayer.isPlaying) exoPlayer.pause() else {
            exoPlayer.playWhenReady = true
            exoPlayer.play()
        }
    }

    fun seekTo(positionMs: Long) = runOnMain {
        val duration = exoPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0L }
        val clamped = if (duration != null) positionMs.coerceIn(0L, duration) else positionMs.coerceAtLeast(0L)
        lastSeekSystemTimeMs = System.currentTimeMillis()
        exoPlayer.seekTo(clamped)
        _playerState.value = _playerState.value.copy(positionMs = clamped)
    }

    fun seekBy(deltaMs: Long) = runOnMain {
        val target = exoPlayer.currentPosition + deltaMs
        seekTo(target)
    }

    fun setPlaybackSpeed(speed: Float) = runOnMain {
        val clamped = speed.coerceIn(0.5f, 2.0f)
        exoPlayer.playbackParameters = PlaybackParameters(clamped)
        _playerState.value = _playerState.value.copy(playbackSpeed = clamped)
    }

    fun nudgeSubtitleOffset(deltaMs: Long) {
        val next = (_playerState.value.subtitleOffsetMs + deltaMs).coerceIn(-60_000L, 60_000L)
        _playerState.value = _playerState.value.copy(subtitleOffsetMs = next)
    }

    fun setSubtitleOffset(offsetMs: Long) {
        _playerState.value = _playerState.value.copy(
            subtitleOffsetMs = offsetMs.coerceIn(-60_000L, 60_000L)
        )
    }

    fun nudgeZhExtraOffset(deltaMs: Long) {
        val next = (_playerState.value.zhExtraOffsetMs + deltaMs).coerceIn(-60_000L, 60_000L)
        _playerState.value = _playerState.value.copy(zhExtraOffsetMs = next)
    }

    fun setZhExtraOffset(offsetMs: Long) {
        _playerState.value = _playerState.value.copy(
            zhExtraOffsetMs = offsetMs.coerceIn(-60_000L, 60_000L)
        )
    }

    fun snapshotVoiceActivityBins(): Map<Int, Float> = voiceActivityProcessor.snapshotVoiceBins()

    fun selectAudioTrack(trackId: String) {
        runOnMain {
            val ref = audioGroupRefs[trackId] ?: return@runOnMain
            val (group, trackIndex) = ref
            exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                .addOverride(TrackSelectionOverride(group.mediaTrackGroup, trackIndex))
                .build()
        }
    }

    fun selectEmbeddedSubtitleTrack(trackId: String?) {
        runOnMain {
            if (trackId == null) {
                _selectedEmbeddedTrackId.value = null
                _liveEmbeddedLanguage.value = null
                _liveEmbeddedCueText.value = null
                exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                    .buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
                return@runOnMain
            }

            val ref = textGroupRefs[trackId] ?: return@runOnMain
            val (group, trackIndex, subtitleTrack) = ref
            _selectedEmbeddedTrackId.value = trackId
            _liveEmbeddedLanguage.value = subtitleTrack.language
            _liveEmbeddedCueText.value = null
            exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters
                .buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .addOverride(TrackSelectionOverride(group.mediaTrackGroup, trackIndex))
                .build()
        }
    }

    private fun handleTracksChanged(tracks: Tracks) {
        audioGroupRefs.clear()
        textGroupRefs.clear()

        val parsedAudio = mutableListOf<AudioTrackCandidate>()
        val parsedEmbeddedSubs = mutableListOf<SubtitleTrack>()

        tracks.groups.forEachIndexed { groupIdx, group ->
            when (group.type) {
                C.TRACK_TYPE_VIDEO -> {
                    for (trackIdx in 0 until group.length) {
                        if (group.isTrackSelected(trackIdx) || trackIdx == 0) {
                            val fmt = group.getTrackFormat(trackIdx)
                            // Only fall back to container header FPS if real decoded frame timestamps haven't locked yet
                            if (videoFpsDetector.currentFps() <= 0f && fmt.frameRate > 10f && fmt.frameRate < 125f) {
                                val snapped = VideoFpsDetector.snapToStandardFps(fmt.frameRate.toDouble())
                                _playerState.value = _playerState.value.copy(videoFrameRate = snapped)
                                if (group.isTrackSelected(trackIdx)) break
                            }
                        }
                    }
                }
                C.TRACK_TYPE_AUDIO -> {
                    for (trackIdx in 0 until group.length) {
                        val fmt = group.getTrackFormat(trackIdx)
                        val trackId = "aud_${groupIdx}_$trackIdx"
                        val candidate = AudioTrackCandidate(
                            id = trackId,
                            groupIndex = groupIdx,
                            trackIndex = trackIdx,
                            language = fmt.language,
                            label = fmt.label,
                            codec = fmt.codecs ?: fmt.sampleMimeType?.substringAfter('/'),
                            channels = fmt.channelCount,
                            isDefaultFlag = (fmt.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0,
                            isMainRole = (fmt.roleFlags and C.ROLE_FLAG_MAIN) != 0,
                            isDubRole = (fmt.roleFlags and C.ROLE_FLAG_DUB) != 0,
                            isSupported = group.isTrackSupported(trackIdx),
                            isSelected = group.isTrackSelected(trackIdx)
                        )
                        parsedAudio.add(candidate)
                        audioGroupRefs[trackId] = group to trackIdx
                    }
                }
                C.TRACK_TYPE_TEXT -> {
                    for (trackIdx in 0 until group.length) {
                        val fmt = group.getTrackFormat(trackIdx)
                        val lang = SubtitleSearchEngine.normalizeLanguage(fmt.language)
                        val trackId = "emb_${groupIdx}_$trackIdx"
                        val title = fmt.label?.takeIf { it.isNotBlank() }
                            ?: "Встроенные (${lang.uppercase()})"
                        val isForced = (fmt.selectionFlags and C.SELECTION_FLAG_FORCED) != 0 ||
                            SubtitleSearchEngine.isForcedSubtitleTitle(title)
                        val subTrack = SubtitleTrack(
                            id = trackId,
                            language = lang,
                            title = title,
                            source = SubtitleSource.EMBEDDED,
                            cues = _observedEmbeddedCues.value[lang].orEmpty(),
                            isSynced = true,
                            format = AudioTrackSelector.mimeToSubtitleFormat(fmt.sampleMimeType),
                            movieHashMatched = false,
                            isForced = isForced
                        )
                        parsedEmbeddedSubs.add(subTrack)
                        textGroupRefs[trackId] = Triple(group, trackIdx, subTrack)
                    }
                }
            }
        }

        _audioTracks.value = parsedAudio
        _embeddedSubtitleTracks.value = parsedEmbeddedSubs

        if (!hasAutoSelectedAudio && parsedAudio.isNotEmpty()) {
            hasAutoSelectedAudio = true
            val best = AudioTrackSelector.pickBestTrackForLanguage(parsedAudio, preferredAudioLang)
            if (best != null && !best.isSelected) {
                selectAudioTrack(best.id)
            }
        }

        if (!hasAutoSelectedEmbeddedSub && parsedEmbeddedSubs.isNotEmpty()) {
            hasAutoSelectedEmbeddedSub = true
            // Always prefer full dialogue embedded tracks matching user's chosen Lang A / Lang B over FORCED stubs!
            val preferred = parsedEmbeddedSubs.firstOrNull { it.language == preferredPrimarySubLang && !it.isForced }
                ?: parsedEmbeddedSubs.firstOrNull { it.language == preferredSecondarySubLang && !it.isForced }
                ?: parsedEmbeddedSubs.firstOrNull { it.language == "en" && !it.isForced }
                ?: parsedEmbeddedSubs.firstOrNull { !it.isForced }
                ?: parsedEmbeddedSubs.firstOrNull { it.language == preferredPrimarySubLang }
                ?: parsedEmbeddedSubs.firstOrNull { it.language == preferredSecondarySubLang }
                ?: parsedEmbeddedSubs.first()
            selectEmbeddedSubtitleTrack(preferred.id)
        }
    }

    private fun recordObservedCueTransition(lang: String?, newText: String?, posMs: Long) {
        val prevText = activeCueText
        val prevStart = activeCueStartMs
        val prevLang = activeCueLang ?: lang

        if (prevText != null && prevStart != null && prevLang != null && prevText != newText) {
            val endMs = max(prevStart + 400L, posMs)
            val currentMap = _observedEmbeddedCues.value.toMutableMap()
            val list = currentMap[prevLang].orEmpty().toMutableList()
            if (list.lastOrNull()?.let { it.startMs == prevStart && it.text == prevText } != true) {
                list.add(
                    SubtitleCue(
                        index = list.size + 1,
                        startMs = prevStart,
                        endMs = endMs,
                        text = prevText
                    )
                )
                currentMap[prevLang] = list
                _observedEmbeddedCues.value = currentMap
            }
        }

        if (newText != null && newText != prevText) {
            activeCueStartMs = posMs
            activeCueText = newText
            activeCueLang = lang
        } else if (newText == null) {
            activeCueStartMs = null
            activeCueText = null
        }
    }

    private fun updatePositionSnapshot() {
        val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
        val dur = exoPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: _playerState.value.durationMs
        val playing = exoPlayer.isPlaying
        val current = _playerState.value
        if (current.positionMs != pos || current.durationMs != dur || current.isPlaying != playing) {
            _playerState.value = current.copy(
                positionMs = pos,
                durationMs = dur,
                isPlaying = playing
            )
        }
    }

    private inline fun runOnMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post { block() }
        }
    }

    fun release() {
        mainHandler.removeCallbacks(positionTicker)
        runOnMain {
            phonePlayerView?.player = null
            externalPlayerView?.player = null
            exoPlayer.clearVideoFrameMetadataListener(videoFrameMetadataListener)
            exoPlayer.removeListener(listener)
            exoPlayer.release()
        }
    }

    companion object {
        private const val POSITION_POLL_MS = 150L
    }
}
