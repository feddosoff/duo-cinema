package com.duocinema.player

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import com.duocinema.subtitles.AudioVadSyncEngine
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Zero-copy, exact-PTS speech vocal analyzer fed directly from ForwardingAudioSink.handleBuffer().
 *
 * Universal movie-agnostic speech isolation:
 * 1. Stamps every 100ms bin using the container's exact microsecond `presentationTimeUs` (zero AudioTrack
 *    buffer-lead bias, zero main-thread polling jitter, zero seek drift, rolling 30-min cache across 3h films).
 * 2. Extracts Front-Center (`FC`, ch 2) in 5.1/7.1 surround and Mid-minus-Side in 2.0 stereo so wide
 *    stereo orchestral scores and sound effects are suppressed while center-panned actor speech stands out.
 * 3. Applies a 300 Hz - 3,400 Hz vocal formant bandpass filter (rejects both LFE bass explosions and
 *    high-frequency horror strings/cymbals).
 */
class VoiceActivityAudioProcessor {

    private val lock = Any()
    private val voiceBins = ConcurrentHashMap<Int, Float>(4096)

    @Volatile
    private var configuredPcm = false

    @Volatile
    private var pcmEncoding: Int = C.ENCODING_INVALID
    private var sampleRateHz: Int = 48_000
    private var channelCount: Int = 2

    private var windowFramesTarget: Int = 4_800 // 100ms at 48kHz
    private var framesInCurrentWindow: Int = 0
    private var currentWindowStartPosMs: Long = -1L
    private var expectedNextBufferPtsMs: Long = -1L

    // Vocal formant bandpass coefficients (300 Hz .. 3,400 Hz)
    private var hpAlpha: Float = 0.927f
    private var lpAlpha: Float = 0.471f
    private var prevRawMono: Float = 0f
    private var prevHpOut: Float = 0f
    private var prevBpOut: Float = 0f

    private var vocalBpSqSum: Double = 0.0
    private var stereoSideSqSum: Double = 0.0

    fun configureFormat(
        sampleMimeType: String?,
        encoding: Int,
        sampleRate: Int,
        channels: Int
    ) = synchronized(lock) {
        val isSupportedEncoding = encoding == C.ENCODING_PCM_16BIT ||
            encoding == C.ENCODING_PCM_FLOAT ||
            encoding == C.ENCODING_PCM_24BIT ||
            encoding == C.ENCODING_PCM_32BIT
        val isRawAudio = sampleMimeType == null || sampleMimeType == MimeTypes.AUDIO_RAW
        if (isRawAudio && isSupportedEncoding && channels in 1..8 && sampleRate in 8_000..192_000) {
            configuredPcm = true
            pcmEncoding = encoding
            sampleRateHz = sampleRate
            channelCount = channels
            windowFramesTarget = ((sampleRateHz * AudioVadSyncEngine.BIN_MS) / 1000L).toInt().coerceAtLeast(400)

            // Sub-sampled at every 2nd frame -> effective sample rate = sampleRate / 2
            val effFs = (sampleRate / 2.0).coerceAtLeast(4_000.0)
            val rcHp = 1.0 / (2.0 * PI * 300.0)
            val dt = 1.0 / effFs
            hpAlpha = (rcHp / (rcHp + dt)).toFloat().coerceIn(0.5f, 0.99f)

            val rcLp = 1.0 / (2.0 * PI * 3400.0)
            lpAlpha = (dt / (rcLp + dt)).toFloat().coerceIn(0.1f, 0.95f)

            resetWindowAccumulatorLocked()
        } else {
            configuredPcm = false
            resetWindowAccumulatorLocked()
        }
    }

    fun isConfiguredPcm(): Boolean = configuredPcm

