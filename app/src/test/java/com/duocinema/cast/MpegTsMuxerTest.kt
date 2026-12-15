package com.duocinema.cast

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MpegTsMuxerTest {

    private fun extractPid(ts: ByteArray, packetOffset: Int): Int {
        return ((ts[packetOffset + 1].toInt() and 0x1F) shl 8) or (ts[packetOffset + 2].toInt() and 0xFF)
    }

    private fun containsSubarray(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }

    @Test
    fun `keyframe muxing emits 188-byte TS packets starting with PAT PMT AUD SPS PPS and IDR`() {
        val muxer = MpegTsMuxer()
        val rawSps = byteArrayOf(0x67, 0x42, 0xC0.toByte(), 0x1F, 0xDA.toByte(), 0x01, 0xE0.toByte())
        val rawPps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        muxer.setAvcCodecConfig(rawSps, rawPps)

        // 4-byte big-endian AVCC length-prefixed IDR slice (NAL type 5 = 0x65)
        val idrPayload = ByteArray(220) { idx -> if (idx == 0) 0x65.toByte() else (idx and 0x7F).toByte() }
        val avccFrame = ByteArray(4 + idrPayload.size).also { buf ->
            val len = idrPayload.size
            buf[0] = ((len ushr 24) and 0xFF).toByte()
            buf[1] = ((len ushr 16) and 0xFF).toByte()
            buf[2] = ((len ushr 8) and 0xFF).toByte()
            buf[3] = (len and 0xFF).toByte()
            System.arraycopy(idrPayload, 0, buf, 4, len)
        }

        val tsBytes = muxer.muxVideoFrame(avccFrame, ptsUs = 1_500_000L, isKeyFrame = true)
        assertTrue(tsBytes.isNotEmpty())
        assertEquals(0, tsBytes.size % MpegTsMuxer.TS_PACKET_SIZE)

        val packetCount = tsBytes.size / MpegTsMuxer.TS_PACKET_SIZE
        assertTrue("Expected PAT + PMT + >=2 video TS packets, got $packetCount", packetCount >= 4)

        for (p in 0 until packetCount) {
            val base = p * MpegTsMuxer.TS_PACKET_SIZE
            assertEquals("Sync byte mismatch at packet $p", MpegTsMuxer.TS_SYNC_BYTE, tsBytes[base])
        }

        // First packet = PAT (0x0000), Second packet = PMT (0x1000), Third+ = Video (0x0100)
        assertEquals(MpegTsMuxer.PID_PAT, extractPid(tsBytes, 0))
        assertEquals(MpegTsMuxer.PID_PMT, extractPid(tsBytes, MpegTsMuxer.TS_PACKET_SIZE))
        assertEquals(MpegTsMuxer.PID_VIDEO, extractPid(tsBytes, MpegTsMuxer.TS_PACKET_SIZE * 2))

        // First video packet must carry adaptation field with random_access_indicator (0x40) & PCR_flag (0x10)
        val firstVideoOffset = MpegTsMuxer.TS_PACKET_SIZE * 2
        val adaptCtrl = (tsBytes[firstVideoOffset + 3].toInt() ushr 4) and 0x03
        assertEquals(3, adaptCtrl) // adaptation + payload
        val adaptFlags = tsBytes[firstVideoOffset + 5].toInt() and 0xFF
        assertTrue((adaptFlags and 0x40) != 0)
        assertTrue((adaptFlags and 0x10) != 0)

        // Verify Annex-B AUD + SPS + PPS + converted IDR start code are embedded
        assertTrue(containsSubarray(tsBytes, byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x09, 0xF0.toByte())))
        assertTrue(containsSubarray(tsBytes, byteArrayOf(0x00, 0x00, 0x00, 0x01) + rawSps))
        assertTrue(containsSubarray(tsBytes, byteArrayOf(0x00, 0x00, 0x00, 0x01) + rawPps))
        assertTrue(containsSubarray(tsBytes, byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65)))

        // Non-keyframe P-slice omits PAT and PMT
        val pFrameAnnexB = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x22, 0x11)
        val deltaTs = muxer.muxVideoFrame(pFrameAnnexB, ptsUs = 1_541_666L, isKeyFrame = false)
        assertEquals(0, deltaTs.size % MpegTsMuxer.TS_PACKET_SIZE)
        assertEquals(MpegTsMuxer.PID_VIDEO, extractPid(deltaTs, 0))
    }

    @Test
    fun `audio AAC muxing wraps raw AAC in 7-byte ADTS header on PID 0x0101`() {
        val muxer = MpegTsMuxer()
        val rawAac = ByteArray(64) { (0x20 + it).toByte() }

        val adtsHeader = MpegTsMuxer.buildAdtsHeader(rawAac.size, sampleRate = 48_000, channelCount = 2)
        assertEquals(7, adtsHeader.size)
        assertEquals(0xFF.toByte(), adtsHeader[0])
        assertEquals(0xF1.toByte(), adtsHeader[1])

        // Decode 13-bit ADTS frame_length from bytes 3..5
        val parsedFrameLen =
            ((adtsHeader[3].toInt() and 0x03) shl 11) or
                ((adtsHeader[4].toInt() and 0xFF) shl 3) or
                ((adtsHeader[5].toInt() ushr 5) and 0x07)
        assertEquals(rawAac.size + 7, parsedFrameLen)

        val tsBytes = muxer.muxAudioAacFrame(rawAac, ptsUs = 500_000L, sampleRate = 48_000, channelCount = 2)
        assertEquals(0, tsBytes.size % MpegTsMuxer.TS_PACKET_SIZE)
        assertEquals(MpegTsMuxer.TS_SYNC_BYTE, tsBytes[0])
        assertEquals(MpegTsMuxer.PID_AUDIO, extractPid(tsBytes, 0))
        assertTrue(containsSubarray(tsBytes, adtsHeader + rawAac))
    }

    @Test
    fun `LiveTsStreamHub aligns new HTTP clients to latest IDR keyframe and streams subsequent chunks`() {
        val hub = LiveTsStreamHub(maxBufferedChunks = 16)
        assertFalse(hub.isActive())

        hub.startNewSession()
        assertTrue(hub.isActive())
        assertFalse(hub.hasKeyframeReady())

        // Pre-keyframe audio or old GOP chunks
        hub.publishChunk(byteArrayOf(1, 2, 3), isKeyframeStart = false)
        assertFalse(hub.hasKeyframeReady())

        // First GOP: Keyframe #1 + delta #1
        hub.publishChunk(byteArrayOf(10, 11), isKeyframeStart = true)
        hub.publishChunk(byteArrayOf(12, 13), isKeyframeStart = false)
        assertTrue(hub.hasKeyframeReady())

        // Second GOP: Keyframe #2 + delta #2
        val key2 = byteArrayOf(20, 21)
        val delta2 = byteArrayOf(22, 23)
        hub.publishChunk(key2, isKeyframeStart = true)
        hub.publishChunk(delta2, isKeyframeStart = false)

        // New DLNA client connecting right now must start strictly at Keyframe #2
        val snapshot = hub.snapshotFromLatestKeyframe()
        assertEquals(2, snapshot.size)
        assertTrue(snapshot[0].isKeyframeStart)
        assertArrayEquals(key2, snapshot[0].bytes)
        assertArrayEquals(delta2, snapshot[1].bytes)

        val lastSeq = snapshot.last().sequence
        val nextAudio = byteArrayOf(30, 31)
        hub.publishChunk(nextAudio, isKeyframeStart = false)

        val polled = hub.pollChunksAfter(lastSeq)
        assertEquals(1, polled.size)
        assertArrayEquals(nextAudio, polled[0].bytes)

        hub.stopSession()
        assertFalse(hub.isActive())
        assertTrue(hub.snapshotFromLatestKeyframe().isEmpty())
    }

    @Test
    fun `MonotonicAvStreamClock stays strictly monotonic across duplicate frames, pause keepalives, and seeks`() {
        val clock = MonotonicAvStreamClock()
        val videoPts = ArrayList<Long>()

        // Normal 24fps frames + simulated duplicate/jittered frame timestamp from decoder
        val mediaSeq = listOf(0L, 41_708L, 41_708L, 83_416L, 125_125L)
        for (m in mediaSeq) {
            videoPts.add(clock.nextVideoPtsUs(m))
        }

        // Pause keepalive ticks (must advance smoothly without causing subsequent resume frames to jump backward!)
        videoPts.add(clock.advancePauseKeepaliveUs(200_000L))
        videoPts.add(clock.advancePauseKeepaliveUs(200_000L))

        // Resume at next media frame + user seek backward to 00:05
        videoPts.add(clock.nextVideoPtsUs(166_833L))
        clock.onSeekOrDiscontinuity()
        videoPts.add(clock.nextVideoPtsUs(5_000_000L))
        videoPts.add(clock.nextVideoPtsUs(5_041_708L))
        clock.onSeekOrDiscontinuity()
        videoPts.add(clock.nextVideoPtsUs(1_000_000L))

        for (i in 1 until videoPts.size) {
            assertTrue(
                "Video PTS MUST be strictly monotonic! Frame $i: ${videoPts[i]} <= ${videoPts[i - 1]}",
                videoPts[i] > videoPts[i - 1]
            )
        }
    }
}
