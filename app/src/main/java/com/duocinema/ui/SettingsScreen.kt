package com.duocinema.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.duocinema.domain.model.SupportedLanguages
import com.duocinema.ui.theme.AlertCoral
import com.duocinema.ui.theme.BorderSubtle
import com.duocinema.ui.theme.CinemaObsidian
import com.duocinema.ui.theme.ControlSurfaceAlt
import com.duocinema.ui.theme.LensTeal
import com.duocinema.ui.theme.MutedSlateText
import com.duocinema.ui.theme.ProjectorRoomSurface
import com.duocinema.ui.theme.SubtitleAmber
import com.duocinema.ui.theme.TungstenAmber
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    viewModel: CinemaViewModel,
    onBack: () -> Unit,
    onOpenSupport: () -> Unit = {}
) {
    val settings by viewModel.settings.collectAsState()
    val cacheBytes by viewModel.cacheSizeBytes.collectAsState()
    val addonStatus by viewModel.addonStatusMessage.collectAsState()
    val strings = remember(settings.uiLanguage) { DuoStrings.resolve(settings.uiLanguage) }

    var osKey by remember(settings.openSubtitlesApiKey) { mutableStateOf(settings.openSubtitlesApiKey) }
    var subDlKey by remember(settings.subDlApiKey) { mutableStateOf(settings.subDlApiKey) }
    var assrtToken by remember(settings.assrtToken) { mutableStateOf(settings.assrtToken) }
    var rdToken by remember(settings.realDebridToken) { mutableStateOf(settings.realDebridToken) }
    var tbToken by remember(settings.torBoxToken) { mutableStateOf(settings.torBoxToken) }
    var deviceName by remember(settings.deviceName) { mutableStateOf(settings.deviceName) }
    var newAddonUrl by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        viewModel.refreshCacheSize()
    }

    Scaffold(
        containerColor = CinemaObsidian,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = CinemaObsidian),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                title = { Text("DuoCinema • ${strings.settingsTitle}", fontWeight = FontWeight.SemiBold) }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. Any Two Subtitle Languages + Audio Language + UI Language
            item {
                SettingsCard(title = strings.languagesSectionTitle) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(strings.primarySubLangLabel, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        FilledTonalButton(
                            onClick = { viewModel.swapSubtitleLanguages() },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                        ) {
                            Icon(Icons.Filled.SwapHoriz, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                "${settings.primarySubtitleLang.uppercase()} ⇄ ${settings.secondarySubtitleLang.uppercase()}",
                                fontSize = 11.sp
                            )
                        }
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        SupportedLanguages.ALL.forEach { lang ->
                            FilterChip(
                                selected = settings.primarySubtitleLang == lang.code,
                                onClick = { viewModel.setPrimarySubtitleLang(lang.code) },
                                label = { Text("${lang.shortBadge} ${lang.nativeName}", fontSize = 12.sp) }
                            )
                        }
                    }

                    HorizontalDivider(color = BorderSubtle)

                    Text(strings.secondarySubLangLabel, color = SubtitleAmber, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        SupportedLanguages.ALL.forEach { lang ->
                            FilterChip(
                                selected = settings.secondarySubtitleLang == lang.code,
                                onClick = { viewModel.setSecondarySubtitleLang(lang.code) },
                                label = { Text("${lang.shortBadge} ${lang.nativeName}", fontSize = 12.sp) }
                            )
                        }
                    }

                    HorizontalDivider(color = BorderSubtle)

                    Text(strings.preferredAudioLabel, color = LensTeal, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        FilterChip(
                            selected = settings.preferredAudioLang == SupportedLanguages.AUDIO_ORIGINAL,
                            onClick = { viewModel.setPreferredAudioLang(SupportedLanguages.AUDIO_ORIGINAL) },
                            label = { Text("Original", fontSize = 12.sp) }
                        )
                        SupportedLanguages.ALL.forEach { lang ->
                            FilterChip(
                                selected = settings.preferredAudioLang == lang.code,
                                onClick = { viewModel.setPreferredAudioLang(lang.code) },
                                label = { Text("${lang.shortBadge} ${lang.nativeName}", fontSize = 12.sp) }
                            )
                        }
                    }

                    HorizontalDivider(color = BorderSubtle)

                    Text(strings.uiLanguageLabel, color = MutedSlateText, fontSize = 13.sp)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            "system" to "Auto",
                            "en" to "English",
                            "ru" to "Русский",
                            "zh" to "简体中文"
                        ).forEach { (code, label) ->
                            FilterChip(
                                selected = settings.uiLanguage == code,
                                onClick = { viewModel.setUiLanguage(code) },
                                label = { Text(label, fontSize = 12.sp) }
                            )
                        }
                    }
                }
            }

            // 2. Dual Subtitle Font Size & Live Preview
            item {
                val pBadge = settings.primarySubtitleLang.uppercase(Locale.ROOT)
                val sBadge = settings.secondarySubtitleLang.uppercase(Locale.ROOT)
                SettingsCard(title = "Subtitle Size ($pBadge + $sBadge)") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Font size", color = MutedSlateText, fontSize = 13.sp)
                        Text(
                            text = "${settings.subtitleFontSizeSp.toInt()} sp",
                            color = TungstenAmber,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Slider(
                        value = settings.subtitleFontSizeSp,
                        onValueChange = { viewModel.setSubtitleFontSizeSp(it) },
                        valueRange = 14f..36f
                    )

                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF06080C), RoundedCornerShape(10.dp))
                            .padding(14.dp)
                    ) {
                        Text(
                            text = sampleLineForLanguage(settings.primarySubtitleLang),
                            color = Color.White,
                            fontSize = settings.subtitleFontSizeSp.sp,
                            fontWeight = FontWeight.SemiBold,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                localeList = LocaleList(SupportedLanguages.bcp47ForLocaleList(settings.primarySubtitleLang))
                            )
                        )
                        Text(
                            text = sampleLineForLanguage(settings.secondarySubtitleLang),
                            color = SubtitleAmber,
                            fontSize = (settings.subtitleFontSizeSp * 1.10f).sp,
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                localeList = LocaleList(SupportedLanguages.bcp47ForLocaleList(settings.secondarySubtitleLang))
                            ),
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                }
            }

            // 3. Stremio-Compatible Add-ons
            item {
                SettingsCard(title = strings.addonsTitle) {
                    Text(strings.addonsSubtitle, color = MutedSlateText, fontSize = 12.sp)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = newAddonUrl,
                            onValueChange = { newAddonUrl = it },
                            placeholder = { Text(strings.addonsUrlHint, fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        FilledTonalButton(
                            onClick = {
                                viewModel.addStremioAddon(newAddonUrl)
                                newAddonUrl = ""
                            },
                            enabled = newAddonUrl.isNotBlank()
                        ) {
                            Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                    }

                    addonStatus?.let { msg ->
                        Text(msg, color = LensTeal, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    }

                    if (settings.installedAddonUrls.isEmpty()) {
                        Text(strings.addonsEmpty, color = MutedSlateText, fontSize = 12.sp)
                    } else {
                        settings.installedAddonUrls.forEach { url ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = url,
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(onClick = { viewModel.removeStremioAddon(url) }) {
                                    Icon(Icons.Filled.Close, contentDescription = "Remove", tint = AlertCoral)
                                }
                            }
                        }
                    }
                }
            }

            // 4. Phone vs TV Receiver Mode
            item {
                SettingsCard(title = "Device Mode") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "TV / Projector Receiver Mode",
                                fontWeight = FontWeight.Medium,
                                fontSize = 15.sp
                            )
                            Text(
                                text = if (settings.isReceiverMode) {
                                    "10-foot Android TV / Projector receiver screen enabled"
                                } else {
                                    "Phone controller mode: browse, play, sync dual subtitles & cast"
                                },
                                color = MutedSlateText,
                                fontSize = 12.sp
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(
                            checked = settings.isReceiverMode,
                            onCheckedChange = { viewModel.setReceiverMode(it) }
                        )
                    }

                    OutlinedTextField(
                        value = deviceName,
                        onValueChange = {
                            deviceName = it
                            viewModel.setDeviceName(it)
                        },
                        label = { Text("LAN Device Name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            // 5. Local Stream Cache Limit & Clear
            item {
                SettingsCard(title = "Local Stream Cache") {
                    val cacheMb = cacheBytes / (1024.0 * 1024.0)
                    val cacheStr = if (cacheMb >= 1024.0) {
                        String.format(Locale.US, "%.2f GB", cacheMb / 1024.0)
                    } else {
                        String.format(Locale.US, "%.1f MB", cacheMb)
                    }
                    Text(
                        text = "Used: $cacheStr • Limit: ${settings.maxCacheGb} GB",
                        color = LensTeal,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )

                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(1, 2, 4, 8).forEach { gb ->
                            FilterChip(
                                selected = settings.maxCacheGb == gb,
                                onClick = { viewModel.setMaxCacheGb(gb) },
                                label = { Text("$gb GB") }
                            )
                        }
                    }

                    OutlinedButton(
                        onClick = { viewModel.clearTorrentCache() },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = AlertCoral),
                        border = BorderStroke(1.dp, AlertCoral.copy(alpha = 0.6f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Filled.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Clear Cache Now")
                    }
                }
            }

            // 6. Optional Encrypted API Keys (AndroidKeyStore AES-256-GCM)
            item {
                SettingsCard(title = "Optional API Keys (Hardware-Encrypted)") {
                    Text(
                        text = "Encrypted on-device via AndroidKeyStore AES-256-GCM. Never uploaded anywhere.",
                        color = MutedSlateText,
                        fontSize = 12.sp
                    )
                    SecretKeyField(label = "OpenSubtitles API Key", value = osKey, onValueChange = { osKey = it })
                    SecretKeyField(label = "SubDL API Key", value = subDlKey, onValueChange = { subDlKey = it })
                    SecretKeyField(label = "ASSRT Token (Chinese fansubs)", value = assrtToken, onValueChange = { assrtToken = it })
                    SecretKeyField(label = "Real-Debrid Token (Optional HTTPS CDN)", value = rdToken, onValueChange = { rdToken = it })
                    SecretKeyField(label = "TorBox Token (Optional HTTPS CDN)", value = tbToken, onValueChange = { tbToken = it })
                    Button(
                        onClick = {
                            viewModel.setOpenSubtitlesApiKey(osKey)
                            viewModel.setSubDlApiKey(subDlKey)
                            viewModel.setAssrtToken(assrtToken)
                            viewModel.setRealDebridToken(rdToken)
                            viewModel.setTorBoxToken(tbToken)
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TungstenAmber,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Save Encrypted Keys", fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            // 7. Support DuoCinema & GPL-3.0 / Commercial Licensing
            item {
                SettingsCard(title = strings.supportTitle) {
                    Text(strings.supportSubtitle, color = MutedSlateText, fontSize = 12.sp)
                    Button(
                        onClick = onOpenSupport,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = TungstenAmber,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Filled.Favorite, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(strings.supportTitle, fontWeight = FontWeight.SemiBold)
                    }
                    Text(strings.licenseNote, color = MutedSlateText, fontSize = 11.sp)
                }
            }
        }
    }
}

private fun sampleLineForLanguage(code: String): String = when (SupportedLanguages.normalize(code)) {
    "zh" -> "我们仍在穿越风暴。"
    "ru" -> "Мы всё ещё летим сквозь бурю."
    "es" -> "Todavía estamos volando a través de la tormenta."
    "fr" -> "Nous volons encore à travers la tempête."
    "de" -> "Wir fliegen immer noch durch den Sturm."
    "ja" -> "私たちはまだ嵐の中を飛んでいる。"
    "ko" -> "우리는 여전히 폭풍 속을 날고 있어요."
    "pt" -> "Ainda estamos voando pela tempestade."
    "it" -> "Stiamo ancora volando nella tempesta."
    "ar" -> "ما زلنا نحلق عبر العاصفة."
    "he" -> "אנחנו עדיין טסים דרך הסופה."
    "tr" -> "Hâlâ fırtınanın içinden uçuyoruz."
    "hi" -> "हम अभी भी तूफ़ान के बीच से उड़ रहे हैं।"
    "uk" -> "Ми все ще летимо крізь бурю."
    "pl" -> "Wciąż lecimy przez burzę."
    else -> "We are still flying through the storm."
}

@Composable
private fun SettingsCard(
    title: String,
    content: @Composable () -> Unit
) {
    Surface(
        color = ProjectorRoomSurface,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, BorderSubtle),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            HorizontalDivider(color = BorderSubtle)
            content()
        }
    }
}

@Composable
private fun SecretKeyField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit
) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }) {
                Icon(
                    imageVector = if (visible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                    contentDescription = if (visible) "Hide" else "Show"
                )
            }
        },
        modifier = Modifier.fillMaxWidth()
    )
}
