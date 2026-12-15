package com.duocinema.player

import com.duocinema.data.AudioPriority
import com.duocinema.domain.model.SubtitleCue
import com.duocinema.domain.model.SupportedLanguages
import java.util.Locale

data class AudioTrackCandidate(
    val id: String,
    val groupIndex: Int,
    val trackIndex: Int,
    val language: String?,
    val label: String?,
    val codec: String?,
    val channels: Int,
    val isDefaultFlag: Boolean,
    val isMainRole: Boolean,
    val isDubRole: Boolean,
    val isSupported: Boolean = true,
    val isSelected: Boolean = false
) {
    val displayTitle: String
        get() {
            val langLabel = AudioTrackSelector.formatLanguageName(language)
            val customLabel = label?.takeIf { it.isNotBlank() && !it.equals(langLabel, ignoreCase = true) }
            val chLabel = when (channels) {
                1 -> "1.0"
                2 -> "2.0"
                6 -> "5.1"
                8 -> "7.1"
                else -> if (channels > 0) "${channels}ch" else ""
            }
            return listOfNotNull(
                langLabel,
                customLabel,
                codec?.uppercase(),
                chLabel.takeIf { it.isNotBlank() }
            ).joinToString(" • ")
        }
}

object AudioTrackSelector {

    private val DUB_HINTS = listOf("dub", "дубл", "mvo", "dvo", "avo", "dubbed", "voiceover")
    private val ORIGINAL_HINTS = listOf("orig", "ориг", "original")

    fun pickBestOriginalTrack(
        tracks: List<AudioTrackCandidate>,
        priority: AudioPriority = AudioPriority.ORIGINAL
    ): AudioTrackCandidate? = pickBestTrackForLanguage(tracks, priority.langCode)

    /**
     * Picks the best audio track according to [preferredLang]:
     * - `"original"` -> prefers original/main non-dubbed audio track (respecting default/original flags),
     * - any ISO-639-1 language code (`"en"`, `"zh"`, `"ru"`, `"es"`, `"ja"`, etc.) -> strongly prefers that
     *   exact spoken language (allowing dubs when explicitly requested by the viewer!).
     */
    fun pickBestTrackForLanguage(
        tracks: List<AudioTrackCandidate>,
        preferredLang: String = SupportedLanguages.AUDIO_ORIGINAL
    ): AudioTrackCandidate? {
        val supported = tracks.filter { it.isSupported }
        val pool = supported.ifEmpty { tracks }
        if (pool.isEmpty()) return null
        return pool.maxByOrNull { scoreAudioTrackForLanguage(it, preferredLang) }
    }

    internal fun scoreAudioTrack(
        track: AudioTrackCandidate,
        priority: AudioPriority
    ): Int = scoreAudioTrackForLanguage(track, priority.langCode)

    internal fun scoreAudioTrackForLanguage(
        track: AudioTrackCandidate,
        preferredLang: String
    ): Int {
        val rawLang = track.language.orEmpty().trim().lowercase(Locale.ROOT)
        val normLang = normalizeAudioLanguage(rawLang)
        val labelLower = track.label.orEmpty().lowercase(Locale.ROOT)

        val isRussian = normLang == "ru" ||
            rawLang == "rus" ||
            labelLower.contains("рус") ||
            labelLower.contains("russian")
        val looksLikeDub = track.isDubRole || DUB_HINTS.any { labelLower.contains(it) }
        val looksOriginal = ORIGINAL_HINTS.any { labelLower.contains(it) }

        var score = 0

        if (preferredLang.equals(SupportedLanguages.AUDIO_ORIGINAL, ignoreCase = true)) {
            if (looksOriginal) score += 45
            if (track.isMainRole) score += 20
            if (track.isDefaultFlag && !isRussian && !looksLikeDub) score += 10
            when {
                normLang == "en" && !looksLikeDub -> score += 80
                normLang.isNotBlank() && !isRussian && normLang != "und" && !looksLikeDub -> score += 60
                normLang == "und" || rawLang.isBlank() -> {
                    score += if (looksLikeDub) -20 else 45
                }
                isRussian || looksLikeDub -> score -= 50
            }
        } else {
            val targetLang = SupportedLanguages.normalize(preferredLang)
            if (normLang == targetLang) {
                score += 120
                if (looksOriginal) score += 15
                if (track.isMainRole) score += 10
                if (track.isDefaultFlag) score += 5
            } else {
                // Fallback preference when requested language track is absent in the container
                if (looksOriginal) score += 35
                if (track.isMainRole) score += 15
                if (normLang == "en" && !looksLikeDub) score += 55
                else if (normLang != "und" && !looksLikeDub) score += 35
                else if (looksLikeDub) score -= 35
            }
        }

        if (track.channels >= 6) score += 5
        // Slightly prefer earlier tracks on ties so the primary original stream wins cleanly
        score -= track.groupIndex
        return score
    }

