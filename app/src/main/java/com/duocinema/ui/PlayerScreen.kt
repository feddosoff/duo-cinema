package com.duocinema.ui

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Brightness6
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.ui.PlayerView
import com.duocinema.domain.model.CastMode
import com.duocinema.domain.model.SubtitleSource
import com.duocinema.domain.model.SubtitleTrack
import com.duocinema.domain.model.SupportedLanguages
import com.duocinema.player.AudioTrackSelector
import com.duocinema.subtitles.SubtitleSyncEngine
import com.duocinema.ui.components.DualSubtitleOverlay
import com.duocinema.ui.theme.AlertCoral
import com.duocinema.ui.theme.BorderSubtle
import com.duocinema.ui.theme.ControlSurfaceAlt
import com.duocinema.ui.theme.LensTeal
import com.duocinema.ui.theme.MutedSlateText
import com.duocinema.ui.theme.ProjectorRoomSurface
import com.duocinema.ui.theme.TungstenAmber
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs

private enum class GestureAxis { NONE, HORIZONTAL_SEEK, VERTICAL_LEFT_BRIGHTNESS, VERTICAL_RIGHT_VOLUME }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(
    viewModel: CinemaViewModel,
    onBack: () -> Unit,
    onOpenProjectorSheet: () -> Unit
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val activity = context as? Activity
    val audioManager = remember(context) { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    val session by viewModel.session.collectAsState()
    val playerState by viewModel.playerState.collectAsState()
    val torrentState by viewModel.torrentState.collectAsState()
    val audioTracks by viewModel.audioTracks.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val activeCues by viewModel.activePhoneCues.collectAsState()
    val castState by viewModel.castState.collectAsState()
    val strings = remember(settings.uiLanguage) { DuoStrings.resolve(settings.uiLanguage) }
    val primaryLang = settings.primarySubtitleLang
    val secondaryLang = settings.secondarySubtitleLang
    val primaryCodeUpper = primaryLang.uppercase(Locale.ROOT)
    val secondaryCodeUpper = secondaryLang.uppercase(Locale.ROOT)

    var pendingLocalSubSlot by remember { mutableStateOf("primary") }
    val localSubtitlePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val bytes = runCatching {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }.getOrNull()
            if (bytes != null && bytes.isNotEmpty()) {
                var displayName = uri.lastPathSegment?.substringAfterLast('/') ?: "subtitle.srt"
                if (uri.scheme.equals("content", ignoreCase = true)) {
                    runCatching {
                        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                            if (c.moveToFirst()) {
                                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                if (idx >= 0) displayName = c.getString(idx) ?: displayName
                            }
                        }
                    }
                }
                viewModel.importLocalSubtitleBytes(pendingLocalSubSlot, bytes, displayName)
                Toast.makeText(context, displayName, Toast.LENGTH_SHORT).show()
            }
        }
    }

    var controlsVisible by remember { mutableStateOf(true) }
    var showAudioSheet by remember { mutableStateOf(false) }
    var showSubtitleSheet by remember { mutableStateOf(false) }
    var offsetToastVisible by remember { mutableStateOf(false) }

    LaunchedEffect(playerState.subtitleOffsetMs) {
        if (playerState.subtitleOffsetMs != 0L) {
            offsetToastVisible = true
            delay(2_200L)
            offsetToastVisible = false
        } else {
            offsetToastVisible = false
        }
    }

    // Gesture feedback HUD state
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var gestureHudText by remember { mutableStateOf<String?>(null) }
    var gestureHudIcon by remember { mutableStateOf<String?>(null) } // "bright", "vol", "seek"
    var previewSeekMs by remember { mutableLongStateOf(-1L) }

    var currentBrightness by remember {
        val initial = activity?.window?.attributes?.screenBrightness
        mutableFloatStateOf(if (initial != null && initial in 0.05f..1.0f) initial else 0.55f)
    }

    DisposableEffect(Unit) {
        onDispose {
            viewModel.playerManager.attachPhonePlayerView(null)
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            activity?.window?.let { win ->
                val lp = win.attributes
                lp.screenBrightness = -1f
                win.attributes = lp
            }
        }
    }

    // Auto-hide HUD while playing
    LaunchedEffect(controlsVisible, playerState.isPlaying) {
        if (controlsVisible && playerState.isPlaying) {
            delay(4_000L)
            controlsVisible = false
        }
    }

    // Clear transient tap/gesture HUD pill
    LaunchedEffect(gestureHudText) {
        if (gestureHudText != null && previewSeekMs < 0L) {
            delay(1_100L)
            gestureHudText = null
            gestureHudIcon = null
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { containerSize = it }
    ) {
        // Video surface
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).also { pv ->
                    viewModel.playerManager.attachPhonePlayerView(pv)
                }
            },
            update = { pv ->
                viewModel.playerManager.attachPhonePlayerView(pv)
            },
            modifier = Modifier.fillMaxSize()
        )

        // Interactive gesture layer
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = {
                            controlsVisible = !controlsVisible
                        },
                        onDoubleTap = { offset ->
                            val w = containerSize.width.coerceAtLeast(1).toFloat()
                            when {
                                offset.x < w * 0.42f -> {
                                    viewModel.onPlayerSeekBy(-10_000L)
                                    gestureHudIcon = "seek"
                                    gestureHudText = "−10s"
                                }
                                offset.x > w * 0.58f -> {
                                    viewModel.onPlayerSeekBy(10_000L)
                                    gestureHudIcon = "seek"
                                    gestureHudText = "+10s"
                                }
                                else -> {
                                    viewModel.onPlayerTogglePlayPause()
                                }
                            }
                        }
                    )
                }
                .pointerInput(Unit) {
                    var axis = GestureAxis.NONE
                    var totalDx = 0f
                    var totalDy = 0f
                    var dragStartPosMs = 0L
                    var startLeftSide = true
                    var startBrightness = currentBrightness
                    var startVolume = 0
                    val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

                    detectDragGestures(
                        onDragStart = { startOffset ->
                            axis = GestureAxis.NONE
                            totalDx = 0f
                            totalDy = 0f
                            dragStartPosMs = playerState.positionMs
                            startBrightness = currentBrightness
                            startVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                            startLeftSide = startOffset.x < (containerSize.width / 2f)
                        },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            totalDx += dragAmount.x
                            totalDy += dragAmount.y

                            if (axis == GestureAxis.NONE) {
                                val dist = abs(totalDx) + abs(totalDy)
                                if (dist > 20f) {
                                    axis = if (abs(totalDx) > abs(totalDy) * 1.2f) {
                                        GestureAxis.HORIZONTAL_SEEK
                                    } else {
                                        if (startLeftSide) GestureAxis.VERTICAL_LEFT_BRIGHTNESS
                                        else GestureAxis.VERTICAL_RIGHT_VOLUME
                                    }
                                }
                            }

                            when (axis) {
                                GestureAxis.HORIZONTAL_SEEK -> {
                                    val w = containerSize.width.coerceAtLeast(1).toFloat()
                                    val deltaMs = ((totalDx / w) * 90_000f).toLong()
                                    val dur = playerState.durationMs.coerceAtLeast(0L)
                                    val target = if (dur > 0L) {
                                        (dragStartPosMs + deltaMs).coerceIn(0L, dur)
                                    } else {
                                        (dragStartPosMs + deltaMs).coerceAtLeast(0L)
                                    }
                                    previewSeekMs = target
                                    val sign = if (deltaMs >= 0) "+" else "−"
                                    val deltaSec = abs(deltaMs) / 1000L
                                    gestureHudIcon = "seek"
                                    gestureHudText = "${AudioTrackSelector.formatTimeMs(target)} ($sign${deltaSec}s)"
                                }
                                GestureAxis.VERTICAL_LEFT_BRIGHTNESS -> {
                                    val h = containerSize.height.coerceAtLeast(1).toFloat()
                                    val delta = -totalDy / (h * 0.7f)
                                    val next = (startBrightness + delta).coerceIn(0.05f, 1.0f)
                                    currentBrightness = next
                                    activity?.window?.let { win ->
                                        val lp = win.attributes
                                        lp.screenBrightness = next
                                        win.attributes = lp
                                    }
                                    gestureHudIcon = "bright"
                                    gestureHudText = "${(next * 100).toInt()}%"
                                }
                                GestureAxis.VERTICAL_RIGHT_VOLUME -> {
                                    val h = containerSize.height.coerceAtLeast(1).toFloat()
                                    val deltaVol = ((-totalDy / (h * 0.7f)) * maxVolume).toInt()
                                    val nextVol = (startVolume + deltaVol).coerceIn(0, maxVolume)
                                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, nextVol, 0)
                                    val pct = ((nextVol.toFloat() / maxVolume.toFloat()) * 100f).toInt()
                                    gestureHudIcon = "vol"
                                    gestureHudText = "$pct%"
                                }
                                GestureAxis.NONE -> Unit
                            }
                        },
                        onDragEnd = {
                            if (axis == GestureAxis.HORIZONTAL_SEEK && previewSeekMs >= 0L) {
                                viewModel.onPlayerSeekTo(previewSeekMs)
                            }
                            previewSeekMs = -1L
                            axis = GestureAxis.NONE
                            gestureHudText = null
                            gestureHudIcon = null
                        },
                        onDragCancel = {
                            previewSeekMs = -1L
                            axis = GestureAxis.NONE
                            gestureHudText = null
                            gestureHudIcon = null
                        }
                    )
                }
        )

        // Dual Subtitles Overlay on phone ONLY while playing locally on phone
        // (while casting to projector, subtitles are burned frame-exact into the projector video — hiding phone text
        // eliminates the confusing 3-5s visual lead caused by the projector's network playback buffer!)
        if (castState.activeMode == CastMode.PHONE_LOCAL) {
            DualSubtitleOverlay(
                enText = activeCues.enText,
                zhText = activeCues.zhText,
                primaryLang = primaryLang,
                secondaryLang = secondaryLang,
                fontSizeSp = settings.subtitleFontSizeSp,
                offsetMs = playerState.subtitleOffsetMs,
                showOffsetIndicator = false,
                bottomPadding = if (controlsVisible) 136.dp else 28.dp
            )
        }

        // Interactive Cinema Remote Card when casting to projector
        if (castState.activeMode != CastMode.PHONE_LOCAL) {
            Surface(
                color = Color(0xE6101B24),
                shape = RoundedCornerShape(18.dp),
                border = BorderStroke(1.dp, LensTeal.copy(alpha = 0.75f)),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 24.dp)
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(horizontal = 22.dp, vertical = 18.dp)
                ) {
                    Icon(Icons.Filled.Cast, contentDescription = null, tint = LensTeal, modifier = Modifier.size(34.dp))
                    Text(
                        text = castState.connectedDevice?.name ?: strings.projectorButton,
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = castState.castStatusMessage ?: "1080p • $primaryCodeUpper + $secondaryCodeUpper",
                        color = LensTeal,
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = { viewModel.nudgeSubtitleFontSize(-2f) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text("A−", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                        Text(
                            text = "${settings.subtitleFontSizeSp.toInt()} sp",
                            color = TungstenAmber,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        OutlinedButton(
                            onClick = { viewModel.nudgeSubtitleFontSize(2f) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text("A+", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                    }
                    Button(
                        onClick = onOpenProjectorSheet,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TungstenAmber,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(strings.projectorButton, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    }
                    OutlinedButton(
                        onClick = {
                            viewModel.finishStreamingAndClearCache()
                            Toast.makeText(context, strings.finishShort, Toast.LENGTH_SHORT).show()
                            onBack()
                        },
                        border = BorderStroke(1.dp, AlertCoral.copy(alpha = 0.75f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = AlertCoral),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Filled.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(strings.finishShort, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    }
                }
            }
        }

        // Buffering / Error state overlay
        val activeError = session.streamError ?: playerState.error
        if (activeError != null) {
            Surface(
                color = Color(0xE6150A0A),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, AlertCoral),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(24.dp)
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(18.dp)
                ) {
                    Text(
                        text = activeError,
                        color = AlertCoral,
                        fontWeight = FontWeight.Medium,
                        fontSize = 14.sp
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { viewModel.restartCurrentStream() },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = TungstenAmber,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            )
                        ) {
                            Text("Retry")
                        }
                        if ((session.movie?.candidates?.size ?: 0) > 1) {
                            FilledTonalButton(onClick = { viewModel.tryNextCandidate() }) {
                                Text("Next source")
                            }
                        }
                        OutlinedButton(onClick = onBack) {
                            Text("Back")
                        }
                    }
                }
            }
        } else if (session.isBufferingStream || (playerState.isBuffering && castState.activeMode == CastMode.PHONE_LOCAL)) {
            Surface(
                color = Color(0xD90D1119),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, BorderSubtle),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 20.dp)
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp), color = TungstenAmber, strokeWidth = 2.5.dp)
                        Column {
                            val stageLabel = when {
                                session.directRemoteUrl != null -> "Direct stream (${session.streamTransportLabel})…"
                                torrentState.statusStage.isNotBlank() -> torrentState.statusStage
                                session.isBufferingStream -> "Preparing stream…"
                                else -> "Buffering…"
                            }
                            Text(
                                text = stageLabel,
                                color = Color.White,
                                fontWeight = FontWeight.Medium,
                                fontSize = 14.sp
                            )
                            val rateBps = torrentState.downloadRateBytesPerSec
                            val speedLabel = if (rateBps >= 1024 * 1024) {
                                String.format(Locale.US, "%.1f MB/s", rateBps / (1024.0 * 1024.0))
                            } else {
                                "${rateBps / 1024} KB/s"
                            }
                            val detailLine = if (session.directRemoteUrl != null) {
                                "Direct HTTPS / Local"
                            } else {
                                "$speedLabel • Seeds: ${torrentState.seeds} • Peers: ${torrentState.peers} • DHT: ${torrentState.dhtNodes}"
                            }
                            Text(
                                text = detailLine,
                                color = MutedSlateText,
                                fontSize = 12.sp
                            )
                        }
                    }
                    if ((session.movie?.candidates?.size ?: 0) > 1 && session.directRemoteUrl == null) {
                        OutlinedButton(
                            onClick = { viewModel.tryNextCandidate() },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text("Try next source", fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        // Gesture Feedback Pill
        gestureHudText?.let { hudText ->
            Surface(
                color = Color(0xCC0C1018),
                shape = RoundedCornerShape(999.dp),
                border = BorderStroke(1.dp, BorderSubtle),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(bottom = 84.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp)
                ) {
                    when (gestureHudIcon) {
                        "bright" -> Icon(Icons.Filled.Brightness6, contentDescription = null, tint = TungstenAmber)
                        "vol" -> Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null, tint = LensTeal)
                        else -> Icon(Icons.Filled.FastForwardOrRewind(hudText), contentDescription = null, tint = Color.White)
                    }
                    Text(
                        text = hudText,
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp
                    )
                }
            }
        }

        // Top & Bottom HUD Controls
        AnimatedVisibility(
            visible = controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                // Top Bar (respects system status bar insets — never overlaps clock/VPN icons!)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color(0xE607090E), Color.Transparent)
                            )
                        )
                        .statusBarsPadding()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White)
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = session.movie?.title ?: "DuoCinema",
                            color = Color.White,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val syncColor = when (session.syncStatus) {
                            SubtitleSyncStatus.EMBEDDED,
                            SubtitleSyncStatus.HASH_MATCHED,
                            SubtitleSyncStatus.BILINGUAL_MATCHED,
                            SubtitleSyncStatus.AUDIO_SYNCED,
                            SubtitleSyncStatus.AUTO_SYNCED -> LensTeal
                            SubtitleSyncStatus.TRANSLATED -> TungstenAmber
                            SubtitleSyncStatus.NOT_FOUND -> AlertCoral
                            else -> MutedSlateText
                        }
                        val rateBps = torrentState.downloadRateBytesPerSec
                        val topSpeedLabel = when {
                            session.directRemoteUrl != null -> session.streamTransportLabel
                            rateBps >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB/s • %dp", rateBps / (1024.0 * 1024.0), torrentState.peers)
                            else -> "${rateBps / 1024} KB/s • ${torrentState.peers}p"
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            val badgeText = buildString {
                                append(session.syncStatus.labelFor(strings.langCode))
                                if (abs(session.appliedFpsRate - 1.0) >= 0.005) {
                                    append(if (session.appliedFpsRate > 1.0) " • 25→24" else " • 24→25")
                                }
                                if (playerState.subtitleOffsetMs != 0L) {
                                    append(String.format(Locale.US, " %+.1fs", playerState.subtitleOffsetMs / 1000.0))
                                }
                            }
                            Surface(
                                color = syncColor.copy(alpha = 0.22f),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    text = badgeText,
                                    color = syncColor,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                            Text(
                                text = topSpeedLabel,
                                color = MutedSlateText,
                                fontSize = 11.sp,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Spacer(Modifier.width(6.dp))
                    Button(
                        onClick = onOpenProjectorSheet,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TungstenAmber,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 7.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(Icons.Filled.Cast, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text(strings.projectorButton, fontWeight = FontWeight.SemiBold, fontSize = 12.sp, maxLines = 1, softWrap = false)
                    }
                }

                // Bottom Bar (respects navigation bar insets & fits 100% of controls cleanly in Portrait AND Landscape!)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, Color(0xF007090E))
                            )
                        )
                        .navigationBarsPadding()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    val displayedPos = if (previewSeekMs >= 0L) previewSeekMs else playerState.positionMs
                    val dur = playerState.durationMs.coerceAtLeast(1L)
                    var sliderDragging by remember { mutableStateOf(false) }
                    var sliderPos by remember(displayedPos) { mutableFloatStateOf(displayedPos.toFloat()) }

                    // Row 1: Clean Seek bar
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = AudioTrackSelector.formatTimeMs(if (sliderDragging) sliderPos.toLong() else displayedPos),
                            color = Color.White,
                            fontSize = 12.sp,
                            maxLines = 1,
                            softWrap = false
                        )
                        Slider(
                            value = (if (sliderDragging) sliderPos else displayedPos.toFloat()).coerceIn(0f, dur.toFloat()),
                            onValueChange = {
                                sliderDragging = true
                                sliderPos = it
                            },
                            onValueChangeFinished = {
                                sliderDragging = false
                                viewModel.onPlayerSeekTo(sliderPos.toLong())
                            },
                            valueRange = 0f..dur.toFloat(),
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = AudioTrackSelector.formatTimeMs(playerState.durationMs),
                            color = MutedSlateText,
                            fontSize = 12.sp,
                            maxLines = 1,
                            softWrap = false
                        )
                    }

                    // Row 2: Transport + Audio + Subtitles CC + Speed + Screen Rotation
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { viewModel.onPlayerSeekBy(-10_000L) }) {
                                Icon(Icons.Filled.Replay10, contentDescription = "-10s", tint = Color.White)
                            }
                            IconButton(
                                onClick = { viewModel.onPlayerTogglePlayPause() },
                                modifier = Modifier.size(44.dp)
                            ) {
                                Icon(
                                    imageVector = if (playerState.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                    contentDescription = if (playerState.isPlaying) "Pause" else "Play",
                                    tint = TungstenAmber,
                                    modifier = Modifier.size(32.dp)
                                )
                            }
                            IconButton(onClick = { viewModel.onPlayerSeekBy(10_000L) }) {
                                Icon(Icons.Filled.Forward10, contentDescription = "+10s", tint = Color.White)
                            }
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            IconButton(onClick = { showAudioSheet = true }) {
                                Icon(Icons.Filled.Audiotrack, contentDescription = strings.audioTrackTitle, tint = Color.White)
                            }
                            IconButton(onClick = { showSubtitleSheet = true }) {
                                Icon(Icons.Filled.Subtitles, contentDescription = strings.subtitlesTitle, tint = TungstenAmber)
                            }
                            TextButtonSpeedBadge(
                                speed = playerState.playbackSpeed,
                                onCycleSpeed = {
                                    val speeds = listOf(1.0f, 1.25f, 1.5f, 0.75f)
                                    val idx = speeds.indexOfFirst { abs(it - playerState.playbackSpeed) < 0.05f }
                                    val next = speeds[(idx + 1) % speeds.size]
                                    viewModel.playerManager.setPlaybackSpeed(next)
                                }
                            )
                            IconButton(
                                onClick = {
                                    activity?.requestedOrientation =
                                        if (configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                                            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                                        } else {
                                            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                                        }
                                }
                            ) {
                                Icon(
                                    Icons.Filled.ScreenRotation,
                                    contentDescription = "Повернуть экран",
                                    tint = Color.White,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAudioSheet) {
        ModalBottomSheet(
            onDismissRequest = { showAudioSheet = false },
            containerColor = ProjectorRoomSurface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(strings.audioTrackTitle, style = MaterialTheme.typography.titleMedium)
                val prefAudio = settings.preferredAudioLang
                val prefAudioLabel = if (prefAudio == SupportedLanguages.AUDIO_ORIGINAL) {
                    "Original"
                } else {
                    SupportedLanguages.findByCode(prefAudio)?.displayLabel ?: prefAudio.uppercase(Locale.ROOT)
                }
                Text(
                    text = "${strings.preferredAudioLabel}: $prefAudioLabel",
                    color = MutedSlateText,
                    fontSize = 12.sp
                )
                if (audioTracks.isEmpty()) {
                    Text(
                        text = "Loading container audio tracks…",
                        color = MutedSlateText,
                        fontSize = 13.sp
                    )
                } else {
                    audioTracks.forEach { track ->
                        val isOrig = AudioTrackSelector.isLikelyOriginal(track)
                        val isPreferredMatch = prefAudio != SupportedLanguages.AUDIO_ORIGINAL &&
                            SupportedLanguages.normalizeNullable(track.language) == SupportedLanguages.normalizeNullable(prefAudio)
                        Surface(
                            color = if (track.isSelected) ControlSurfaceAlt else Color.Transparent,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, if (track.isSelected) TungstenAmber else BorderSubtle),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    viewModel.playerManager.selectAudioTrack(track.id)
                                    showAudioSheet = false
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(track.displayTitle, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                                    val badge = when {
                                        isPreferredMatch -> "Preferred ($prefAudioLabel)"
                                        isOrig -> "Original"
                                        else -> null
                                    }
                                    if (badge != null) {
                                        Text(badge, color = LensTeal, fontSize = 11.sp)
                                    }
                                }
                                if (track.isSelected) {
                                    Icon(Icons.Filled.Check, contentDescription = null, tint = TungstenAmber)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSubtitleSheet) {
        ModalBottomSheet(
            onDismissRequest = { showSubtitleSheet = false },
            containerColor = ProjectorRoomSurface
        ) {
            SubtitlePickerSheetContent(
                strings = strings,
                session = session,
                primaryLang = primaryLang,
                secondaryLang = secondaryLang,
                subtitleFontSizeSp = settings.subtitleFontSizeSp,
                onNudgeFontSize = { viewModel.nudgeSubtitleFontSize(it) },
                onSelectPrimary = { viewModel.selectSubtitleTrack("primary", it) },
                onSelectSecondary = { viewModel.selectSubtitleTrack("secondary", it) },
                onLoadLocalSub = { slot ->
                    pendingLocalSubSlot = slot
                    localSubtitlePicker.launch(arrayOf("text/*", "application/x-subrip", "*/*"))
                },
                onTranslateFallback = { viewModel.triggerManualTranslationFallback() }
            )
        }
    }
}

@Composable
private fun CompactOffsetChip(label: String, onClick: () -> Unit) {
    Surface(
        color = ControlSurfaceAlt,
        shape = RoundedCornerShape(7.dp),
        border = BorderStroke(1.dp, BorderSubtle),
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Text(
            text = label,
            color = Color.White,
            fontSize = 11.sp,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun TextButtonSpeedBadge(speed: Float, onCycleSpeed: () -> Unit) {
    Surface(
        color = ControlSurfaceAlt,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.clickable(onClick = onCycleSpeed)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
        ) {
            Icon(Icons.Filled.Speed, contentDescription = null, tint = Color.White, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(3.dp))
            Text(
                text = String.format(Locale.US, "%.2gx", speed),
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

private fun Icons.Filled.FastForwardOrRewind(hudText: String) =
    if (hudText.contains("−") && !hudText.contains("+")) Icons.Filled.Replay10 else Icons.Filled.Forward10

@Composable
private fun SubtitlePickerSheetContent(
    strings: DuoStrings,
    session: ActiveSessionState,
    primaryLang: String,
    secondaryLang: String,
    subtitleFontSizeSp: Float,
    onNudgeFontSize: (Float) -> Unit,
    onSelectPrimary: (SubtitleTrack) -> Unit,
    onSelectSecondary: (SubtitleTrack) -> Unit,
    onLoadLocalSub: (String) -> Unit,
    onTranslateFallback: () -> Unit
) {
    val primaryInfo = SupportedLanguages.findByCode(primaryLang)
    val secondaryInfo = SupportedLanguages.findByCode(secondaryLang)
    val primaryCode = primaryLang.uppercase(Locale.ROOT)
    val secondaryCode = secondaryLang.uppercase(Locale.ROOT)
    val primaryName = primaryInfo?.displayLabel ?: primaryCode
    val secondaryName = secondaryInfo?.displayLabel ?: secondaryCode

    LazyColumn(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("${strings.subtitlesTitle} ($primaryCode + $secondaryCode)", style = MaterialTheme.typography.titleMedium)
                Text(
                    text = session.syncStatus.labelFor(strings.langCode) +
                        if (session.syncDetail.isNotBlank()) " • ${session.syncDetail}" else "",
                    color = LensTeal,
                    fontSize = 12.sp
                )
            }
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(strings.subsSizeLabel, color = MutedSlateText, fontSize = 13.sp)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { onNudgeFontSize(-2f) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp)
                        ) {
                            Text("A−", fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        }
                        Text(
                            text = "${subtitleFontSizeSp.toInt()} sp",
                            color = TungstenAmber,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 4.dp)
                        )
                        OutlinedButton(
                            onClick = { onNudgeFontSize(2f) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp)
                        ) {
                            Text("A+", fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                // Import local .srt / .ass / .vtt subtitle files for either slot
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { onLoadLocalSub("primary") },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Filled.FileOpen, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("Load $primaryCode .srt", fontSize = 12.sp, maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = { onLoadLocalSub("secondary") },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Filled.FileOpen, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("Load $secondaryCode .srt", fontSize = 12.sp, maxLines = 1)
                    }
                }

                FilledTonalButton(
                    onClick = onTranslateFallback,
                    enabled = !session.isTranslating && (session.enCues.isNotEmpty() || session.zhCues.isNotEmpty()),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Filled.Translate, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (session.isTranslating) "Translating…"
                        else "Auto-Translate $primaryCode ↔ $secondaryCode"
                    )
                }
            }
        }

        item {
            HorizontalDivider(color = BorderSubtle)
            Spacer(Modifier.height(4.dp))
            Text("$primaryName (Top)", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        }

        if (session.enTracks.isEmpty()) {
            item { Text("No $primaryCode tracks found yet — load a local .srt or use auto-translate", color = MutedSlateText, fontSize = 12.sp) }
        } else {
            items(session.enTracks, key = { "pri_${it.id}" }) { track ->
                SubtitleTrackRow(
                    track = track,
                    selected = track.id == session.selectedEnTrackId,
                    onClick = { onSelectPrimary(track) }
                )
            }
        }

        item {
            HorizontalDivider(color = BorderSubtle)
            Spacer(Modifier.height(4.dp))
            Text("$secondaryName (Bottom)", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        }

        if (session.zhTracks.isEmpty()) {
            item { Text("No $secondaryCode tracks found — using synced translation or local .srt", color = MutedSlateText, fontSize = 12.sp) }
        } else {
            items(session.zhTracks, key = { "sec_${it.id}" }) { track ->
                SubtitleTrackRow(
                    track = track,
                    selected = track.id == session.selectedZhTrackId,
                    onClick = { onSelectSecondary(track) }
                )
            }
        }
    }
}

@Composable
private fun FpsRateChip(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        color = if (selected) ControlSurfaceAlt else Color.Transparent,
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, if (selected) TungstenAmber else BorderSubtle),
        modifier = modifier.clickable(onClick = onClick)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 7.dp)
        ) {
            Text(
                text = label,
                color = if (selected) TungstenAmber else Color.White,
                fontSize = 11.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun SubtitleTrackRow(
    track: SubtitleTrack,
    selected: Boolean,
    onClick: () -> Unit
) {
    val badge = when {
        track.source == SubtitleSource.EMBEDDED -> "Embedded"
        track.movieHashMatched -> "Exact Hash"
        track.source == SubtitleSource.ASSRT -> "ASSRT"
        track.source == SubtitleSource.SUBDL -> "SubDL"
        else -> "OpenSubtitles"
    }
    Surface(
        color = if (selected) ControlSurfaceAlt else Color.Transparent,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, if (selected) TungstenAmber else BorderSubtle),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val fpsSuffix = track.fps?.let { String.format(Locale.US, " • %.3f fps", it).removeSuffix("0").removeSuffix(".00") } ?: ""
                val biSuffix = if (track.isBilingualHint) " • Bilingual" else ""
                val forcedSuffix = if (track.isForced) " • FORCED" else ""
                Text(
                    text = "$badge • ${track.format.uppercase()}$biSuffix$fpsSuffix$forcedSuffix",
                    color = if (track.movieHashMatched || track.source == SubtitleSource.EMBEDDED || track.isBilingualHint) LensTeal else MutedSlateText,
                    fontSize = 11.sp
                )
            }
            if (selected) {
                Icon(Icons.Filled.Check, contentDescription = null, tint = TungstenAmber)
            }
        }
    }
}
