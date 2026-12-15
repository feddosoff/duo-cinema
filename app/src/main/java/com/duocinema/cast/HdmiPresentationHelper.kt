package com.duocinema.cast

import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.media3.ui.PlayerView
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.duocinema.player.CinemaPlayerManager
import com.duocinema.ui.components.DualSubtitleOverlay
import com.duocinema.ui.theme.DuoCinemaTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ExternalDisplayInfo(
    val displayId: Int,
    val name: String,
    val widthPx: Int,
    val heightPx: Int
)

data class HdmiSubtitleSource(
    val enText: String? = null,
    val zhText: String? = null,
    val fontSizeSp: Float = 22f,
    val offsetMs: Long = 0L
)

class HdmiPresentationHelper(
    context: Context,
    private val playerManager: CinemaPlayerManager
) {
    private val appContext = context.applicationContext
    private val displayManager = appContext.getSystemService(DisplayManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _externalDisplays = MutableStateFlow<List<ExternalDisplayInfo>>(emptyList())
    val externalDisplays: StateFlow<List<ExternalDisplayInfo>> = _externalDisplays.asStateFlow()

    private val _activeDisplay = MutableStateFlow<ExternalDisplayInfo?>(null)
    val activeDisplay: StateFlow<ExternalDisplayInfo?> = _activeDisplay.asStateFlow()

    private val subtitleState = MutableStateFlow(HdmiSubtitleSource())
    private var presentation: CinemaHdmiPresentation? = null

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refreshDisplays()
        override fun onDisplayRemoved(displayId: Int) {
            if (_activeDisplay.value?.displayId == displayId) {
                stopPresentation()
            }
            refreshDisplays()
        }
        override fun onDisplayChanged(displayId: Int) = refreshDisplays()
    }

    init {
        refreshDisplays()
        displayManager?.registerDisplayListener(displayListener, mainHandler)
    }

    fun refreshDisplays() {
        val displays = displayManager
            ?.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            ?.filter { it.displayId != Display.DEFAULT_DISPLAY && it.isValid }
            .orEmpty()

        _externalDisplays.value = displays.map { display ->
            val mode = display.mode
            ExternalDisplayInfo(
                displayId = display.displayId,
                name = display.name ?: "HDMI Проектор #${display.displayId}",
                widthPx = mode?.physicalWidth ?: 1920,
                heightPx = mode?.physicalHeight ?: 1080
            )
        }
    }

    fun updateSubtitles(
        enText: String?,
        zhText: String?,
        fontSizeSp: Float,
        offsetMs: Long
    ) {
        subtitleState.value = HdmiSubtitleSource(
            enText = enText,
            zhText = zhText,
            fontSizeSp = (fontSizeSp + 4f).coerceIn(16f, 36f),
            offsetMs = offsetMs
        )
    }

    fun startPresentation(activity: ComponentActivity, displayId: Int? = null): Boolean {
        val candidates = displayManager
            ?.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            ?.filter { it.displayId != Display.DEFAULT_DISPLAY && it.isValid }
            .orEmpty()
        val targetDisplay = if (displayId != null) {
            candidates.firstOrNull { it.displayId == displayId }
        } else {
            candidates.firstOrNull()
        } ?: return false

        stopPresentation()

        val pres = CinemaHdmiPresentation(
            activity = activity,
            display = targetDisplay,
            playerManager = playerManager,
            subtitleFlow = subtitleState
        )
        pres.setOnDismissListener {
            playerManager.attachExternalPlayerView(null)
            if (presentation === pres) {
                presentation = null
                _activeDisplay.value = null
            }
        }
        pres.show()
        presentation = pres
        val mode = targetDisplay.mode
        _activeDisplay.value = ExternalDisplayInfo(
            displayId = targetDisplay.displayId,
            name = targetDisplay.name ?: "HDMI Экран",
            widthPx = mode?.physicalWidth ?: 1920,
            heightPx = mode?.physicalHeight ?: 1080
        )
        return true
    }

    fun stopPresentation() {
        playerManager.attachExternalPlayerView(null)
        runCatching { presentation?.dismiss() }
        presentation = null
        _activeDisplay.value = null
    }

    fun release() {
        stopPresentation()
        displayManager?.unregisterDisplayListener(displayListener)
    }

    private class CinemaHdmiPresentation(
        private val activity: ComponentActivity,
        display: Display,
        private val playerManager: CinemaPlayerManager,
        private val subtitleFlow: StateFlow<HdmiSubtitleSource>
    ) : Presentation(activity, display) {

        private lateinit var playerView: PlayerView

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)

            window?.decorView?.let { decor ->
                decor.setViewTreeLifecycleOwner(activity)
                decor.setViewTreeSavedStateRegistryOwner(activity)
                decor.setViewTreeViewModelStoreOwner(activity)
            }

            val root = FrameLayout(context).apply {
                setBackgroundColor(Color.BLACK)
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }

            playerView = PlayerView(context).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER
                )
            }

            val composeOverlay = ComposeView(context).apply {
                setViewTreeLifecycleOwner(activity)
                setViewTreeSavedStateRegistryOwner(activity)
                setViewTreeViewModelStoreOwner(activity)
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                setContent {
                    DuoCinemaTheme {
                        val sub by subtitleFlow.collectAsState()
                        DualSubtitleOverlay(
                            enText = sub.enText,
                            zhText = sub.zhText,
                            fontSizeSp = sub.fontSizeSp,
                            offsetMs = sub.offsetMs,
                            showOffsetIndicator = false
                        )
                    }
                }
            }

            root.addView(playerView)
            root.addView(composeOverlay)
            setContentView(root)
            playerManager.attachExternalPlayerView(playerView)
        }

        override fun onStop() {
            playerManager.attachExternalPlayerView(null)
            super.onStop()
        }
    }
}
