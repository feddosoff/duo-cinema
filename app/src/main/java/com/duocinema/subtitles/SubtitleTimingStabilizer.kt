package com.duocinema.subtitles

import com.duocinema.domain.model.SubtitleCue
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Presentation-grade Dual-Subtitle Timing Stabilizer & Cue-Locked Aligner.
 *
 * Solves two chronic problems in real-world fansub releases (especially TV movies with act breaks
 * and ASS/SRT fansubs with rapid micro-cues or overlapping styles):
 *
 * 1. **Piecewise Act-Break Drift Correction**: detects local `+-3.5s` scene/act shifts between a
 *    synced English anchor track (`anchorEnCues`) and a human Chinese fansub (`secondaryZhCues`),
 *    interpolating smoothly across the movie without abrupt step jumps.
 * 2. **Cue-Locked Pulse Snapping (`ZH -> EN`)**: snaps corresponding Chinese cues directly onto
 *    their English partner's `[startMs, endMs]` window (merging rapid micro-fragments inside a single
 *    English line when compact), so both languages appear and vanish in lockstep instead of Chinese
 *    rushing ~1s early or flickering chaotically.
 * 3. **Readability Stabilization**: deduplicates consecutive identical lines, trims chaotic overlaps
 *    between distinct cues, and gently extends ultra-brief flashes (`< minDisplayMs`) into trailing
 *    silence without ever shifting `startMs` or colliding with the next cue.
 */
object SubtitleTimingStabilizer {

    private const val PIECEWISE_WINDOW_MS = 120_000L
    private const val PIECEWISE_STEP_MS = 60_000L
    private const val PIECEWISE_MAX_SHIFT_MS = 3_500L
    private const val PIECEWISE_MIN_CUES_PER_WINDOW = 8
    private const val PIECEWISE_MIN_SCORE = 0.52
    private const val PIECEWISE_MIN_GAIN_OVER_ZERO = 0.14

    private const val SNAP_MAX_START_DIFF_MS = 1_000L
    private const val MAX_MERGED_ZH_CHARS = 28
    private const val MAX_FRAGMENT_DURATION_MS = 850L

    /**
     * Aligns [secondaryZhCues] smoothly onto [anchorEnCues] via piecewise local-drift correction,
     * cue-level start/end snapping, and readability stabilization.
     */
    fun alignPiecewiseAndSnapSecondaryToAnchor(
        anchorEnCues: List<SubtitleCue>,
        secondaryZhCues: List<SubtitleCue>,
        minDisplayMs: Long = 1_150L
    ): List<SubtitleCue> {
        if (secondaryZhCues.isEmpty()) return emptyList()
        val cleanedZh = stabilizeReadability(secondaryZhCues, minDisplayMs = 600L)
        if (anchorEnCues.isEmpty()) {
            return stabilizeReadability(cleanedZh, minDisplayMs = minDisplayMs)
        }

        val sortedEn = anchorEnCues.sortedWith(compareBy<SubtitleCue> { it.startMs }.thenBy { it.endMs })

        // Stage 1: Smooth piecewise act-break correction (fixes 0.5s-3.5s local shifts in TV/WEB-DL rips)
        val locallyAlignedZh = applySmoothPiecewiseDriftCorrection(sortedEn, cleanedZh)

        // Stage 2: Cue-locked pulse snapping (EN & ZH appear/disappear together; micro-fragments inside 1 EN line merge calmly)
        val snappedZh = snapSecondaryCuesToAnchor(sortedEn, locallyAlignedZh)

        // Stage 3: Final readability polish (no overlaps, no ultra-fast flashes)
        return stabilizeReadability(snappedZh, minDisplayMs = minDisplayMs)
    }

