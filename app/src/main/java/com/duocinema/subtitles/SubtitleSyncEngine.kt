package com.duocinema.subtitles

import com.duocinema.domain.model.SubtitleCue
import com.duocinema.domain.model.SyncResult
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Aligns a secondary subtitle track (e.g. ZH) against a known-synced anchor track (e.g. EN)
 * by searching linear offset + standard FPS drift ratios (23.976 / 24.0 / 25.0).
 */
object SubtitleSyncEngine {

    private const val FPS_23_976 = 24000.0 / 1001.0
    private const val FPS_24 = 24.0
    private const val FPS_25 = 25.0

    const val RATE_25_TO_23976: Double = FPS_25 / FPS_23_976 // 1.04270833... (slows rushing 25fps subs onto 23.976fps movie)
    const val RATE_23976_TO_25: Double = FPS_23_976 / FPS_25 // 0.95904000... (speeds up lagging 23.976fps subs onto 25fps movie)

    private val NON_UNIT_CANDIDATE_RATES = listOf(
        FPS_24 / FPS_23_976,
        FPS_23_976 / FPS_24,
        RATE_25_TO_23976,
        RATE_23976_TO_25,
        FPS_25 / FPS_24,
        FPS_24 / FPS_25
    )

    private const val MAX_SEARCH_OFFSET_MS = 240_000L
    private const val COARSE_BIN_MS = 400L
    private const val TOLERANCE_MS = 320L
    private const val MIN_SPAN_FOR_MAJOR_FPS_DRIFT_MS = 900_000L // >= 15 min required to diagnose 25 <-> 23.976 drift
    private const val MIN_SPAN_FOR_MINOR_FPS_DRIFT_MS = 1_500_000L // >= 25 min required to diagnose 24.0 <-> 23.976 drift
    private const val MAJOR_DRIFT_MIN_SCORE_GAIN = 0.085 // Non-1.0 PAL/Cinema warp must beat rate=1.0 by >= +8.5% F1+IoU!
    private const val MINOR_DRIFT_MIN_SCORE_GAIN = 0.040 // 24.0 <-> 23.976 warp must beat rate=1.0 by >= +4.0% F1+IoU!

    fun align(anchorCues: List<SubtitleCue>, targetCues: List<SubtitleCue>): SyncResult {
        if (anchorCues.isEmpty() || targetCues.isEmpty()) {
            return SyncResult(
                offsetMs = 0L,
                rate = 1.0,
                confidence = 0.0,
                alignedCues = targetCues
            )
        }

        val fullSortedTarget = targetCues.sortedWith(compareBy<SubtitleCue> { it.startMs }.thenBy { it.endMs })
        val sortedAnchor = BilingualCueSplitter.filterDialogueOnlyForSync(anchorCues)
            .sortedWith(compareBy<SubtitleCue> { it.startMs }.thenBy { it.endMs })
        val sortedTarget = BilingualCueSplitter.filterDialogueOnlyForSync(fullSortedTarget)
        if (sortedAnchor.isEmpty() || sortedTarget.isEmpty()) {
            return SyncResult(offsetMs = 0L, rate = 1.0, confidence = 0.0, alignedCues = fullSortedTarget)
        }

        // 1. Always evaluate fixed rate = 1.0 first (strictly preserves native framerate unless genuine FPS drift is proven!)
        val (fixedOffsetMs, fixedScore) = findBestOffsetForRate(sortedAnchor, sortedTarget, 1.0)
        var bestRate = 1.0
        var bestOffsetMs = fixedOffsetMs
        var bestEffectiveGain = 0.0

        val anchorSpanMs = (sortedAnchor.last().endMs - sortedAnchor.first().startMs).coerceAtLeast(0L)
        val targetSpanMs = (sortedTarget.last().endMs - sortedTarget.first().startMs).coerceAtLeast(0L)
        val minSpanMs = min(anchorSpanMs, targetSpanMs)

        // 2. Only consider FPS rate warping if dialogue spans >= 15 minutes AND beats rate=1.0 by a decisive margin!
        // Prevents the fatal bug where two 23.976fps tracks from slightly different cuts get compressed by 0.95904 (+4.27% speedup).
        if (minSpanMs >= MIN_SPAN_FOR_MAJOR_FPS_DRIFT_MS) {
            for (rate in NON_UNIT_CANDIDATE_RATES) {
                val isMinorDrift = abs(rate - 1.0) < 0.003
                if (isMinorDrift && minSpanMs < MIN_SPAN_FOR_MINOR_FPS_DRIFT_MS) continue
                val requiredGain = if (isMinorDrift) MINOR_DRIFT_MIN_SCORE_GAIN else MAJOR_DRIFT_MIN_SCORE_GAIN

                val (candOffsetMs, candScore) = findBestOffsetForRate(sortedAnchor, sortedTarget, rate)
                val gainOverUnit = candScore - fixedScore
                if (gainOverUnit >= requiredGain && (gainOverUnit - requiredGain) > bestEffectiveGain) {
                    bestEffectiveGain = gainOverUnit - requiredGain
                    bestRate = rate
                    bestOffsetMs = candOffsetMs
                }
            }
        }

        val finalConfidence = computeOverlapF1(
            sortedAnchor,
            LongArray(sortedTarget.size) { (sortedTarget[it].startMs * bestRate).roundToLong() },
            LongArray(sortedTarget.size) { (sortedTarget[it].endMs * bestRate).roundToLong() },
            bestOffsetMs
        ).coerceIn(0.0, 1.0)
        val aligned = applySync(fullSortedTarget, bestOffsetMs, bestRate)
        return SyncResult(
            offsetMs = bestOffsetMs,
            rate = bestRate,
            confidence = finalConfidence,
            alignedCues = aligned,
            usedFallbackTranslation = false
        )
    }

