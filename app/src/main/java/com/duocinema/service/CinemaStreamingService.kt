package com.duocinema.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.duocinema.CinemaApp
import com.duocinema.MainActivity
import com.duocinema.R
import com.duocinema.domain.model.CastMode
import com.duocinema.player.AudioTrackSelector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class CinemaStreamingService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateObserverJob: Job? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var currentTitle: String = "DuoCinema"
    private var lastNotifyWallMs: Long = 0L
    private var lastNotifySignature: String = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        acquireLocks()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as? CinemaApp
        when (intent?.action) {
            ACTION_STOP -> {
                app?.stopAllBackgroundStreaming(purgeTorrentCache = true)
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PLAY_PAUSE -> {
                app?.togglePlayPauseFromAnywhere()
                refreshNotificationNow(force = true)
                return START_STICKY
            }
            ACTION_SEEK_BACK -> {
                app?.seekPlaybackByFromAnywhere(-15_000L)
                refreshNotificationNow(force = true)
                return START_STICKY
            }
            ACTION_SEEK_FWD -> {
                app?.seekPlaybackByFromAnywhere(15_000L)
                refreshNotificationNow(force = true)
                return START_STICKY
            }
            else -> {
                intent?.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() }?.let {
                    currentTitle = it
                }
                val isPlaying = app?.let { isEffectivelyPlaying(it) } ?: true
                val notification = buildNotification(
                    title = currentTitle,
                    subtitle = "Трансляция активна в фоне — можно сворачивать и смахивать",
                    isPlaying = isPlaying
                )
                startForegroundCompat(notification)
                ensureServerAndObserveStream()
            }
        }
        return START_STICKY
    }

    /**
     * Critical for Android 12-15 & Xiaomi HyperOS / ColorOS / OneUI:
     * When the user swipes MainActivity UP out of Recents while streaming/casting to a TV or projector,
     * keep the foreground mediaPlayback service, locks, ExoPlayer, LiveBurnInTranscoder, and Ktor server alive!
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val app = application as? CinemaApp
        if (app != null && app.isStreamingOrCastingActive()) {
            refreshNotificationNow(force = true)
        } else {
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun isEffectivelyPlaying(app: CinemaApp): Boolean {
        val cast = app.castState.value
        return if ((cast.activeMode == CastMode.DLNA && !cast.isLiveBurnInActive) || cast.activeMode == CastMode.COMPANION) {
            cast.remoteIsPlaying
        } else {
            app.playerManager.playerState.value.isPlaying
        }
    }

    private fun ensureServerAndObserveStream() {
        val app = application as? CinemaApp ?: return
        app.localMediaServer.start()
        if (stateObserverJob?.isActive == true) return
        stateObserverJob = serviceScope.launch {
            combine(
                app.torrentStreamEngine.state,
                app.castState,
                app.playerManager.playerState
            ) { tState, cast, pState -> Triple(tState, cast, pState) }
                .collect { (tState, cast, pState) ->
                    val playing = isEffectivelyPlaying(app)
                    val title = app.sessionState.value.movie?.title?.takeIf { it.isNotBlank() }
                        ?.let { movieTitle ->
                            if (cast.connectedDevice != null && cast.activeMode != CastMode.PHONE_LOCAL) {
                                "$movieTitle → ${cast.connectedDevice.name}"
                            } else {
                                movieTitle
                            }
                        } ?: currentTitle
                    currentTitle = title

                    val speedKb = tState.downloadRateBytesPerSec / 1024
                    val posMs = if ((cast.activeMode == CastMode.DLNA && !cast.isLiveBurnInActive) || cast.activeMode == CastMode.COMPANION) {
                        cast.remotePositionMs
                    } else {
                        pState.positionMs
                    }
                    val durMs = pState.durationMs
                    val timePart = if (durMs > 0L) {
                        "${AudioTrackSelector.formatTimeMs(posMs)} / ${AudioTrackSelector.formatTimeMs(durMs)}"
                    } else {
                        null
                    }
                    val statusText = when {
                        tState.error != null -> tState.error
                        cast.isLiveBurnInActive -> listOfNotNull(
                            if (playing) "1080p EN+ZH на проекторе" else "Пауза на проекторе",
                            timePart,
                            if (speedKb > 0) "$speedKb КБ/с" else null
                        ).joinToString(" • ")
                        cast.activeMode != CastMode.PHONE_LOCAL -> listOfNotNull(
                            "DLNA/Companion",
                            timePart,
                            if (speedKb > 0) "$speedKb КБ/с" else null
                        ).joinToString(" • ")
                        tState.isReady -> listOfNotNull(
                            timePart,
                            "$speedKb КБ/с",
                            "Пиры: ${tState.peers}"
                        ).joinToString(" • ")
                        else -> "Буферизация торрента • Пиры: ${tState.peers}"
                    }

                    val now = System.currentTimeMillis()
                    val sig = "$title|$statusText|$playing"
                    if (sig != lastNotifySignature && now - lastNotifyWallMs >= 1_000L) {
                        lastNotifySignature = sig
                        lastNotifyWallMs = now
                        val nm = getSystemService(NotificationManager::class.java)
                        runCatching {
                            nm?.notify(NOTIFICATION_ID, buildNotification(title, statusText, playing))
                        }
                    }
                }
        }
    }

    private fun refreshNotificationNow(force: Boolean = false) {
        val app = application as? CinemaApp ?: return
        val playing = isEffectivelyPlaying(app)
        val cast = app.castState.value
        val subtitle = if (cast.isLiveBurnInActive) {
            if (playing) "1080p EN+ZH трансляция на проектор активна" else "Трансляция на проекторе на паузе"
        } else {
            if (playing) "Фоновый поток DuoCinema активен" else "Пауза • поток готов"
        }
        val notif = buildNotification(currentTitle, subtitle, playing)
        if (force) {
            lastNotifyWallMs = System.currentTimeMillis()
            startForegroundCompat(notif)
        } else {
            val nm = getSystemService(NotificationManager::class.java)
            runCatching { nm?.notify(NOTIFICATION_ID, notif) }
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Трансляция DuoCinema",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Удерживает торрент-поток и трансляцию на проектор в фоне и при смахивании приложения"
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(title: String, subtitle: String, isPlaying: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
                putExtra(MainActivity.EXTRA_OPEN_PLAYER, true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val backIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, CinemaStreamingService::class.java).apply { action = ACTION_SEEK_BACK },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val toggleIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, CinemaStreamingService::class.java).apply { action = ACTION_TOGGLE_PLAY_PAUSE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val fwdIntent = PendingIntent.getService(
            this,
            4,
            Intent(this, CinemaStreamingService::class.java).apply { action = ACTION_SEEK_FWD },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CinemaStreamingService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setSmallIcon(R.drawable.ic_notification_cinema)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "−15с", backIntent).build())
            .addAction(Notification.Action.Builder(null, if (isPlaying) "Пауза" else "Старт", toggleIntent).build())
            .addAction(Notification.Action.Builder(null, "+15с", fwdIntent).build())
            .addAction(Notification.Action.Builder(null, "Стоп", stopIntent).build())
            .build()
    }

    private fun acquireLocks() {
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm?.createWifiLock(mode, "DuoCinema:WifiStream")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        runCatching {
            val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DuoCinema:StreamWake")?.apply {
                setReferenceCounted(false)
                acquire(6L * 60L * 60L * 1000L)
            }
        }
    }

    override fun onDestroy() {
        stateObserverJob?.cancel()
        serviceScope.cancel()
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "duocinema_streaming_channel"
        private const val NOTIFICATION_ID = 8765
        const val ACTION_START = "com.duocinema.action.START_STREAM_SERVICE"
        const val ACTION_STOP = "com.duocinema.action.STOP_STREAM_SERVICE"
        const val ACTION_TOGGLE_PLAY_PAUSE = "com.duocinema.action.TOGGLE_PLAY_PAUSE"
        const val ACTION_SEEK_BACK = "com.duocinema.action.SEEK_BACK_15"
        const val ACTION_SEEK_FWD = "com.duocinema.action.SEEK_FWD_15"
        const val EXTRA_TITLE = "extra_title"

        fun start(context: Context, title: String) {
            val intent = Intent(context, CinemaStreamingService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TITLE, title)
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, CinemaStreamingService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
