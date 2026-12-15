package com.duocinema.subtitles

import com.duocinema.domain.model.SubtitleCue
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sqrt

data class AudioSyncEstimate(
    val offsetMs: Long,
    val confidence: Double,
    val analyzedSeconds: Int,
    val matchedDialogueCues: Int = 0,
    val rate: Double = 1.0
)

/**
 * Pure Kotlin ffsubsync-style audio-to-subtitle timing & framerate aligner.
 *
 * Universal movie-agnostic speech lock:
 * 1. Relative SNR thresholding (`p85 / median`) works identically on quiet -35 dBFS 5.1 Dolby/DTS mixes
 *    and loud -14 dBFS stereo WEBRips without ever dropping whispered thriller/horror dialogue.
 * 2. Splits sparse recorded voice bins into contiguous observed playback segments (never bridges seek gaps).
 * 3. Suppresses continuous non-syllabic drone/music runs (> 6.5s without a breath pause).
 * 4. Verifies that the WINNING shifted subtitle window actually places >= [minObservedDialogueCues] spoken cues
 *    and >= 3.0s of dialogue inside the observed audio window (prevents sliding empty silence or unrelated clusters).
 * 5. Jointly diagnoses PAL 25.0 <-> Cinema 23.976 FPS speed drift across >= 110s of observed playback when
 *    a non-unit FPS stretch decisively improves multi-window correlation (+0.10 NCC gain).
 */
object AudioVadSyncEngine {

    const val BIN_MS = 100L
    private const val DEFAULT_MAX_SHIFT_MS = 45_000L
    private const val MAX_CONTIGUOUS_GAP_BINS = 35 // >3.5s gap indicates a user seek
    private const val MIN_SPAN_BINS_FOR_FPS_SOLVE = 1_100 // >= 110s span across movie timeline to solve 25 <-> 23.976 rate
    private const val FPS_RATE_REQUIRED_NCC_GAIN = 0.10

    private data class PreparedAudioWindow(
        val minBin: Int,
        val maxBin: Int,
        val audioSpeech: FloatArray,
        val validSampleCount: Int
    )

    fun estimateOffsetAgainstAudio(
        voiceEnergyByBin: Map<Int, Float>,
        cues: List<SubtitleCue>,
        maxShiftMs: Long = DEFAULT_MAX_SHIFT_MS,
        minObservedDialogueCues: Int = 5
    ): AudioSyncEstimate? {
        return estimateOffsetAndRateAgainstAudio(
            voiceEnergyByBin = voiceEnergyByBin,
            rawUnwarpedCues = cues,
            baseRate = 1.0,
            allowFpsRateSolve = false,
            maxShiftMs = maxShiftMs,
            minObservedDialogueCues = minObservedDialogueCues
        )
    }