    private fun findBestOffsetForRate(
        sortedAnchor: List<SubtitleCue>,
        sortedTarget: List<SubtitleCue>,
        rate: Double
    ): Pair<Long, Double> {
        val scaledStarts = LongArray(sortedTarget.size) { idx ->
            (sortedTarget[idx].startMs * rate).roundToLong()
        }
        val scaledEnds = LongArray(sortedTarget.size) { idx ->
            (sortedTarget[idx].endMs * rate).roundToLong()
        }

        var bestOffsetMs = 0L
        var bestScore = -1.0
        val candidateOffsets = findCandidateOffsets(sortedAnchor, scaledStarts)
        for (coarseOffset in candidateOffsets) {
            // Stage 1 sweep around coarse peak: +-600ms with 60ms steps
            var bestLocalOffset = coarseOffset
            var bestLocalScore = -1.0
            var localOffset = coarseOffset - 600L
            while (localOffset <= coarseOffset + 600L) {
                val score = computeAlignmentScore(sortedAnchor, scaledStarts, scaledEnds, localOffset)
                if (score > bestLocalScore) {
                    bestLocalScore = score
                    bestLocalOffset = localOffset
                }
                localOffset += 60L
            }
            // Stage 2 ultra-fine polish: +-60ms with 20ms steps (frame-level accuracy!)
            var fineOffset = bestLocalOffset - 60L
            while (fineOffset <= bestLocalOffset + 60L) {
                val score = computeAlignmentScore(sortedAnchor, scaledStarts, scaledEnds, fineOffset)
                if (score > bestScore) {
                    bestScore = score
                    bestOffsetMs = fineOffset
                }
                fineOffset += 20L
            }
        }
        return bestOffsetMs to bestScore.coerceAtLeast(0.0)
    }

    fun applySync(cues: List<SubtitleCue>, offsetMs: Long, rate: Double): List<SubtitleCue> {
        if (cues.isEmpty()) return emptyList()
        return cues
            .sortedWith(compareBy<SubtitleCue> { it.startMs }.thenBy { it.endMs })
            .mapIndexed { idx, cue ->
                val newStart = (cue.startMs * rate + offsetMs).roundToLong().coerceAtLeast(0L)
                val rawEnd = (cue.endMs * rate + offsetMs).roundToLong()
                val newEnd = max(newStart + 200L, rawEnd)
                cue.copy(index = idx + 1, startMs = newStart, endMs = newEnd)
            }
    }

