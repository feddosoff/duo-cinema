package com.duocinema.torrent

import com.duocinema.cast.LiveTsStreamHub
import com.duocinema.cast.MpegTsMuxer
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.Socket
import java.util.concurrent.TimeUnit

class LocalMediaServerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeMediaStreamSource(
        var activeFile: Pair<File, Long>? = null,
        var byteRangeReady: (Long, Int) -> Boolean = { _, _ -> true }
    ) : MediaStreamSource {
        override fun getActiveFileInfo(): Pair<File, Long>? = activeFile
        override fun prioritizeByteRange(offset: Long, length: Int) = Unit
        override fun hasByteRange(offset: Long, length: Int): Boolean = byteRangeReady(offset, length)
    }

    private var server: LocalMediaServer? = null
    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    @After
    fun tearDown() {
        server?.stop()
        server = null
    }

    private fun startServer(
        source: MediaStreamSource,
        pieceWaitTimeoutMs: Long = 200L,
        liveTsHub: LiveTsStreamHub? = null,
        requireToken: Boolean = false
    ): Int = runBlocking {
        val mediaServer = LocalMediaServer(
            streamEngine = source,
            port = 0,
            pieceWaitTimeoutMs = pieceWaitTimeoutMs,
            liveTsHub = liveTsHub,
            requireToken = requireToken
        )
        mediaServer.start()
        server = mediaServer
        mediaServer.boundPort()
    }

    @Test
    fun `GET stream returns 200 with single Content-Length, no chunked encoding, and exact bytes`() {
        val content = "0123456789ABCDEF".toByteArray(Charsets.UTF_8)
        val file = tempFolder.newFile("sample.mkv").apply { writeBytes(content) }
        val port = startServer(FakeMediaStreamSource(activeFile = file to content.size.toLong()))

        val req = Request.Builder().url("http://127.0.0.1:$port/stream").get().build()
        client.newCall(req).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals(listOf(content.size.toString()), resp.headers("Content-Length"))
            assertNull(resp.header("Transfer-Encoding"))
            assertEquals("bytes", resp.header("Accept-Ranges"))
            assertArrayEquals(content, resp.body!!.bytes())
        }
    }

    @Test
    fun `GET stream with Range bytes=2-5 returns 206 with Content-Range and exact 4 bytes`() {
        val content = "0123456789ABCDEF".toByteArray(Charsets.UTF_8)
        val file = tempFolder.newFile("range.mp4").apply { writeBytes(content) }
        val port = startServer(FakeMediaStreamSource(activeFile = file to content.size.toLong()))

        val req = Request.Builder()
            .url("http://127.0.0.1:$port/stream")
            .header("Range", "bytes=2-5")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            assertEquals(206, resp.code)
            assertEquals("bytes 2-5/${content.size}", resp.header("Content-Range"))
            assertEquals(listOf("4"), resp.headers("Content-Length"))
            assertNull(resp.header("Transfer-Encoding"))
            assertArrayEquals("2345".toByteArray(Charsets.UTF_8), resp.body!!.bytes())
        }
    }

    @Test
    fun `HEAD stream returns 200 and 206 with single Content-Length and empty body`() {
        val content = "0123456789ABCDEF".toByteArray(Charsets.UTF_8)
        val file = tempFolder.newFile("head.mkv").apply { writeBytes(content) }
        val port = startServer(FakeMediaStreamSource(activeFile = file to content.size.toLong()))

        val fullHead = Request.Builder().url("http://127.0.0.1:$port/stream").head().build()
        client.newCall(fullHead).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals(listOf(content.size.toString()), resp.headers("Content-Length"))
            assertEquals("bytes", resp.header("Accept-Ranges"))
            assertEquals(0, resp.body?.bytes()?.size ?: 0)
        }

        val rangeHead = Request.Builder()
            .url("http://127.0.0.1:$port/stream")
            .header("Range", "bytes=2-5")
            .head()
            .build()
        client.newCall(rangeHead).execute().use { resp ->
            assertEquals(206, resp.code)
            assertEquals("bytes 2-5/${content.size}", resp.header("Content-Range"))
            assertEquals(listOf("4"), resp.headers("Content-Length"))
            assertEquals(0, resp.body?.bytes()?.size ?: 0)
        }
    }

    @Test
    fun `GET stream with out-of-bounds Range returns 416`() {
        val content = "0123456789".toByteArray(Charsets.UTF_8)
        val file = tempFolder.newFile("oob.mkv").apply { writeBytes(content) }
        val port = startServer(FakeMediaStreamSource(activeFile = file to content.size.toLong()))

        val req = Request.Builder()
            .url("http://127.0.0.1:$port/stream")
            .header("Range", "bytes=99999-")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            assertEquals(416, resp.code)
            assertEquals("bytes */${content.size}", resp.header("Content-Range"))
        }
    }

    @Test
    fun `path traversal and unknown or inactive paths return 404`() {
        val content = "0123456789".toByteArray(Charsets.UTF_8)
        val file = tempFolder.newFile("active.mkv").apply { writeBytes(content) }
        val source = FakeMediaStreamSource(activeFile = file to content.size.toLong())
        val port = startServer(source)

        // Normalized path traversal via OkHttp -> 404
        val okHttpReq = Request.Builder().url("http://127.0.0.1:$port/stream/../../etc/passwd").get().build()
        client.newCall(okHttpReq).execute().use { resp ->
            assertEquals(404, resp.code)
        }

        // Literal unnormalized path traversal over raw socket -> 404
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 3000
            val out = socket.getOutputStream()
            out.write("GET /stream/../../etc/passwd HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            val statusLine = socket.getInputStream().bufferedReader().readLine()
            assertTrue("Expected 404 status line, got: $statusLine", statusLine.contains("404"))
        }

        // Non-active stream on /stream -> 404
        source.activeFile = null
        val noActiveReq = Request.Builder().url("http://127.0.0.1:$port/stream").get().build()
        client.newCall(noActiveReq).execute().use { resp ->
            assertEquals(404, resp.code)
        }
    }

    @Test
    fun `missing file or piece timeout before headers returns 503 Service Unavailable`() {
        val missingFile = File(tempFolder.root, "not_created_yet.mkv")
        val source = FakeMediaStreamSource(activeFile = missingFile to 1024L)
        val port = startServer(source, pieceWaitTimeoutMs = 150L)

        val missingReq = Request.Builder().url("http://127.0.0.1:$port/stream").get().build()
        client.newCall(missingReq).execute().use { resp ->
            assertEquals(503, resp.code)
        }

        val existingFile = tempFolder.newFile("sparse.mkv").apply { writeBytes(ByteArray(1024)) }
        source.activeFile = existingFile to 1024L
        source.byteRangeReady = { _, _ -> false }

        val timeoutReq = Request.Builder().url("http://127.0.0.1:$port/stream").get().build()
        client.newCall(timeoutReq).execute().use { resp ->
            assertEquals(503, resp.code)
        }
    }

    @Test
    fun `GET stream with safe movie filename extension returns DLNA streaming and CaptionInfo headers`() {
        val content = "0123456789ABCDEF".toByteArray(Charsets.UTF_8)
        val file = tempFolder.newFile("movie.mkv").apply { writeBytes(content) }
        val source = FakeMediaStreamSource(activeFile = file to content.size.toLong())
        val port = startServer(source)
        server!!.updateSubtitles("1\n00:00:01,000 --> 00:00:03,000\nHello\n你好\n", "", "")

        val req = Request.Builder().url("http://127.0.0.1:$port/stream/movie.mkv").get().build()
        client.newCall(req).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals("Streaming", resp.header("transferMode.dlna.org"))
            assertTrue(resp.header("CaptionInfo.sec").orEmpty().endsWith("/subs/dual.srt"))
            assertArrayEquals(content, resp.body!!.bytes())
        }

        // Unsafe filename under /stream/{fileName} must return 404
        val badReq = Request.Builder().url("http://127.0.0.1:$port/stream/secret.txt").get().build()
        client.newCall(badReq).execute().use { resp ->
            assertEquals(404, resp.code)
        }
    }

    @Test
    fun `GET and HEAD live_ts stream keyframe-aligned MPEG-TS packets and movie_srt serves dualSrt`() {
        val hub = LiveTsStreamHub()
        val port = startServer(FakeMediaStreamSource(), liveTsHub = hub)
        val dualSrt = "1\n00:00:01,000 --> 00:00:03,000\nHello\n你好\n"
        server!!.updateSubtitles(dualSrt, "", "")

        // Same-stem /stream/movie.srt fallback endpoint
        client.newCall(Request.Builder().url("http://127.0.0.1:$port/stream/movie.srt").get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertEquals(dualSrt, resp.body!!.string())
        }

        // Inactive live burn-in hub -> 503
        client.newCall(Request.Builder().url("http://127.0.0.1:$port/stream/live.ts").get().build()).execute().use { resp ->
            assertEquals(503, resp.code)
        }

        // Activate hub and publish real MPEG-TS keyframe + audio packets
        val muxer = MpegTsMuxer().apply {
            setAvcCodecConfig(byteArrayOf(0x67, 0x42, 0x00, 0x1E), byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte()))
        }
        val keyChunk = muxer.muxVideoFrame(byteArrayOf(0, 0, 0, 1, 0x65, 0x11, 0x22), ptsUs = 0L, isKeyFrame = true)
        val audioChunk = muxer.muxAudioAacFrame(byteArrayOf(0x21, 0x10, 0x04, 0x60, 0x8C.toByte(), 0x1C), ptsUs = 0L, sampleRate = 48_000, channelCount = 2)

        hub.startNewSession()
        hub.publishChunk(keyChunk, isKeyframeStart = true)
        hub.publishChunk(audioChunk, isKeyframeStart = false)

        // HEAD /stream/live.ts -> 200 video/mp2t with DLNA live flags
        client.newCall(Request.Builder().url("http://127.0.0.1:$port/stream/live.ts").head().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertTrue(resp.header("Content-Type").orEmpty().startsWith("video/mp2t"))
            assertEquals("Streaming", resp.header("transferMode.dlna.org"))
            assertTrue(resp.header("contentFeatures.dlna.org").orEmpty().contains("DLNA.ORG_CI=1"))
        }

        // Stop session shortly after GET connects so response body finishes cleanly with exact bytes
        Thread {
            Thread.sleep(180)
            hub.stopSession()
        }.start()

        client.newCall(Request.Builder().url("http://127.0.0.1:$port/stream/live.ts").get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertTrue(resp.header("Content-Type").orEmpty().startsWith("video/mp2t"))
            val bodyBytes = resp.body!!.bytes()
            assertEquals(0, bodyBytes.size % MpegTsMuxer.TS_PACKET_SIZE)
            assertArrayEquals(keyChunk + audioChunk, bodyBytes)
        }
    }

    @Test
    fun `when requireToken is true, rejects unauthenticated LAN requests with 403 and serves valid tokenized paths`() {
        val content = "TOKENIZED_BYTES_123456".toByteArray(Charsets.UTF_8)
        val file = tempFolder.newFile("secret.mkv").apply { writeBytes(content) }
        val port = startServer(
            FakeMediaStreamSource(activeFile = file to content.size.toLong()),
            requireToken = true
        )
        val token = server!!.sessionToken
        assertTrue(token.length >= 24)
        server!!.updateSubtitles("1\n00:00:01,000 --> 00:00:02,000\nHi\n", "1\n00:00:01,000 --> 00:00:02,000\nHi\n", "")

        // Unauthenticated /stream and wrong token -> 403
        client.newCall(Request.Builder().url("http://127.0.0.1:$port/stream").get().build()).execute().use { resp ->
            assertEquals(403, resp.code)
        }
        client.newCall(Request.Builder().url("http://127.0.0.1:$port/s/wrongtoken/subs/en.srt").get().build()).execute().use { resp ->
            assertEquals(403, resp.code)
        }

        // Unauthenticated companion control POST -> 403
        val controlBody = """{"action":"pause"}""".toRequestBody("application/json".toMediaType())
        client.newCall(
            Request.Builder().url("http://127.0.0.1:$port/companion/control").post(controlBody).build()
        ).execute().use { resp ->
            assertEquals(403, resp.code)
        }

        // Valid tokenized media & subtitle endpoints -> 200 (and CaptionInfo.sec includes token prefix!)
        client.newCall(Request.Builder().url("http://127.0.0.1:$port/s/$token/stream").get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertTrue(
                "CaptionInfo.sec must include session token prefix, got: ${resp.header("CaptionInfo.sec")}",
                resp.header("CaptionInfo.sec").orEmpty().endsWith("/s/$token/subs/dual.srt")
            )
            assertArrayEquals(content, resp.body!!.bytes())
        }
        client.newCall(Request.Builder().url("http://127.0.0.1:$port/s/$token/subs/en.srt").get().build()).execute().use { resp ->
            assertEquals(200, resp.code)
            assertTrue(resp.body!!.string().contains("Hi"))
        }

        // Valid header-authenticated companion control POST -> 200
        val authControlBody = """{"action":"pause"}""".toRequestBody("application/json".toMediaType())
        client.newCall(
            Request.Builder()
                .url("http://127.0.0.1:$port/companion/control")
                .header("X-DuoCinema-Token", token)
                .post(authControlBody)
                .build()
        ).execute().use { resp ->
            assertEquals(200, resp.code)
        }
    }
}
