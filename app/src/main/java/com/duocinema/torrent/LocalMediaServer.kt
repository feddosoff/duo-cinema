package com.duocinema.torrent

import com.duocinema.cast.LiveTsStreamHub
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.SecureRandom
import kotlin.math.min

@Serializable
data class CompanionStatePayload(
    val title: String = "",
    val streamUrl: String = "",
    val enSubUrl: String = "",
    val zhSubUrl: String = "",
    val dualSubUrl: String = "",
    val positionMs: Long = 0L,
    val isPlaying: Boolean = false,
    val subtitleOffsetMs: Long = 0L,
    val subtitleFontSizeSp: Float = 22f
)

class LocalMediaServer(
    private val streamEngine: MediaStreamSource,
    private val port: Int = DEFAULT_PORT,
    private val onRemoteControlCommand: ((String) -> Unit)? = null,
    private val pieceWaitTimeoutMs: Long = DEFAULT_PIECE_WAIT_TIMEOUT_MS,
    private val liveTsHub: LiveTsStreamHub? = null,
    private val requireToken: Boolean = false,
    val sessionToken: String = generateSessionToken()
) {
    @Volatile
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

    @Volatile
    private var activePort: Int = port

    fun pathPrefix(): String = if (requireToken) "/s/$sessionToken" else ""

    fun isAuthorizedToken(provided: String?): Boolean {
        if (!requireToken) return true
        return !provided.isNullOrBlank() && provided == sessionToken
    }

    @Volatile
    private var dualSrtContent: String = ""

    @Volatile
    private var enSrtContent: String = ""

    @Volatile
    private var zhSrtContent: String = ""

    @Volatile
    private var companionState: CompanionStatePayload = CompanionStatePayload()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun updateSubtitles(dualSrt: String, enSrt: String, zhSrt: String) {
        dualSrtContent = dualSrt
        enSrtContent = enSrt
        zhSrtContent = zhSrt
    }

    fun updateCompanionState(state: CompanionStatePayload) {
        companionState = state
    }

    @Synchronized
    fun start() {
        if (server != null) return
        val candidatePorts = if (port == 0) listOf(0) else (0..10).map { port + it }
        var lastError: Throwable? = null
        for (candidatePort in candidatePorts) {
            try {
                val created = embeddedServer(CIO, port = candidatePort, host = "0.0.0.0") {
                    routing {
                        fun io.ktor.server.routing.Route.mountMediaEndpoints() {
                            head("/stream") {
                                handleStream(call, headOnly = true)
                            }
                            get("/stream") {
                                handleStream(call, headOnly = false)
                            }
                            head("/stream/live.ts") {
                                handleLiveTsStream(call, headOnly = true)
                            }
                            get("/stream/live.ts") {
                                handleLiveTsStream(call, headOnly = false)
                            }
                            head("/stream/movie.srt") {
                                call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
                                call.respond(HttpStatusCode.OK)
                            }
                            get("/stream/movie.srt") {
                                call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
                                call.response.header("transferMode.dlna.org", "Interactive")
                                call.respondText(dualSrtContent, ContentType.parse("text/srt; charset=utf-8"))
                            }
                            head("/stream/{fileName}") {
                                val name = call.parameters["fileName"].orEmpty()
                                if (!SAFE_STREAM_FILENAME_REGEX.matches(name)) {
                                    call.respond(HttpStatusCode.NotFound, "Not found")
                                } else {
                                    handleStream(call, headOnly = true)
                                }
                            }
                            get("/stream/{fileName}") {
                                val name = call.parameters["fileName"].orEmpty()
                                if (!SAFE_STREAM_FILENAME_REGEX.matches(name)) {
                                    call.respond(HttpStatusCode.NotFound, "Not found")
                                } else {
                                    handleStream(call, headOnly = false)
                                }
                            }
                            get("/subs/dual.srt") {
                                call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
                                call.response.header("transferMode.dlna.org", "Interactive")
                                call.respondText(dualSrtContent, ContentType.Text.Plain.withParameter("charset", "utf-8"))
                            }
                            get("/subs/en.srt") {
                                call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
                                call.respondText(enSrtContent, ContentType.Text.Plain.withParameter("charset", "utf-8"))
                            }
                            get("/subs/zh.srt") {
                                call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
                                call.respondText(zhSrtContent, ContentType.Text.Plain.withParameter("charset", "utf-8"))
                            }
                            get("/companion/state") {
                                call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
                                call.respondText(
                                    json.encodeToString(companionState),
                                    ContentType.Application.Json
                                )
                            }
                            post("/companion/control") {
                                val body = call.receiveText()
                                onRemoteControlCommand?.invoke(body)
                                call.respond(HttpStatusCode.OK, "ok")
                            }
                            get("/tv") {
                                call.respondText(buildTvReceiverHtml(), ContentType.Text.Html.withParameter("charset", "utf-8"))
                            }
                        }

                        if (requireToken) {
                            // Explicit 403 Forbidden for unauthenticated root media routes
                            get("/stream") { call.respond(HttpStatusCode.Forbidden, "Forbidden") }
                            head("/stream") { call.respond(HttpStatusCode.Forbidden, "Forbidden") }
                            get("/subs/{...}") { call.respond(HttpStatusCode.Forbidden, "Forbidden") }
                            // Token-authenticated session endpoints (`/s/<128-bit-token>/...`) protect LAN streams on shared Wi-Fi
                            get("/s/{token}/stream") {
                                if (!isAuthorizedToken(call.parameters["token"])) call.respond(HttpStatusCode.Forbidden, "Forbidden")
                                else handleStream(call, headOnly = false)
                            }
                            head("/s/{token}/stream") {
                                if (!isAuthorizedToken(call.parameters["token"])) call.respond(HttpStatusCode.Forbidden, "Forbidden")
                                else handleStream(call, headOnly = true)
                            }
                            get("/s/{token}/stream/live.ts") {
                                if (!isAuthorizedToken(call.parameters["token"])) call.respond(HttpStatusCode.Forbidden, "Forbidden")
                                else handleLiveTsStream(call, headOnly = false)
                            }
                            head("/s/{token}/stream/live.ts") {
                                if (!isAuthorizedToken(call.parameters["token"])) call.respond(HttpStatusCode.Forbidden, "Forbidden")
                                else handleLiveTsStream(call, headOnly = true)
                            }
                            head("/s/{token}/stream/movie.srt") {
                                if (!isAuthorizedToken(call.parameters["token"])) call.respond(HttpStatusCode.Forbidden, "Forbidden")
                                else {
                                    call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
                                    call.respond(HttpStatusCode.OK)
                                }
                            }
                            get("/s/{token}/stream/movie.srt") {
                                if (!isAuthorizedToken(call.parameters["token"])) call.respond(HttpStatusCode.Forbidden, "Forbidden")
                                else {
                                    call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
                                    call.response.header("transferMode.dlna.org", "Interactive")
                                    call.respondText(dualSrtContent, ContentType.parse("text/srt; charset=utf-8"))
                                }
                            }
                            head("/s/{token}/stream/{fileName}") {
                                val name = call.parameters["fileName"].orEmpty()
                                when {
                                    !isAuthorizedToken(call.parameters["token"]) -> call.respond(HttpStatusCode.Forbidden, "Forbidden")
                                    !SAFE_STREAM_FILENAME_REGEX.matches(name) -> call.respond(HttpStatusCode.NotFound, "Not found")
                                    else -> handleStream(call, headOnly = true)
                                }
                            }
                            get("/s/{token}/stream/{fileName}") {
                                val name = call.parameters["fileName"].orEmpty()
                                when {
                                    !isAuthorizedToken(call.parameters["token"]) -> call.respond(HttpStatusCode.Forbidden, "Forbidden")
                                    !SAFE_STREAM_FILENAME_REGEX.matches(name) -> call.respond(HttpStatusCode.NotFound, "Not found")
                                    else -> handleStream(call, headOnly = false)
                                }
                            }
                            get("/s/{token}/subs/dual.srt") {
                                if (!isAuthorizedToken(call.parameters["token"])) call.respond(HttpStatusCode.Forbidden, "Forbidden")
                                else {
                                    call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
                                    call.response.header("transferMode.dlna.org", "Interactive")
                                    call.respondText(dualSrtContent, ContentType.Text.Plain.withParameter("charset", "utf-8"))
                                }
                            }
                            get("/s/{token}/subs/en.srt") {
                                if (!isAuthorizedToken(call.parameters["token"])) call.respond(HttpStatusCode.Forbidden, "Forbidden")
                                else {
                                    call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
                                    call.respondText(enSrtContent, ContentType.Text.Plain.withParameter("charset", "utf-8"))
                                }
                            }
                            get("/s/{token}/subs/zh.srt") {
                                if (!isAuthorizedToken(call.parameters["token"])) call.respond(HttpStatusCode.Forbidden, "Forbidden")
                                else {
                                    call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
                                    call.respondText(zhSrtContent, ContentType.Text.Plain.withParameter("charset", "utf-8"))
                                }
                            }
                            get("/s/{token}/tv") {
                                if (!isAuthorizedToken(call.parameters["token"])) call.respond(HttpStatusCode.Forbidden, "Forbidden")
                                else call.respondText(buildTvReceiverHtml(), ContentType.Text.Html.withParameter("charset", "utf-8"))
                            }
                            get("/companion/state") {
                                val tok = call.request.headers[TOKEN_HEADER] ?: call.request.queryParameters["token"]
                                if (!isAuthorizedToken(tok)) call.respond(HttpStatusCode.Forbidden, "Forbidden")
                                else {
                                    call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
                                    call.respondText(json.encodeToString(companionState), ContentType.Application.Json)
                                }
                            }
                            post("/companion/control") {
                                val tok = call.request.headers[TOKEN_HEADER] ?: call.request.queryParameters["token"]
                                if (!isAuthorizedToken(tok)) call.respond(HttpStatusCode.Forbidden, "Forbidden")
                                else {
                                    val body = call.receiveText()
                                    onRemoteControlCommand?.invoke(body)
                                    call.respond(HttpStatusCode.OK, "ok")
                                }
                            }
                        } else {
                            mountMediaEndpoints()
                        }
                    }
                }.start(wait = false)
                server = created
                activePort = candidatePort
                return
            } catch (e: Throwable) {
                lastError = e
            }
        }
        if (lastError != null) throw lastError
    }

    @Synchronized
    fun stop() {
        runCatching { server?.stop(gracePeriodMillis = 150, timeoutMillis = 600) }
        server = null
    }

    suspend fun boundPort(): Int {
        val activeServer = server ?: return activePort
        return runCatching { activeServer.engine.resolvedConnectors().firstOrNull()?.port }.getOrNull() ?: activePort
    }

    private suspend fun handleLiveTsStream(call: ApplicationCall, headOnly: Boolean) {
        val hub = liveTsHub
        if (hub == null || !hub.isActive()) {
            call.respond(HttpStatusCode.ServiceUnavailable, "Live burn-in stream inactive")
            return
        }

        // Ensure first IDR keyframe (PAT + PMT + SPS/PPS + IDR) is ready before committing 200 OK headers
        val keyframeDeadline = System.currentTimeMillis() + 6_000L
        while (!hub.hasKeyframeReady() && hub.isActive() &&
            System.currentTimeMillis() < keyframeDeadline && currentCoroutineContext().isActive
        ) {
            hub.awaitNextSignal(120L)
        }
        if (!hub.hasKeyframeReady()) {
            call.respond(HttpStatusCode.ServiceUnavailable, "Waiting for first keyframe")
            return
        }

        val tsMime = ContentType.parse("video/mp2t")
        if (headOnly) {
            val responseHeaders = Headers.build {
                append(HttpHeaders.AccessControlAllowOrigin, "*")
                append(HttpHeaders.CacheControl, "no-cache, no-store")
                append("transferMode.dlna.org", "Streaming")
                append("contentFeatures.dlna.org", DLNA_LIVE_TS_CONTENT_FEATURES)
            }
            call.respond(
                object : OutgoingContent.NoContent() {
                    override val status: HttpStatusCode = HttpStatusCode.OK
                    override val contentType: ContentType = tsMime
                    override val headers: Headers = responseHeaders
                }
            )
            return
        }

        call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
        call.response.header(HttpHeaders.CacheControl, "no-cache, no-store")
        call.response.header("transferMode.dlna.org", "Streaming")
        call.response.header("contentFeatures.dlna.org", DLNA_LIVE_TS_CONTENT_FEATURES)

        call.respondBytesWriter(
            contentType = tsMime,
            status = HttpStatusCode.OK
        ) {
            var lastSeq = 0L
            val coalesceBuf = java.io.ByteArrayOutputStream(64 * 1024)
            val initial = hub.snapshotFromLatestKeyframe()
            for (chunk in initial) {
                coalesceBuf.write(chunk.bytes)
                lastSeq = chunk.sequence
            }
            if (coalesceBuf.size() > 0) {
                val burst = coalesceBuf.toByteArray()
                coalesceBuf.reset()
                writeFully(burst, 0, burst.size)
                flush()
            }

            while (currentCoroutineContext().isActive && hub.isActive()) {
                val next = hub.pollChunksAfter(lastSeq)
                if (next.isNotEmpty()) {
                    coalesceBuf.reset()
                    for (chunk in next) {
                        coalesceBuf.write(chunk.bytes)
                        lastSeq = chunk.sequence
                    }
                    val batch = coalesceBuf.toByteArray()
                    writeFully(batch, 0, batch.size)
                    flush()
                } else {
                    hub.awaitNextSignal(250L)
                }
            }
        }
    }

    private suspend fun handleStream(call: ApplicationCall, headOnly: Boolean) {
        val activeInfo = streamEngine.getActiveFileInfo()
        if (activeInfo == null) {
            call.respond(HttpStatusCode.NotFound, "No active stream")
            return
        }
        val (videoFile, totalSize) = activeInfo
        if (!videoFile.exists() || totalSize <= 0L) {
            call.respond(HttpStatusCode.ServiceUnavailable, "Stream not ready")
            return
        }

        val mimeType = when (videoFile.extension.lowercase()) {
            "mp4", "m4v" -> ContentType.Video.MP4
            "webm" -> ContentType.parse("video/webm")
            else -> ContentType.parse("video/x-matroska")
        }

        val rangeHeader = call.request.headers[HttpHeaders.Range]
        val parsed = HttpRangeParser.parse(rangeHeader, totalSize)

        val start: Long
        val endInclusive: Long
        val contentLength: Long
        val status: HttpStatusCode
        val contentRangeHeader: String?

        when (parsed) {
            is RangeParseResult.Unsatisfiable -> {
                call.response.header(HttpHeaders.ContentRange, "bytes */$totalSize")
                call.respond(HttpStatusCode.RequestedRangeNotSatisfiable)
                return
            }
            is RangeParseResult.FullContent -> {
                start = 0L
                endInclusive = totalSize - 1L
                contentLength = totalSize
                status = HttpStatusCode.OK
                contentRangeHeader = null
            }
            is RangeParseResult.SingleRange -> {
                start = parsed.start
                endInclusive = parsed.endInclusive
                contentLength = parsed.contentLength
                status = HttpStatusCode.PartialContent
                contentRangeHeader = "bytes ${parsed.start}-${parsed.endInclusive}/$totalSize"
            }
        }

        val hostHeader = call.request.headers[HttpHeaders.Host]
        val captionHeaderUrl = if (dualSrtContent.isNotBlank() && !hostHeader.isNullOrBlank()) {
            "http://$hostHeader${pathPrefix()}/subs/dual.srt"
        } else null

        if (headOnly) {
            val responseHeaders = Headers.build {
                append(HttpHeaders.AcceptRanges, "bytes")
                append(HttpHeaders.AccessControlAllowOrigin, "*")
                append("transferMode.dlna.org", "Streaming")
                append("contentFeatures.dlna.org", DLNA_CONTENT_FEATURES)
                if (captionHeaderUrl != null) {
                    append("CaptionInfo.sec", captionHeaderUrl)
                }
                if (contentRangeHeader != null) {
                    append(HttpHeaders.ContentRange, contentRangeHeader)
                }
            }
            call.respond(
                object : OutgoingContent.NoContent() {
                    override val status: HttpStatusCode = status
                    override val contentType: ContentType = mimeType
                    override val contentLength: Long = contentLength
                    override val headers: Headers = responseHeaders
                }
            )
            return
        }

        streamFileRange(
            call = call,
            videoFile = videoFile,
            start = start,
            endInclusive = endInclusive,
            contentLength = contentLength,
            mimeType = mimeType,
            status = status,
            contentRangeHeader = contentRangeHeader
        )
    }

    private suspend fun waitForByteRange(
        videoFile: File,
        offset: Long,
        length: Int
    ): Boolean {
        fun isDiskReady(): Boolean =
            streamEngine.hasByteRange(offset, length) &&
                videoFile.exists() &&
                videoFile.length() >= offset + length

        if (isDiskReady()) return true
        // Pass exact length so TorrentStreamEngine recognizes short tail-metadata probes
        streamEngine.prioritizeByteRange(offset, length)
        val deadline = System.currentTimeMillis() + pieceWaitTimeoutMs
        val pieceFlow = streamEngine.pieceFinishedEvents

        while (System.currentTimeMillis() < deadline && currentCoroutineContext().isActive) {
            val remainingMs = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
            val waitSlice = min(remainingMs, PIECE_POLL_INTERVAL_MS)
            if (pieceFlow != null) {
                withTimeoutOrNull(waitSlice) {
                    pieceFlow.first()
                }
            } else {
                delay(waitSlice)
            }
            if (isDiskReady()) return true
        }
        return isDiskReady()
    }

    private suspend fun streamFileRange(
        call: ApplicationCall,
        videoFile: File,
        start: Long,
        endInclusive: Long,
        contentLength: Long,
        mimeType: ContentType,
        status: HttpStatusCode,
        contentRangeHeader: String?
    ) {
        val requestSpan = contentLength.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        streamEngine.prioritizeByteRange(start, requestSpan)

        // Verify first chunk is both verified by libtorrent AND flushed to disk before committing 200/206 headers
        val firstChunkLen = min(CHUNK_SIZE.toLong(), contentLength).toInt()
        if (!waitForByteRange(videoFile, start, firstChunkLen)) {
            call.respond(HttpStatusCode.ServiceUnavailable, "Stream chunk not ready")
            return
        }

        call.response.header(HttpHeaders.AcceptRanges, "bytes")
        call.response.header(HttpHeaders.AccessControlAllowOrigin, "*")
        call.response.header("transferMode.dlna.org", "Streaming")
        call.response.header("contentFeatures.dlna.org", DLNA_CONTENT_FEATURES)
        val hostHeader = call.request.headers[HttpHeaders.Host]
        if (dualSrtContent.isNotBlank() && !hostHeader.isNullOrBlank()) {
            call.response.header("CaptionInfo.sec", "http://$hostHeader${pathPrefix()}/subs/dual.srt")
        }
        if (contentRangeHeader != null) {
            call.response.header(HttpHeaders.ContentRange, contentRangeHeader)
        }

        call.respondBytesWriter(
            contentType = mimeType,
            status = status,
            contentLength = contentLength
        ) {
            val buffer = ByteArray(CHUNK_SIZE)
            var cursor = start

            RandomAccessFile(videoFile, "r").use { raf ->
                while (cursor <= endInclusive && currentCoroutineContext().isActive) {
                    val remaining = endInclusive - cursor + 1L
                    val toRead = min(CHUNK_SIZE.toLong(), remaining).toInt()

                    if (!waitForByteRange(videoFile, cursor, toRead)) {
                        throw IOException("Timed out waiting for byte range [$cursor, ${cursor + toRead - 1}]")
                    }
                    if (!videoFile.exists() || raf.length() < cursor + toRead) {
                        throw IOException("Video file unavailable or truncated at offset $cursor")
                    }

                    raf.seek(cursor)
                    var readTotal = 0
                    while (readTotal < toRead) {
                        val read = raf.read(buffer, readTotal, toRead - readTotal)
                        if (read <= 0) {
                            throw IOException("Unexpected EOF at offset ${cursor + readTotal}")
                        }
                        readTotal += read
                    }
                    writeFully(buffer, 0, readTotal)
                    flush()
                    cursor += readTotal
                }
            }
        }
    }

    private fun buildTvReceiverHtml(): String = """
        <!DOCTYPE html>
        <html lang="ru">
        <head>
          <meta charset="utf-8" />
          <meta name="viewport" content="width=device-width,initial-scale=1" />
          <title>DuoCinema TV Receiver</title>
          <style>
            body { margin:0; background:#000; color:#fff; font-family: system-ui, "Noto Sans CJK SC", sans-serif; overflow:hidden; }
            video { width:100vw; height:100vh; object-fit:contain; background:#000; }
            #subs { position:fixed; bottom:6vh; left:5vw; right:5vw; text-align:center; pointer-events:none; text-shadow:0 2px 6px #000, 0 0 2px #000; }
            .en { font-size: clamp(18px, 2.6vw, 34px); font-weight:600; color:#fff; white-space:pre-line; }
            .zh { font-size: clamp(20px, 3vw, 38px); font-weight:700; color:#ffd54f; margin-top:4px; white-space:pre-line; }
          </style>
        </head>
        <body>
          <video id="player" src="./stream" controls autoplay playsinline></video>
          <div id="subs"><div class="en" id="en"></div><div class="zh" id="zh"></div></div>
          <script>
            function parseSrt(txt){
              if(!txt || !txt.trim()) return [];
              return txt.trim().split(/\r?\n\r?\n/).map(b=>{
                const l=b.split(/\r?\n/); if(l.length<2) return null;
                const m=l.find(x=>x.includes('-->')); if(!m) return null;
                const [a,b2]=m.split('-->').map(t=>toSec(t.trim()));
                const idx=l.indexOf(m);
                return {s:a,e:b2,t:l.slice(idx+1).join('\n')};
              }).filter(Boolean);
            }
            function toSec(s){
              const [hms,ms]=s.replace(',', '.').split('.');
              const p=hms.split(':').map(Number);
              return p[0]*3600+p[1]*60+p[2]+(Number('0.'+(ms||'0')));
            }
            let enCues=[], zhCues=[], lastEn='', lastZh='';
            function refreshSubs(){
              Promise.all([fetch('./subs/en.srt',{cache:'no-store'}).then(r=>r.text()), fetch('./subs/zh.srt',{cache:'no-store'}).then(r=>r.text())])
                .then(([en,zh])=>{
                  if(en!==lastEn){ lastEn=en; enCues=parseSrt(en); }
                  if(zh!==lastZh){ lastZh=zh; zhCues=parseSrt(zh); }
                }).catch(()=>{});
            }
            refreshSubs();
            setInterval(refreshSubs, 4000);
            const v=document.getElementById('player'), enEl=document.getElementById('en'), zhEl=document.getElementById('zh');
            v.ontimeupdate=()=>{
              const t=v.currentTime;
              const ec=enCues.filter(c=>t>=c.s && t<=c.e).map(c=>c.t).join('\n');
              const zc=zhCues.filter(c=>t>=c.s && t<=c.e).map(c=>c.t).join('\n');
              enEl.textContent=ec;
              zhEl.textContent=zc;
            };
          </script>
        </body>
        </html>
    """.trimIndent()

    companion object {
        const val DEFAULT_PORT = 8765
        const val TOKEN_HEADER = "X-DuoCinema-Token"
        const val DEFAULT_PIECE_WAIT_TIMEOUT_MS = 60_000L

        fun generateSessionToken(): String {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
        private const val PIECE_POLL_INTERVAL_MS = 250L
        private const val CHUNK_SIZE = 1024 * 1024
        private const val DLNA_CONTENT_FEATURES =
            "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
        private const val DLNA_LIVE_TS_CONTENT_FEATURES =
            "DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000"
        private val SAFE_STREAM_FILENAME_REGEX =
            Regex("""^movie\.(mp4|mkv|webm|avi|mov|m4v)$""", RegexOption.IGNORE_CASE)
    }
}
