package com.duocinema.ui

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.duocinema.data.WatchHistoryEntry
import com.duocinema.data.WatchHistoryStore
import com.duocinema.domain.model.CastMode
import com.duocinema.domain.model.MovieItem
import com.duocinema.domain.model.TorrentCandidate
import com.duocinema.player.AudioTrackSelector
import com.duocinema.ui.components.PosterImage
import com.duocinema.ui.theme.AlertCoral
import com.duocinema.ui.theme.BorderSubtle
import com.duocinema.ui.theme.CinemaObsidian
import com.duocinema.ui.theme.ControlSurfaceAlt
import com.duocinema.ui.theme.LensTeal
import com.duocinema.ui.theme.MutedSlateText
import com.duocinema.ui.theme.ProjectorRoomSurface
import com.duocinema.ui.theme.TungstenAmber
import okhttp3.OkHttpClient
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun HomeScreen(
    viewModel: CinemaViewModel,
    onOpenPlayer: () -> Unit,
    onOpenProjectorSheet: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSupport: () -> Unit = {}
) {
    val searchState by viewModel.searchState.collectAsState()
    val session by viewModel.session.collectAsState()
    val castState by viewModel.castState.collectAsState()
    val playerState by viewModel.playerState.collectAsState()
    val watchHistory by viewModel.watchHistory.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val strings = remember(settings.uiLanguage) { DuoStrings.resolve(settings.uiLanguage) }
    val langPairBadge = "${settings.primarySubtitleLang.uppercase(Locale.ROOT)} + ${settings.secondarySubtitleLang.uppercase(Locale.ROOT)}"
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val expandedMovieIds = remember { mutableStateMapOf<String, Boolean>() }

    val localVideoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            val displayName = resolveDocumentDisplayName(context, uri) ?: "Local Video"
            viewModel.playLocalVideoUri(uri, displayName)
            onOpenPlayer()
        }
    }

    val torrentFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val bytes = runCatching {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }.getOrNull()
            if (bytes != null && bytes.isNotEmpty()) {
                val fileName = resolveDocumentDisplayName(context, uri) ?: "movie.torrent"
                viewModel.playTorrentBytes(bytes, fileName)
                onOpenPlayer()
            }
        }
    }

    Scaffold(
        containerColor = CinemaObsidian,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = CinemaObsidian),
                title = {
                    Column {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "DuoCinema",
                                fontWeight = FontWeight.Bold,
                                fontSize = 20.sp
                            )
                            Surface(
                                color = ControlSurfaceAlt,
                                shape = RoundedCornerShape(8.dp),
                                border = BorderStroke(1.dp, TungstenAmber.copy(alpha = 0.5f)),
                                modifier = Modifier.clickable(onClick = onOpenSettings)
                            ) {
                                Text(
                                    text = langPairBadge,
                                    color = TungstenAmber,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                )
                            }
                        }
                        Text(
                            text = strings.appSubtitle,
                            color = MutedSlateText,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                actions = {
                    IconButton(onClick = onOpenSupport) {
                        Icon(
                            imageVector = Icons.Filled.Favorite,
                            contentDescription = strings.supportTitle,
                            tint = AlertCoral,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    IconButton(onClick = onOpenProjectorSheet) {
                        val isCasting = castState.activeMode != CastMode.PHONE_LOCAL
                        Icon(
                            imageVector = if (isCasting) Icons.Filled.CastConnected else Icons.Filled.Cast,
                            contentDescription = strings.projectorButton,
                            tint = if (isCasting) LensTeal else TungstenAmber
                        )
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Filled.Settings, contentDescription = strings.settingsTitle)
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Active Now-Playing / Projector Cast Banner
            if (session.movie != null) {
                item(key = "active_now_playing") {
                    ActiveNowPlayingBanner(
                        strings = strings,
                        title = session.movie?.title.orEmpty(),
                        posterUrl = session.movie?.posterUrl,
                        year = session.movie?.year,
                        isCasting = castState.activeMode != CastMode.PHONE_LOCAL,
                        deviceName = castState.connectedDevice?.name,
                        isPlaying = if (castState.activeMode == CastMode.DLNA && !castState.isLiveBurnInActive) {
                            castState.remoteIsPlaying
                        } else {
                            playerState.isPlaying
                        },
                        positionMs = playerState.positionMs,
                        durationMs = playerState.durationMs,
                        httpClient = viewModel.getSharedHttpClient(),
                        onOpenPlayer = onOpenPlayer,
                        onTogglePlayPause = { viewModel.onPlayerTogglePlayPause() },
                        onOpenProjector = onOpenProjectorSheet,
                        onFinishAndClearCache = {
                            viewModel.finishStreamingAndClearCache()
                            Toast.makeText(context, strings.finishShort, Toast.LENGTH_SHORT).show()
                        }
                    )
                }
            }

            // Sleek Unified Search Bar
            item(key = "search_bar") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = searchState.query,
                            onValueChange = { viewModel.onQueryChanged(it) },
                            placeholder = { Text(strings.searchPlaceholder, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            singleLine = true,
                            shape = RoundedCornerShape(16.dp),
                            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null, tint = TungstenAmber) },
                            trailingIcon = {
                                if (searchState.query.isNotEmpty()) {
                                    IconButton(onClick = { viewModel.onQueryChanged("") }) {
                                        Icon(Icons.Filled.Clear, contentDescription = strings.clearLabel)
                                    }
                                }
                            },
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(
                                onSearch = {
                                    focusManager.clearFocus()
                                    viewModel.launchDirectInput(searchState.query, onOpenPlayer)
                                }
                            ),
                            modifier = Modifier.weight(1f)
                        )

                        FilledTonalIconButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                val pasted = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
                                if (pasted.isNotEmpty()) {
                                    viewModel.onQueryChanged(pasted)
                                    if (pasted.startsWith("magnet:?", ignoreCase = true) ||
                                        pasted.startsWith("http://", ignoreCase = true) ||
                                        pasted.startsWith("https://", ignoreCase = true) ||
                                        pasted.startsWith("stremio://", ignoreCase = true)
                                    ) {
                                        viewModel.launchDirectInput(pasted, onOpenPlayer)
                                    }
                                }
                            },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(Icons.Filled.ContentPaste, contentDescription = strings.pasteLink)
                        }

                        FilledTonalIconButton(
                            onClick = { localVideoPicker.launch(arrayOf("video/*")) },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(Icons.Filled.VideoFile, contentDescription = strings.openLocalFile, tint = TungstenAmber)
                        }
                    }

                    // Quick Action Strip: Local Video, .torrent file, Stremio Add-ons
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilledTonalButton(
                            onClick = { localVideoPicker.launch(arrayOf("video/*")) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Filled.VideoFile, contentDescription = null, modifier = Modifier.size(16.dp), tint = TungstenAmber)
                            Spacer(Modifier.width(5.dp))
                            Text(strings.openLocalFile, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = { torrentFilePicker.launch(arrayOf("application/x-bittorrent", "*/*")) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(".torrent", fontSize = 12.sp, maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = onOpenSettings,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.Filled.Extension, contentDescription = null, modifier = Modifier.size(16.dp), tint = LensTeal)
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = "${settings.installedAddonUrls.size}",
                                fontSize = 12.sp,
                                color = LensTeal,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    if (searchState.query.isNotBlank()) {
                        Button(
                            onClick = {
                                focusManager.clearFocus()
                                viewModel.launchDirectInput(searchState.query, onOpenPlayer)
                            },
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = TungstenAmber,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            val trimmedQ = searchState.query.trim()
                            val isDirectLink = trimmedQ.startsWith("magnet:?", ignoreCase = true) ||
                                trimmedQ.startsWith("http://", ignoreCase = true) ||
                                trimmedQ.startsWith("https://", ignoreCase = true) ||
                                trimmedQ.startsWith("stremio://", ignoreCase = true)
                            Text(
                                text = if (isDirectLink) strings.playNow else "Search \"${trimmedQ.take(28)}\"",
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }

                    if (searchState.isSearching) {
                        LinearProgressIndicator(
                            color = TungstenAmber,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(999.dp))
                        )
                    }
                }
            }

            // Continue Watching / Lightweight Watch History (< 10 KB total, zero video bloat!)
            if (watchHistory.isNotEmpty()) {
                item(key = "watch_history_section") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    Icons.Filled.History,
                                    contentDescription = null,
                                    tint = TungstenAmber,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = strings.continueWatching,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 15.sp
                                )
                            }
                            TextButton(
                                onClick = { viewModel.clearWatchHistory() },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text(strings.clearLabel, fontSize = 12.sp, color = MutedSlateText)
                            }
                        }

                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            items(watchHistory, key = { it.id }) { entry ->
                                WatchHistoryCard(
                                    entry = entry,
                                    httpClient = viewModel.getSharedHttpClient(),
                                    onResume = {
                                        viewModel.resumeFromHistory(entry)
                                        onOpenPlayer()
                                    },
                                    onRemove = { viewModel.removeHistoryEntry(entry.id) }
                                )
                            }
                        }
                    }
                }
            }

            searchState.error?.let { err ->
                item {
                    Surface(
                        color = AlertCoral.copy(alpha = 0.14f),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, AlertCoral.copy(alpha = 0.5f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = err,
                            color = AlertCoral,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }
            }

            if (!searchState.hasSearched && searchState.movies.isEmpty()) {
                item(key = "open_demo_catalog") {
                    InstantDemoCatalogSection(
                        strings = strings,
                        demoMovies = viewModel.demoCatalogMovies,
                        installedAddonCount = settings.installedAddonUrls.size,
                        httpClient = viewModel.getSharedHttpClient(),
                        onPlayDemoMovie = { demo ->
                            viewModel.playBest(demo)
                            onOpenPlayer()
                        },
                        onOpenSettings = onOpenSettings
                    )
                }
            }

            items(searchState.movies, key = { it.id }) { movie ->
                val isExpanded = expandedMovieIds[movie.id] == true
                val savedResume = remember(watchHistory, movie.id) {
                    WatchHistoryStore.findResumeEntry(
                        watchHistory,
                        movie.imdbId,
                        movie.bestCandidate?.infoHash,
                        movie.title
                    )
                }
                MovieResultCard(
                    strings = strings,
                    movie = movie,
                    resumeEntry = savedResume,
                    httpClient = viewModel.getSharedHttpClient(),
                    isExpanded = isExpanded,
                    onToggleExpand = {
                        val next = !isExpanded
                        expandedMovieIds[movie.id] = next
                        if (next) {
                            viewModel.enrichMovieCandidates(movie)
                        }
                    },
                    onPlayBest = {
                        viewModel.playBest(movie)
                        onOpenPlayer()
                    },
                    onPlayCandidate = { candidate ->
                        viewModel.playCandidate(movie, candidate)
                        onOpenPlayer()
                    }
                )
            }
        }
    }
}

