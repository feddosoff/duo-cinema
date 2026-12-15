package com.duocinema.player

import kotlin.math.abs

/**
 * Measures the real hardware-decoded video framerate directly from consecutive rendered frame
 * `presentationTimeUs` timestamps (via ExoPlayer `VideoFrameMetadataListener`).
 *
 * Solves the universal MP4/MKV bug where container headers omit `Format.frameRate` (`-1f`) or misreport it:
 * - Emits an initial lock at 14 frames (~0.5s of playback) and a high-precision lock at 48 frames (~2.0s),
 *   accurate even on Matroska 1ms-quantized block timestamps and resilient to occasional dropped frames.
 * - Zero overhead once locked (`@Volatile` boolean fast-exit after 48 frames).
 */
class VideoFpsDetector {

    private val ptsBuffer = LongArray(MAX_FRAMES)
    private var count = 0
    private var lastRawPtsUs = Long.MIN_VALUE

    @Volatile
    private var locked = false

    @Volatile
    private var detectedFps: Float = 0f

    fun currentFps(): Float = detectedFps

    @Synchronized
    fun reset() {
        count = 0
        lastRawPtsUs = Long.MIN_VALUE
        locked = false
        detectedFps = 0f
    }

    /**
     * Feeds a rendered frame's `presentationTimeUs`.
     * Returns a newly updated FPS value whenever an estimate milestone (14 or 48 frames) is reached, else `null`.
     */
    fun onFrameRendered(presentationTimeUs: Long): Float? {
        if (locked || presentationTimeUs < 0L) return null
        synchronized(this) {
            if (locked) return null

            // Reset window if user sought or stream jumped (> 1.0s discontinuity)
            if (lastRawPtsUs != Long.MIN_VALUE && abs(presentationTimeUs - lastRawPtsUs) > 1_000_000L) {
                count = 0
            }
            lastRawPtsUs = presentationTimeUs

            if (count < MAX_FRAMES) {
                ptsBuffer[count++] = presentationTimeUs
            }

            if (count == EARLY_LOCK_FRAMES || count == MAX_FRAMES) {
                val measured = computeFpsFromSamples(ptsBuffer, count)
                if (count == MAX_FRAMES && measured != null) {
                    locked = true
                }
                if (measured != null && abs(measured - detectedFps) >= 0.005f) {
                    detectedFps = measured
                    return measured
                }
            }
            return null
        }
    }

    companion object {
        private const val EARLY_LOCK_FRAMES = 14
        private const val MAX_FRAMES = 48

        internal fun computeFpsFromSamples(samples: LongArray, sampleCount: Int): Float? {
            if (sampleCount < 10) return null
            val sorted = samples.copyOf(sampleCount)
            sorted.sort()

            val rawDeltas = LongArray(sampleCount - 1)
            var validRawCount = 0
            for (i in 1 until sampleCount) {
                val d = sorted[i] - sorted[i - 1]
                // 8,000 us .. 100,000 us corresponds to 10 fps .. 125 fps
                if (d in 8_000L..100_000L) {
                    rawDeltas[validRawCount++] = d
                }
            }
            if (validRawCount < 8) return null

            val sortedDeltas = rawDeltas.copyOf(validRawCount)
            sortedDeltas.sort()
            val medianDelta = sortedDeltas[validRawCount / 2].toDouble()

            // Average only inlier frame intervals (excludes 2x/3x dropped-frame gaps while averaging out MKV 1ms rounding!)
            val minInlier = medianDelta * 0.65
            val maxInlier = medianDelta * 1.45
            var sumUs = 0.0
            var inliers = 0
            for (i in 0 until validRawCount) {
                val d = rawDeltas[i].toDouble()
                if (d in minInlier..maxInlier) {
                    sumUs += d
                    inliers++
                }
            }
            if (inliers < 6 || sumUs <= 0.0) return null

            val meanDeltaUs = sumUs / inliers.toDouble()
            val rawFps = 1_000_000.0 / meanDeltaUs
            if (rawFps !in 12.0..122.0) return null
            return snapToStandardFps(rawFps)
        }

        internal fun snapToStandardFps(rawFps: Double): Float {
            return when {
                rawFps in 23.70..23.988 -> 24000f / 1001f // 23.976025f
                rawFps in 23.988..24.22 -> 24.000f
                rawFps in 24.75..25.25 -> 25.000f
                rawFps in 29.75..29.985 -> 30000f / 1001f // 29.97003f
                rawFps in 29.985..30.22 -> 30.000f
                rawFps in 49.70..50.30 -> 50.000f
                rawFps in 59.70..59.97 -> 60000f / 1001f // 59.94006f
                rawFps in 59.97..60.25 -> 60.000f
                else -> rawFps.toFloat()
            }
        }
    }
}