    /**
     * Detects localized act-break / scene-cut timing shifts (`+-3.5s`) between [sortedEn] and [sortedZh]
     * using sliding 2-minute windows and applies a smooth linearly interpolated offset curve (never step jumps!).
     */
    internal fun applySmoothPiecewiseDriftCorrection(
        sortedEn: List<SubtitleCue>,
        sortedZh: List<SubtitleCue>
    ): List<SubtitleCue> {
        if (sortedEn.size < 20 || sortedZh.size < 20) return sortedZh

        val minTime = min(sortedEn.first().startMs, sortedZh.first().startMs)
        val maxTime = max(sortedEn.last().endMs, sortedZh.last().endMs)
        if (maxTime - minTime < PIECEWISE_WINDOW_MS) return sortedZh

        val controlPoints = ArrayList<Pair<Long, Long>>()
        var winStart = minTime
        while (winStart < maxTime) {
            val winEnd = winStart + PIECEWISE_WINDOW_MS
            val enSlice = sortedEn.filter { it.endMs >= winStart && it.startMs <= winEnd }
            val zhSlice = sortedZh.filter { it.endMs >= winStart - PIECEWISE_MAX_SHIFT_MS && it.startMs <= winEnd + PIECEWISE_MAX_SHIFT_MS }

            if (enSlice.size >= PIECEWISE_MIN_CUES_PER_WINDOW && zhSlice.size >= PIECEWISE_MIN_CUES_PER_WINDOW) {
                val (bestShift, bestScore) = findBestLocalWindowShift(
                    enSlice = enSlice,
                    zhSlice = zhSlice,
                    maxShiftMs = PIECEWISE_MAX_SHIFT_MS
                )
                val zeroScore = computeWindowStartAndIouScore(enSlice, zhSlice, 0L)
                val centerMs = (winStart + winEnd) / 2L
                if (bestScore >= PIECEWISE_MIN_SCORE &&
                    abs(bestShift) >= 200L &&
                    bestScore >= zeroScore + PIECEWISE_MIN_GAIN_OVER_ZERO
                ) {
                    controlPoints.add(centerMs to bestShift)
                } else if (zeroScore >= PIECEWISE_MIN_SCORE) {
                    // Explicit 0 ms anchor so healthy scenes don't get dragged by an adjacent shifted act!
                    controlPoints.add(centerMs to 0L)
                }
            }
            winStart += PIECEWISE_STEP_MS
        }

        if (controlPoints.isEmpty() || controlPoints.all { it.second == 0L }) {
            return sortedZh
        }

        // Smooth out single-window outlier spikes using 3-point median filter
        val smoothed = if (controlPoints.size >= 3) {
            controlPoints.mapIndexed { idx, pt ->
                if (idx == 0 || idx == controlPoints.lastIndex) {
                    pt
                } else {
                    val vals = listOf(
                        controlPoints[idx - 1].second,
                        pt.second,
                        controlPoints[idx + 1].second
                    ).sorted()
                    pt.first to vals[1]
                }
            }
        } else {
            controlPoints
        }

        if (smoothed.all { abs(it.second) < 200L }) return sortedZh

        var prevStart = -1L
        return sortedZh.mapIndexed { idx, cue ->
            val shift = interpolateOffsetAt(cue.startMs, smoothed)
            val ns = max(prevStart, (cue.startMs + shift).coerceAtLeast(0L))
            val dur = (cue.endMs - cue.startMs).coerceAtLeast(250L)
            val ne = ns + dur
            prevStart = ns
            cue.copy(index = idx + 1, startMs = ns, endMs = ne)
        }
    }

    /**
     * Finds the exact local offset (`+-maxShiftMs`) maximizing start-time proximity + IoU inside a 2-minute window.
     * Unlike binary overlap F1 (which falsely scores 1.0 even when cues rush 1.4s early!), this sharply separates
     * a true 0ms match (`score ~ 0.95`) from a 1.0-1.4s early rush (`score ~ 0.15`).
     */
    private fun findBestLocalWindowShift(
        enSlice: List<SubtitleCue>,
        zhSlice: List<SubtitleCue>,
        maxShiftMs: Long
    ): Pair<Long, Double> {
        var bestCoarse = 0L
        var bestScore = -1.0
        var shift = -maxShiftMs
        while (shift <= maxShiftMs) {
            val s = computeWindowStartAndIouScore(enSlice, zhSlice, shift)
            if (s > bestScore) {
                bestScore = s
                bestCoarse = shift
            }
            shift += 100L
        }
        var bestFine = bestCoarse
        var fine = (bestCoarse - 100L).coerceAtLeast(-maxShiftMs)
        val fineMax = (bestCoarse + 100L).coerceAtMost(maxShiftMs)
        while (fine <= fineMax) {
            val s = computeWindowStartAndIouScore(enSlice, zhSlice, fine)
            if (s > bestScore) {
                bestScore = s
                bestFine = fine
            }
            fine += 25L
        }
        return bestFine to bestScore.coerceAtLeast(0.0)
    }

