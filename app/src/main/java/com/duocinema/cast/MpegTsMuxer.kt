package com.duocinema.cast

import java.io.ByteArrayOutputStream
import kotlin.math.max

/**
 * Pure-Kotlin ISO/IEC 13818-1 MPEG-2 Transport Stream (188-byte packets) muxer for live DLNA streaming
 * (`video/mp2t`) to Chinese Android TV / projector renderers (`奇异果TV投屏`, `Rockchip QuickShare`, `乐播`).
 *
 * Guarantees instant decoder lock at any connection time:
 * - Emits PAT (PID 0x0000) + PMT (PID 0x1000) + H.264 AUD + SPS + PPS right before every IDR keyframe,
 * - Wraps H.264 output in Annex-B start codes (`00 00 00 01`) with 90 kHz PTS and PCR on PID 0x0100,
 * - Wraps raw AAC-LC access units in 7-byte ISO/IEC 13818-7 ADTS headers with 90 kHz PTS on PID 0x0101.
 */
class MpegTsMuxer {

    private var patCc = 0
    private var pmtCc = 0
    private var videoCc = 0
    private var audioCc = 0

    @Volatile
    private var spsAnnexB: ByteArray? = null

    @Volatile
    private var ppsAnnexB: ByteArray? = null

    @Synchronized
    fun setAvcCodecConfig(csd0: ByteArray?, csd1: ByteArray?) {
        if (csd0 != null && csd0.isNotEmpty()) {
            spsAnnexB = ensureAnnexBPrefix(csd0)
        }
        if (csd1 != null && csd1.isNotEmpty()) {
            ppsAnnexB = ensureAnnexBPrefix(csd1)
        }
    }

    /**
     * Muxes one encoded H.264 frame into 188-byte MPEG-TS packets.
     * When [isKeyFrame] is true, prepends PAT + PMT + AUD + SPS + PPS so the returned byte array
     * is a 100% self-contained random-access entry point for new DLNA HTTP clients!
     */
    @Synchronized
    fun muxVideoFrame(rawEncoded: ByteArray, ptsUs: Long, isKeyFrame: Boolean): ByteArray {
        if (rawEncoded.isEmpty()) return ByteArray(0)
        val annexBPayload = normalizeAvcPayloadToAnnexB(rawEncoded)
        val out = ByteArrayOutputStream(annexBPayload.size + 1024)

        if (isKeyFrame) {
            out.write(buildPatPacket())
            out.write(buildPmtPacket())
        }

        val frameStream = ByteArrayOutputStream(annexBPayload.size + 128)
        // Always start video access unit with H.264 AUD (NAL type 9) for strict Stagefright / Rockchip TS demuxers
        if (!startsWithAudNal(annexBPayload)) {
            frameStream.write(H264_AUD_NAL)
        }
        if (isKeyFrame) {
            spsAnnexB?.let { if (!containsNalType(annexBPayload, 7)) frameStream.write(it) }
            ppsAnnexB?.let { if (!containsNalType(annexBPayload, 8)) frameStream.write(it) }
        }
        frameStream.write(annexBPayload)

        val pts90k = usToPts90k(ptsUs)
        val pes = buildPesPacket(
            streamId = STREAM_ID_VIDEO_H264,
            pts90k = pts90k,
            payload = frameStream.toByteArray(),
            unboundedVideoLength = true
        )
        packetizePesIntoTs(
            out = out,
            pid = PID_VIDEO,
            pes = pes,
            pcr90k = pts90k,
            randomAccessIndicator = isKeyFrame,
            isVideo = true
        )
        return out.toByteArray()
    }