    /**
     * Jointly solves constant `offsetMs` and (once >= 110s of movie timeline has been observed) checks whether
     * a `25.0 <-> 23.976` FPS speed ratio decisively aligns actor speech across earlier and later scenes.
     */
    fun estimateOffsetAndRateAgainstAudio(
        voiceEnergyByBin: Map<Int, Float>,
        rawUnwarpedCues: List<SubtitleCue>,
        baseRate: Double = 1.0,
        allowFpsRateSolve: Boolean = true,
        maxShiftMs: Long = DEFAULT_MAX_SHIFT_MS,
        minObservedDialogueCues: Int = 5
    ): AudioSyncEstimate? {
        if (voiceEnergyByBin.size < 120 || rawUnwarpedCues.isEmpty()) return null

        val cleanRawCues = BilingualCueSplitter.filterSpokenDialogueForAudioSync(rawUnwarpedCues)
            .sortedBy { it.startMs }
        if (cleanRawCues.size < minObservedDialogueCues) return null

        val candidateRanges = extractCandidateAudioWindows(voiceEnergyByBin)
        if (candidateRanges.isEmpty()) return null

        val preparedWindows = candidateRanges.mapNotNull { (segMin, segMax) ->
            prepareAudioSpeechWindow(voiceEnergyByBin, segMin, segMax)
        }
        if (preparedWindows.isEmpty()) return null

        val baseCues = if (baseRate == 1.0) cleanRawCues else scaleCueTimestamps(cleanRawCues, baseRate)
        val baseBest = evaluateBestOffsetAcrossWindows(
            windows = preparedWindows,
            scaledCues = baseCues,
            rateTag = baseRate,
            maxShiftMs = maxShiftMs,
            minObservedDialogueCues = minObservedDialogueCues
        )

        if (!allowFpsRateSolve) return baseBest

        val globalMinBin = preparedWindows.minOf { it.minBin }
        val globalMaxBin = preparedWindows.maxOf { it.maxBin }
        if (globalMaxBin - globalMinBin < MIN_SPAN_BINS_FOR_FPS_SOLVE) {
            return baseBest
        }

        // Multi-scene / multi-minute FPS drift solver: evaluates all non-overlapping observed windows simultaneously!
        val nonOverlappingWindows = selectNonOverlappingWindows(preparedWindows)
        val unitMulti = evaluateSimultaneousMultiWindowRate(
            windows = nonOverlappingWindows,
            rawCleanCues = cleanRawCues,
            rate = baseRate,
            maxShiftMs = maxShiftMs,
            minObservedDialogueCues = minObservedDialogueCues
        )
        val unitRefScore = unitMulti?.second ?: -1.0

        var bestAltEst: AudioSyncEstimate? = null
        var bestAltScore = -1.0
        val altRates = listOf(
            1.0,
            SubtitleSyncEngine.RATE_25_TO_23976,
            SubtitleSyncEngine.RATE_23976_TO_25
        ).filter { abs(it - baseRate) > 0.005 }

        for (altRate in altRates) {
            val altRes = evaluateSimultaneousMultiWindowRate(
                windows = nonOverlappingWindows,
                rawCleanCues = cleanRawCues,
                rate = altRate,
                maxShiftMs = max(maxShiftMs, 90_000L),
                minObservedDialogueCues = minObservedDialogueCues
            ) ?: continue
            val (altEst, altRawScore) = altRes
            if (altRawScore >= max(0.34, unitRefScore + FPS_RATE_REQUIRED_NCC_GAIN) && altRawScore > bestAltScore) {
                bestAltScore = altRawScore
                bestAltEst = altEst
            }
        }

        return bestAltEst ?: unitMulti?.first ?: baseBest
    }

    private fun evaluateBestOffsetAcrossWindows(
        windows: List<PreparedAudioWindow>,
        scaledCues: List<SubtitleCue>,
        rateTag: Double,
        maxShiftMs: Long,
        minObservedDialogueCues: Int
    ): AudioSyncEstimate? {
        var best: AudioSyncEstimate? = null
        for (win in windows) {
            val est = evaluateSinglePreparedWindow(
                win = win,
                cleanCues = scaledCues,
                rateTag = rateTag,
                maxShiftMs = maxShiftMs,
                minObservedDialogueCues = minObservedDialogueCues
            )
            if (est != null && (best == null || est.confidence > best.confidence)) {
                best = est
            }
        }
        return best
    }

    private fun selectNonOverlappingWindows(windows: List<PreparedAudioWindow>): List<PreparedAudioWindow> {
        if (windows.size <= 1) return windows
        val sortedByLenDesc = windows.sortedByDescending { it.maxBin - it.minBin }
        val chosen = ArrayList<PreparedAudioWindow>(3)
        for (w in sortedByLenDesc) {
            val overlapsExisting = chosen.any { c -> min(c.maxBin, w.maxBin) >= max(c.minBin, w.minBin) }
            if (!overlapsExisting) {
                chosen.add(w)
            }
        }
        return chosen.sortedBy { it.minBin }
    }