    fun onBufferConsumed(rawSlice: ByteBuffer, presentationTimeUs: Long) = synchronized(lock) {
        if (!configuredPcm || presentationTimeUs < 0L) return
        val remaining = rawSlice.remaining()
        if (remaining <= 0) return

        val enc = pcmEncoding
        val ch = channelCount
        val sr = sampleRateHz
        val bytesPerSample = when (enc) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_24BIT -> 3
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
            else -> return
        }
        val frameBytes = ch * bytesPerSample
        if (frameBytes <= 0) return
        val totalFrames = remaining / frameBytes
        if (totalFrames <= 0) return

        val bufPtsMs = (presentationTimeUs / 1000L).coerceAtLeast(0L)
        if (currentWindowStartPosMs < 0L || expectedNextBufferPtsMs < 0L || abs(bufPtsMs - expectedNextBufferPtsMs) > 250L) {
            resetWindowAccumulatorLocked()
            currentWindowStartPosMs = bufPtsMs
        }
        val bufferDurationMs = (totalFrames * 1000L) / sr.coerceAtLeast(1)
        expectedNextBufferPtsMs = bufPtsMs + bufferDurationMs

        val buf = rawSlice.order(ByteOrder.LITTLE_ENDIAN)
        val basePos = buf.position()
        val bufLimit = buf.limit()

