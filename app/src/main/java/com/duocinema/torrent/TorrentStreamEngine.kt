package com.duocinema.torrent

import com.duocinema.catalog.StremioAddonClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.libtorrent4j.AlertListener
import org.libtorrent4j.AnnounceEntry
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.alerts.AddTorrentAlert
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.MetadataReceivedAlert
import org.libtorrent4j.alerts.PieceFinishedAlert
import org.libtorrent4j.alerts.TorrentErrorAlert
import org.libtorrent4j.swig.settings_pack
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

data class TorrentStreamState(
    val isReady: Boolean = false,
    val videoFile: File? = null,
    val totalSizeBytes: Long = 0L,
    val downloadRateBytesPerSec: Int = 0,
    val progress: Float = 0f,
    val peers: Int = 0,
    val seeds: Int = 0,
    val dhtNodes: Long = 0L,
    val statusStage: String = "",
    val error: String? = null
)

interface MediaStreamSource {
    fun getActiveFileInfo(): Pair<File, Long>?
    fun prioritizeByteRange(offset: Long, length: Int = 24 * 1024 * 1024)
    fun hasByteRange(offset: Long, length: Int): Boolean
    val pieceFinishedEvents: SharedFlow<Int>? get() = null
}

class TorrentStreamEngine(
    private val cacheRootDir: File
) : MediaStreamSource {
    private val sessionManager = SessionManager()
    private val _state = MutableStateFlow(TorrentStreamState())
    val state: StateFlow<TorrentStreamState> = _state.asStateFlow()

    private val _pieceFinishedEvents = MutableSharedFlow<Int>(extraBufferCapacity = 128)
    override val pieceFinishedEvents: SharedFlow<Int> = _pieceFinishedEvents.asSharedFlow()

    @Volatile
    private var activeHandle: TorrentHandle? = null

    @Volatile
    private var pendingHandleDeferred: CompletableDeferred<TorrentHandle>? = null

    @Volatile
    private var pendingMetadataDeferred: CompletableDeferred<TorrentInfo>? = null

    @Volatile
    private var activeFileIndex: Int = -1

    @Volatile
    private var activeVideoFile: File? = null

    @Volatile
    private var activeTorrentInfo: TorrentInfo? = null

    @Volatile
    private var activeSubtitleFiles: List<Pair<Int, File>> = emptyList()

    @Volatile
    private var pendingExplicitSeekReset: Boolean = false

    @Volatile
    private var lastPrioritizedPiece: Int = -1

    @Volatile
    private var lastPrioritizedTimeMs: Long = 0L

    private val videoExtensions = setOf("mkv", "mp4", "avi", "mov", "webm", "m4v")
    private val sidecarSubtitleExtensions = setOf("srt", "ass", "ssa", "vtt")

    private val alertListener = object : AlertListener {
        override fun types(): IntArray = intArrayOf(
            AlertType.ADD_TORRENT.swig(),
            AlertType.METADATA_RECEIVED.swig(),
            AlertType.PIECE_FINISHED.swig(),
            AlertType.TORRENT_ERROR.swig()
        )

        override fun alert(alert: Alert<*>) {
            when (alert) {
                is AddTorrentAlert -> {
                    val handle = alert.handle()
                    if (handle != null && handle.isValid) {
                        pendingHandleDeferred?.complete(handle)
                    }
                }
                is MetadataReceivedAlert -> {
                    val handle = alert.handle()
                    if (handle != null && handle.isValid) {
                        val ti = runCatching { handle.torrentFile() }.getOrNull()
                        if (ti != null) {
                            pendingMetadataDeferred?.complete(ti)
                        }
                    }
                }
                is PieceFinishedAlert -> {
                    _pieceFinishedEvents.tryEmit(alert.pieceIndex())
                    val handle = activeHandle
                    if (handle != null && handle.isValid) {
                        refreshState(handle, currentStage = "Поток активен")
                    }
                }
                is TorrentErrorAlert -> {
                    val msg: String? = runCatching { alert.error()?.message }.getOrNull()
                    if (!msg.isNullOrBlank()) {
                        _state.value = _state.value.copy(statusStage = "Ошибка торрента: $msg")
                    }
                }
            }
        }
    }

    fun startSession() {
        if (!sessionManager.isRunning) {
            cacheRootDir.mkdirs()
            sessionManager.addListener(alertListener)
            val params = buildStreamingSessionParams()
            sessionManager.start(params)
        }
    }

    /**
     * Triggered automatically by ConnectivityManager whenever the active network or VPN (e.g. Hysteria2)
     * connects, disconnects, or switches interface — re-binds all sockets and re-announces immediately!
     */
    fun onNetworkChanged() {
        if (!sessionManager.isRunning) return
        runCatching {
            sessionManager.reopenNetworkSockets()
            val handle = activeHandle
            if (handle != null && handle.isValid) {
                handle.forceReannounce(0, -1, TorrentHandle.IGNORE_MIN_INTERVAL)
                handle.forceDHTAnnounce()
            }
        }
    }

    fun stopSession() {
        runCatching {
            activeHandle?.let { handle ->
                if (handle.isValid) runCatching { sessionManager.remove(handle) }
            }
            activeHandle = null
            activeFileIndex = -1
            activeVideoFile = null
            activeTorrentInfo = null
            if (sessionManager.isRunning) {
                sessionManager.removeListener(alertListener)
                sessionManager.stop()
            }
        }
    }

    /**
     * Direct single-stage magnet streaming: NEVER uses fetchMagnet() (which drops all trackers
     * and discovered peers before re-adding). Keeps every tracker + peer live from millisecond 0.
     */
    suspend fun startStream(magnetUri: String, metadataTimeoutSec: Int = 45): TorrentStreamState =
        withContext(Dispatchers.IO) {
            startSession()
            clearActiveHandleAndWait()

            val enrichedMagnet = StremioAddonClient.enrichMagnetUri(magnetUri)
            val parsedCandidate = StremioAddonClient.parseMagnetUri(enrichedMagnet)
            val dirKey = parsedCandidate?.infoHash?.take(12)?.ifBlank { "mag" } ?: "mag_${System.currentTimeMillis()}"
            // Always start in a clean directory so a leftover sparse file from a previous session NEVER
            // traps libtorrent in a multi-minute `CHECKING_FILES` state (0 KB/s, 0 peers)!
            val downloadDir = synchronized(cacheLifecycleLock) {
                File(cacheRootDir, "stream_$dirKey").apply {
                    if (exists()) runCatching { deleteRecursively() }
                    mkdirs()
                }.also {
                    // Immediately evict other inactive movie folders so Watch History NEVER bloats phone storage!
                    evictOtherMovieFolders(keepDirName = it.name)
                }
            }

            val handleDeferred = CompletableDeferred<TorrentHandle>()
            val metadataDeferred = CompletableDeferred<TorrentInfo>()
            pendingHandleDeferred = handleDeferred
            pendingMetadataDeferred = metadataDeferred

            _state.value = TorrentStreamState(
                dhtNodes = safeDhtNodes(),
                statusStage = "Подключаемся к трекерам и DHT…"
            )

            runCatching {
                sessionManager.download(enrichedMagnet, downloadDir, TorrentFlags.SEQUENTIAL_DOWNLOAD)
            }.onFailure { err ->
                val errState = TorrentStreamState(
                    dhtNodes = safeDhtNodes(),
                    error = "Ошибка запуска magnet: ${err.localizedMessage ?: err.javaClass.simpleName}"
                )
                _state.value = errState
                return@withContext errState
            }

            // Acquire handle via AddTorrentAlert or fallback infoHash lookup
            val handle = awaitHandle(handleDeferred, parsedCandidate?.infoHash)
            if (handle == null || !handle.isValid) {
                val errState = TorrentStreamState(
                    dhtNodes = safeDhtNodes(),
                    error = "Не удалось добавить торрент в сессию"
                )
                _state.value = errState
                return@withContext errState
            }

            activeHandle = handle
            runCatching {
                handle.unsetFlags(TorrentFlags.PAUSED)
                handle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                handle.resume()
            }
            injectExtraTrackersAndAnnounce(handle)

            // Wait for metadata while keeping peers & trackers live and streaming telemetry to UI
            val ti = awaitMetadata(handle, metadataDeferred, metadataTimeoutSec)
            if (ti == null) {
                val st = runCatching { handle.status() }.getOrNull()
                val peers = st?.numPeers() ?: 0
                val dht = safeDhtNodes()
                val errState = TorrentStreamState(
                    peers = peers,
                    seeds = st?.numSeeds() ?: 0,
                    dhtNodes = dht,
                    error = "Не удалось получить метаданные за ${metadataTimeoutSec}с (пиров: $peers, DHT: $dht). Попробуйте другой торрент или включите VPN/Debrid."
                )
                _state.value = errState
                return@withContext errState
            }

            configureAndBufferVideoFile(handle, ti, downloadDir)
        }

    suspend fun startStreamFromTorrentBytes(torrentBytes: ByteArray): TorrentStreamState =
        withContext(Dispatchers.IO) {
            if (torrentBytes.isEmpty()) {
                val errState = TorrentStreamState(error = "Пустой .torrent файл")
                _state.value = errState
                return@withContext errState
            }
            startSession()
            clearActiveHandleAndWait()
            val ti = runCatching { TorrentInfo.bdecode(torrentBytes) }.getOrNull()
            if (ti == null) {
                val errState = TorrentStreamState(error = "Некорректный формат .torrent")
                _state.value = errState
                return@withContext errState
            }
            val dirKey = runCatching { ti.infoHash().toHex().take(12) }.getOrDefault("file")
            val downloadDir = synchronized(cacheLifecycleLock) {
                File(cacheRootDir, "stream_$dirKey").apply {
                    if (exists()) runCatching { deleteRecursively() }
                    mkdirs()
                }.also {
                    // Immediately evict other inactive movie folders so Watch History NEVER bloats phone storage!
                    evictOtherMovieFolders(keepDirName = it.name)
                }
            }

            val mainFileIdx = pickMainVideoFileIndex(ti)
            if (mainFileIdx < 0) {
                val errState = TorrentStreamState(error = "В торренте не найден видеофайл")
                _state.value = errState
                return@withContext errState
            }

            val filePriorities = Priority.array(Priority.IGNORE, ti.numFiles())
            filePriorities[mainFileIdx] = Priority.DEFAULT
            val sidecarIdxs = pickBundledSubtitleFileIndices(ti)
            for (sIdx in sidecarIdxs) {
                filePriorities[sIdx] = Priority.TOP_PRIORITY
            }

            sessionManager.download(ti, downloadDir, null, filePriorities, null, TorrentFlags.SEQUENTIAL_DOWNLOAD)
            val handle = sessionManager.find(ti.infoHash())
            if (handle == null || !handle.isValid) {
                val errState = TorrentStreamState(error = "Не удалось запустить торрент-сессию")
                _state.value = errState
                return@withContext errState
            }

            activeHandle = handle
            runCatching {
                handle.unsetFlags(TorrentFlags.PAUSED)
                handle.setFlags(TorrentFlags.SEQUENTIAL_DOWNLOAD)
                handle.resume()
            }
            injectExtraTrackersAndAnnounce(handle)
            configureAndBufferVideoFile(handle, ti, downloadDir)
        }

    private suspend fun awaitHandle(
        deferred: CompletableDeferred<TorrentHandle>,
        infoHashHex: String?
    ): TorrentHandle? {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            if (deferred.isCompleted) {
                return runCatching { deferred.getCompleted() }.getOrNull()
            }
            if (!infoHashHex.isNullOrBlank() && infoHashHex.length == 40) {
                val found = runCatching { sessionManager.find(Sha1Hash.parseHex(infoHashHex)) }.getOrNull()
                if (found != null && found.isValid) return found
            }
            delay(100)
        }
        return if (deferred.isCompleted) runCatching { deferred.getCompleted() }.getOrNull() else null
    }

    private suspend fun awaitMetadata(
        handle: TorrentHandle,
        metadataDeferred: CompletableDeferred<TorrentInfo>,
        timeoutSec: Int
    ): TorrentInfo? {
        val startMs = System.currentTimeMillis()
        val deadline = startMs + timeoutSec * 1000L
        var lastReannounce = startMs
        var didSocketSelfHeal = false
        while (System.currentTimeMillis() < deadline) {
            if (!handle.isValid) return null
            if (metadataDeferred.isCompleted) {
                val ti = runCatching { metadataDeferred.getCompleted() }.getOrNull()
                if (ti != null) return ti
            }
            val directTi = runCatching { handle.torrentFile() }.getOrNull()
            if (directTi != null && directTi.isValid) return directTi

            val now = System.currentTimeMillis()
            val curPeers = runCatching { handle.status()?.numPeers() ?: 0 }.getOrDefault(0)
            // Self-heal sockets after 5s if 0 peers connected (e.g. right after APK update under Hysteria2 VPN!)
            if (!didSocketSelfHeal && now - startMs >= 5_000L && curPeers == 0) {
                didSocketSelfHeal = true
                runCatching {
                    sessionManager.reopenNetworkSockets()
                    handle.forceReannounce(0, -1, TorrentHandle.IGNORE_MIN_INTERVAL)
                    handle.forceDHTAnnounce()
                }
            }
            if (now - lastReannounce >= 9_000L) {
                lastReannounce = now
                runCatching {
                    handle.forceReannounce(0, -1, TorrentHandle.IGNORE_MIN_INTERVAL)
                    handle.forceDHTAnnounce()
                }
            }
            refreshState(handle, currentStage = "Ищем пиров и метаданные…")
            delay(250)
        }
        return runCatching { handle.torrentFile() }.getOrNull()?.takeIf { it.isValid }
    }

    private suspend fun configureAndBufferVideoFile(
        handle: TorrentHandle,
        ti: TorrentInfo,
        downloadDir: File
    ): TorrentStreamState {
        val mainFileIdx = pickMainVideoFileIndex(ti)
        if (mainFileIdx < 0) {
            val errState = TorrentStreamState(error = "В торренте не найден видеофайл")
            _state.value = errState
            return errState
        }

        val filePriorities = Priority.array(Priority.IGNORE, ti.numFiles())
        filePriorities[mainFileIdx] = Priority.DEFAULT
        val sidecarIdxs = pickBundledSubtitleFileIndices(ti)
        for (sIdx in sidecarIdxs) {
            filePriorities[sIdx] = Priority.TOP_PRIORITY
        }
        handle.prioritizeFiles(filePriorities)
        runCatching {
            handle.unsetFlags(TorrentFlags.PAUSED)
            handle.resume()
        }

        activeHandle = handle
        activeFileIndex = mainFileIdx
        activeTorrentInfo = ti
        activeSubtitleFiles = sidecarIdxs.map { sIdx -> sIdx to File(downloadDir, ti.files().filePath(sIdx)) }
        pendingExplicitSeekReset = false
        lastPrioritizedPiece = -1
        lastPrioritizedTimeMs = 0L

        val relPath = ti.files().filePath(mainFileIdx)
        activeVideoFile = File(downloadDir, relPath)

        prioritizeSidecarSubtitlePieces(handle, ti, sidecarIdxs)
        applyInitialPiecePriorities(handle, ti, mainFileIdx)
        val buffered = waitForInitialBuffer(handle, ti, mainFileIdx)

        refreshState(handle, currentStage = if (buffered) "Готов к воспроизведению" else "Медленный старт…")
        if (!buffered && activeVideoFile?.exists() != true) {
            val st = _state.value
            val errState = st.copy(
                error = "Пиры не отдают первые куски (пиров: ${st.peers}, сидов: ${st.seeds}, DHT: ${st.dhtNodes}). Попробуйте другой торрент."
            )
            _state.value = errState
            return errState
        }
        return _state.value
    }

    private fun injectExtraTrackersAndAnnounce(handle: TorrentHandle) {
        runCatching {
            val existing = handle.trackers().mapTo(HashSet()) { it.url().lowercase() }
            for (tr in StremioAddonClient.OPEN_PUBLIC_TRACKERS) {
                if (tr.lowercase() !in existing) {
                    handle.addTracker(AnnounceEntry(tr))
                }
            }
            handle.forceReannounce(0, -1, TorrentHandle.IGNORE_MIN_INTERVAL)
            handle.forceDHTAnnounce()
            handle.forceLSDAnnounce()
        }
    }

    /**
     * Sliding read-ahead streaming window (32 MB default).
     * Deduplicates deadline calls so we NEVER spam libtorrent.
     * Short tail-probe requests (e.g., ExoPlayer reading MKV Cues / MP4 moov at end of file)
     * boost ONLY the tail pieces without hijacking the main sequential download range!
     */
    override fun prioritizeByteRange(offset: Long, length: Int) {
        val handle = activeHandle ?: return
        val ti = activeTorrentInfo ?: return
        if (!handle.isValid || activeFileIndex < 0) return

        runCatching {
            val fileSize = ti.files().fileSize(activeFileIndex)
            if (fileSize <= 0L) return
            val safeOffset = offset.coerceIn(0L, fileSize - 1L)
            val req = ti.files().mapFile(activeFileIndex, safeOffset, 1)
            val startPiece = req.piece().coerceIn(0, ti.numPieces() - 1)

            val fileFirstPiece = ti.files().pieceIndexAtFile(activeFileIndex)
            val fileLastPiece = ti.files().lastPieceIndexAtFile(activeFileIndex).coerceAtMost(ti.numPieces() - 1)
            val pieceLen = ti.pieceLength().coerceAtLeast(16 * 1024)

            val isTailMetadataProbe = fileSize > 4 * 1024 * 1024 &&
                safeOffset >= (fileSize * 0.95).toLong() &&
                length <= 2 * 1024 * 1024

            if (isTailMetadataProbe) {
                val tailPieces = max(1, ceil(length.toDouble() / pieceLen.toDouble()).toInt()).coerceAtMost(3)
                val endTail = min(fileLastPiece, startPiece + tailPieces - 1)
                for (p in startPiece..endTail) {
                    if (!handle.havePiece(p)) {
                        handle.piecePriority(p, Priority.TOP_PRIORITY)
                        handle.setPieceDeadline(p, 500 + (p - startPiece) * 250)
                    }
                }
                return
            }

            val now = System.currentTimeMillis()
            val explicitSeek = pendingExplicitSeekReset
            // Avoid deadline thrashing when DLNA/ExoPlayer opens concurrent probe connections:
            // ONLY clear active piece deadlines on an explicit user seek or a massive > 48-piece manual jump after >= 1.5s!
            val massiveJump = lastPrioritizedPiece >= 0 &&
                abs(startPiece - lastPrioritizedPiece) > 48 &&
                (now - lastPrioritizedTimeMs) >= 1_500L &&
                length > 2 * 1024 * 1024
            if (!explicitSeek && !massiveJump && startPiece == lastPrioritizedPiece && now - lastPrioritizedTimeMs < PRIORITIZE_DEDUP_MS) {
                return
            }
            if (explicitSeek || massiveJump) {
                pendingExplicitSeekReset = false
                handle.clearPieceDeadlines()
            }
            lastPrioritizedPiece = startPiece
            lastPrioritizedTimeMs = now

            val effectiveWindowBytes = max(length, DEFAULT_READ_AHEAD_BYTES)
            val windowPieces = max(8, ceil(effectiveWindowBytes.toDouble() / pieceLen.toDouble()).toInt())

            val criticalEnd = min(fileLastPiece, startPiece + CRITICAL_HEAD_PIECES - 1)
            val prefetchEnd = min(fileLastPiece, startPiece + windowPieces - 1)

            for (p in startPiece..criticalEnd) {
                if (!handle.havePiece(p)) {
                    handle.piecePriority(p, Priority.TOP_PRIORITY)
                    // Smooth 700ms+ ladder avoids libtorrent panic duplicate-block storm while maximizing pipeline throughput
                    handle.setPieceDeadline(p, 700 + (p - startPiece) * 450)
                }
            }
            for (p in (criticalEnd + 1)..prefetchEnd) {
                if (!handle.havePiece(p)) {
                    handle.piecePriority(p, Priority.SIX)
                }
            }
            if (startPiece in fileFirstPiece..fileLastPiece) {
                handle.setSequentialRange(startPiece, fileLastPiece)
            }
        }
    }

    override fun hasByteRange(offset: Long, length: Int): Boolean {
        val handle = activeHandle ?: return false
        val ti = activeTorrentInfo ?: return false
        if (!handle.isValid || activeFileIndex < 0) return false
        val fileSize = ti.files().fileSize(activeFileIndex)
        if (offset < 0 || offset >= fileSize) return false

        val clampedLen = min(length.toLong(), fileSize - offset).toInt().coerceAtLeast(1)
        val firstReq = ti.files().mapFile(activeFileIndex, offset, 1)
        val lastReq = ti.files().mapFile(activeFileIndex, offset + clampedLen - 1, 1)
        for (p in firstReq.piece()..lastReq.piece()) {
            if (!handle.havePiece(p)) return false
        }
        return true
    }

    fun readActiveFileRange(offset: Long, length: Int): ByteArray? {
        val file = activeVideoFile ?: return null
        if (!file.exists() || offset < 0 || length < 0) return null
        if (length == 0) return ByteArray(0)
        val ti = activeTorrentInfo ?: return null
        if (activeFileIndex < 0) return null
        val fileSize = ti.files().fileSize(activeFileIndex)
        if (offset >= fileSize) return ByteArray(0)

        val expectedRead = min(length.toLong(), fileSize - offset).toInt()
        if (expectedRead <= 0) return ByteArray(0)
        if (!hasByteRange(offset, expectedRead)) return null

        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                if (raf.length() < offset + expectedRead) return@use null
                raf.seek(offset)
                val buf = ByteArray(expectedRead)
                raf.readFully(buf)
                buf
            }
        }.getOrNull()
    }

    override fun getActiveFileInfo(): Pair<File, Long>? {
        val file = activeVideoFile ?: return null
        val ti = activeTorrentInfo ?: return null
        if (activeFileIndex < 0) return null
        return file to ti.files().fileSize(activeFileIndex)
    }

    /**
     * Signals an explicit user seek so the next HTTP Range request from ExoPlayer/DLNA immediately
     * redirects 100% of time-critical piece deadlines to the new seek target without false thrashing.
     */
    fun notifyExplicitUserSeek() {
        pendingExplicitSeekReset = true
    }

    /**
     * Returns how many contiguous bytes starting from byte 0 of the active video file are already
     * SHA-1 verified by libtorrent and flushed to disk (safe for non-blocking [ContainerSubtitleExtractor]).
     */
    fun getContiguousVerifiedPrefixBytes(): Long {
        val handle = activeHandle ?: return 0L
        val ti = activeTorrentInfo ?: return 0L
        val file = activeVideoFile ?: return 0L
        if (!handle.isValid || activeFileIndex < 0 || !file.exists()) return 0L

        return runCatching {
            val files = ti.files()
            val fileSize = files.fileSize(activeFileIndex)
            if (fileSize <= 0L) return@runCatching 0L
            val firstReq = files.mapFile(activeFileIndex, 0L, 1)
            val firstPiece = firstReq.piece()
            val lastPiece = files.lastPieceIndexAtFile(activeFileIndex).coerceAtMost(ti.numPieces() - 1)
            val pieceLen = ti.pieceLength().toLong().coerceAtLeast(16_384L)

            var verifiedPieces = 0
            for (p in firstPiece..lastPiece) {
                if (handle.havePiece(p)) verifiedPieces++ else break
            }
            if (verifiedPieces <= 0) return@runCatching 0L
            if (firstPiece + verifiedPieces > lastPiece) {
                min(fileSize, file.length())
            } else {
                val firstPieceAvail = (pieceLen - firstReq.start()).coerceAtLeast(0L)
                val extraBytes = (verifiedPieces - 1).coerceAtLeast(0).toLong() * pieceLen
                min(min(fileSize, file.length()), firstPieceAvail + extraBytes)
            }
        }.getOrDefault(0L)
    }

    /**
     * Returns all bundled `.srt` / `.ass` / `.ssa` / `.vtt` files inside the torrent that have finished downloading.
     */
    fun getReadyBundledSubtitleFiles(): List<File> {
        val handle = activeHandle ?: return emptyList()
        val ti = activeTorrentInfo ?: return emptyList()
        val pairs = activeSubtitleFiles
        if (!handle.isValid || pairs.isEmpty()) return emptyList()

        val ready = ArrayList<File>(pairs.size)
        runCatching {
            val files = ti.files()
            for ((fileIdx, file) in pairs) {
                val expectedSize = files.fileSize(fileIdx)
                if (expectedSize <= 0L || !file.exists() || file.length() < expectedSize) continue
                val pStart = files.pieceIndexAtFile(fileIdx).coerceAtLeast(0)
                val pEnd = files.lastPieceIndexAtFile(fileIdx).coerceAtMost(ti.numPieces() - 1)
                var allHave = true
                for (p in pStart..pEnd) {
                    if (!handle.havePiece(p)) {
                        allHave = false
                        break
                    }
                }
                if (allHave) ready.add(file)
            }
        }
        return ready
    }

    fun evictOtherMovieFolders(keepDirName: String? = null) {
        runCatching {
            val activeRootName = keepDirName ?: activeVideoFile?.let { file ->
                var cur: File? = file
                while (cur?.parentFile != null && cur.parentFile != cacheRootDir) {
                    cur = cur.parentFile
                }
                cur?.name
            }
            cacheRootDir.listFiles()?.forEach { child ->
                if (child.name != activeRootName) {
                    child.deleteRecursively()
                }
            }
        }
    }

    fun cleanupCache(maxCacheBytes: Long = 2L * 1024L * 1024L * 1024L) {
        // First reclaim all inactive previous-movie stream folders so only the active movie uses flash space!
        evictOtherMovieFolders()
        val activeDir = activeVideoFile?.parentFile
        val files = cacheRootDir.walkBottomUp().filter { it.isFile }.toList()
        var total = files.sumOf { it.length() }
        if (total <= maxCacheBytes) return

        val removable = files
            .filter { activeDir == null || !it.absolutePath.startsWith(activeDir.absolutePath) }
            .sortedBy { it.lastModified() }

        for (file in removable) {
            if (total <= maxCacheBytes) break
            val len = file.length()
            if (file.delete()) {
                total -= len
            }
        }
    }

    fun getCacheSizeBytes(): Long {
        if (!cacheRootDir.exists()) return 0L
        return cacheRootDir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
    }

    private val cacheLifecycleLock = Any()

    fun purgeAllCache() = synchronized(cacheLifecycleLock) {
        clearActiveHandleOnly()
        cacheRootDir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
        cacheRootDir.mkdirs()
        _state.value = TorrentStreamState(dhtNodes = safeDhtNodes())
    }

    fun stopActiveTorrentOnly() = synchronized(cacheLifecycleLock) {
        clearActiveHandleOnly()
        _state.value = TorrentStreamState(dhtNodes = safeDhtNodes())
    }

    private suspend fun clearActiveHandleAndWait() {
        val prevHandle = activeHandle
        val prevHash = runCatching { prevHandle?.infoHash() }.getOrNull()
        clearActiveHandleOnly()
        if (prevHash != null && sessionManager.isRunning) {
            val deadline = System.currentTimeMillis() + 1_500L
            while (System.currentTimeMillis() < deadline) {
                val stillThere = runCatching { sessionManager.find(prevHash) }.getOrNull()
                if (stillThere == null || !stillThere.isValid) break
                delay(50)
            }
        }
    }

    private fun clearActiveHandleOnly() {
        pendingHandleDeferred?.cancel()
        pendingMetadataDeferred?.cancel()
        pendingHandleDeferred = null
        pendingMetadataDeferred = null
        activeHandle?.let { handle ->
            if (handle.isValid) {
                runCatching { sessionManager.remove(handle) }
            }
        }
        activeHandle = null
        activeFileIndex = -1
        activeVideoFile = null
        activeTorrentInfo = null
        activeSubtitleFiles = emptyList()
        pendingExplicitSeekReset = false
        lastPrioritizedPiece = -1
        lastPrioritizedTimeMs = 0L
    }

    private fun pickBundledSubtitleFileIndices(ti: TorrentInfo): List<Int> {
        val files = ti.files()
        val indices = ArrayList<Int>()
        for (i in 0 until files.numFiles()) {
            val name = files.fileName(i).lowercase()
            val ext = name.substringAfterLast('.', "")
            val size = files.fileSize(i)
            if (ext in sidecarSubtitleExtensions && size in 32L..(5L * 1024L * 1024L)) {
                indices.add(i)
            }
        }
        return indices.take(12)
    }

    private fun prioritizeSidecarSubtitlePieces(handle: TorrentHandle, ti: TorrentInfo, sidecarIndices: List<Int>) {
        if (sidecarIndices.isEmpty()) return
        runCatching {
            val files = ti.files()
            var step = 0
            for (sIdx in sidecarIndices) {
                val pStart = files.pieceIndexAtFile(sIdx).coerceAtLeast(0)
                val pEnd = files.lastPieceIndexAtFile(sIdx).coerceAtMost(ti.numPieces() - 1)
                for (p in pStart..pEnd) {
                    if (!handle.havePiece(p)) {
                        handle.piecePriority(p, Priority.TOP_PRIORITY)
                        handle.setPieceDeadline(p, 350 + (step.coerceAtMost(12) * 120))
                        step++
                    }
                }
            }
        }
    }

    private fun pickMainVideoFileIndex(ti: TorrentInfo): Int {
        val files = ti.files()
        var bestIdx = -1
        var bestSize = -1L
        for (i in 0 until files.numFiles()) {
            val name = files.fileName(i).lowercase()
            val ext = name.substringAfterLast('.', "")
            val size = files.fileSize(i)
            if (ext in videoExtensions && size > bestSize) {
                bestSize = size
                bestIdx = i
            }
        }
        if (bestIdx >= 0) return bestIdx
        for (i in 0 until files.numFiles()) {
            val size = files.fileSize(i)
            if (size > bestSize) {
                bestSize = size
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun applyInitialPiecePriorities(handle: TorrentHandle, ti: TorrentInfo, fileIndex: Int) {
        val files = ti.files()
        val firstPiece = files.pieceIndexAtFile(fileIndex)
        val lastPiece = files.lastPieceIndexAtFile(fileIndex).coerceAtMost(ti.numPieces() - 1)
        val totalFilePieces = (lastPiece - firstPiece + 1).coerceAtLeast(0)
        val relativeIndices = computeInitialPriorityPieces(totalFilePieces)

        // Proven high-throughput v7 pipeline: immediate head (first 3 pieces) + final tail (last 1 piece)
        // with smooth 800ms+ deadlines plus 48 MB Priority.SIX read-ahead so TCP cwnd ramps fast over VPN!
        var deadlineStep = 0
        for (rel in relativeIndices) {
            val globalPiece = firstPiece + rel
            if (globalPiece in 0 until ti.numPieces()) {
                handle.piecePriority(globalPiece, Priority.TOP_PRIORITY)
                handle.setPieceDeadline(globalPiece, 800 + deadlineStep * 400)
                deadlineStep++
            }
        }

        val pieceLen = ti.pieceLength().coerceAtLeast(16 * 1024)
        val prefetchCount = max(8, ceil(DEFAULT_READ_AHEAD_BYTES.toDouble() / pieceLen.toDouble()).toInt())
        val prefetchEnd = min(lastPiece, firstPiece + prefetchCount)
        for (p in firstPiece..prefetchEnd) {
            if ((p - firstPiece) !in relativeIndices && p in 0 until ti.numPieces()) {
                handle.piecePriority(p, Priority.SIX)
            }
        }
        handle.setSequentialRange(firstPiece, lastPiece)
    }

    /**
     * Waits until BOTH the first piece (head) AND the last piece (tail/moov/Cues) are downloaded
     * and written to disk, so ExoPlayer never hits a 503 Source error when probing container indices.
     */
    private suspend fun waitForInitialBuffer(handle: TorrentHandle, ti: TorrentInfo, fileIndex: Int): Boolean {
        val files = ti.files()
        val firstPiece = files.pieceIndexAtFile(fileIndex)
        val lastPiece = files.lastPieceIndexAtFile(fileIndex).coerceAtMost(ti.numPieces() - 1)
        val deadlineMs = System.currentTimeMillis() + 45_000L
        var headReadyAtMs: Long? = null

        while (System.currentTimeMillis() < deadlineMs) {
            if (!handle.isValid) return false
            val hasStart = handle.havePiece(firstPiece)
            val hasEnd = handle.havePiece(lastPiece)
            val fileExists = activeVideoFile?.exists() == true

            if (hasStart && hasEnd && fileExists) {
                return true
            }
            if (hasStart && fileExists) {
                val now = System.currentTimeMillis()
                if (headReadyAtMs == null) headReadyAtMs = now
                // Give tail piece up to 12s after head is ready so MKV Cues / MP4 moov are ready on disk
                if (now - headReadyAtMs >= 12_000L) return true
            }

            val stage = when {
                hasStart && !hasEnd -> "Голова готова, докачиваем индекс файла…"
                !hasStart && hasEnd -> "Индекс готов, буферизируем начало видео…"
                else -> "Буферизация старта (первые куски)…"
            }
            refreshState(handle, currentStage = stage)
            delay(200)
        }
        return handle.havePiece(firstPiece) && activeVideoFile?.exists() == true
    }

    private fun refreshState(handle: TorrentHandle, currentStage: String = _state.value.statusStage) {
        val status = runCatching { handle.status() }.getOrNull() ?: return
        val fileSize = activeTorrentInfo?.let {
            if (activeFileIndex >= 0) it.files().fileSize(activeFileIndex) else 0L
        } ?: 0L

        _state.value = TorrentStreamState(
            isReady = activeVideoFile?.exists() == true,
            videoFile = activeVideoFile,
            totalSizeBytes = fileSize,
            downloadRateBytesPerSec = status.downloadPayloadRate(),
            progress = status.progress(),
            peers = status.numPeers(),
            seeds = status.numSeeds(),
            dhtNodes = safeDhtNodes(),
            statusStage = currentStage,
            error = null
        )
    }

    private fun safeDhtNodes(): Long = runCatching { sessionManager.dhtNodes() }.getOrDefault(0L)

    companion object {
        private const val CRITICAL_HEAD_PIECES = 4
        private const val DEFAULT_READ_AHEAD_BYTES = 48 * 1024 * 1024
        private const val PRIORITIZE_DEDUP_MS = 2_500L

        private const val DHT_BOOTSTRAP_NODES =
            "router.bittorrent.com:6881,dht.transmissionbt.com:6881,router.utorrent.com:6881,dht.aelitis.com:6881,dht.libtorrent.org:25401"

        fun buildStreamingSessionParams(): SessionParams {
            val sp = SettingsPack()
            // Ephemeral OS-assigned port avoids TIME_WAIT collisions on :6881 right after APK update/restart
            sp.listenInterfaces("0.0.0.0:0,[::]:0")
            sp.downloadRateLimit(0)
            sp.uploadRateLimit(0)
            sp.setEnableDht(true)
            sp.setEnableLsd(true)
            sp.setDhtBootstrapNodes(DHT_BOOTSTRAP_NODES)
            sp.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.prefer_udp_trackers.swigValue(), false)
            sp.setBoolean(settings_pack.bool_types.dht_aggressive_lookups.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.allow_multiple_connections_per_ip.swigValue(), true)
            // Disable strict_end_game_mode to prevent wasting bandwidth on duplicate block requests
            sp.setBoolean(settings_pack.bool_types.strict_end_game_mode.swigValue(), false)
            sp.setBoolean(settings_pack.bool_types.enable_outgoing_tcp.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.enable_incoming_tcp.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.enable_outgoing_utp.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.enable_incoming_utp.swigValue(), true)
            // Prefer TCP bandwidth over uTP LEDBAT and relax uTP target delay for VPN/Hysteria2 RTT
            sp.setInteger(
                settings_pack.int_types.mixed_mode_algorithm.swigValue(),
                settings_pack.bandwidth_mixed_algo_t.prefer_tcp.swigValue()
            )
            sp.setInteger(settings_pack.int_types.utp_target_delay.swigValue(), 250)
            sp.setInteger(settings_pack.int_types.utp_gain_factor.swigValue(), 3000)
            sp.setInteger(settings_pack.int_types.utp_min_timeout.swigValue(), 500)
            // Enable protocol encryption (helps bypass ISP BitTorrent DPI throttling)
            sp.setInteger(
                settings_pack.int_types.out_enc_policy.swigValue(),
                settings_pack.enc_policy.pe_enabled.swigValue()
            )
            sp.setInteger(
                settings_pack.int_types.in_enc_policy.swigValue(),
                settings_pack.enc_policy.pe_enabled.swigValue()
            )
            sp.setBoolean(settings_pack.bool_types.prefer_rc4.swigValue(), true)

            sp.connectionsLimit(300)
            sp.activeDownloads(4)
            sp.activeLimit(8)
            sp.maxPeerlistSize(4000)
            sp.maxQueuedDiskBytes(32 * 1024 * 1024)
            sp.sendBufferWatermark(2 * 1024 * 1024)
            // High BDP request pipeline for VPN links (RTT 50-150ms)
            sp.setInteger(settings_pack.int_types.max_out_request_queue.swigValue(), 2500)
            sp.setInteger(settings_pack.int_types.max_allowed_in_request_queue.swigValue(), 1500)
            sp.setInteger(settings_pack.int_types.request_queue_time.swigValue(), 3)
            sp.setInteger(settings_pack.int_types.request_timeout.swigValue(), 15)
            sp.setInteger(settings_pack.int_types.peer_connect_timeout.swigValue(), 7)
            sp.setInteger(settings_pack.int_types.peer_timeout.swigValue(), 25)
            sp.setInteger(settings_pack.int_types.aio_threads.swigValue(), 4)
            sp.tickInterval(250)

            return SessionParams(sp).apply {
                // POSIX pread/pwrite avoids mmap virtual memory issues on 32-bit/Android flash storage
                setPosixDiskIO()
            }
        }

        /**
         * Returns the immediate critical pieces needed to begin streaming in 2-5 seconds:
         * first 3 pieces (EBML/MP4 header + initial playback) plus the final 1 piece (Cues/moov/moviehash).
         */
        fun computeInitialPriorityPieces(totalPieces: Int): Set<Int> {
            if (totalPieces <= 0) return emptySet()
            val headCount = min(3, totalPieces)
            val result = LinkedHashSet<Int>(headCount + 1)
            for (i in 0 until headCount) {
                result.add(i)
            }
            result.add(totalPieces - 1)
            return result
        }
    }
}
