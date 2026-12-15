package com.duocinema.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SettingsInputHdmi
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.duocinema.domain.model.CastMode
import com.duocinema.player.AudioTrackSelector
import com.duocinema.ui.theme.AlertCoral
import com.duocinema.ui.theme.BorderSubtle
import com.duocinema.ui.theme.ControlSurfaceAlt
import com.duocinema.ui.theme.LensTeal
import com.duocinema.ui.theme.MutedSlateText
import com.duocinema.ui.theme.ProjectorRoomSurface
import com.duocinema.ui.theme.TungstenAmber
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProjectorSheet(
    viewModel: CinemaViewModel,
    onDismiss: () -> Unit
) {
    val castState by viewModel.castState.collectAsState()
    val externalDisplays by viewModel.externalDisplays.collectAsState()
    val activeHdmi by viewModel.activeHdmiDisplay.collectAsState()
    val playerState by viewModel.playerState.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val strings = remember(settings.uiLanguage) { DuoStrings.resolve(settings.uiLanguage) }
    val primaryCode = settings.primarySubtitleLang.uppercase(Locale.ROOT)
    val secondaryCode = settings.secondarySubtitleLang.uppercase(Locale.ROOT)
    val pairLabel = "$primaryCode + $secondaryCode"
    val context = LocalContext.current
    val activity = context as? ComponentActivity
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var manualDlnaIp by remember { mutableStateOf("") }
    var manualCompanionIp by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        viewModel.refreshWebTvUrl()
        viewModel.hdmiPresentationHelper.refreshDisplays()
        viewModel.scanDlnaDevices()
        viewModel.scanCompanionDevices()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = ProjectorRoomSurface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = strings.projectorTitle,
                        style = MaterialTheme.typography.headlineSmall
                    )
                    Text(
                        text = strings.projectorSubtitle,
                        color = MutedSlateText,
                        fontSize = 13.sp
                    )
                }
                if (castState.activeMode != CastMode.PHONE_LOCAL) {
                    TextButton(onClick = { viewModel.disconnectCast() }) {
                        Icon(Icons.Filled.Stop, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.width(4.dp))
                        Text(strings.disconnectReturnPhone, color = MaterialTheme.colorScheme.error)
                    }
                }
            }

            castState.castStatusMessage?.let { msg ->
                Surface(
                    color = ControlSurfaceAlt,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, LensTeal.copy(alpha = 0.5f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = msg,
                        color = LensTeal,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            // Live Remote Card when DLNA or Companion is active
            if (castState.activeMode == CastMode.DLNA || castState.activeMode == CastMode.COMPANION) {
                val useLocalPlayerState = castState.activeMode == CastMode.DLNA && castState.isLiveBurnInActive
                ActiveRemoteControlCard(
                    strings = strings,
                    pairLabel = pairLabel,
                    secondaryCode = secondaryCode,
                    mode = castState.activeMode,
                    isLiveBurnIn = useLocalPlayerState,
                    deviceName = castState.connectedDevice?.name ?: "Smart TV",
                    isPlaying = if (useLocalPlayerState) playerState.isPlaying else castState.remoteIsPlaying,
                    positionMs = if (useLocalPlayerState) playerState.positionMs else castState.remotePositionMs,
                    durationMs = playerState.durationMs,
                    subtitleOffsetMs = if (useLocalPlayerState) playerState.subtitleOffsetMs else castState.remoteSubtitleOffsetMs,
                    zhExtraOffsetMs = playerState.zhExtraOffsetMs,
                    subtitleFontSizeSp = settings.subtitleFontSizeSp,
                    onNudgeFontSize = { viewModel.nudgeSubtitleFontSize(it) },
                    onNudgeZhOffset = { viewModel.nudgeZhExtraOffset(it) },
                    onResetZhOffset = { viewModel.resetZhExtraOffset() },
                    onTogglePlayPause = {
                        if (castState.activeMode == CastMode.DLNA) viewModel.dlnaTogglePlayPause()
                        else viewModel.companionTogglePlayPause()
                    },
                    onSeek = { targetMs ->
                        if (castState.activeMode == CastMode.DLNA) viewModel.dlnaSeek(targetMs)
                        else viewModel.companionSeek(targetMs)
                    },
                    onNudgeSubtitle = { deltaMs ->
                        if (useLocalPlayerState) viewModel.nudgeSubtitleOffset(deltaMs)
                        else viewModel.companionNudgeOffset(deltaMs)
                    },
                    onFinishAndClearCache = {
                        viewModel.finishStreamingAndClearCache()
                        Toast.makeText(context, strings.finishShort, Toast.LENGTH_SHORT).show()
                        onDismiss()
                    }
                )
            } else if (castState.activeMode != CastMode.PHONE_LOCAL) {
                OutlinedButton(
                    onClick = {
                        viewModel.finishStreamingAndClearCache()
                        Toast.makeText(context, strings.finishShort, Toast.LENGTH_SHORT).show()
                        onDismiss()
                    },
                    border = BorderStroke(1.dp, AlertCoral.copy(alpha = 0.7f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = AlertCoral),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Filled.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(strings.finishAndClearCache, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            // 1. DLNA / UPnP
            ModeSectionCard(
                icon = Icons.Filled.Cast,
                title = "1. DLNA / UPnP",
                subtitle = "${strings.burnInTitle} ($pairLabel)",
                trailing = {
                    IconButton(
                        onClick = { viewModel.scanDlnaDevices() },
                        enabled = !castState.isScanningDlna
                    ) {
                        if (castState.isScanningDlna) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Filled.Refresh, contentDescription = "Refresh DLNA")
                        }
                    }
                }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = strings.burnInTitle,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp
                        )
                        Text(
                            text = strings.burnInSubtitle,
                            color = MutedSlateText,
                            fontSize = 11.sp
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = castState.dlnaBurnInSubtitles,
                        onCheckedChange = { viewModel.setDlnaBurnInSubtitles(it) }
                    )
                }

                if (castState.dlnaBurnInSubtitles) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = castState.dlnaPrefer1080p,
                            onClick = { viewModel.setDlnaPrefer1080p(true) },
                            label = { Text(strings.mode1080p, fontSize = 11.sp) },
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = !castState.dlnaPrefer1080p,
                            onClick = { viewModel.setDlnaPrefer1080p(false) },
                            label = { Text(strings.mode720p, fontSize = 11.sp) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                if (castState.dlnaDevices.isEmpty()) {
                    Text(
                        text = if (castState.isScanningDlna) "Scanning LAN for DLNA/UPnP renderers…"
                        else "No DLNA renderers found yet. Make sure your TV/projector is on the same Wi-Fi.",
                        color = MutedSlateText,
                        fontSize = 13.sp
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        castState.dlnaDevices.forEach { dev ->
                            val isSelected = castState.connectedDevice?.id == dev.id && castState.activeMode == CastMode.DLNA
                            DeviceActionRow(
                                name = dev.name,
                                detail = "${dev.host}:${dev.port}" + (dev.modelName?.let { " • $it" } ?: ""),
                                isActive = isSelected,
                                actionLabel = if (isSelected) "Active" else "Cast",
                                onClick = { viewModel.castToDlna(dev) }
                            )
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = manualDlnaIp,
                        onValueChange = { manualDlnaIp = it },
                        label = { Text("Manual DLNA IP") },
                        placeholder = { Text("192.168.1.6") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    FilledTonalButton(
                        onClick = { viewModel.connectManualDlnaIp(manualDlnaIp) },
                        enabled = manualDlnaIp.isNotBlank()
                    ) {
                        Text("Cast")
                    }
                }
            }

            // 2. Companion Receiver (Android TV / Projector APK)
            ModeSectionCard(
                icon = Icons.Filled.Tv,
                title = "2. DuoCinema Receiver (Companion APK)",
                subtitle = "Direct stream + native $pairLabel overlay with instant ±0.1s sync",
                trailing = {
                    IconButton(
                        onClick = { viewModel.scanCompanionDevices() },
                        enabled = !castState.isScanningCompanion
                    ) {
                        if (castState.isScanningCompanion) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Filled.Refresh, contentDescription = "Refresh Companion")
                        }
                    }
                }
            ) {
                if (castState.companionDevices.isEmpty()) {
                    Text(
                        text = if (castState.isScanningCompanion) "Listening for UDP beacon on port 8766…"
                        else "Open DuoCinema on your Android TV / projector and enable Receiver Mode in Settings.",
                        color = MutedSlateText,
                        fontSize = 13.sp
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        castState.companionDevices.forEach { dev ->
                            val isSelected = castState.connectedDevice?.id == dev.id && castState.activeMode == CastMode.COMPANION
                            DeviceActionRow(
                                name = dev.name,
                                detail = "${dev.host}:${dev.port}",
                                isActive = isSelected,
                                actionLabel = if (isSelected) "Connected" else "Connect",
                                onClick = { viewModel.castToCompanion(dev) }
                            )
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = manualCompanionIp,
                        onValueChange = { manualCompanionIp = it },
                        label = { Text("Receiver IP") },
                        placeholder = { Text("192.168.1.50") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    FilledTonalButton(
                        onClick = { viewModel.connectManualCompanionIp(manualCompanionIp) },
                        enabled = manualCompanionIp.isNotBlank()
                    ) {
                        Text("Start")
                    }
                }
            }

            // 3. USB-C -> HDMI Presentation
            ModeSectionCard(
                icon = Icons.Filled.SettingsInputHdmi,
                title = "3. USB-C → HDMI Cable",
                subtitle = "Zero-transcode native video + DualSubtitleOverlay on external display",
                trailing = {
                    IconButton(onClick = { viewModel.hdmiPresentationHelper.refreshDisplays() }) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Refresh HDMI")
                    }
                }
            ) {
                if (externalDisplays.isEmpty()) {
                    Text(
                        text = "No external HDMI display detected. Connect a USB-C → HDMI adapter.",
                        color = MutedSlateText,
                        fontSize = 13.sp
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        externalDisplays.forEach { disp ->
                            val isActive = activeHdmi?.displayId == disp.displayId
                            DeviceActionRow(
                                name = disp.name,
                                detail = "${disp.widthPx}×${disp.heightPx}",
                                isActive = isActive,
                                actionLabel = if (isActive) strings.disconnectReturnPhone else "Present",
                                onClick = {
                                    if (isActive) {
                                        viewModel.stopHdmiPresentation()
                                    } else if (activity != null) {
                                        viewModel.startHdmiPresentation(activity, disp.displayId)
                                    }
                                }
                            )
                        }
                    }
                }
            }

            // 4. Web /tv receiver link
            ModeSectionCard(
                icon = Icons.Filled.Language,
                title = "4. Web Receiver (/tv in TV Browser)",
                subtitle = "Open this LAN link (with session token) in any smart TV or projector browser"
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = castState.webTvUrl,
                        color = TungstenAmber,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("DuoCinema TV URL", castState.webTvUrl))
                            Toast.makeText(context, strings.copiedToast, Toast.LENGTH_SHORT).show()
                        }
                    ) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(strings.supportCopyAddress)
                    }
                }
            }
        }
    }
}