private fun resolveDocumentDisplayName(context: Context, uri: Uri): String? {
    if (uri.scheme.equals("content", ignoreCase = true)) {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return cursor.getString(idx)
                }
            }
        }
    }
    return uri.lastPathSegment?.substringAfterLast('/')
}

@Composable
private fun ActiveNowPlayingBanner(
    strings: DuoStrings,
    title: String,
    posterUrl: String?,
    year: Int?,
    isCasting: Boolean,
    deviceName: String?,
    isPlaying: Boolean,
    positionMs: Long,
    durationMs: Long,
    httpClient: OkHttpClient,
    onOpenPlayer: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onOpenProjector: () -> Unit,
    onFinishAndClearCache: () -> Unit
) {
    Surface(
        color = ControlSurfaceAlt,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, if (isCasting) LensTeal.copy(alpha = 0.7f) else TungstenAmber.copy(alpha = 0.6f)),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpenPlayer)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                PosterImage(
                    url = posterUrl,
                    title = title,
                    year = year,
                    httpClient = httpClient,
                    modifier = Modifier
                        .width(42.dp)
                        .height(60.dp)
                        .clip(RoundedCornerShape(8.dp))
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = if (isCasting) "${strings.castingTo} • ${deviceName ?: "TV"}" else strings.nowPlaying,
                        color = if (isCasting) LensTeal else TungstenAmber,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = title,
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (durationMs > 0L) {
                        Text(
                            text = "${AudioTrackSelector.formatTimeMs(positionMs)} / ${AudioTrackSelector.formatTimeMs(durationMs)}",
                            color = MutedSlateText,
                            fontSize = 11.sp
                        )
                    }
                }
                IconButton(onClick = onTogglePlayPause) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (isPlaying) "Pause" else "Play",
                        tint = TungstenAmber,
                        modifier = Modifier.size(28.dp)
                    )
                }
                IconButton(onClick = onOpenProjector) {
                    Icon(
                        imageVector = if (isCasting) Icons.Filled.CastConnected else Icons.Filled.Cast,
                        contentDescription = strings.projectorButton,
                        tint = if (isCasting) LensTeal else Color.White
                    )
                }
                IconButton(onClick = onFinishAndClearCache) {
                    Icon(
                        imageVector = Icons.Filled.Stop,
                        contentDescription = strings.finishShort,
                        tint = AlertCoral
                    )
                }
            }
            if (durationMs > 0L) {
                LinearProgressIndicator(
                    progress = { (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) },
                    color = if (isCasting) LensTeal else TungstenAmber,
                    trackColor = BorderSubtle,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(999.dp))
                )
            }
        }
    }
}

