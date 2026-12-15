package com.duocinema.subtitles

import com.duocinema.domain.model.SubtitleCue

data class BilingualSplitResult(
    val enCues: List<SubtitleCue>,
    val zhCues: List<SubtitleCue>,
    val isBilingualSource: Boolean
)

/**
 * Handles Chinese bilingual fansub files (中英双语 / 简体&英文) that pack BOTH Chinese and English
 * lines inside every cue, and strips fansub credit/watermark banners so they never skew timing sync.
 */
object BilingualCueSplitter {

    private val cjkRegex = Regex("""[\u4E00-\u9FFF\u3400-\u4DBF\uF900-\uFAFF]""")
    private val latinWordRegex = Regex("""[A-Za-z]{2,}""")
    private val fansubCreditRegex = Regex(
        """(字幕组|字幕社|提取组|克隆字幕|0day-sub|本字幕由|字幕错漏|合作联系|(?:^|\s)(?:翻译|校对|时间轴|后期|压制|总监|片源|提取|统筹)(?:[:：\s]{1,4})|QQ群|微信号|公众号|仅供(?:交流)?学习|禁止(?:商用|压制)|opensubtitles\.org|subdl\.com|assrt\.net|zimuku|subhd|[a-z0-9._%+-]+@[a-z0-9.-]+\.[a-z]{2,}|www\.[a-z0-9.-]+\.[a-z]{2,})""",
        RegexOption.IGNORE_CASE
    )
    private val musicNoteRegex = Regex("""[♪♫♬♩]""")
    private val pureBracketedSdhRegex = Regex("""^\s*(?:[\[(（【][^\]\)）】]{1,48}[\])）】]\s*)+$""")
    private val conversationalPunctRegex = Regex("""[?!,.'"？!，。、“”‘’—\-]""")

    fun containsCjk(text: String): Boolean = cjkRegex.containsMatchIn(text)

    fun containsLatinWords(text: String): Boolean = latinWordRegex.containsMatchIn(text)

    fun isFansubCreditOrWatermark(text: String): Boolean = fansubCreditRegex.containsMatchIn(text)

    /**
     * Filters out fansub group credits, recruitment banners, and site watermarks so timing
     * alignment histograms lock onto real movie dialogue rather than 00:00:05 intro banners.
     */
    fun filterDialogueOnlyForSync(cues: List<SubtitleCue>): List<SubtitleCue> {
        if (cues.size < 10) return cues
        val filtered = cues.filterNot { isFansubCreditOrWatermark(it.text) }
        return if (filtered.size >= cues.size / 2) filtered else cues
    }

    /**
     * Stricter filter specifically for Audio-to-Subtitle speech correlation (AudioVadSyncEngine):
     * excludes fansub banners, background song lyrics (`♪`), pure SDH sound-effect descriptions (`[music]`, `(sighs)`),
     * and long unpunctuated on-screen title/location cards (e.g. `ESTONIA, 2007` / `爱沙尼亚 2007年` lasting >= 4.5s)
     * so the subtitle mask represents 100% genuine spoken human dialogue!
     */
    fun filterSpokenDialogueForAudioSync(cues: List<SubtitleCue>): List<SubtitleCue> {
        if (cues.isEmpty()) return emptyList()
        val filtered = cues.filter { cue ->
            val text = cue.text.trim()
            if (text.isEmpty()) return@filter false
            if (isFansubCreditOrWatermark(text)) return@filter false
            if (musicNoteRegex.containsMatchIn(text)) return@filter false

            val nonBlankLines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (nonBlankLines.isEmpty()) return@filter false
            if (nonBlankLines.all { pureBracketedSdhRegex.matches(it) }) return@filter false

            // Long (>= 4.5s) short-text unpunctuated overlays are almost always movie title cards or location stamps
            val durationMs = cue.endMs - cue.startMs
            if (durationMs >= 4_500L && text.length <= 20 && !conversationalPunctRegex.containsMatchIn(text)) {
                val hasYearStamp = Regex("""\b(19|20)\d{2}\s*年?\b""").containsMatchIn(text)
                val isAllCapsLatin = containsLatinWords(text) && text.none { it in 'a'..'z' }
                if (hasYearStamp || isAllCapsLatin || durationMs >= 5_500L) {
                    return@filter false
                }
            }
            true
        }
        return if (filtered.isNotEmpty()) filtered else filterDialogueOnlyForSync(cues)
    }