@Composable
private fun ModeSectionCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit
) {
    Surface(
        color = ControlSurfaceAlt,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, BorderSubtle),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = TungstenAmber,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Text(subtitle, color = MutedSlateText, fontSize = 12.sp)
                }
                trailing?.invoke()
            }
            HorizontalDivider(
                color = BorderSubtle,
                modifier = Modifier.padding(vertical = 10.dp)
            )
            content()
        }
    }
}

@Composable
private fun DeviceActionRow(
    name: String,
    detail: String,
    isActive: Boolean,
    actionLabel: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(name, fontWeight = FontWeight.Medium, fontSize = 14.sp)
            Text(detail, color = MutedSlateText, fontSize = 12.sp)
        }
        Spacer(Modifier.width(8.dp))
        Button(
            onClick = onClick,
            colors = if (isActive) {
                ButtonDefaults.buttonColors(containerColor = LensTeal, contentColor = MaterialTheme.colorScheme.onSecondary)
            } else {
                ButtonDefaults.buttonColors(containerColor = TungstenAmber, contentColor = MaterialTheme.colorScheme.onPrimary)
            }
        ) {
            if (isActive) {
                Icon(Icons.Filled.CastConnected, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
            }
            Text(actionLabel, fontSize = 13.sp)
        }
    }
}