@Composable
private fun WatchHistoryCard(
    entry: WatchHistoryEntry,
    httpClient: OkHttpClient,
    onResume: () -> Unit,
    onRemove: () -> Unit
) {
    Surface(
        color = ProjectorRoomSurface,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, BorderSubtle),
        modifier = Modifier
            .width(148.dp)
            .clickable(onClick = onResume)
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(172.dp)
            ) {
                PosterImage(
                    url = entry.posterUrl,
                    title = entry.title,
                    year = entry.year,
                    httpClient = httpClient,
                    modifier = Modifier.fillMaxSize()
                )
                // Dark bottom scrim for legible timestamp badge
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(64.dp)
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(listOf(Color.Transparent, Color(0xEE080B12)))
                        )
                )
                // Discreet remove button
                Surface(
                    color = Color(0xAA080B12),
                    shape = CircleShape,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .size(24.dp)
                        .clickable(onClick = onRemove)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Filled.Close,
                            contentDescription = "Remove from history",
                            tint = Color.White,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
                // Play badge + position stamp
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Surface(
                        color = TungstenAmber,
                        shape = CircleShape,
                        modifier = Modifier.size(24.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Filled.PlayArrow,
                                contentDescription = null,
                                tint = Color.Black,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                    Text(
                        text = if (entry.shouldAutoResume) AudioTrackSelector.formatTimeMs(entry.positionMs) else "Restart",
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            // Progress bar
            LinearProgressIndicator(
                progress = { entry.progressFraction },
                color = TungstenAmber,
                trackColor = ControlSurfaceAlt,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
            )

            Column(
                modifier = Modifier.padding(horizontal = 9.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = entry.title,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val subLabel = when {
                    entry.isCompleted -> "Watched"
                    entry.remainingMinutes > 0 -> "${entry.remainingMinutes}m left"
                    entry.year != null -> entry.year.toString()
                    else -> entry.quality
                }
                Text(
                    text = subLabel,
                    color = if (entry.isCompleted) LensTeal else MutedSlateText,
                    fontSize = 10.sp,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun InstantDemoCatalogSection(
    strings: DuoStrings,
    demoMovies: List<MovieItem>,
    installedAddonCount: Int,
    httpClient: OkHttpClient,
    onPlayDemoMovie: (MovieItem) -> Unit,
    onOpenSettings: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = strings.demoCatalogTitle,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = strings.demoCatalogSubtitle,
                color = MutedSlateText,
                fontSize = 12.sp
            )
        }

        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(demoMovies, key = { it.id }) { movie ->
                Surface(
                    color = ProjectorRoomSurface,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, BorderSubtle),
                    modifier = Modifier
                        .width(164.dp)
                        .clickable { onPlayDemoMovie(movie) }
                ) {
                    Column {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(184.dp)
                        ) {
                            PosterImage(
                                url = movie.posterUrl,
                                title = movie.title,
                                year = movie.year,
                                httpClient = httpClient,
                                modifier = Modifier.fillMaxSize()
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(72.dp)
                                    .align(Alignment.BottomCenter)
                                    .background(
                                        Brush.verticalGradient(listOf(Color.Transparent, Color(0xEE080B12)))
                                    )
                            )
                            Surface(
                                color = LensTeal.copy(alpha = 0.88f),
                                shape = RoundedCornerShape(6.dp),
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(8.dp)
                            ) {
                                Text(
                                    text = movie.bestCandidate?.source ?: "Open License",
                                    color = Color.Black,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .align(Alignment.BottomStart)
                                    .padding(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Surface(
                                    color = TungstenAmber,
                                    shape = CircleShape,
                                    modifier = Modifier.size(26.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            Icons.Filled.PlayArrow,
                                            contentDescription = null,
                                            tint = Color.Black,
                                            modifier = Modifier.size(17.dp)
                                        )
                                    }
                                }
                                Text(
                                    text = strings.playNow,
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = movie.title,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = listOfNotNull(
                                    movie.year?.toString(),
                                    movie.runtimeMinutes?.let { "${it}m" }
                                ).joinToString(" • "),
                                color = MutedSlateText,
                                fontSize = 11.sp,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }

        Surface(
            color = ProjectorRoomSurface,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, BorderSubtle),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    Icons.Filled.Extension,
                    contentDescription = null,
                    tint = LensTeal,
                    modifier = Modifier.size(26.dp)
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = strings.addonsTitle,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp
                    )
                    Text(
                        text = if (installedAddonCount == 0) strings.addonsSubtitle else "$installedAddonCount active add-on(s)",
                        color = MutedSlateText,
                        fontSize = 12.sp
                    )
                }
                OutlinedButton(
                    onClick = onOpenSettings,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(strings.settingsTitle, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun MovieResultCard(
    strings: DuoStrings,
    movie: MovieItem,
    resumeEntry: WatchHistoryEntry?,
    httpClient: OkHttpClient,
    isExpanded: Boolean,
    onToggleExpand: () -> Unit,
    onPlayBest: () -> Unit,
    onPlayCandidate: (TorrentCandidate) -> Unit
) {
    val best = movie.bestCandidate ?: movie.candidates.firstOrNull()

    Surface(
        color = ProjectorRoomSurface,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, BorderSubtle),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                PosterImage(
                    url = movie.posterUrl,
                    title = movie.title,
                    year = movie.year,
                    httpClient = httpClient,
                    modifier = Modifier
                        .width(92.dp)
                        .height(134.dp)
                        .clip(RoundedCornerShape(10.dp))
                )

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Text(
                        text = movie.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        movie.year?.let {
                            Text(text = it.toString(), color = MutedSlateText, fontSize = 12.sp)
                        }
                        movie.rating?.takeIf { it > 0.0 }?.let { r ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Filled.Star,
                                    contentDescription = null,
                                    tint = TungstenAmber,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(Modifier.width(2.dp))
                                Text(
                                    text = String.format(Locale.US, "%.1f", r),
                                    color = TungstenAmber,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                        movie.runtimeMinutes?.takeIf { it > 0 }?.let { mins ->
                            Text(text = "${mins}m", color = MutedSlateText, fontSize = 12.sp)
                        }
                    }

                    if (movie.genres.isNotEmpty()) {
                        Text(
                            text = movie.genres.take(3).joinToString(" • "),
                            color = LensTeal,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    movie.overview?.takeIf { it.isNotBlank() }?.let { desc ->
                        Text(
                            text = desc,
                            color = MutedSlateText,
                            fontSize = 12.sp,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            if (best != null) {
                Button(
                    onClick = onPlayBest,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = TungstenAmber,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Column(horizontalAlignment = Alignment.Start) {
                        val ctaTitle = if (resumeEntry != null) {
                            "${strings.resumeAt} ${AudioTrackSelector.formatTimeMs(resumeEntry.positionMs)}"
                        } else {
                            strings.playNow
                        }
                        Text(
                            text = ctaTitle,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp
                        )
                        val scoreVal = best.score?.total?.toInt() ?: 0
                        Text(
                            text = if (scoreVal > 0) "$scoreVal/100 • ${best.score?.reason ?: best.quality}" else best.quality.ifBlank { best.source },
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            if (movie.candidates.size > 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onToggleExpand() }
                        .padding(vertical = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Sources (${movie.candidates.size})",
                        color = MutedSlateText,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Icon(
                        imageVector = if (isExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        contentDescription = null,
                        tint = MutedSlateText
                    )
                }

                AnimatedVisibility(visible = isExpanded) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        HorizontalDivider(color = BorderSubtle)
                        movie.candidates.forEach { candidate ->
                            TorrentCandidateRow(
                                candidate = candidate,
                                isBest = candidate.id == best?.id,
                                onClick = { onPlayCandidate(candidate) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TorrentCandidateRow(
    candidate: TorrentCandidate,
    isBest: Boolean,
    onClick: () -> Unit
) {
    val totalScore = candidate.score?.total?.toInt() ?: 0
    val isDead = candidate.score?.isDead == true
    val scoreColor = when {
        isDead -> AlertCoral
        totalScore >= 75 -> LensTeal
        totalScore >= 50 -> TungstenAmber
        else -> MutedSlateText
    }
    val sizeGb = candidate.sizeBytes / (1024.0 * 1024.0 * 1024.0)
    val sizeStr = if (sizeGb >= 1.0) {
        String.format(Locale.US, "%.1f GB", sizeGb)
    } else if (candidate.sizeBytes > 0L) {
        "${candidate.sizeBytes / (1024L * 1024L)} MB"
    } else {
        "?"
    }

    Surface(
        color = if (isBest) ControlSurfaceAlt else CinemaObsidian,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, if (isBest) TungstenAmber.copy(alpha = 0.55f) else BorderSubtle),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = candidate.title,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                Surface(
                    color = scoreColor.copy(alpha = 0.16f),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        text = if (isDead) "Low seeds" else "$totalScore/100",
                        color = scoreColor,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                MetaBadge(candidate.source, MutedSlateText)
                MetaBadge("S:${candidate.seeders} / L:${candidate.leechers}", if (candidate.seeders >= 10) LensTeal else MutedSlateText)
                MetaBadge(sizeStr, Color.White)
                candidate.quality.takeIf { it.isNotBlank() }?.let { MetaBadge(it, TungstenAmber) }
                candidate.videoCodec?.let { MetaBadge(it, if (it == "AV1") AlertCoral else LensTeal) }
                candidate.audioCodec?.let { MetaBadge(it, MutedSlateText) }
                if (candidate.hasSubtitlesTag) MetaBadge("Sub", LensTeal)
                if (candidate.hasOriginalAudioTag) MetaBadge("Orig", TungstenAmber)
            }
        }
    }
}

@Composable
private fun MetaBadge(text: String, color: Color) {
    Surface(
        color = color.copy(alpha = 0.12f),
        shape = RoundedCornerShape(6.dp)
    ) {
        Text(
            text = text,
            color = color,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}