    private fun computeWindowStartAndIouScore(
        enSlice: List<SubtitleCue>,
        zhSlice: List<SubtitleCue>,
        offsetMs: Long
    ): Double {
        if (enSlice.isEmpty() || zhSlice.isEmpty()) return 0.0
        var scoreSum = 0.0
        var matched = 0
        var zPtr = 0
        for (en in enSlice) {
            while (zPtr < zhSlice.size && (zhSlice[zPtr].endMs + offsetMs) < en.startMs - 500L) {
                zPtr++
            }
            var bestPair = 0.0
            var j = zPtr
            while (j < zhSlice.size && (zhSlice[j].startMs + offsetMs) <= en.endMs + 500L) {
                val zs = zhSlice[j].startMs + offsetMs
                val ze = zhSlice[j].endMs + offsetMs
                val inter = (min(en.endMs, ze) - max(en.startMs, zs)).coerceAtLeast(0L)
                val union = (max(en.endMs, ze) - min(en.startMs, zs)).coerceAtLeast(1L)
                val iou = inter.toDouble() / union.toDouble()
                val startProx = (1.0 - abs(en.startMs - zs).toDouble() / 1_100.0).coerceIn(0.0, 1.0)
                val pair = 0.55 * iou + 0.45 * startProx
                if (pair > bestPair) bestPair = pair
                j++
            }
            if (bestPair > 0.05) {
                scoreSum += bestPair
                matched++
            }
        }
        if (matched == 0) return 0.0
        val coverage = matched.toDouble() / enSlice.size.toDouble()
        val avgQuality = scoreSum / matched.toDouble()
        return coverage * avgQuality
    }

    /**
     * Smooth linear interpolation between ordered `(timeMs, offsetMs)` control points.
     * Clamps cleanly to the first/last control point outside their range (zero extrapolation drift!).
     */
    internal fun interpolateOffsetAt(timeMs: Long, controlPoints: List<Pair<Long, Long>>): Long {
        if (controlPoints.isEmpty()) return 0L
        if (controlPoints.size == 1 || timeMs <= controlPoints.first().first) {
            return controlPoints.first().second
        }
        if (timeMs >= controlPoints.last().first) {
            return controlPoints.last().second
        }
        var lo = 0
        var hi = controlPoints.lastIndex
        while (lo + 1 < hi) {
            val mid = (lo + hi) ushr 1
            if (controlPoints[mid].first <= timeMs) lo = mid else hi = mid
        }
        val (t0, o0) = controlPoints[lo]
        val (t1, o1) = controlPoints[hi]
        val span = (t1 - t0).coerceAtLeast(1L)
        val frac = (timeMs - t0).toDouble() / span.toDouble()
        return (o0 + (o1 - o0) * frac).roundToLong()
    }