    /**
     * Inspects a Chinese subtitle track:
     * - If >= 30% of cues contain separate Chinese and English lines (typical 中英双语 ASS/SRT),
     *   splits them cleanly into pure-Chinese `zhCues` and pure-English `enCues` with 0ms inter-track drift!
     * - Even if below threshold, strips duplicate English lines from multi-line Chinese cues when
     *   a Chinese line is already present, preventing 3-row duplicate English clutter on screen.
     */
    fun splitOrCleanChineseTrack(cues: List<SubtitleCue>): BilingualSplitResult {
        if (cues.isEmpty()) {
            return BilingualSplitResult(emptyList(), emptyList(), isBilingualSource = false)
        }

        val sortedCues = cues.sortedWith(compareBy<SubtitleCue> { it.startMs }.thenBy { it.endMs })
        val extractedEn = ArrayList<SubtitleCue>(sortedCues.size)
        val cleanedZh = ArrayList<SubtitleCue>(sortedCues.size)
        var bilingualCueCount = 0

        for (cue in sortedCues) {
            if (isFansubCreditOrWatermark(cue.text)) continue

            val lines = cue.text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val zhLines = mutableListOf<String>()
            val enLines = mutableListOf<String>()

            for (line in lines) {
                val hasZh = containsCjk(line)
                val hasEn = containsLatinWords(line)
                when {
                    hasZh && !hasEn -> zhLines.add(line)
                    !hasZh && hasEn -> enLines.add(line)
                    hasZh && hasEn -> {
                        // Mixed on a single line (e.g. "你好 Hello there" or Chinese with an English proper noun)
                        val cjkCount = cjkRegex.findAll(line).count()
                        val latinChars = line.count { it in 'A'..'Z' || it in 'a'..'z' }
                        if (cjkCount >= 2 && latinChars > cjkCount * 3) {
                            // Likely inline "中文 / English" separated by space or slash
                            val parts = splitInlineZhEn(line)
                            if (parts != null) {
                                zhLines.add(parts.first)
                                enLines.add(parts.second)
                            } else {
                                zhLines.add(line)
                            }
                        } else {
                            zhLines.add(line)
                        }
                    }
                    else -> zhLines.add(line)
                }
            }

            if (zhLines.isNotEmpty() && enLines.isNotEmpty()) {
                bilingualCueCount++
                cleanedZh.add(cue.copy(index = cleanedZh.size + 1, text = zhLines.joinToString("\n")))
                extractedEn.add(cue.copy(index = extractedEn.size + 1, text = enLines.joinToString("\n")))
            } else if (zhLines.isNotEmpty()) {
                cleanedZh.add(cue.copy(index = cleanedZh.size + 1, text = zhLines.joinToString("\n")))
            } else if (enLines.isNotEmpty()) {
                // Keep untranslated English sign/song if no Chinese line exists
                extractedEn.add(cue.copy(index = extractedEn.size + 1, text = enLines.joinToString("\n")))
            }
        }

        val isSameCueBilingual = cues.size >= 20 &&
            bilingualCueCount >= 15 &&
            bilingualCueCount.toDouble() / cues.size.toDouble() >= 0.25

        // Also detect dual-layer ASS bilingual files where separate Chinese and English `Dialogue:` lines
        // share timestamps instead of living inside one `\N`-joined cue!
        val isDualLayerAssBilingual = !isSameCueBilingual &&
            cleanedZh.size >= 80 &&
            extractedEn.size >= 80 &&
            countOverlappingPairs(cleanedZh, extractedEn) >= 50

        val isBilingual = isSameCueBilingual || isDualLayerAssBilingual

        return BilingualSplitResult(
            enCues = if (isBilingual) extractedEn else emptyList(),
            zhCues = if (cleanedZh.isNotEmpty()) cleanedZh else sortedCues,
            isBilingualSource = isBilingual
        )
    }

    private fun countOverlappingPairs(zhCues: List<SubtitleCue>, enCues: List<SubtitleCue>): Int {
        var hits = 0
        var ePtr = 0
        for (zh in zhCues) {
            while (ePtr < enCues.size && enCues[ePtr].endMs < zh.startMs - 400L) {
                ePtr++
            }
            var j = ePtr
            while (j < enCues.size && enCues[j].startMs <= zh.endMs + 400L) {
                if (kotlin.math.abs(enCues[j].startMs - zh.startMs) <= 600L) {
                    hits++
                    break
                }
                j++
            }
        }
        return hits
    }

    private fun splitInlineZhEn(line: String): Pair<String, String>? {
        val lastCjkMatch = cjkRegex.findAll(line).lastOrNull() ?: return null
        var splitIdx = lastCjkMatch.range.last + 1
        // Include trailing CJK punctuation right after the last CJK character
        while (splitIdx < line.length && line[splitIdx] in "，。！？、；：”’）】》—… /|-") {
            splitIdx++
        }
        if (splitIdx >= line.length) return null
        val zhPart = line.substring(0, splitIdx).trim(' ', '/', '|', '-')
        val enPart = line.substring(splitIdx).trim(' ', '/', '|', '-')
        return if (containsCjk(zhPart) && enPart.length >= 3 && containsLatinWords(enPart)) {
            zhPart to enPart
        } else {
            null
        }
    }
}