    /**
     * Wraps one raw AAC-LC frame into a 7-byte ADTS frame and muxes it into 188-byte MPEG-TS packets.
     */
    @Synchronized
    fun muxAudioAacFrame(rawAac: ByteArray, ptsUs: Long, sampleRate: Int, channelCount: Int): ByteArray {
        if (rawAac.isEmpty()) return ByteArray(0)
        val adtsFrame = if (hasAdtsSyncword(rawAac)) {
            rawAac
        } else {
            val header = buildAdtsHeader(rawAac.size, sampleRate, channelCount)
            ByteArray(header.size + rawAac.size).also { merged ->
                System.arraycopy(header, 0, merged, 0, header.size)
                System.arraycopy(rawAac, 0, merged, header.size, rawAac.size)
            }
        }

        val pts90k = usToPts90k(ptsUs)
        val pes = buildPesPacket(
            streamId = STREAM_ID_AUDIO_AAC,
            pts90k = pts90k,
            payload = adtsFrame,
            unboundedVideoLength = false
        )
        val out = ByteArrayOutputStream(pes.size + TS_PACKET_SIZE * 2)
        packetizePesIntoTs(
            out = out,
            pid = PID_AUDIO,
            pes = pes,
            pcr90k = null,
            randomAccessIndicator = true,
            isVideo = false
        )
        return out.toByteArray()
    }

    private fun buildPatPacket(): ByteArray {
        // Section: table_id=0x00, program_number=1 -> PMT_PID=0x1000
        val sectionNoCrc = byteArrayOf(
            0x00.toByte(), // table_id = PAT
            0xB0.toByte(), 0x0D.toByte(), // section_syntax_indicator=1, section_length=13
            0x00.toByte(), 0x01.toByte(), // transport_stream_id = 1
            0xC1.toByte(), // version=0, current_next=1
            0x00.toByte(), // section_number = 0
            0x00.toByte(), // last_section_number = 0
            0x00.toByte(), 0x01.toByte(), // program_number = 1
            (0xE0 or ((PID_PMT shr 8) and 0x1F)).toByte(),
            (PID_PMT and 0xFF).toByte()
        )
        val crc = crc32Mpeg2(sectionNoCrc)
        val cc = nextPatCc()
        return buildPsiTsPacket(PID_PAT, cc, sectionNoCrc, crc)
    }

    private fun buildPmtPacket(): ByteArray {
        // Program 1: PCR_PID=0x0100, stream 0x1B (H.264) on 0x0100, stream 0x0F (ADTS AAC) on 0x0101
        val sectionNoCrc = byteArrayOf(
            0x02.toByte(), // table_id = PMT
            0xB0.toByte(), 0x17.toByte(), // section_syntax_indicator=1, section_length=23
            0x00.toByte(), 0x01.toByte(), // program_number = 1
            0xC1.toByte(), // version=0, current_next=1
            0x00.toByte(), // section_number = 0
            0x00.toByte(), // last_section_number = 0
            (0xE0 or ((PID_VIDEO shr 8) and 0x1F)).toByte(),
            (PID_VIDEO and 0xFF).toByte(), // PCR_PID = PID_VIDEO
            0xF0.toByte(), 0x00.toByte(), // program_info_length = 0
            // Stream 1: H.264 Video (stream_type = 0x1B)
            0x1B.toByte(),
            (0xE0 or ((PID_VIDEO shr 8) and 0x1F)).toByte(),
            (PID_VIDEO and 0xFF).toByte(),
            0xF0.toByte(), 0x00.toByte(),
            // Stream 2: ADTS AAC Audio (stream_type = 0x0F)
            0x0F.toByte(),
            (0xE0 or ((PID_AUDIO shr 8) and 0x1F)).toByte(),
            (PID_AUDIO and 0xFF).toByte(),
            0xF0.toByte(), 0x00.toByte()
        )
        val crc = crc32Mpeg2(sectionNoCrc)
        val cc = nextPmtCc()
        return buildPsiTsPacket(PID_PMT, cc, sectionNoCrc, crc)
    }

