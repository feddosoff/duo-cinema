package com.duocinema.torrent

import com.duocinema.domain.model.TorrentCandidate
import com.duocinema.domain.model.TorrentScore
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

/**
 * Computes a 0..100 suitability score for instant streaming on phones, Smart TVs, and projectors.
 * Weights:
 * - Seeders/leechers availability: 45%
 * - Optimal size/bitrate: 30%
 * - Hardware codec compatibility: 15%
 * - Subtitle/original audio tags & reliable release type: 10%
 */
object TorrentScorer {

    private const val GB = 1024.0 * 1024.0 * 1024.0
    private const val MIN_LIVE_SEEDERS = 3

    fun score(candidate: TorrentCandidate): TorrentScore {
        val isDead = candidate.seeders < MIN_LIVE_SEEDERS
        val speedScore = computeSpeedScore(candidate.seeders, candidate.leechers)
        val sizeScore = computeSizeScore(candidate.sizeBytes, candidate.quality, candidate.releaseType)
        val compatibilityScore = computeCompatibilityScore(candidate)
        val subtitleOriginalScore = computeSubtitleOriginalScore(candidate)

        val isCam = Regex("""\b(cam|hdcam|camrip|hdts|telesync)\b""", RegexOption.IGNORE_CASE)
            .containsMatchIn("${candidate.releaseType.orEmpty()} ${candidate.title}")
        val total = if (isDead) {
            0.0
        } else {
            val raw = speedScore + sizeScore + compatibilityScore + subtitleOriginalScore - (if (isCam) 25.0 else 0.0)
            raw.coerceIn(0.0, 100.0)
        }

        val reason = buildString {
            if (isDead) {
                append("Мало сидов (${candidate.seeders})")
            } else {
                append("Сиды ${candidate.seeders}")
                val sizeGb = candidate.sizeBytes / GB
                if (sizeGb > 0.0) append(" • ${"%.1f".format(sizeGb)} ГБ")
                candidate.videoCodec?.let { append(" • $it") }
            }
        }

        return TorrentScore(
            total = total,
            speedScore = speedScore,
            sizeScore = sizeScore,
            compatibilityScore = compatibilityScore,
            subtitleOriginalScore = subtitleOriginalScore,
            isDead = isDead,
            reason = reason
        )
    }

    fun rank(candidates: List<TorrentCandidate>): List<TorrentCandidate> {
        if (candidates.isEmpty()) return emptyList()
        val scored = candidates.map { it.copy(score = score(it)) }
        val live = scored.filter { it.score?.isDead == false }
        return if (live.isNotEmpty()) {
            live.sortedByDescending { it.score?.total ?: 0.0 }
        } else {
            scored.sortedByDescending { it.seeders }
        }
    }

    fun pickBest(candidates: List<TorrentCandidate>): TorrentCandidate? =
        rank(candidates).firstOrNull()

    private fun computeSpeedScore(seeders: Int, leechers: Int): Double {
        if (seeders <= 0) return 0.0
        // Differentiates swarms all the way up to ~5000 seeders instead of capping at 316!
        val seederComponent = min(1.0, log10(seeders + 1.0) / 3.7) * 38.0
        val ratio = seeders.toDouble() / max(leechers, 1).toDouble()
        val ratioBonus = when {
            ratio >= 3.0 -> 7.0
            ratio >= 1.5 -> 5.5
            else -> (ratio / 1.5) * 4.0
        }
        return (seederComponent + ratioBonus).coerceIn(0.0, 45.0)
    }