    /**
     * Fast `rate = 1.0` overlap check within `+-maxOffsetMs` (no FPS warp!).
     * Used by SubtitleConsensusPicker to identify which subtitle candidates belong to the same
     * framerate & studio-bumper timeline cluster.
     */
    fun computeFixedRateBestOverlap(
        anchorCues: List<SubtitleCue>,
        targetCues: List<SubtitleCue>,
        maxOffsetMs: Long = 2_500L
    ): Pair<Long, Double> {
        if (anchorCues.isEmpty() || targetCues.isEmpty()) return 0L to 0.0
        val cleanAnchor = BilingualCueSplitter.filterDialogueOnlyForSync(anchorCues).sortedBy { it.startMs }
        val cleanTarget = BilingualCueSplitter.filterDialogueOnlyForSync(targetCues).sortedBy { it.startMs }
        if (cleanAnchor.isEmpty() || cleanTarget.isEmpty()) return 0L to 0.0

        val starts = LongArray(cleanTarget.size) { cleanTarget[it].startMs }
        val ends = LongArray(cleanTarget.size) { cleanTarget[it].endMs }

        var bestOffset = 0L
        var bestF1 = -1.0
        var offset = -maxOffsetMs
        val step = 250L
        while (offset <= maxOffsetMs) {
            val f1 = computeOverlapF1(cleanAnchor, starts, ends, offset)
            if (f1 > bestF1) {
                bestF1 = f1
                bestOffset = offset
            }
            offset += step
        }
        return bestOffset to bestF1.coerceIn(0.0, 1.0)
    }

    /**
     * Computes exact analytical FPS stretch factor (`subFps / videoFps`) when a subtitle track's
     * known framerate differs from the real video stream's framerate (e.g., 25.000 PAL vs 23.976 Cinema).
     */
    fun computeAnalyticalFpsRate(subFps: Double?, videoFps: Float?): Double? {
        if (subFps == null || videoFps == null) return null
        val rawVFps = videoFps.toDouble()
        val effSubFps = if (subFps in 49.60..50.40) subFps / 2.0 else subFps
        val effVFps = if (rawVFps in 49.60..50.40) rawVFps / 2.0 else rawVFps
        if (effSubFps !in 22.0..31.0 || effVFps !in 22.0..31.0) return null
        // Apply analytical conversion across PAL (25/50) <-> Cinema (23.976 / 24.0) boundaries
        // AND exact micro-drift 23.976 (24000/1001) <-> 24.000 (which drifts ~5.4s over a 90-minute movie!)
        val subIs25 = effSubFps in 24.80..25.20
        val vidIs25 = effVFps in 24.80..25.20
        val subIs24Family = effSubFps in 23.75..24.15
        val vidIs24Family = effVFps in 23.75..24.15
        if ((subIs25 && vidIs24Family) || (subIs24Family && vidIs25)) {
            return effSubFps / effVFps
        }
        val subIs23976 = effSubFps in 23.960..23.988
        val vidIs23976 = effVFps in 23.960..23.988
        val subIsExact24 = effSubFps in 23.994..24.010
        val vidIsExact24 = effVFps in 23.994..24.010
        if ((subIs23976 && vidIsExact24) || (subIsExact24 && vidIs23976)) {
            return effSubFps / effVFps
        }
        return null
    }

    private fun findCandidateOffsets(
        anchor: List<SubtitleCue>,
        scaledTargetStarts: LongArray
    ): List<Long> {
        val histogram = HashMap<Long, Int>()
        val anchorStep = max(1, anchor.size / 350)
        val targetStep = max(1, scaledTargetStarts.size / 450)

        for (ai in anchor.indices step anchorStep) {
            val aStart = anchor[ai].startMs
            for (ti in scaledTargetStarts.indices step targetStep) {
                val delta = aStart - scaledTargetStarts[ti]
                if (abs(delta) <= MAX_SEARCH_OFFSET_MS) {
                    val bin = (delta / COARSE_BIN_MS) * COARSE_BIN_MS
                    histogram[bin] = (histogram[bin] ?: 0) + 1
                }
            }
        }

        if (histogram.isEmpty()) return listOf(0L)

        return histogram.entries
            .sortedByDescending { it.value }
            .take(5)
            .map { it.key }
    }