    private fun buildPsiTsPacket(pid: Int, cc: Int, sectionNoCrc: ByteArray, crc: Int): ByteArray {
        val pkt = ByteArray(TS_PACKET_SIZE) { 0xFF.toByte() }
        pkt[0] = TS_SYNC_BYTE
        pkt[1] = (0x40 or ((pid shr 8) and 0x1F)).toByte() // payload_unit_start_indicator = 1
        pkt[2] = (pid and 0xFF).toByte()
        pkt[3] = (0x10 or (cc and 0x0F)).toByte() // payload only
        pkt[4] = 0x00.toByte() // pointer_field = 0
        System.arraycopy(sectionNoCrc, 0, pkt, 5, sectionNoCrc.size)
        val crcOffset = 5 + sectionNoCrc.size
        pkt[crcOffset] = ((crc ushr 24) and 0xFF).toByte()
        pkt[crcOffset + 1] = ((crc ushr 16) and 0xFF).toByte()
        pkt[crcOffset + 2] = ((crc ushr 8) and 0xFF).toByte()
        pkt[crcOffset + 3] = (crc and 0xFF).toByte()
        return pkt
    }

    private fun packetizePesIntoTs(
        out: ByteArrayOutputStream,
        pid: Int,
        pes: ByteArray,
        pcr90k: Long?,
        randomAccessIndicator: Boolean,
        isVideo: Boolean
    ) {
        var offset = 0
        var isFirst = true

        while (offset < pes.size) {
            val pkt = ByteArray(TS_PACKET_SIZE) { 0xFF.toByte() }
            pkt[0] = TS_SYNC_BYTE
            val pusi = if (isFirst) 0x40 else 0x00
            pkt[1] = (pusi or ((pid shr 8) and 0x1F)).toByte()
            pkt[2] = (pid and 0xFF).toByte()

            val cc = if (isVideo) nextVideoCc() else nextAudioCc()
            val remainingPes = pes.size - offset

            val needPcr = isFirst && pcr90k != null
            val minAdaptPayload = if (needPcr) {
                8 // adaptation_field_length(1) + flags(1) + PCR(6)
            } else if (isFirst && randomAccessIndicator) {
                2 // adaptation_field_length(1) + flags(1)
            } else {
                0
            }

            val maxPayloadWithoutStuffing = TS_PACKET_SIZE - 4 - minAdaptPayload
            if (remainingPes >= maxPayloadWithoutStuffing && minAdaptPayload == 0) {
                // Pure 184-byte payload packet
                pkt[3] = (0x10 or (cc and 0x0F)).toByte()
                System.arraycopy(pes, offset, pkt, 4, 184)
                offset += 184
            } else {
                // Adaptation field + payload
                val payloadToCopy = remainingPes.coerceAtMost(maxPayloadWithoutStuffing)
                val totalAdaptBytes = (TS_PACKET_SIZE - 4) - payloadToCopy // >= 1
                pkt[3] = (0x30 or (cc and 0x0F)).toByte() // adaptation + payload

                if (totalAdaptBytes == 1) {
                    pkt[4] = 0x00.toByte() // adaptation_field_length = 0 (1 byte stuffing)
                } else {
                    val adaptFieldLen = totalAdaptBytes - 1
                    pkt[4] = adaptFieldLen.toByte()
                    var flags = 0
                    if (isFirst && randomAccessIndicator) flags = flags or 0x40
                    if (needPcr && adaptFieldLen >= 7) flags = flags or 0x10
                    pkt[5] = flags.toByte()

                    if (needPcr && adaptFieldLen >= 7 && pcr90k != null) {
                        // 33-bit PCR base (90 kHz) + 6 reserved '1' bits + 9-bit PCR ext (0)
                        pkt[6] = ((pcr90k ushr 25) and 0xFF).toByte()
                        pkt[7] = ((pcr90k ushr 17) and 0xFF).toByte()
                        pkt[8] = ((pcr90k ushr 9) and 0xFF).toByte()
                        pkt[9] = ((pcr90k ushr 1) and 0xFF).toByte()
                        pkt[10] = (((pcr90k and 1L).toInt() shl 7) or 0x7E).toByte()
                        pkt[11] = 0x00.toByte()
                    }
                }

                val payloadStart = 4 + totalAdaptBytes
                System.arraycopy(pes, offset, pkt, payloadStart, payloadToCopy)
                offset += payloadToCopy
            }

            out.write(pkt)
            isFirst = false
        }
    }

