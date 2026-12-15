package com.duocinema.subtitles

import com.duocinema.domain.model.SubtitleCue
import kotlin.math.abs
import kotlin.math.roundToLong

data class TextAnchorMatch(
    val offsetMs: Long,
    val similarity: Double,
    val matchedText: String,
    val livePosMs: Long = 0L,
    val externalStartMs: Long = 0L
)

data class TwoPointDriftSolution(
    val rate: Double,
    val baseOffsetMs: Long
)

/**
 * Instant millisecond-accurate subtitle lock + two-point FPS drift solver using live embedded container cues!
 * - Anchor #1 (first distinctive spoken sentence): locks exact `offsetMs = livePosMs - externalCue.startMs` immediately.
 * - Anchor #2 (>= 3 minutes later): detects any linear framerate drift (e.g. 25fps PAL external sub on a 23.976fps MKV)
 *   and solves exact `(rate, baseOffsetMs)` across the entire movie!
 */
object ExactTextAnchorSync {

    private const val FPS_23_976 = 24000.0 / 1001.0
    private val STANDARD_RATES = listOf(
        1.0,
        25.0 / FPS_23_976,
        FPS_23_976 / 25.0,
        24.0 / FPS_23_976,
        FPS_23_976 / 24.0,
        25.0 / 24.0,
        24.0 / 25.0
    )

    private val nonWordRegex = Regex("""[^a-z0-9\u4E00-\u9FFF\s']+""")
    private val whitespaceRegex = Regex("""\s+""")

    fun findExactOffsetFromLiveCue(
        liveCueText: String,
        livePosMs: Long,
        externalCues: List<SubtitleCue>,
        maxWindowMs: Long = 150_000L
    ): TextAnchorMatch? {
        if (externalCues.isEmpty()) return null
        val liveTokens = tokenize(liveCueText)
        if (liveTokens.size < 3) return null // Require a distinctive phrase (>= 3 words/tokens)

        var bestMatch: SubtitleCue? = null
        var bestSim = 0.0
        var secondBestSim = 0.0

        for (cue in externalCues) {
            if (abs(cue.startMs - livePosMs) > maxWindowMs) continue
            val cueTokens = tokenize(cue.text)
            if (cueTokens.size < 2) continue

            val sim = jaccardSimilarity(liveTokens, cueTokens)
            if (sim > bestSim) {
                secondBestSim = bestSim
                bestSim = sim
                bestMatch = cue
            } else if (sim > secondBestSim) {
                secondBestSim = sim
            }
        }

        val winner = bestMatch ?: return null
        // Require stronger specificity for single-cue live lock so generic 3-word phrases ("Are you okay?", "I don't know")
        // NEVER jump to an unrelated scene 90 seconds away! Multi-cue consensus is handled by SemanticFansubAligner.
        val tokenWeights = SemanticFansubAligner.weightedTokens(liveCueText)
        val specificity = tokenWeights.values.sum()
        val isUnambiguousSpecificLine =
            (liveTokens.size >= 5 && specificity >= 4.2 && bestSim >= 0.68 && (bestSim - secondBestSim >= 0.18 || bestSim >= 0.90)) ||
                (liveTokens.size >= 4 && specificity >= 4.8 && bestSim >= 0.82 && (bestSim - secondBestSim >= 0.24 || bestSim >= 0.94))
        if (!isUnambiguousSpecificLine) {
            return null
        }

        return TextAnchorMatch(
            offsetMs = livePosMs - winner.startMs,
            similarity = bestSim,
            matchedText = winner.text,
            livePosMs = livePosMs,
            externalStartMs = winner.startMs
        )
    }

    /**
     * Given two verified live anchor points separated by >= 3 minutes, checks if linear framerate
     * drift accumulated (>= 450ms difference between anchor1 and anchor2 offsets) and solves `(rate, baseOffsetMs)`.
     */
    fun solveTwoPointLinearDrift(
        first: TextAnchorMatch,
        second: TextAnchorMatch,
        minSpanMs: Long = 180_000L
    ): TwoPointDriftSolution? {
        val (a1, a2) = if (first.externalStartMs <= second.externalStartMs) first to second else second to first
        val extSpan = a2.externalStartMs - a1.externalStartMs
        val liveSpan = a2.livePosMs - a1.livePosMs
        if (extSpan < minSpanMs || liveSpan < minSpanMs) return null

        val offsetDriftMs = a2.offsetMs - a1.offsetMs
        if (abs(offsetDriftMs) < 450L) {
            // Zero framerate drift: refine constant offset as average of the two exact anchors
            return TwoPointDriftSolution(
                rate = 1.0,
                baseOffsetMs = ((a1.offsetMs + a2.offsetMs) / 2.0).roundToLong()
            )
        }

        val rawRate = liveSpan.toDouble() / extSpan.toDouble()
        if (rawRate !in 0.93..1.07) return null

        val nearestStandard = STANDARD_RATES.minByOrNull { abs(it - rawRate) } ?: 1.0
        val finalRate = if (abs(nearestStandard - rawRate) <= 0.004) nearestStandard else rawRate
        val solvedOffset = (a1.livePosMs.toDouble() - a1.externalStartMs.toDouble() * finalRate).roundToLong()

        return TwoPointDriftSolution(
            rate = finalRate,
            baseOffsetMs = solvedOffset
        )
    }

    internal fun tokenize(text: String): Set<String> {
        val lower = text.lowercase()
            .replace("♪", " ")
            .replace(nonWordRegex, " ")
            .trim()
        if (lower.isEmpty()) return emptySet()

        val result = LinkedHashSet<String>()
        for (part in lower.split(whitespaceRegex)) {
            if (part.isEmpty()) continue
            val hasCjk = part.any { it in '\u4E00'..'\u9FFF' }
            if (hasCjk) {
                val cjkChars = part.filter { it in '\u4E00'..'\u9FFF' }
                if (cjkChars.length == 1) {
                    result.add(cjkChars)
                } else {
                    for (i in 0 until cjkChars.length - 1) {
                        result.add(cjkChars.substring(i, i + 2))
                    }
                }
            } else if (part.length >= 2) {
                result.add(part)
            }
        }
        return result
    }

    private fun jaccardSimilarity(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var inter = 0
        for (token in a) {
            if (token in b) inter++
        }
        if (inter == 0) return 0.0
        val union = a.size + b.size - inter
        return inter.toDouble() / union.toDouble()
    }
}