    /**
     * Snaps [sortedZh] cues onto matching [sortedEn] timing slots:
     * - Eliminates ~0.3s-1.0s early-rushing / premature-vanishing Chinese lines relative to English,
     * - Consolidates rapid multi-fragment Chinese cues that all belong to one single English cue,
     * - Preserves standalone Chinese cues (e.g. translated signs or extra lines) untouched.
     */
    internal fun snapSecondaryCuesToAnchor(
        sortedEn: List<SubtitleCue>,
        sortedZh: List<SubtitleCue>
    ): List<SubtitleCue> {
        if (sortedEn.isEmpty() || sortedZh.isEmpty()) return sortedZh

        // Map each ZH cue to its best unambiguous EN partner index (or -1 if standalone)
        val assignedEnIdx = IntArray(sortedZh.size) { -1 }
        val assignedScores = DoubleArray(sortedZh.size) { Double.NEGATIVE_INFINITY }
        var enCursor = 0

        for (zi in sortedZh.indices) {
            val zh = sortedZh[zi]
            while (enCursor < sortedEn.size && sortedEn[enCursor].endMs < zh.startMs - SNAP_MAX_START_DIFF_MS) {
                enCursor++
            }

            var bestIdx = -1
            var bestScore = Double.NEGATIVE_INFINITY
            var j = enCursor
            while (j < sortedEn.size && sortedEn[j].startMs <= zh.endMs + SNAP_MAX_START_DIFF_MS) {
                val en = sortedEn[j]
                val startDiff = abs(en.startMs - zh.startMs)
                val inter = (min(en.endMs, zh.endMs) - max(en.startMs, zh.startMs)).coerceAtLeast(0L)
                val union = (max(en.endMs, zh.endMs) - min(en.startMs, zh.startMs)).coerceAtLeast(1L)
                val iou = inter.toDouble() / union.toDouble()

                // Require meaningful overlap or close start proximity
                val isPlausibleMatch = iou >= 0.20 || startDiff <= 750L
                if (isPlausibleMatch) {
                    val startProx = (1.0 - startDiff.toDouble() / 1_400.0).coerceIn(0.0, 1.0)
                    val score = iou * 0.65 + startProx * 0.35
                    if (score > bestScore) {
                        bestScore = score
                        bestIdx = j
                    }
                }
                j++
            }

            if (bestIdx >= 0 && bestScore >= 0.20) {
                assignedEnIdx[zi] = bestIdx
                assignedScores[zi] = bestScore
            }
        }

        // Enforce monotonic EN assignment so ZH never jumps backwards to an earlier EN cue
        var maxAssignedEn = -1
        for (zi in assignedEnIdx.indices) {
            val target = assignedEnIdx[zi]
            if (target >= 0) {
                if (target < maxAssignedEn) {
                    assignedEnIdx[zi] = -1
                } else {
                    maxAssignedEn = target
                }
            }
        }

        val result = ArrayList<SubtitleCue>(sortedZh.size)
        var zi = 0
        while (zi < sortedZh.size) {
            val enIdx = assignedEnIdx[zi]
            if (enIdx < 0) {
                result.add(sortedZh[zi])
                zi++
                continue
            }

            // Collect all consecutive ZH cues mapped to the SAME EN cue
            var groupEnd = zi + 1
            while (groupEnd < sortedZh.size && assignedEnIdx[groupEnd] == enIdx) {
                groupEnd++
            }
            val group = sortedZh.subList(zi, groupEnd)
            val en = sortedEn[enIdx]

            if (group.size == 1) {
                val zh = group.first()
                // Check if this single ZH cue actually spans smoothly across BOTH en[enIdx] and en[enIdx+1]
                val spansNextEn = enIdx + 1 < sortedEn.size &&
                    (groupEnd >= sortedZh.size || assignedEnIdx[groupEnd] != enIdx + 1) &&
                    zh.endMs > sortedEn[enIdx + 1].startMs + 350L &&
                    abs(zh.endMs - sortedEn[enIdx + 1].endMs) <= 850L
                val targetEnd = if (spansNextEn) sortedEn[enIdx + 1].endMs else en.endMs
                result.add(
                    zh.copy(
                        startMs = en.startMs,
                        endMs = max(en.startMs + 500L, targetEnd)
                    )
                )
            } else {
                // Only merge if these are genuinely 2 tiny rapid micro-fragments (< 850ms each, <= 28 chars total)!
                // NEVER compress multiple full dialogue sentences into one short EN slot (which causes machine-gun flicker!).
                val distinctTexts = group.map { it.text.trim() }.filter { it.isNotEmpty() }.distinct()
                val joinedCompact = distinctTexts.joinToString("  ")
                val totalChars = distinctTexts.sumOf { it.length }
                val allShortFragments = group.all { (it.endMs - it.startMs) <= MAX_FRAGMENT_DURATION_MS }

                if (distinctTexts.size == 1 ||
                    (distinctTexts.size == 2 && allShortFragments && totalChars <= MAX_MERGED_ZH_CHARS && !joinedCompact.contains('\n'))
                ) {
                    result.add(
                        group.first().copy(
                            startMs = en.startMs,
                            endMs = max(en.startMs + 500L, en.endMs),
                            text = if (distinctTexts.size == 1) distinctTexts.first() else joinedCompact
                        )
                    )
                } else {
                    // Dense multi-line dialogue: keep natural calm cadence!
                    // Snap only the single best-matching cue if it won't collide; leave siblings on their piecewise-aligned timing.
                    var bestInGroupOffset = 0
                    var bestGroupScore = Double.NEGATIVE_INFINITY
                    for (k in group.indices) {
                        val sc = assignedScores[zi + k]
                        if (sc > bestGroupScore) {
                            bestGroupScore = sc
                            bestInGroupOffset = k
                        }
                    }
                    for (k in group.indices) {
                        val cue = group[k]
                        if (k == bestInGroupOffset && group.size == 2 && k == 0 && group[1].startMs >= en.endMs - 200L) {
                            result.add(cue.copy(startMs = en.startMs, endMs = max(en.startMs + 500L, en.endMs)))
                        } else {
                            result.add(cue)
                        }
                    }
                }
            }
            zi = groupEnd
        }

        return result
            .sortedWith(compareBy<SubtitleCue> { it.startMs }.thenBy { it.endMs })
            .mapIndexed { idx, cue -> cue.copy(index = idx + 1) }
    }