    private fun buildPesPacket(
        streamId: Int,
        pts90k: Long,
        payload: ByteArray,
        unboundedVideoLength: Boolean
    ): ByteArray {
        // Optional PES header: 3 bytes flags + 5 bytes PTS = 8 bytes (so PES_packet_length = payload.size + 8)
        val pesPacketLen = if (unboundedVideoLength || payload.size + 8 > 0xFFFF) 0 else (payload.size + 8)
        val header = ByteArray(14)
        header[0] = 0x00
        header[1] = 0x00
        header[2] = 0x01
        header[3] = streamId.toByte()
        header[4] = ((pesPacketLen ushr 8) and 0xFF).toByte()
        header[5] = (pesPacketLen and 0xFF).toByte()
        header[6] = 0x80.toByte() // '10' marker, data_alignment_indicator=0
        header[7] = 0x80.toByte() // PTS_DTS_flags = '10' (PTS only)
        header[8] = 0x05.toByte() // PES_header_data_length = 5

        // 33-bit PTS encoded into 5 bytes with marker bits: '0010' + PTS[32..30] + 1 + PTS[29..15] + 1 + PTS[14..0] + 1
        header[9] = (0x20 or (((pts90k ushr 30) and 0x07).toInt() shl 1) or 1).toByte()
        header[10] = ((pts90k ushr 22) and 0xFF).toByte()
        header[11] = ((((pts90k ushr 15) and 0x7F).toInt() shl 1) or 1).toByte()
        header[12] = ((pts90k ushr 7) and 0xFF).toByte()
        header[13] = (((pts90k and 0x7F).toInt() shl 1) or 1).toByte()

        val result = ByteArray(header.size + payload.size)
        System.arraycopy(header, 0, result, 0, header.size)
        System.arraycopy(payload, 0, result, header.size, payload.size)
        return result
    }

    private fun nextPatCc(): Int = patCc.also { patCc = (patCc + 1) and 0x0F }
    private fun nextPmtCc(): Int = pmtCc.also { pmtCc = (pmtCc + 1) and 0x0F }
    private fun nextVideoCc(): Int = videoCc.also { videoCc = (videoCc + 1) and 0x0F }
    private fun nextAudioCc(): Int = audioCc.also { audioCc = (audioCc + 1) and 0x0F }

    companion object {
        const val TS_PACKET_SIZE = 188
        const val TS_SYNC_BYTE: Byte = 0x47
        const val PID_PAT = 0x0000
        const val PID_PMT = 0x1000
        const val PID_VIDEO = 0x0100
        const val PID_AUDIO = 0x0101

        private const val STREAM_ID_VIDEO_H264 = 0xE0
        private const val STREAM_ID_AUDIO_AAC = 0xC0
        private val H264_AUD_NAL = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x09, 0xF0.toByte())

        // Base offset (+1.0s = 90_000 ticks) avoids 0-timestamp edge cases in older UPnP players
        internal fun usToPts90k(ptsUs: Long): Long {
            val safeUs = max(0L, ptsUs)
            return (90_000L + (safeUs * 9L) / 100L) and 0x1FFFFFFFFL
        }

        internal fun buildAdtsHeader(rawAacLength: Int, sampleRate: Int, channelCount: Int): ByteArray {
            val packetLen = rawAacLength + 7
            val profile = 2 // AAC LC
            val freqIdx = sampleRateToAdtsFreqIndex(sampleRate)
            val chanCfg = channelCount.coerceIn(1, 7)

            return byteArrayOf(
                0xFF.toByte(),
                0xF1.toByte(),
                (((profile - 1) shl 6) or (freqIdx shl 2) or (chanCfg ushr 2)).toByte(),
                (((chanCfg and 3) shl 6) or ((packetLen ushr 11) and 0x03)).toByte(),
                ((packetLen ushr 3) and 0xFF).toByte(),
                (((packetLen and 7) shl 5) or 0x1F).toByte(),
                0xFC.toByte()
            )
        }