    fun isLikelyOriginal(track: AudioTrackCandidate): Boolean {
        val norm = normalizeAudioLanguage(track.language)
        val labelLower = track.label.orEmpty().lowercase(Locale.ROOT)
        val isRus = norm == "ru" || labelLower.contains("рус")
        val isDub = track.isDubRole || DUB_HINTS.any { labelLower.contains(it) }
        return !isRus && !isDub
    }

    fun normalizeAudioLanguage(raw: String?): String {
        val clean = raw.orEmpty().trim().lowercase(Locale.ROOT)
        if (clean.isEmpty() || clean == "und" || clean == "unknown") return "und"
        return SupportedLanguages.normalizeNullable(clean) ?: "und"
    }

    fun formatLanguageName(raw: String?): String {
        val norm = normalizeAudioLanguage(raw)
        if (norm == "und") return "Unknown"
        val known = SupportedLanguages.findByCode(norm)
        if (known != null) return known.displayLabel
        return raw?.uppercase(Locale.ROOT) ?: "Track"
    }

    fun mimeToSubtitleFormat(sampleMimeType: String?): String {
        return when (sampleMimeType?.lowercase(Locale.ROOT)) {
            "text/x-ssa", "text/x-ass" -> "ass"
            "text/vtt" -> "vtt"
            else -> "srt"
        }
    }

    /**
     * Resolves active subtitle cue text at [positionMs] with user [offsetMs].
     * Positive [offsetMs] delays subtitles (appears later relative to video);
     * negative [offsetMs] advances subtitles (appears earlier).
     */
    fun findActiveCueText(
        cues: List<SubtitleCue>,
        positionMs: Long,
        offsetMs: Long
    ): String? {
        if (cues.isEmpty()) return null
        val targetMs = positionMs - offsetMs
        if (targetMs < 0L) return null

        // Verify startMs monotonicity (O(N) integer check < 2us; falls back to full scan if an external caller passed unsorted cues)
        var monotonicStart = true
        for (i in 1 until cues.size) {
            if (cues[i].startMs < cues[i - 1].startMs) {
                monotonicStart = false
                break
            }
        }

        if (!monotonicStart) {
            val fallbackMatches = cues.asSequence()
                .filter { targetMs in it.startMs until it.endMs && it.text.isNotBlank() }
                .sortedBy { it.startMs }
                .map { it.text }
                .distinct()
                .toList()
            return if (fallbackMatches.isEmpty()) null else fallbackMatches.joinToString("\n")
        }

        // Binary search on monotonic startMs for the last cue that started at or before targetMs.
        // Unlike endMs (which is non-monotonic whenever a long sign/song cue overlaps short dialogue lines),
        // startMs is strictly non-decreasing after SubtitleParser sorting!
        var lo = 0
        var hi = cues.lastIndex
        var lastStarted = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].startMs <= targetMs) {
                lastStarted = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (lastStarted < 0) return null

        val matches = ArrayList<String>(2)
        var idx = lastStarted
        while (idx >= 0) {
            val cue = cues[idx]
            // Look back up to 2 minutes to catch any long overlapping song/banner cues
            if (targetMs - cue.startMs > 120_000L) break
            if (targetMs < cue.endMs && cue.text.isNotBlank()) {
                matches.add(cue.text)
            }
            idx--
        }
        if (matches.isEmpty()) return null
        if (matches.size > 1) matches.reverse()
        return matches.distinct().joinToString("\n")
    }

    fun formatTimeMs(ms: Long): String {
        val safeSec = (ms.coerceAtLeast(0L)) / 1000L
        val h = safeSec / 3600L
        val m = (safeSec % 3600L) / 60L
        val s = safeSec % 60L
        return if (h > 0L) {
            "%d:%02d:%02d".format(Locale.US, h, m, s)
        } else {
            "%02d:%02d".format(Locale.US, m, s)
        }
    }
}