@Composable
private fun ActiveRemoteControlCard(
    strings: DuoStrings,
    pairLabel: String,
    secondaryCode: String,
    mode: CastMode,
    isLiveBurnIn: Boolean,
    deviceName: String,
    isPlaying: Boolean,
    positionMs: Long,
    durationMs: Long,
    subtitleOffsetMs: Long,
    zhExtraOffsetMs: Long,
    subtitleFontSizeSp: Float,
    onNudgeFontSize: (Float) -> Unit,
    onNudgeZhOffset: (Long) -> Unit,
    onResetZhOffset: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSeek: (Long) -> Unit,
    onNudgeSubtitle: (Long) -> Unit,
    onFinishAndClearCache: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, TungstenAmber.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            val modeBadge = when {
                mode == CastMode.DLNA && isLiveBurnIn -> "DLNA • Burn-in $pairLabel"
                mode == CastMode.DLNA -> "DLNA"
                else -> "Companion"
            }
            Text(
                text = "$deviceName ($modeBadge)",
                fontWeight = FontWeight.SemiBold,
                color = TungstenAmber
            )

            if (durationMs > 0L) {
                var sliderPos by remember(positionMs) { mutableFloatStateOf(positionMs.toFloat()) }
                Slider(
                    value = sliderPos.coerceIn(0f, durationMs.toFloat()),
                    onValueChange = { sliderPos = it },
                    onValueChangeFinished = { onSeek(sliderPos.toLong()) },
                    valueRange = 0f..durationMs.toFloat()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(AudioTrackSelector.formatTimeMs(positionMs), color = MutedSlateText, fontSize = 12.sp)
                    Text(AudioTrackSelector.formatTimeMs(durationMs), color = MutedSlateText, fontSize = 12.sp)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilledTonalButton(
                    onClick = { onSeek((positionMs - 15_000L).coerceAtLeast(0L)) },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Icon(Icons.Filled.FastRewind, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("−15s", maxLines = 1, softWrap = false)
                }
                Button(
                    onClick = onTogglePlayPause,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(if (isPlaying) "Pause" else "Play", maxLines = 1, softWrap = false)
                }
                FilledTonalButton(
                    onClick = { onSeek(positionMs + 15_000L) },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text("+15s", maxLines = 1, softWrap = false)
                    Spacer(Modifier.width(4.dp))
                    Icon(Icons.Filled.FastForward, contentDescription = null, modifier = Modifier.size(18.dp))
                }
            }

            if (mode == CastMode.COMPANION || isLiveBurnIn) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(strings.subsSizeLabel, fontSize = 13.sp, color = MutedSlateText)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(
                            onClick = { onNudgeFontSize(-2f) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp)
                        ) { Text("A−", fontSize = 13.sp, fontWeight = FontWeight.Bold) }
                        Text(
                            text = "${subtitleFontSizeSp.toInt()} sp",
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp,
                            color = TungstenAmber
                        )
                        OutlinedButton(
                            onClick = { onNudgeFontSize(2f) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp)
                        ) { Text("A+", fontSize = 13.sp, fontWeight = FontWeight.Bold) }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("$secondaryCode:", fontSize = 13.sp, color = MutedSlateText)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(
                            onClick = { onNudgeZhOffset(-250L) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) { Text(strings.earlierBtn, fontSize = 11.sp, fontWeight = FontWeight.SemiBold) }
                        TextButton(
                            onClick = onResetZhOffset,
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = String.format(Locale.US, "%+.2fs", zhExtraOffsetMs / 1000.0),
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.sp,
                                color = if (zhExtraOffsetMs == 0L) MutedSlateText else LensTeal
                            )
                        }
                        OutlinedButton(
                            onClick = { onNudgeZhOffset(250L) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) { Text(strings.laterBtn, fontSize = 11.sp, fontWeight = FontWeight.SemiBold) }
                    }
                }
                if (isLiveBurnIn) {
                    Text(
                        text = strings.burnInBufferHint,
                        color = MutedSlateText,
                        fontSize = 11.sp,
                        lineHeight = 15.sp
                    )
                }
            }

            OutlinedButton(
                onClick = onFinishAndClearCache,
                border = BorderStroke(1.dp, AlertCoral.copy(alpha = 0.7f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = AlertCoral),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Filled.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(strings.finishAndClearCache, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