    private fun computeSizeScore(sizeBytes: Long, quality: String, releaseType: String?): Double {
        if (sizeBytes <= 0L) return 12.0
        val sizeGb = sizeBytes.toDouble() / GB
        val normQuality = quality.lowercase()
        val isRemux = releaseType?.contains("remux", ignoreCase = true) == true

        if (sizeGb > 25.0 || isRemux && sizeGb > 18.0) {
            return (5.0 - ((sizeGb - 25.0) * 0.25)).coerceIn(0.0, 5.0)
        }
        if (sizeGb < 0.5) {
            return (sizeGb / 0.5 * 8.0).coerceIn(1.0, 8.0)
        }

        return when {
            normQuality.contains("720") -> when {
                sizeGb in 0.8..2.5 -> 30.0
                sizeGb < 0.8 -> 12.0 + ((sizeGb - 0.5) / 0.3) * 18.0
                sizeGb <= 5.0 -> 30.0 - ((sizeGb - 2.5) / 2.5) * 14.0
                else -> (16.0 - (sizeGb - 5.0) * 1.5).coerceIn(4.0, 16.0)
            }
            normQuality.contains("2160") || normQuality.contains("4k") -> when {
                // Deprioritize heavy 4K UHD rips relative to 1080p SDR (budget LCD projectors have 720p/1080p panels
                // and native Rockchip QuickShare decoders reject 4K 10-bit HDR HEVC streams)
                sizeGb in 4.0..12.0 -> 15.0
                sizeGb < 4.0 -> 11.0
                else -> (15.0 - (sizeGb - 12.0) * 1.3).coerceIn(3.0, 15.0)
            }
            else -> when { // 1080p or unspecified default
                sizeGb in 1.5..6.0 -> 30.0
                sizeGb < 1.5 -> 12.0 + ((sizeGb - 0.5) / 1.0) * 18.0
                sizeGb <= 12.0 -> 30.0 - ((sizeGb - 6.0) / 6.0) * 12.0
                else -> (18.0 - (sizeGb - 12.0) * 1.0).coerceIn(5.0, 18.0)
            }
        }.coerceIn(0.0, 30.0)
    }

    private fun computeCompatibilityScore(candidate: TorrentCandidate): Double {
        val videoText = (candidate.videoCodec?.takeIf { it.isNotBlank() } ?: candidate.title).lowercase()
        val audioText = (candidate.audioCodec?.takeIf { it.isNotBlank() } ?: candidate.title).lowercase()
        val titleLower = candidate.title.lowercase()

        var score = 7.5 // Neutral baseline (e.g., HEVC / unknown)

        val isAv1 = videoText.contains("av1") || titleLower.contains("av1")
        val isDolbyVision = videoText.contains("dolby vision") ||
            titleLower.contains("dolby vision") ||
            Regex("""\b(dovi|dv)\b""").containsMatchIn(titleLower)
        val isH264 = videoText.contains("h.264") || videoText.contains("h264") ||
            videoText.contains("x264") || videoText.contains("avc")
        val isHevc = videoText.contains("hevc") || videoText.contains("h.265") ||
            videoText.contains("h265") || videoText.contains("x265")

        val isHdr10Bit = Regex("""\b(hdr|hdr10|hdr10plus|10bit|10-bit)\b""").containsMatchIn(titleLower)

        when {
            isAv1 || isDolbyVision -> score -= 6.5
            isH264 -> score += if (isHdr10Bit) 2.5 else 6.0
            isHevc -> score -= if (isHdr10Bit) 4.5 else 2.0
        }

        val hasCompatibleAudio = audioText.contains("aac") || audioText.contains("ac3") || audioText.contains("dd5.1")
        if (hasCompatibleAudio && !isAv1 && !isDolbyVision) {
            score += 2.5
        } else if (audioText.contains("truehd") || audioText.contains("dts-hd")) {
            score -= 2.0
        }

        return score.coerceIn(0.0, 15.0)
    }

    private fun computeSubtitleOriginalScore(candidate: TorrentCandidate): Double {
        var score = 0.0
        val titleLower = candidate.title.lowercase()
        val hasSub = candidate.hasSubtitlesTag ||
            titleLower.contains("multisub") ||
            Regex("""\b(sub|subs|dual)\b""").containsMatchIn(titleLower)
        val hasOrig = candidate.hasOriginalAudioTag ||
            titleLower.contains("original") ||
            Regex("""\b(eng|dual)\b""").containsMatchIn(titleLower)
        val release = (candidate.releaseType ?: candidate.title).lowercase()
        val isGoodRelease = release.contains("web-dl") ||
            release.contains("webdl") ||
            release.contains("bluray") ||
            release.contains("blu-ray") ||
            release.contains("webrip")

        if (hasSub) score += 4.0
        if (hasOrig) score += 3.0
        if (isGoodRelease) score += 3.0
        return score.coerceIn(0.0, 10.0)
    }
}
