package com.duocinema.subtitles

import com.duocinema.domain.model.SubtitleCue
import com.duocinema.domain.model.SubtitleTrack
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.min

data class RankedConsensusTrack(
    val track: SubtitleTrack,
    val totalScore: Double,
    val consensusPeers: Int,
    val agreesWithBilingualAtFixedRate: Boolean
)

/**
 * Movie-agnostic multi-track consensus selector.
 * Solves the universal OpenSubtitles "wrong FPS / wrong streaming cut" problem:
 * - Evaluates every downloaded candidate against the real video stream's `videoFps` & `videoDurationMs`,
 * - Clusters candidates by `rate = 1.0` (unwarped!) pairwise dialogue overlap within +-2.5s,
 * - Outvotes PAL 25.000fps speedup outliers and mismatched Extended/Director's/TV cuts automatically,
 * - Protects native bilingual (中英双语) tracks from ever being warped onto unverified outlier cuts!
 */
object SubtitleConsensusPicker {

    fun rankCandidatesByConsensus(
        pool: List<SubtitleTrack>,
        torrentRelease: String,
        videoFps: Float? = null,
        videoDurationMs: Long = 0L,
        extraReferenceCues: List<SubtitleCue>? = null
    ): List<RankedConsensusTrack> {
        if (pool.isEmpty()) return emptyList()
        if (pool.size == 1 && extraReferenceCues.isNullOrEmpty()) {
            val only = pool.first()
            val base = computeIntrinsicScore(only, torrentRelease, videoFps, videoDurationMs, poolMaxDialogueEndMs(pool))
            return listOf(RankedConsensusTrack(only, base, consensusPeers = 0, agreesWithBilingualAtFixedRate = false))
        }

        val maxEndAcrossPool = poolMaxDialogueEndMs(pool)

        // Deduplicate byte-identical timing tracks when counting independent consensus votes
        // (e.g. Stremio v3 and Legacy OS serving the exact same file ID shouldn't double-count against everything else,
        // wait: two providers serving the same popular release IS mild evidence, so cap exact-0ms clones at 1.35x vote)
        return pool.mapIndexed { i, cand ->
            val intrinsic = computeIntrinsicScore(
                track = cand,
                torrentRelease = torrentRelease,
                videoFps = videoFps,
                videoDurationMs = videoDurationMs,
                maxEndAcrossPool = maxEndAcrossPool
            )

            var clusterBonus = 0.0
            var peers = 0
            var exactCloneSeen = false

            for (j in pool.indices) {
                if (i == j) continue
                val other = pool[j]
                // Don't let an explicitly wrong-FPS PAL track vote up its own clone on a 23.976fps movie
                if (isExplicitFpsMismatch(other.fps, torrentRelease, videoFps)) continue

                val (offsetMs, f1) = SubtitleSyncEngine.computeFixedRateBestOverlap(
                    anchorCues = cand.cues,
                    targetCues = other.cues,
                    maxOffsetMs = 2_500L
                )
                if (f1 >= 0.55) {
                    val isExactClone = f1 >= 0.97 && abs(offsetMs) == 0L
                    val weight = if (isExactClone && exactCloneSeen) {
                        0.35
                    } else {
                        if (isExactClone) exactCloneSeen = true
                        1.0
                    }
                    peers++
                    // Tighter offset agreement (+-500ms) gets slightly stronger cluster weight
                    val tightness = if (abs(offsetMs) <= 500L) 1.15 else 1.0
                    clusterBonus += 20.0 * f1 * weight * tightness
                }
            }

            var agreesWithExtra = false
            if (!extraReferenceCues.isNullOrEmpty() && extraReferenceCues.size >= 100) {
                val (offsetMs, f1) = SubtitleSyncEngine.computeFixedRateBestOverlap(
                    anchorCues = cand.cues,
                    targetCues = extraReferenceCues,
                    maxOffsetMs = 2_500L
                )
                if (f1 >= 0.55) {
                    agreesWithExtra = true
                    peers++
                    val tightness = if (abs(offsetMs) <= 500L) 1.2 else 1.0
                    clusterBonus += 24.0 * f1 * tightness
                }
            }

            RankedConsensusTrack(
                track = cand,
                totalScore = intrinsic + min(85.0, clusterBonus),
                consensusPeers = peers,
                agreesWithBilingualAtFixedRate = agreesWithExtra
            )
        }.sortedByDescending { it.totalScore }
    }

