package com.duocinema

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.duocinema.ui.CinemaViewModel
import com.duocinema.ui.DuoStrings
import com.duocinema.ui.HomeScreen
import com.duocinema.ui.PlayerScreen
import com.duocinema.ui.ProjectorSheet
import com.duocinema.ui.ReceiverScreen
import com.duocinema.ui.SettingsScreen
import com.duocinema.ui.SupportSheet
import com.duocinema.ui.theme.DuoCinemaTheme
import com.duocinema.ui.theme.CinemaObsidian

private object Routes {
    const val HOME = "home"
    const val PLAYER = "player"
    const val SETTINGS = "settings"
}

class MainActivity : ComponentActivity() {

    private val viewModel: CinemaViewModel by viewModels()
    private var externalPlayerNavTrigger by mutableIntStateOf(0)

    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        maybeRequestNotificationsPermission()
        if (savedInstanceState == null) {
            handleIncomingViewIntent(intent)
        }

        setContent {
            DuoCinemaTheme {
                Surface(
                    color = CinemaObsidian,
                    modifier = Modifier.fillMaxSize()
                ) {
                    val settings by viewModel.settings.collectAsState()
                    val strings = remember(settings.uiLanguage) { DuoStrings.resolve(settings.uiLanguage) }
                    var showProjectorSheet by remember { mutableStateOf(false) }
                    var showSupportSheet by remember { mutableStateOf(false) }

                    if (settings.isReceiverMode) {
                        var receiverShowSettings by remember { mutableStateOf(false) }
                        if (receiverShowSettings) {
                            SettingsScreen(
                                viewModel = viewModel,
                                onBack = { receiverShowSettings = false },
                                onOpenSupport = { showSupportSheet = true }
                            )
                        } else {
                            ReceiverScreen(
                                viewModel = viewModel,
                                onOpenSettings = { receiverShowSettings = true }
                            )
                        }
                    } else {
                        val navController = rememberNavController()

                        LaunchedEffect(Unit) {
                            val cinemaApp = application as? CinemaApp
                            if (cinemaApp?.isStreamingOrCastingActive() == true) {
                                navController.navigate(Routes.PLAYER) {
                                    launchSingleTop = true
                                }
                            }
                        }

                        LaunchedEffect(externalPlayerNavTrigger) {
                            if (externalPlayerNavTrigger > 0) {
                                navController.navigate(Routes.PLAYER) {
                                    launchSingleTop = true
                                }
                            }
                        }

                        NavHost(
                            navController = navController,
                            startDestination = Routes.HOME
                        ) {
                            composable(Routes.HOME) {
                                HomeScreen(
                                    viewModel = viewModel,
                                    onOpenPlayer = {
                                        navController.navigate(Routes.PLAYER) {
                                            launchSingleTop = true
                                        }
                                    },
                                    onOpenProjectorSheet = { showProjectorSheet = true },
                                    onOpenSettings = {
                                        navController.navigate(Routes.SETTINGS) {
                                            launchSingleTop = true
                                        }
                                    },
                                    onOpenSupport = { showSupportSheet = true }
                                )
                            }
                            composable(Routes.PLAYER) {
                                PlayerScreen(
                                    viewModel = viewModel,
                                    onBack = {
                                        if (!navController.popBackStack()) {
                                            navController.navigate(Routes.HOME) {
                                                popUpTo(0) { inclusive = true }
                                                launchSingleTop = true
                                            }
                                        }
                                    },
                                    onOpenProjectorSheet = { showProjectorSheet = true }
                                )
                            }
                            composable(Routes.SETTINGS) {
                                SettingsScreen(
                                    viewModel = viewModel,
                                    onBack = { navController.popBackStack() },
                                    onOpenSupport = { showSupportSheet = true }
                                )
                            }
                        }

                        if (showProjectorSheet) {
                            ProjectorSheet(
                                viewModel = viewModel,
                                onDismiss = { showProjectorSheet = false }
                            )
                        }
                    }

                    if (showSupportSheet) {
                        SupportSheet(
                            strings = strings,
                            onDismiss = { showSupportSheet = false }
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingViewIntent(intent)
    }

    private fun handleIncomingViewIntent(incoming: Intent?) {
        if (incoming?.getBooleanExtra(EXTRA_OPEN_PLAYER, false) == true) {
            externalPlayerNavTrigger++
            return
        }
        if (incoming?.action != Intent.ACTION_VIEW) return
        val data = incoming.data ?: return
        val scheme = data.scheme?.lowercase().orEmpty()

        when {
            scheme == "magnet" -> {
                viewModel.launchDirectInput(data.toString()) {
                    externalPlayerNavTrigger++
                }
            }
            scheme == "content" || scheme == "file" -> {
                val fileName = resolveUriDisplayName(data) ?: "media"
                val mime = incoming.type.orEmpty().lowercase()
                val isTorrent = fileName.endsWith(".torrent", ignoreCase = true) || mime.contains("bittorrent")
                if (isTorrent) {
                    val bytes = runCatching {
                        contentResolver.openInputStream(data)?.use { it.readBytes() }
                    }.getOrNull()
                    if (bytes != null && bytes.isNotEmpty()) {
                        viewModel.playTorrentBytes(bytes, fileName)
                        externalPlayerNavTrigger++
                    }
                } else {
                    viewModel.playLocalVideoUri(data, fileName)
                    externalPlayerNavTrigger++
                }
            }
        }
    }

    private fun resolveUriDisplayName(uri: Uri): String? {
        if (uri.scheme.equals("content", ignoreCase = true)) {
            runCatching {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) return cursor.getString(idx)
                    }
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun maybeRequestNotificationsPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    companion object {
        const val EXTRA_OPEN_PLAYER = "extra_open_player"
    }
}