    private fun evaluateSimultaneousMultiWindowRate(
        windows: List<PreparedAudioWindow>,
        rawCleanCues: List<SubtitleCue>,
        rate: Double,
        maxShiftMs: Long,
        minObservedDialogueCues: Int
    ): Pair<AudioSyncEstimate, Double>? {
        if (windows.isEmpty()) return null
        val scaledCues = if (rate == 1.0) rawCleanCues else scaleCueTimestamps(rawCleanCues, rate)
        if (windows.size == 1) {
            val single = evaluateSinglePreparedWindow(
                win = windows.first(),
                cleanCues = scaledCues,
                rateTag = rate,
                maxShiftMs = maxShiftMs,
                minObservedDialogueCues = minObservedDialogueCues
            ) ?: return null
            return single to single.confidence
        }

        val maxShiftBins = (maxShiftMs / BIN_MS).toInt()
        val masks = windows.map { win ->
            val subStartBin = (win.minBin - maxShiftBins).coerceAtLeast(0)
            val subEndBin = win.maxBin + maxShiftBins
            val mask = FloatArray((subEndBin - subStartBin + 1).coerceAtLeast(1))
            for (cue in scaledCues) {
                val sBin = (cue.startMs / BIN_MS).toInt()
                val eBin = (cue.endMs / BIN_MS).toInt()
                if (eBin < subStartBin || sBin > subEndBin) continue
                val cs = max(subStartBin, sBin)
                val ce = min(subEndBin, eBin)
                for (b in cs..ce) {
                    mask[b - subStartBin] = 1f
                }
            }
            subStartBin to mask
        }

        val totalValidSamples = windows.sumOf { it.validSampleCount }.coerceAtLeast(1)
        val scoresByShift = DoubleArray(maxShiftBins * 2 + 1)
        var bestShiftBins = 0
        var bestScore = -1.0
        var secondBestPeak = -1.0

        for (shift in -maxShiftBins..maxShiftBins) {
            var weightedNccSum = 0.0
            for (wIdx in windows.indices) {
                val win = windows[wIdx]
                val (subStartBin, mask) = masks[wIdx]
                val ncc = computeMaskedNcc(
                    audioSpeech = win.audioSpeech,
                    minAudioBin = win.minBin,
                    subMask = mask,
                    subStartBin = subStartBin,
                    shiftBins = shift
                )
                weightedNccSum += ncc * win.validSampleCount.toDouble()
            }
            val combinedNcc = weightedNccSum / totalValidSamples.toDouble()
            val penalized = combinedNcc - (abs(shift).toDouble() / maxShiftBins.toDouble().coerceAtLeast(1.0)) * 0.015
            scoresByShift[shift + maxShiftBins] = penalized
            if (penalized > bestScore) {
                bestScore = penalized
                bestShiftBins = shift
            }
        }

        for (shift in -maxShiftBins..maxShiftBins) {
            if (abs(shift - bestShiftBins) > 15) {
                val s = scoresByShift[shift + maxShiftBins]
                if (s > secondBestPeak) secondBestPeak = s
            }
        }

        val peakMargin = (bestScore - secondBestPeak).coerceAtLeast(0.0)
        if (bestScore < 0.30 || peakMargin < 0.065) return null

        val bestOffsetMs = bestShiftBins * BIN_MS
        var totalMatchedCues = 0
        for (win in windows) {
            val shiftedStartMs = win.minBin * BIN_MS - bestOffsetMs
            val shiftedEndMs = win.maxBin * BIN_MS - bestOffsetMs
            totalMatchedCues += scaledCues.count { it.endMs >= shiftedStartMs && it.startMs <= shiftedEndMs }
        }
        if (totalMatchedCues < minObservedDialogueCues) return null

        val confidence = ((bestScore.coerceAtLeast(0.0) * 0.62) + (min(0.28, peakMargin) * 1.45)).coerceIn(0.0, 1.0)
        val est = AudioSyncEstimate(
            offsetMs = bestOffsetMs,
            confidence = confidence,
            analyzedSeconds = totalValidSamples / 10,
            matchedDialogueCues = totalMatchedCues,
            rate = rate
        )
        return est to bestScore
    }

    private fun scaleCueTimestamps(cues: List<SubtitleCue>, rate: Double): List<SubtitleCue> {
        return cues.map { cue ->
            val ns = (cue.startMs * rate).roundToLong().coerceAtLeast(0L)
            val ne = max(ns + 200L, (cue.endMs * rate).roundToLong())
            cue.copy(startMs = ns, endMs = ne)
        }
    }

    /**
     * Splits observed bins at seek discontinuities and generates both full contiguous segments
     * and focused trailing 75s / 125s windows so long musical intros don't skew speech percentiles.
     */
    private fun extractCandidateAudioWindows(voiceEnergyByBin: Map<Int, Float>): List<Pair<Int, Int>> {
        val sortedBins = voiceEnergyByBin.keys.sorted()
        if (sortedBins.size < 120) return emptyList()

        val rawRuns = ArrayList<Pair<Int, Int>>()
        var runStart = sortedBins.first()
        var prev = runStart
        for (i in 1 until sortedBins.size) {
            val b = sortedBins[i]
            if (b - prev > MAX_CONTIGUOUS_GAP_BINS) {
                if (prev - runStart + 1 >= 150) {
                    rawRuns.add(runStart to prev)
                }
                runStart = b
            }
            prev = b
        }
        if (prev - runStart + 1 >= 150) {
            rawRuns.add(runStart to prev)
        }

        val windows = LinkedHashSet<Pair<Int, Int>>()
        for ((start, end) in rawRuns.takeLast(3)) {
            val len = end - start + 1
            if (len <= 1_450) {
                windows.add(start to end)
            } else {
                // Focused trailing 75s and 135s windows isolate fresh dialogue scenes cleanly
                windows.add((end - 750).coerceAtLeast(start) to end)
                windows.add((end - 1_350).coerceAtLeast(start) to end)
            }
        }
        return windows.toList()
    }