    /**
     * Decides whether a clean bilingual (中英双语) track should be warped (`offset + rate`) onto `bestEn`.
     * Prevents the fatal bug where an already-accurate bilingual track gets shifted/stretched onto a
     * wrong-FPS or wrong-cut external EN track!
     */
    fun shouldWarpBilingualTrackToExternalEn(
        bilingualZhTrack: SubtitleTrack,
        bilingualEnCues: List<SubtitleCue>,
        rankedEnPool: List<RankedConsensusTrack>,
        torrentRelease: String,
        videoFps: Float?
    ): Boolean {
        val winner = rankedEnPool.firstOrNull() ?: return false
        val bestEn = winner.track

        // 1. Byte-exact OpenSubtitles moviehash match on the video file itself is 100% ground truth!
        if (bestEn.movieHashMatched) return true

        // 2. Never warp a bilingual track onto an external EN track whose FPS contradicts the video!
        if (isExplicitFpsMismatch(bestEn.fps, torrentRelease, videoFps)) return false

        // 3. Check if ANY valid (non-mismatched-FPS) EN track in the pool ALREADY agrees with the bilingual track
        // at `rate = 1.0` within +-1.5s. If yes, the bilingual track is already on a verified release timeline!
        val anyValidEnTightlyAgrees = rankedEnPool.any { ranked ->
            if (isExplicitFpsMismatch(ranked.track.fps, torrentRelease, videoFps)) return@any false
            val (offsetMs, f1) = SubtitleSyncEngine.computeFixedRateBestOverlap(
                anchorCues = ranked.track.cues,
                targetCues = bilingualEnCues,
                maxOffsetMs = 1_500L
            )
            f1 >= 0.55 && abs(offsetMs) <= 1_500L
        }
        if (anyValidEnTightlyAgrees) {
            val relLower = torrentRelease.lowercase()
            val relGroup = Regex("-([a-z0-9]{2,15})(?:\\[|\\s|$)").find(relLower)?.groupValues?.get(1)
            val winnerMatchesExactGroup = !relGroup.isNullOrBlank() &&
                bestEn.title.lowercase().contains(relGroup) &&
                !bilingualZhTrack.title.lowercase().contains(relGroup)
            return winnerMatchesExactGroup && winner.consensusPeers >= 2
        }

        // 4. ZERO valid EN tracks agree with this bilingual file's timestamps (e.g. bilingual file was uploaded
        // with a -11s offset like SWTYBLZ.zh.srt)! If `bestEn` is backed by a multi-track consensus cluster
        // (>= 2 agreeing peers), shift/align the bilingual (EN+ZH) pair together onto the consensus timeline!
        return winner.consensusPeers >= 2
    }

    internal fun isExplicitFpsMismatch(subFps: Double?, torrentRelease: String, videoFps: Float?): Boolean {
        if (subFps == null) return false
        val rel = torrentRelease.lowercase()
        val targetIsPal25 = (videoFps != null && (videoFps in 24.75f..25.25f || videoFps in 49.75f..50.25f)) ||
            Regex("""\b(pal|25fps|50fps|dvb|uk\.hdtv)\b""").containsMatchIn(rel)
        val subIsPal25 = subFps in 24.75..25.25 || subFps in 49.75..50.25
        val subIsCinema24 = subFps in 23.70..24.20
        return (subIsPal25 && !targetIsPal25) || (subIsCinema24 && targetIsPal25)
    }

    private fun computeIntrinsicScore(
        track: SubtitleTrack,
        torrentRelease: String,
        videoFps: Float?,
        videoDurationMs: Long,
        maxEndAcrossPool: Long
    ): Double {
        var score = 0.0
        if (track.movieHashMatched) score += 1_000.0

        score += SubtitleSearchEngine.scoreReleaseMatch(
            subTitle = track.title,
            torrentRelease = torrentRelease,
            subFps = track.fps,
            videoFps = videoFps
        ).toDouble()

        if (track.downloadCount > 0) {
            score += min(10.0, log10(track.downloadCount + 1.0) * 2.5)
        }

        // Hidden PAL 25fps speedup detection even when provider (e.g. Stremio v3) omits `fps` metadata!
        // A 25.000fps PAL track finishes its final dialogue ~4.1% earlier than a 23.976fps track of the same movie.
        val cleanDialogue = BilingualCueSplitter.filterDialogueOnlyForSync(track.cues)
        val trackEndMs = cleanDialogue.lastOrNull()?.endMs ?: 0L
        if (trackEndMs > 0L) {
            if (videoDurationMs >= 25 * 60_000L) {
                // Subtitles extending past actual video duration belong to a longer Extended/Director's cut (or 24fps sub on 25fps video)
                if (trackEndMs > videoDurationMs + 12_000L) {
                    score -= 40.0
                }
            }
            val targetIsPal25 = (videoFps != null && videoFps in 24.75f..25.25f) ||
                Regex("""\b(pal|25fps|dvb)\b""").containsMatchIn(torrentRelease.lowercase())
            if (!targetIsPal25 && track.fps == null && maxEndAcrossPool >= 40 * 60_000L) {
                // If the main 23.976fps pool ends around T (<= videoDurationMs) and this metadata-less track ends ~3.5%..5.5% earlier,
                // suspect an unlabeled 25fps PAL speedup rip!
                val validUpper = if (videoDurationMs > 0L) min(maxEndAcrossPool, videoDurationMs) else maxEndAcrossPool
                if (validUpper >= 40 * 60_000L) {
                    val ratio = trackEndMs.toDouble() / validUpper.toDouble()
                    if (ratio in 0.935..0.968) {
                        score -= 22.0
                    }
                }
            }
        }
        return score
    }

    private fun poolMaxDialogueEndMs(pool: List<SubtitleTrack>): Long {
        var best = 0L
        for (t in pool) {
            val end = BilingualCueSplitter.filterDialogueOnlyForSync(t.cues).lastOrNull()?.endMs ?: 0L
            if (end > best) best = end
        }
        return best
    }
}
