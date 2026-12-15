package com.duocinema.ui

import android.view.KeyEvent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.ui.PlayerView
import com.duocinema.player.AudioTrackSelector
import com.duocinema.ui.components.DualSubtitleOverlay
import com.duocinema.ui.theme.BorderSubtle
import com.duocinema.ui.theme.CinemaObsidian
import com.duocinema.ui.theme.ControlSurfaceAlt
import com.duocinema.ui.theme.LensTeal
import com.duocinema.ui.theme.MutedSlateText
import com.duocinema.ui.theme.ProjectorRoomSurface
import com.duocinema.ui.theme.TungstenAmber
import kotlinx.coroutines.delay
import java.util.Locale

@Composable
fun ReceiverScreen(
    viewModel: CinemaViewModel,
    onOpenSettings: () -> Unit
) {
    val receiverState by viewModel.receiverState.collectAsState()
    val playerState by viewModel.playerState.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val strings = remember(settings.uiLanguage) { DuoStrings.resolve(settings.uiLanguage) }
    val activeCues by viewModel.activeReceiverCues.collectAsState()

    var showControls by remember { mutableStateOf(true) }
    var lastInteractionSeq by remember { mutableIntStateOf(0) }
    val initialFocusRequester = remember { FocusRequester() }

    DisposableEffect(Unit) {
        onDispose {
            viewModel.playerManager.attachPhonePlayerView(null)
        }
    }

    LaunchedEffect(receiverState.streamUrl) {
        runCatching { initialFocusRequester.requestFocus() }
    }

    LaunchedEffect(showControls, playerState.isPlaying, lastInteractionSeq, receiverState.streamUrl) {
        if (receiverState.streamUrl != null && showControls && playerState.isPlaying) {
            delay(5_000L)
            showControls = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(CinemaObsidian)
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown) {
                    lastInteractionSeq++
                    if (receiverState.streamUrl != null && !showControls) {
                        showControls = true
                    }
                    when (event.nativeKeyEvent.keyCode) {
                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                            viewModel.playerManager.togglePlayPause()
                            true
                        }
                        KeyEvent.KEYCODE_MEDIA_PLAY -> {
                            viewModel.playerManager.play()
                            true
                        }
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                            viewModel.playerManager.pause()
                            true
                        }
                        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                            viewModel.playerManager.seekBy(10_000L)
                            true
                        }
                        KeyEvent.KEYCODE_MEDIA_REWIND -> {
                            viewModel.playerManager.seekBy(-10_000L)
                            true
                        }
                        else -> false
                    }
                } else {
                    false
                }
            }
    ) {
        if (receiverState.streamUrl == null) {
            // Standby 10-foot UI for Android TV / projector receiver
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    color = ProjectorRoomSurface,
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, BorderSubtle),
                    modifier = Modifier.fillMaxWidth(0.86f)
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                        modifier = Modifier.padding(32.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Tv,
                            contentDescription = null,
                            tint = TungstenAmber,
                            modifier = Modifier.size(56.dp)
                        )
                        Text(
                            text = "DuoCinema Receiver Ready",
                            fontSize = 26.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center
                        )
                        Text(
                            text = "${settings.deviceName}\nLAN: ${receiverState.localIp}:${receiverState.port}",
                            color = LensTeal,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center
                        )
                        Text(
                            text = "Open DuoCinema on your phone → Play a movie → Cast / TV → DuoCinema Receiver.\nOr enter ${receiverState.localIp} manually.",
                            color = MutedSlateText,
                            fontSize = 15.sp,
                            textAlign = TextAlign.Center,
                            lineHeight = 22.sp
                        )

                        receiverState.lastCommandSummary?.let { summary ->
                            Surface(
                                color = ControlSurfaceAlt,
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Text(
                                    text = summary,
                                    color = TungstenAmber,
                                    fontSize = 14.sp,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                                )
                            }
                        }

                        Spacer(Modifier.height(6.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TvFocusableButton(
                                label = strings.settingsTitle,
                                icon = Icons.Filled.Settings,
                                isPrimary = true,
                                modifier = Modifier.focusRequester(initialFocusRequester),
                                onClick = onOpenSettings
                            )
                            TvFocusableButton(
                                label = "Phone Mode",
                                icon = Icons.Filled.PhoneAndroid,
                                isPrimary = false,
                                onClick = { viewModel.setReceiverMode(false) }
                            )
                        }
                    }
                }
            }
        } else {
            // Active big-screen playback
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

            DualSubtitleOverlay(
                enText = activeCues.enText,
                zhText = activeCues.zhText,
                primaryLang = settings.primarySubtitleLang,
                secondaryLang = settings.secondarySubtitleLang,
                fontSizeSp = (settings.subtitleFontSizeSp + 4f).coerceAtMost(36f),
                offsetMs = playerState.subtitleOffsetMs,
                showOffsetIndicator = showControls,
                bottomPadding = if (showControls) 130.dp else 32.dp
            )

            if (playerState.isBuffering || receiverState.isLoadingSubs) {
                Surface(
                    color = Color(0xCC0D1119),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.align(Alignment.Center)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(horizontal = 22.dp, vertical = 14.dp)
                    ) {
                        CircularProgressIndicator(color = TungstenAmber, modifier = Modifier.size(24.dp))
                        Text(
                            text = if (receiverState.isLoadingSubs) "Loading dual subtitles…" else "Buffering stream…",
                            fontSize = 16.sp,
                            color = Color.White
                        )
                    }
                }
            }

            AnimatedVisibility(
                visible = showControls,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.fillMaxSize()
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    // Top bar
                    Surface(
                        color = Color(0xCC090B10),
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.TopCenter)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 24.dp, vertical = 14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text(
                                    text = receiverState.currentTitle,
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White
                                )
                                Text(
                                    text = "DuoCinema Receiver • ${receiverState.localIp}:${receiverState.port}",
                                    fontSize = 13.sp,
                                    color = LensTeal
                                )
                            }
                            TvFocusableButton(
                                label = strings.settingsTitle,
                                icon = Icons.Filled.Settings,
                                isPrimary = false,
                                onClick = onOpenSettings
                            )
                        }
                    }

                    // Bottom D-pad control bar
                    Surface(
                        color = Color(0xD9090B10),
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.BottomCenter)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 24.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            val dur = playerState.durationMs.coerceAtLeast(1L)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Text(AudioTrackSelector.formatTimeMs(playerState.positionMs), fontSize = 14.sp)
                                Slider(
                                    value = playerState.positionMs.toFloat().coerceIn(0f, dur.toFloat()),
                                    onValueChange = { viewModel.playerManager.seekTo(it.toLong()) },
                                    valueRange = 0f..dur.toFloat(),
                                    modifier = Modifier.weight(1f)
                                )
                                Text(AudioTrackSelector.formatTimeMs(playerState.durationMs), fontSize = 14.sp, color = MutedSlateText)
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TvFocusableButton(
                                    label = "−10s",
                                    icon = Icons.Filled.Replay10,
                                    isPrimary = false,
                                    onClick = { viewModel.playerManager.seekBy(-10_000L) }
                                )
                                Spacer(Modifier.width(12.dp))
                                TvFocusableButton(
                                    label = if (playerState.isPlaying) "Pause" else "Play",
                                    icon = if (playerState.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                    isPrimary = true,
                                    modifier = Modifier.focusRequester(initialFocusRequester),
                                    onClick = { viewModel.playerManager.togglePlayPause() }
                                )
                                Spacer(Modifier.width(12.dp))
                                TvFocusableButton(
                                    label = "+10s",
                                    icon = Icons.Filled.Forward10,
                                    isPrimary = false,
                                    onClick = { viewModel.playerManager.seekBy(10_000L) }
                                )
                                Spacer(Modifier.width(24.dp))
                                TvFocusableButton(
                                    label = "Subs −0.1s",
                                    icon = null,
                                    isPrimary = false,
                                    onClick = { viewModel.nudgeSubtitleOffset(-100L) }
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = String.format(Locale.US, "%+.1fs", playerState.subtitleOffsetMs / 1000.0),
                                    color = LensTeal,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 15.sp
                                )
                                Spacer(Modifier.width(8.dp))
                                TvFocusableButton(
                                    label = "Subs +0.1s",
                                    icon = null,
                                    isPrimary = false,
                                    onClick = { viewModel.nudgeSubtitleOffset(100L) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvFocusableButton(
    label: String,
    icon: ImageVector?,
    isPrimary: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    var isFocused by remember { mutableStateOf(false) }
    val borderColor = if (isFocused) TungstenAmber else BorderSubtle
    val borderWidth = if (isFocused) 3.dp else 1.dp

    if (isPrimary) {
        Button(
            onClick = onClick,
            colors = ButtonDefaults.buttonColors(
                containerColor = TungstenAmber,
                contentColor = MaterialTheme.colorScheme.onPrimary
            ),
            border = BorderStroke(borderWidth, if (isFocused) Color.White else TungstenAmber),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
            modifier = modifier
                .onFocusChanged { isFocused = it.isFocused }
                .focusable()
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
            }
            Text(label, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        }
    } else {
        OutlinedButton(
            onClick = onClick,
            border = BorderStroke(borderWidth, borderColor),
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = if (isFocused) ControlSurfaceAlt else Color.Transparent,
                contentColor = Color.White
            ),
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
            modifier = modifier
                .onFocusChanged { isFocused = it.isFocused }
                .focusable()
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
            }
            Text(label, fontSize = 15.sp, fontWeight = FontWeight.Medium)
        }
    }
}