    private fun prepareAudioSpeechWindow(
        voiceEnergyByBin: Map<Int, Float>,
        minBin: Int,
        maxBin: Int
    ): PreparedAudioWindow? {
        val spanBins = maxBin - minBin + 1
        if (spanBins < 150) return null

        val rawAudio = FloatArray(spanBins) { Float.NaN }
        val validSamples = ArrayList<Float>(spanBins)
        for (bin in minBin..maxBin) {
            val e = voiceEnergyByBin[bin]
            if (e != null) {
                rawAudio[bin - minBin] = e
                validSamples.add(e)
            }
        }
        if (validSamples.size < 120) return null

        validSamples.sort()
        val median = validSamples[validSamples.size / 2]
        val p85 = validSamples[(validSamples.size * 0.85).toInt().coerceIn(0, validSamples.lastIndex)]

        // Universal relative SNR check: works down to -38 dBFS whispered 5.1 thriller dialogue AND -12 dBFS stereo rips,
        // while rejecting digital silence or flat background hiss!
        if (p85 < 0.0008f || (p85 - median) < 0.0012f || p85 < median * 1.55f) return null

        val threshold = median + (p85 - median) * 0.38f
        val audioSpeech = FloatArray(spanBins)
        var voicedBins = 0
        for (i in 0 until spanBins) {
            val v = rawAudio[i]
            if (!v.isNaN()) {
                val active = if (v >= threshold) 1f else 0f
                audioSpeech[i] = active
                if (active > 0f) voicedBins++
            } else {
                audioSpeech[i] = Float.NaN
            }
        }

        // Suppress continuous non-syllabic drone/music walls lasting > 6.5s (65 bins) without a single breath pause!
        var runStart = -1
        for (i in 0..spanBins) {
            val isVoiced = i < spanBins && audioSpeech[i] == 1f
            if (isVoiced && runStart < 0) {
                runStart = i
            } else if (!isVoiced && runStart >= 0) {
                val runLen = i - runStart
                if (runLen > 65) {
                    for (k in runStart until i) {
                        audioSpeech[k] = 0f
                        voicedBins--
                    }
                }
                runStart = -1
            }
        }

        if (voicedBins < 25) return null
        val voicedRatio = voicedBins.toDouble() / validSamples.size.toDouble()
        if (voicedRatio > 0.78) return null

        return PreparedAudioWindow(
            minBin = minBin,
            maxBin = maxBin,
            audioSpeech = audioSpeech,
            validSampleCount = validSamples.size
        )
    }

