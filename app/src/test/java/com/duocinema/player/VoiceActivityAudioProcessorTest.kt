package com.duocinema.player

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

class VoiceActivityAudioProcessorTest {

    @Test
    fun `stamps exact container presentationTimeUs across seeks and suppresses stereo music relative to 5_1 center speech`() {
        val processor = VoiceActivityAudioProcessor()
        val sampleRate = 48_000
        val channels = 6 // 5.1 surround: 0=FL, 1=FR, 2=FC, 3=LFE, 4=BL, 5=BR
        processor.configureFormat(
            sampleMimeType = MimeTypes.AUDIO_RAW,
            encoding = C.ENCODING_PCM_16BIT,
            sampleRate = sampleRate,
            channels = channels
        )

        // 1. Feed 200ms of wide stereo out-of-phase bass + high treble strings in FL/FR at PTS = 10_000ms (bin 100..101)
        val frames200ms = sampleRate / 5 // 9600 frames
        val musicBuf = ByteBuffer.allocate(frames200ms * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames200ms) {
            val t = i.toDouble() / sampleRate
            val bass = (0.45 * sin(2.0 * PI * 65.0 * t))
            val highStrings = (0.45 * sin(2.0 * PI * 9000.0 * t))
            val fl = ((bass + highStrings) * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
            val fr = ((-bass - highStrings) * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
            musicBuf.putShort(fl) // FL
            musicBuf.putShort(fr) // FR (wide out-of-phase stereo)
            musicBuf.putShort(0)  // FC (no actor speaking!)
            musicBuf.putShort(fl) // LFE
            musicBuf.putShort(0)
            musicBuf.putShort(0)
        }
        musicBuf.flip()
        processor.onBufferConsumed(musicBuf, presentationTimeUs = 10_000_000L)

        // 2. Simulate seek jump to PTS = 141_500ms (bin 1415..1416) with 1,000 Hz vocal-band speech in Front Center (FC)!
        processor.onDiscontinuity()
        val speechBuf = ByteBuffer.allocate(frames200ms * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames200ms) {
            val t = i.toDouble() / sampleRate
            val centerSpeech = (0.50 * sin(2.0 * PI * 1000.0 * t) * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
            speechBuf.putShort(0)            // FL
            speechBuf.putShort(0)            // FR
            speechBuf.putShort(centerSpeech) // FC (actor dialogue!)
            speechBuf.putShort(0)
            speechBuf.putShort(0)
            speechBuf.putShort(0)
        }
        speechBuf.flip()
        processor.onBufferConsumed(speechBuf, presentationTimeUs = 141_500_000L)

        val bins = processor.snapshotVoiceBins()
        val musicBinEnergy = bins[100]
        val speechBinEnergy = bins[1415]

        assertNotNull("Expected bin 100 from PTS=10.0s", musicBinEnergy)
        assertNotNull("Expected bin 1415 from PTS=141.5s after seek", speechBinEnergy)
        assertTrue(
            "Expected 5.1 center vocal speech ($speechBinEnergy) >> wide stereo bass/strings ($musicBinEnergy)",
            speechBinEnergy!! > musicBinEnergy!! * 3.0f
        )
    }

    @Test
    fun `handles PCM_FLOAT with NaN samples and PCM_24BIT non-aligned trailing bytes without crashing or poisoning bins`() {
        val processor = VoiceActivityAudioProcessor()
        val sampleRate = 48_000
        processor.configureFormat(
            sampleMimeType = MimeTypes.AUDIO_RAW,
            encoding = C.ENCODING_PCM_FLOAT,
            sampleRate = sampleRate,
            channels = 2
        )

        val frames150ms = (sampleRate * 15) / 100
        val floatBuf = ByteBuffer.allocate(frames150ms * 2 * 4 + 3).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames150ms) {
            if (i == 42) {
                floatBuf.putFloat(Float.NaN)
                floatBuf.putFloat(Float.POSITIVE_INFINITY)
            } else {
                val s = (0.3f * sin(2.0 * PI * 900.0 * i / sampleRate)).toFloat()
                floatBuf.putFloat(s)
                floatBuf.putFloat(s)
            }
        }
        // Append 3 unaligned trailing bytes
        floatBuf.put(1).put(2).put(3)
        floatBuf.flip()

        processor.onBufferConsumed(floatBuf, presentationTimeUs = 0L)
        val bins = processor.snapshotVoiceBins()
        val bin0 = bins[0]
        assertNotNull(bin0)
        assertTrue("Bin energy must remain finite even after NaN/Inf float sample!", bin0!!.isFinite() && bin0 > 0.01f)

        // Switch format to 6-channel 24-bit packed PCM with unaligned trailing bytes
        processor.configureFormat(
            sampleMimeType = MimeTypes.AUDIO_RAW,
            encoding = C.ENCODING_PCM_24BIT,
            sampleRate = sampleRate,
            channels = 6
        )
        val pcm24Buf = ByteBuffer.allocate(frames150ms * 6 * 3 + 5).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames150ms) {
            val v = (0.4 * sin(2.0 * PI * 1000.0 * i / sampleRate) * 8_388_607.0).toInt()
            // FL=0, FR=0, FC=v, LFE=0, BL=0, BR=0
            repeat(2) { pcm24Buf.put(0).put(0).put(0) }
            pcm24Buf.put((v and 0xFF).toByte()).put(((v shr 8) and 0xFF).toByte()).put(((v shr 16) and 0xFF).toByte())
            repeat(3) { pcm24Buf.put(0).put(0).put(0) }
        }
        pcm24Buf.put(9).put(9)
        pcm24Buf.flip()
        processor.onBufferConsumed(pcm24Buf, presentationTimeUs = 5_000_000L)
        val bin50 = processor.snapshotVoiceBins()[50]
        assertNotNull(bin50)
        assertTrue(bin50!!.isFinite() && bin50 > 0.01f)
    }
}