    private fun computeAlignmentScore(
        anchor: List<SubtitleCue>,
        scaledStarts: LongArray,
        scaledEnds: LongArray,
        offsetMs: Long
    ): Double {
        var matchedAnchor = 0
        var matchedTarget = 0
        var iouSum = 0.0
        var iouCount = 0
        val targetMatchedFlags = BooleanArray(scaledStarts.size)

        var tPtr = 0
        for (a in anchor) {
            val aStartTol = a.startMs - TOLERANCE_MS
            val aEndTol = a.endMs + TOLERANCE_MS

            while (tPtr < scaledStarts.size && (scaledEnds[tPtr] + offsetMs) < aStartTol) {
                tPtr++
            }
            var j = tPtr
            var bestPairIou = 0.0
            var anchorHit = false
            while (j < scaledStarts.size && (scaledStarts[j] + offsetMs) <= aEndTol) {
                val tStart = scaledStarts[j] + offsetMs
                val tEnd = scaledEnds[j] + offsetMs
                if (min(aEndTol, tEnd) >= max(aStartTol, tStart)) {
                    anchorHit = true
                    val inter = (min(a.endMs, tEnd) - max(a.startMs, tStart)).coerceAtLeast(0L)
                    val union = (max(a.endMs, tEnd) - min(a.startMs, tStart)).coerceAtLeast(1L)
                    val startProx = (1.0 - abs(a.startMs - tStart) / 1500.0).coerceIn(0.0, 1.0)
                    val pairScore = 0.6 * (inter.toDouble() / union.toDouble()) + 0.4 * startProx
                    if (pairScore > bestPairIou) bestPairIou = pairScore

                    if (!targetMatchedFlags[j]) {
                        targetMatchedFlags[j] = true
                        matchedTarget++
                    }
                }
                j++
            }
            if (anchorHit) {
                matchedAnchor++
                iouSum += bestPairIou
                iouCount++
            }
        }

        if (matchedAnchor == 0 || matchedTarget == 0) return 0.0
        val precision = matchedTarget.toDouble() / scaledStarts.size.toDouble()
        val recall = matchedAnchor.toDouble() / anchor.size.toDouble()
        val f1 = (2.0 * precision * recall) / (precision + recall)
        val avgIou = if (iouCount > 0) iouSum / iouCount else 0.0
        return 0.5 * f1 + 0.5 * avgIou
    }

    private fun computeOverlapF1(
        anchor: List<SubtitleCue>,
        scaledStarts: LongArray,
        scaledEnds: LongArray,
        offsetMs: Long
    ): Double {
        var matchedAnchor = 0
        var matchedTarget = 0
        val targetMatchedFlags = BooleanArray(scaledStarts.size)

        var tPtr = 0
        for (a in anchor) {
            val aStart = a.startMs - TOLERANCE_MS
            val aEnd = a.endMs + TOLERANCE_MS

            while (tPtr < scaledStarts.size && (scaledEnds[tPtr] + offsetMs) < aStart) {
                tPtr++
            }
            var j = tPtr
            var anchorHit = false
            while (j < scaledStarts.size && (scaledStarts[j] + offsetMs) <= aEnd) {
                val tStart = scaledStarts[j] + offsetMs
                val tEnd = scaledEnds[j] + offsetMs
                if (min(aEnd, tEnd) >= max(aStart, tStart)) {
                    anchorHit = true
                    if (!targetMatchedFlags[j]) {
                        targetMatchedFlags[j] = true
                        matchedTarget++
                    }
                }
                j++
            }
            if (anchorHit) matchedAnchor++
        }

        if (matchedAnchor == 0 || matchedTarget == 0) return 0.0
        val precision = matchedTarget.toDouble() / scaledStarts.size.toDouble()
        val recall = matchedAnchor.toDouble() / anchor.size.toDouble()
        return (2.0 * precision * recall) / (precision + recall)
    }
}