        private fun sampleRateToAdtsFreqIndex(sampleRate: Int): Int = when {
            sampleRate >= 92017 -> 0  // 96000
            sampleRate >= 75132 -> 1  // 88200
            sampleRate >= 55426 -> 2  // 64000
            sampleRate >= 46009 -> 3  // 48000
            sampleRate >= 37566 -> 4  // 44100
            sampleRate >= 27713 -> 5  // 32000
            sampleRate >= 23004 -> 6  // 24000
            sampleRate >= 18783 -> 7  // 22050
            sampleRate >= 13856 -> 8  // 16000
            sampleRate >= 11502 -> 9  // 12000
            sampleRate >= 9391 -> 10  // 11025
            else -> 11                // 8000
        }

        private fun hasAdtsSyncword(data: ByteArray): Boolean =
            data.size >= 7 && data[0] == 0xFF.toByte() && (data[1].toInt() and 0xF0) == 0xF0

        private fun ensureAnnexBPrefix(nal: ByteArray): ByteArray {
            if (hasAnnexBStartCode(nal, 0)) return nal
            return ByteArray(nal.size + 4).also {
                it[3] = 0x01
                System.arraycopy(nal, 0, it, 4, nal.size)
            }
        }

        private fun normalizeAvcPayloadToAnnexB(data: ByteArray): ByteArray {
            if (hasAnnexBStartCode(data, 0)) return data
            // Convert 4-byte big-endian AVCC length-prefixed NAL units to Annex-B 00 00 00 01 start codes
            if (data.size >= 5) {
                val out = ByteArrayOutputStream(data.size + 16)
                var pos = 0
                var validAvcc = true
                while (pos + 4 <= data.size) {
                    val nalLen = ((data[pos].toInt() and 0xFF) shl 24) or
                        ((data[pos + 1].toInt() and 0xFF) shl 16) or
                        ((data[pos + 2].toInt() and 0xFF) shl 8) or
                        (data[pos + 3].toInt() and 0xFF)
                    if (nalLen <= 0 || pos + 4 + nalLen > data.size) {
                        validAvcc = false
                        break
                    }
                    out.write(byteArrayOf(0, 0, 0, 1))
                    out.write(data, pos + 4, nalLen)
                    pos += 4 + nalLen
                }
                if (validAvcc && pos == data.size) {
                    return out.toByteArray()
                }
            }
            return ensureAnnexBPrefix(data)
        }

        private fun hasAnnexBStartCode(data: ByteArray, idx: Int): Boolean {
            if (idx + 3 <= data.size && data[idx] == 0.toByte() && data[idx + 1] == 0.toByte() && data[idx + 2] == 1.toByte()) {
                return true
            }
            return idx + 4 <= data.size &&
                data[idx] == 0.toByte() &&
                data[idx + 1] == 0.toByte() &&
                data[idx + 2] == 0.toByte() &&
                data[idx + 3] == 1.toByte()
        }

        private fun startsWithAudNal(data: ByteArray): Boolean {
            val nalHeaderIdx = when {
                data.size >= 5 && data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 0.toByte() && data[3] == 1.toByte() -> 4
                data.size >= 4 && data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 1.toByte() -> 3
                else -> return false
            }
            return (data[nalHeaderIdx].toInt() and 0x1F) == 9
        }

        private fun containsNalType(data: ByteArray, targetNalType: Int): Boolean {
            var i = 0
            while (i + 4 < data.size) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                    if (data[i + 2] == 1.toByte()) {
                        if ((data[i + 3].toInt() and 0x1F) == targetNalType) return true
                        i += 3
                        continue
                    } else if (data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() && i + 4 < data.size) {
                        if ((data[i + 4].toInt() and 0x1F) == targetNalType) return true
                        i += 4
                        continue
                    }
                }
                i++
            }
            return false
        }

        internal fun crc32Mpeg2(data: ByteArray): Int {
            var crc = -1 // 0xFFFFFFFF
            for (b in data) {
                crc = crc xor ((b.toInt() and 0xFF) shl 24)
                for (bit in 0 until 8) {
                    crc = if ((crc and Int.MIN_VALUE) != 0) {
                        (crc shl 1) xor 0x04C11DB7
                    } else {
                        crc shl 1
                    }
                }
            }
            return crc
        }
    }
}