    private fun evaluateSinglePreparedWindow(
        win: PreparedAudioWindow,
        cleanCues: List<SubtitleCue>,
        rateTag: Double,
        maxShiftMs: Long,
        minObservedDialogueCues: Int
    ): AudioSyncEstimate? {
        val minBin = win.minBin
        val maxBin = win.maxBin
        val observedStartMs = minBin * BIN_MS
        val observedEndMs = maxBin * BIN_MS

        val maxShiftBins = (maxShiftMs / BIN_MS).toInt()
        val subStartBin = (minBin - maxShiftBins).coerceAtLeast(0)
        val subEndBin = maxBin + maxShiftBins
        val subSpan = subEndBin - subStartBin + 1
        if (subSpan <= 0) return null

        val subMask = FloatArray(subSpan)
        var totalMaskSpeechBins = 0
        for (cue in cleanCues) {
            val sBin = (cue.startMs / BIN_MS).toInt()
            val eBin = (cue.endMs / BIN_MS).toInt()
            if (eBin < subStartBin || sBin > subEndBin) continue
            val clampedStart = max(subStartBin, sBin)
            val clampedEnd = min(subEndBin, eBin)
            for (b in clampedStart..clampedEnd) {
                val idx = b - subStartBin
                if (subMask[idx] == 0f) {
                    totalMaskSpeechBins++
                }
                subMask[idx] = 1f
            }
        }
        // Check speech presence across the candidate shift window (NOT just shift=0!) so opening scenes
        // where subtitles are +12..+25s LATE are caught immediately on the very first 15s pass!
        if (totalMaskSpeechBins < 28) return null

        var bestShiftBins = 0
        var bestScore = -1.0
        var secondBestPeak = -1.0
        val scoresByShift = DoubleArray(maxShiftBins * 2 + 1)

        for (shift in -maxShiftBins..maxShiftBins) {
            val ncc = computeMaskedNcc(
                audioSpeech = win.audioSpeech,
                minAudioBin = minBin,
                subMask = subMask,
                subStartBin = subStartBin,
                shiftBins = shift
            )
            val penalized = ncc - (abs(shift).toDouble() / maxShiftBins.toDouble().coerceAtLeast(1.0)) * 0.02
            scoresByShift[shift + maxShiftBins] = penalized
            if (penalized > bestScore) {
                bestScore = penalized
                bestShiftBins = shift
            }
        }

        for (shift in -maxShiftBins..maxShiftBins) {
            if (abs(shift - bestShiftBins) > 15) {
                val s = scoresByShift[shift + maxShiftBins]
                if (s > secondBestPeak) secondBestPeak = s
            }
        }

        val peakMargin = (bestScore - secondBestPeak).coerceAtLeast(0.0)
        // Strict prominence threshold prevents ambient music or rhythmic SFX from causing erratic jumps!
        if (bestScore < 0.28 || peakMargin < 0.065) return null

        // Verify the WINNING shifted subtitle window actually places >= minObservedDialogueCues spoken lines
        // AND >= 2.8s (28 bins) of subtitle speech inside the observed audio window [minBin..maxBin]!
        val bestOffsetMs = bestShiftBins * BIN_MS
        val shiftedWindowStartMs = observedStartMs - bestOffsetMs
        val shiftedWindowEndMs = observedEndMs - bestOffsetMs
        val cuesAtWinningShift = cleanCues.count { it.endMs >= shiftedWindowStartMs && it.startMs <= shiftedWindowEndMs }
        if (cuesAtWinningShift < minObservedDialogueCues) return null
        var winningSpeechBinsInObserved = 0
        for (b in minBin..maxBin) {
            val subIdx = (b - bestShiftBins) - subStartBin
            if (subIdx in subMask.indices && subMask[subIdx] > 0f) {
                winningSpeechBinsInObserved++
            }
        }
        if (winningSpeechBinsInObserved < 28) return null

        val confidence = ((bestScore.coerceAtLeast(0.0) * 0.62) + (min(0.28, peakMargin) * 1.45)).coerceIn(0.0, 1.0)
        return AudioSyncEstimate(
            offsetMs = bestOffsetMs,
            confidence = confidence,
            analyzedSeconds = win.validSampleCount / 10,
            matchedDialogueCues = cuesAtWinningShift,
            rate = rateTag
        )
    }

    private fun computeMaskedNcc(
        audioSpeech: FloatArray,
        minAudioBin: Int,
        subMask: FloatArray,
        subStartBin: Int,
        shiftBins: Int
    ): Double {
        var n = 0
        var sumA = 0.0
        var sumS = 0.0
        var sumAA = 0.0
        var sumSS = 0.0
        var sumAS = 0.0

        for (i in audioSpeech.indices) {
            val a = audioSpeech[i]
            if (a.isNaN()) continue
            val globalBin = minAudioBin + i
            val lookupBin = globalBin - shiftBins
            val subIdx = lookupBin - subStartBin
            val s = if (subIdx in subMask.indices) subMask[subIdx].toDouble() else 0.0
            val ad = a.toDouble()

            n++
            sumA += ad
            sumS += s
            sumAA += ad * ad
            sumSS += s * s
            sumAS += ad * s
        }

        if (n < 80) return 0.0
        val meanA = sumA / n
        val meanS = sumS / n
        val varA = sumAA - n * meanA * meanA
        val varS = sumSS - n * meanS * meanS
        if (varA <= 1e-6 || varS <= 1e-6) return 0.0

        return (sumAS - n * meanA * meanS) / sqrt(varA * varS)
    }
}