        var frameIdx = 0
        while (frameIdx < totalFrames) {
            val frameOffset = basePos + frameIdx * frameBytes
            if (frameOffset < 0 || frameOffset + frameBytes > bufLimit) break

            val rawFl: Float
            val rawFr: Float
            val rawFc: Float

            when (enc) {
                C.ENCODING_PCM_16BIT -> {
                    rawFl = buf.getShort(frameOffset).toFloat() / 32768f
                    rawFr = if (ch >= 2) buf.getShort(frameOffset + 2).toFloat() / 32768f else rawFl
                    rawFc = if (ch >= 3) buf.getShort(frameOffset + 4).toFloat() / 32768f else 0f
                }
                C.ENCODING_PCM_24BIT -> {
                    rawFl = readPcm24LeNormalized(buf, frameOffset)
                    rawFr = if (ch >= 2) readPcm24LeNormalized(buf, frameOffset + 3) else rawFl
                    rawFc = if (ch >= 3) readPcm24LeNormalized(buf, frameOffset + 6) else 0f
                }
                C.ENCODING_PCM_32BIT -> {
                    rawFl = buf.getInt(frameOffset).toFloat() / 2147483648f
                    rawFr = if (ch >= 2) buf.getInt(frameOffset + 4).toFloat() / 2147483648f else rawFl
                    rawFc = if (ch >= 3) buf.getInt(frameOffset + 8).toFloat() / 2147483648f else 0f
                }
                else -> {
                    rawFl = buf.getFloat(frameOffset)
                    rawFr = if (ch >= 2) buf.getFloat(frameOffset + 4) else rawFl
                    rawFc = if (ch >= 3) buf.getFloat(frameOffset + 8) else 0f
                }
            }

            // Guard against NaN/Infinity in floating-point streams (Float.NaN.coerceIn returns NaN in Kotlin!)
            val fl = if (rawFl.isFinite()) rawFl.coerceIn(-1f, 1f) else 0f
            val fr = if (rawFr.isFinite()) rawFr.coerceIn(-1f, 1f) else 0f
            val fc = if (rawFc.isFinite()) rawFc.coerceIn(-1f, 1f) else 0f

            // Isolate center-panned dialogue and measure stereo-side music width
            val vocalMono: Float
            val stereoSide: Float
            when {
                ch >= 6 -> {
                    // 5.1 / 7.1 surround (SMPTE: 0=FL, 1=FR, 2=FC, 3=LFE, 4=BL, 5=BR)
                    val mid = 0.5f * (fl + fr)
                    vocalMono = 0.80f * fc + 0.25f * mid
                    stereoSide = 0.5f * abs(fl - fr)
                }
                ch >= 2 -> {
                    vocalMono = 0.5f * (fl + fr)
                    stereoSide = 0.5f * abs(fl - fr)
                }
                else -> {
                    vocalMono = fl
                    stereoSide = 0f
                }
            }

            // 300 Hz - 3,400 Hz bandpass filter isolating human vocal formants
            val hpOut = hpAlpha * (prevHpOut + vocalMono - prevRawMono)
            prevRawMono = vocalMono
            prevHpOut = hpOut

            val bpOut = prevBpOut + lpAlpha * (hpOut - prevBpOut)
            prevBpOut = bpOut

            vocalBpSqSum += (bpOut * bpOut).toDouble()
            stereoSideSqSum += (stereoSide * stereoSide).toDouble()
            framesInCurrentWindow += 2

            if (framesInCurrentWindow >= windowFramesTarget) {
                val measuredSamples = (framesInCurrentWindow / 2).coerceAtLeast(1)
                val vocalRms = sqrt(vocalBpSqSum / measuredSamples).toFloat()
                val sideRms = sqrt(stereoSideSqSum / measuredSamples).toFloat()

                // Suppress wide stereo orchestral music where sideRms >= vocalRms
                val sideRatio = (sideRms / (vocalRms + 1e-4f)).coerceIn(0f, 1.5f)
                val stereoSuppression = (1f - 0.50f * sideRatio).coerceIn(0.25f, 1f)
                val finalVocalEnergy = (vocalRms * stereoSuppression).coerceIn(0f, 1f)

                val binIndex = (currentWindowStartPosMs / AudioVadSyncEngine.BIN_MS).toInt()
                if (binIndex >= 0) {
                    storeBinWithRollingCap(binIndex, finalVocalEnergy)
                }

                vocalBpSqSum = 0.0
                stereoSideSqSum = 0.0
                framesInCurrentWindow = 0
                currentWindowStartPosMs += AudioVadSyncEngine.BIN_MS
            }
            frameIdx += 2
        }
    }

    private fun storeBinWithRollingCap(binIndex: Int, value: Float) {
        if (voiceBins.size >= MAX_STORED_BINS && !voiceBins.containsKey(binIndex)) {
            // Evict bins furthest from current playback bin so seeking anywhere in a 3h movie works!
            val cutoffDistance = MAX_STORED_BINS / 2
            val iter = voiceBins.keys.iterator()
            var removed = 0
            while (iter.hasNext() && removed < 1500) {
                val k = iter.next()
                if (abs(k - binIndex) > cutoffDistance) {
                    iter.remove()
                    removed++
                }
            }
        }
        voiceBins[binIndex] = value
    }

    fun onDiscontinuity() = synchronized(lock) {
        resetWindowAccumulatorLocked()
    }

    private fun resetWindowAccumulatorLocked() {
        framesInCurrentWindow = 0
        vocalBpSqSum = 0.0
        stereoSideSqSum = 0.0
        prevRawMono = 0f
        prevHpOut = 0f
        prevBpOut = 0f
        currentWindowStartPosMs = -1L
        expectedNextBufferPtsMs = -1L
    }

    fun clearHistory() = synchronized(lock) {
        voiceBins.clear()
        resetWindowAccumulatorLocked()
    }

    fun snapshotVoiceBins(): Map<Int, Float> = HashMap(voiceBins)

    fun recordedBinsCount(): Int = voiceBins.size

    private fun readPcm24LeNormalized(buf: ByteBuffer, offset: Int): Float {
        val b0 = buf.get(offset).toInt() and 0xFF
        val b1 = buf.get(offset + 1).toInt() and 0xFF
        val b2 = buf.get(offset + 2).toInt() // sign-extended most significant byte
        val signed24 = b0 or (b1 shl 8) or (b2 shl 16)
        return (signed24.toFloat() / 8388608f).coerceIn(-1f, 1f)
    }

    companion object {
        private const val MAX_STORED_BINS = 18_000 // Rolling 30 minutes of 100ms speech envelope bins
    }
}