    /**
     * Stabilizes cue cadence for comfortable cinema reading WITHOUT shifting `startMs` of valid cues:
     * 1. Merges back-to-back duplicate cues (e.g. ASS layer/fade duplicates within 400ms),
     * 2. Drops sub-160ms animation flicker fragments when another cue is immediately adjacent,
     * 3. Trims chaotic overlaps between consecutive distinct cues so the subtitle box doesn't jump to 4 lines,
     * 4. Extends ultra-brief cues (`< minDisplayMs`) into trailing silence up to `next.startMs - 50ms`.
     */
    fun stabilizeReadability(
        cues: List<SubtitleCue>,
        minDisplayMs: Long = 1_100L
    ): List<SubtitleCue> {
        if (cues.isEmpty()) return emptyList()
        val sorted = cues
            .filter { it.text.isNotBlank() && it.endMs > it.startMs }
            .sortedWith(compareBy<SubtitleCue> { it.startMs }.thenBy { it.endMs })
        if (sorted.isEmpty()) return emptyList()

        // 1. Deduplicate consecutive identical/contained cues (common in ASS fade/shadow layers)
        val deduped = ArrayList<SubtitleCue>(sorted.size)
        for (cue in sorted) {
            val prev = deduped.lastOrNull()
            val cleanText = cue.text.trim()
            if (prev != null && prev.text == cleanText && cue.startMs <= prev.endMs + 400L) {
                deduped[deduped.lastIndex] = prev.copy(endMs = max(prev.endMs, cue.endMs))
                continue
            }
            // Drop identical-start sub-160ms flicker micro-cues
            val dur = cue.endMs - cue.startMs
            if (dur < 160L && prev != null && abs(cue.startMs - prev.startMs) <= 200L) {
                continue
            }
            deduped.add(cue.copy(text = cleanText))
        }

        // 2. Trim chaotic overlaps & extend ultra-brief cues gently into trailing silence
        val stabilized = ArrayList<SubtitleCue>(deduped.size)
        for (i in deduped.indices) {
            val cur = deduped[i]
            val next = deduped.getOrNull(i + 1)
            var endMs = cur.endMs

            if (next != null) {
                if (endMs > next.startMs) {
                    // Trim overlap whenever current cue already had >= 650ms of screen time
                    // (prevents 3-4 line chaotic stacking when fansubbers leave sloppy trailing tails!)
                    if (next.startMs - cur.startMs >= 650L) {
                        endMs = next.startMs
                    }
                } else {
                    // Gently extend overly rushed cues into free silence (never shifts startMs!)
                    val curDur = endMs - cur.startMs
                    if (curDur < minDisplayMs) {
                        val maxSafeEnd = (next.startMs - 50L).coerceAtLeast(endMs)
                        val desiredEnd = cur.startMs + minDisplayMs
                        endMs = min(desiredEnd, maxSafeEnd)
                    }
                }
            } else {
                val curDur = endMs - cur.startMs
                if (curDur < minDisplayMs) {
                    endMs = cur.startMs + minDisplayMs
                }
            }

            stabilized.add(
                cur.copy(
                    index = stabilized.size + 1,
                    endMs = max(cur.startMs + 250L, endMs)
                )
            )
        }

        return stabilized
    }
}
