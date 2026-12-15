package com.duocinema.subtitles

import com.duocinema.domain.model.SubtitleCue
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

object SubtitleParser {

    private val HTML_BR_REGEX = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
    private val HTML_TAG_REGEX = Regex("<[^>]+>")
    // Strips entire ASS vector drawing blocks: {\p1}m 211 -8 b ...{\p0} (or until end of line if \p0 omitted)
    private val ASS_DRAWING_BLOCK_REGEX = Regex(
        """\{[^}]*\\p[1-9]\d*[^}]*\}.*?(?:\{[^}]*\\p0[^}]*\}|$)""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    private val ASS_OVERRIDE_REGEX = Regex("\\{[^}]*\\}")
    // Detects raw leftover ASS Bezier/polygon coordinate lines like "m 211 -8 b 217 -6 217 -4 217 -2 l ..."
    private val ASS_VECTOR_PATH_LINE_REGEX = Regex(
        """^\s*m\s+-?\d+(?:\.\d+)?\s+-?\d+(?:\.\d+)?(?:\s+[mlbspcn]\s*|\s+-?\d+(?:\.\d+)?){3,}\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val NON_DIALOGUE_STYLE_OR_EFFECT_REGEX = Regex(
        """(banner|scroll|logo|watermark|credit|shape|drawing|vector|staff|karaoke|comment|annot|tips|note|title|sign)""",
        RegexOption.IGNORE_CASE
    )
    private val ASS_POSITIONED_OVERLAY_REGEX = Regex(
        """\\(?:pos|move)\s*\(|\\an[789]\b""",
        RegexOption.IGNORE_CASE
    )

    fun decodeBytes(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""

        // 1. BOM detection
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2) {
            if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
                return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            }
            if (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
                return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            }
        }

        // 2. BOM-less UTF-16 heuristic (many zero bytes in alternating positions)
        val sampleLen = bytes.size.coerceAtMost(256)
        if (sampleLen >= 4) {
            var evenZeros = 0
            var oddZeros = 0
            for (i in 0 until sampleLen) {
                if (bytes[i] == 0.toByte()) {
                    if (i % 2 == 0) evenZeros++ else oddZeros++
                }
            }
            if (oddZeros > sampleLen / 4 && evenZeros < sampleLen / 16) {
                return String(bytes, Charsets.UTF_16LE)
            }
            if (evenZeros > sampleLen / 4 && oddZeros < sampleLen / 16) {
                return String(bytes, Charsets.UTF_16BE)
            }
        }

        // 3. Strict UTF-8 check
        tryDecodeStrict(bytes, Charsets.UTF_8)?.let { return it }

        // 4. Chinese legacy charsets: GB18030 (superset of GBK/GB2312) vs Big5
        val gbCharset = runCatching { Charset.forName("GB18030") }.getOrNull()
        val big5Charset = runCatching { Charset.forName("Big5") }.getOrNull()

        val gbDecoded = gbCharset?.let { tryDecodeStrict(bytes, it) }
        val big5Decoded = big5Charset?.let { tryDecodeStrict(bytes, it) }

        return when {
            gbDecoded != null && big5Decoded != null -> {
                if (scoreChineseReadability(big5Decoded, preferTraditional = true) >
                    scoreChineseReadability(gbDecoded, preferTraditional = false)
                ) big5Decoded else gbDecoded
            }
            gbDecoded != null -> gbDecoded
            big5Decoded != null -> big5Decoded
            else -> String(bytes, gbCharset ?: Charsets.UTF_8)
        }
    }

    fun parse(bytes: ByteArray, formatHint: String? = null): List<SubtitleCue> =
        parse(decodeBytes(bytes), formatHint)

    fun parse(content: String, formatHint: String? = null): List<SubtitleCue> {
        val normalized = content.removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace("\r", "\n")
            .trim()
        if (normalized.isEmpty()) return emptyList()

        val format = detectFormat(normalized, formatHint)
        return when (format) {
            "ass", "ssa" -> parseAss(normalized)
            "vtt" -> parseVtt(normalized)
            else -> parseSrt(normalized)
        }
    }

    private fun detectFormat(content: String, hint: String?): String {
        val head = content.take(512)
        if (head.startsWith("WEBVTT", ignoreCase = true)) return "vtt"
        if (head.contains("[Script Info]", ignoreCase = true) ||
            head.contains("Dialogue:", ignoreCase = true)
        ) {
            return "ass"
        }
        val cleanHint = hint?.lowercase()?.trim()
        if (cleanHint in setOf("srt", "vtt", "ass", "ssa")) return cleanHint!!
        return "srt"
    }

    private fun parseSrt(content: String): List<SubtitleCue> {
        val blocks = content.split(Regex("\n\\s*\n+"))
        val cues = ArrayList<SubtitleCue>(blocks.size)
        var autoIdx = 1

        for (block in blocks) {
            val lines = block.lines().map { it.trimEnd() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue

            val arrowLineIdx = lines.indexOfFirst { it.contains("-->") }
            if (arrowLineIdx < 0) continue

            val times = parseTimingLine(lines[arrowLineIdx]) ?: continue
            val textLines = lines.drop(arrowLineIdx + 1)
            val cleanedText = cleanCueText(textLines.joinToString("\n"))
            if (cleanedText.isBlank()) continue

            cues.add(
                SubtitleCue(
                    index = autoIdx++,
                    startMs = times.first,
                    endMs = times.second,
                    text = cleanedText
                )
            )
        }
        return sortAndReindex(cues)
    }

    private fun parseVtt(content: String): List<SubtitleCue> {
        val blocks = content.split(Regex("\n\\s*\n+"))
        val cues = ArrayList<SubtitleCue>(blocks.size)
        var autoIdx = 1

        for (block in blocks) {
            val lines = block.lines().map { it.trimEnd() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            val first = lines.first().trim()
            if (first.startsWith("WEBVTT", ignoreCase = true) ||
                first.startsWith("NOTE", ignoreCase = true) ||
                first.startsWith("STYLE", ignoreCase = true)
            ) {
                continue
            }

            val arrowLineIdx = lines.indexOfFirst { it.contains("-->") }
            if (arrowLineIdx < 0) continue

            val times = parseTimingLine(lines[arrowLineIdx]) ?: continue
            val textLines = lines.drop(arrowLineIdx + 1)
            val cleanedText = cleanCueText(textLines.joinToString("\n"))
            if (cleanedText.isBlank()) continue

            cues.add(
                SubtitleCue(
                    index = autoIdx++,
                    startMs = times.first,
                    endMs = times.second,
                    text = cleanedText
                )
            )
        }
        return sortAndReindex(cues)
    }

    private fun parseAss(content: String): List<SubtitleCue> {
        data class RawAssCue(
            val cue: SubtitleCue,
            val isOverlayOrSign: Boolean
        )
        val rawCues = ArrayList<RawAssCue>()
        var formatFields: List<String>? = null
        var inEvents = false
        var autoIdx = 1

        for (rawLine in content.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith(";")) continue
            if (line.startsWith("[")) {
                inEvents = line.equals("[Events]", ignoreCase = true)
                continue
            }
            if (!inEvents && !line.startsWith("Dialogue:", ignoreCase = true)) continue

            if (line.startsWith("Format:", ignoreCase = true)) {
                formatFields = line.substringAfter(":")
                    .split(",")
                    .map { it.trim().lowercase() }
                continue
            }

            if (line.startsWith("Dialogue:", ignoreCase = true)) {
                val payload = line.substringAfter(":").trimStart()
                val fields = formatFields ?: listOf(
                    "layer", "start", "end", "style", "name",
                    "marginl", "marginr", "marginv", "effect", "text"
                )
                val parts = payload.split(",", limit = fields.size)
                if (parts.size < fields.size) continue

                val startIdx = fields.indexOf("start").takeIf { it >= 0 } ?: 1
                val endIdx = fields.indexOf("end").takeIf { it >= 0 } ?: 2
                val styleIdx = fields.indexOf("style").takeIf { it >= 0 } ?: 3
                val effectIdx = fields.indexOf("effect").takeIf { it >= 0 } ?: 8
                val textIdx = fields.indexOf("text").takeIf { it >= 0 } ?: (fields.size - 1)

                val styleVal = parts.getOrNull(styleIdx)?.trim().orEmpty()
                val effectVal = parts.getOrNull(effectIdx)?.trim().orEmpty()
                val isHardNonDialogue = (effectVal.isNotEmpty() &&
                    Regex("""(banner|scroll|logo|watermark|credit|shape|drawing|vector|staff)""", RegexOption.IGNORE_CASE).containsMatchIn(effectVal)) ||
                    (styleVal.isNotEmpty() &&
                        Regex("""(banner|scroll|logo|watermark|credit|shape|drawing|vector|staff)""", RegexOption.IGNORE_CASE).containsMatchIn(styleVal))
                if (isHardNonDialogue) {
                    continue
                }

                val startMs = parseTimestampMs(parts[startIdx].trim()) ?: continue
                val endMs = parseTimestampMs(parts[endIdx].trim()) ?: continue
                if (endMs <= startMs) continue

                val rawField = parts[textIdx]
                // Drop pure vector drawing layers or fully transparent invisible layers (\alpha&HFF&)
                if (rawField.contains("\\alpha&HFF&", ignoreCase = true) ||
                    rawField.contains("\\1a&HFF&", ignoreCase = true)
                ) {
                    continue
                }

                val isPositionedOverlay = ASS_POSITIONED_OVERLAY_REGEX.containsMatchIn(rawField) ||
                    (styleVal.isNotEmpty() && NON_DIALOGUE_STYLE_OR_EFFECT_REGEX.containsMatchIn(styleVal)) ||
                    (effectVal.isNotEmpty() && NON_DIALOGUE_STYLE_OR_EFFECT_REGEX.containsMatchIn(effectVal))

                val withoutVectorBlocks = rawField.replace(ASS_DRAWING_BLOCK_REGEX, "")
                val rawText = withoutVectorBlocks
                    .replace("\\N", "\n")
                    .replace("\\n", "\n")
                    .replace("\\h", " ")
                val cleaned = cleanCueText(rawText)
                if (cleaned.isBlank()) continue

                rawCues.add(
                    RawAssCue(
                        cue = SubtitleCue(
                            index = autoIdx++,
                            startMs = startMs,
                            endMs = endMs,
                            text = cleaned
                        ),
                        isOverlayOrSign = isPositionedOverlay
                    )
                )
            }
        }
        val dialogueOnly = rawCues.filterNot { it.isOverlayOrSign }
        // Strip top-screen signs/translator notes/positioned overlays when normal dialogue makes up >= 55% of the track
        // (eliminates chaotic 3-4 line stacking while never breaking files that put \pos on every line!)
        val chosen = if (dialogueOnly.size >= 10 && dialogueOnly.size * 100 >= rawCues.size * 55) {
            dialogueOnly.map { it.cue }
        } else {
            rawCues.map { it.cue }
        }
        return sortAndReindex(chosen)
    }

    private fun sortAndReindex(cues: List<SubtitleCue>): List<SubtitleCue> {
        if (cues.size <= 1) return cues
        return cues
            .sortedWith(compareBy<SubtitleCue> { it.startMs }.thenBy { it.endMs })
            .mapIndexed { idx, cue -> cue.copy(index = idx + 1) }
    }

    private fun parseTimingLine(line: String): Pair<Long, Long>? {
        val parts = line.split("-->")
        if (parts.size < 2) return null
        val startStr = parts[0].trim().split(Regex("\\s+")).firstOrNull() ?: return null
        val endStr = parts[1].trim().split(Regex("\\s+")).firstOrNull() ?: return null
        val startMs = parseTimestampMs(startStr) ?: return null
        val endMs = parseTimestampMs(endStr) ?: return null
        if (endMs <= startMs) return null
        return startMs to endMs
    }

    internal fun parseTimestampMs(raw: String): Long? {
        val clean = raw.trim().replace(',', '.')
        val segments = clean.split(':')
        return when (segments.size) {
            3 -> {
                val h = segments[0].toLongOrNull() ?: return null
                val m = segments[1].toLongOrNull() ?: return null
                val secMs = parseSecondsAndMillis(segments[2]) ?: return null
                (h * 3600L + m * 60L) * 1000L + secMs
            }
            2 -> {
                val m = segments[0].toLongOrNull() ?: return null
                val secMs = parseSecondsAndMillis(segments[1]) ?: return null
                m * 60L * 1000L + secMs
            }
            else -> null
        }
    }

    private fun parseSecondsAndMillis(secPart: String): Long? {
        val dot = secPart.indexOf('.')
        return if (dot < 0) {
            val s = secPart.toLongOrNull() ?: return null
            s * 1000L
        } else {
            val s = secPart.substring(0, dot).toLongOrNull() ?: return null
            val frac = secPart.substring(dot + 1)
            val ms = when {
                frac.isEmpty() -> 0L
                frac.length == 1 -> (frac.toLongOrNull() ?: return null) * 100L
                frac.length == 2 -> (frac.toLongOrNull() ?: return null) * 10L
                else -> frac.take(3).toLongOrNull() ?: return null
            }
            s * 1000L + ms
        }
    }

    private fun cleanCueText(raw: String): String {
        return raw
            .replace(ASS_DRAWING_BLOCK_REGEX, "")
            .replace("\\N", "\n")
            .replace("\\n", "\n")
            .replace("\\h", " ")
            .replace(HTML_BR_REGEX, "\n")
            .replace(ASS_OVERRIDE_REGEX, "")
            .replace(HTML_TAG_REGEX, "")
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !ASS_VECTOR_PATH_LINE_REGEX.matches(it) }
            .joinToString("\n")
    }

    private fun tryDecodeStrict(bytes: ByteArray, charset: Charset): String? {
        return runCatching {
            val decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        }.getOrNull()
    }

    private fun scoreChineseReadability(text: String, preferTraditional: Boolean): Int {
        // Common Simplified vs Traditional cues to break ties when both GB18030 and Big5 decode without errors
        val simplifiedCommon = "的一是不了我在人有这你他们来到说要去就好欢界电"
        val traditionalCommon = "的一是不了我在人有這你他們來到說要去就好歡界電測試繁體影"
        val targetSet = if (preferTraditional) traditionalCommon else simplifiedCommon

        var score = 0
        val limit = text.length.coerceAtMost(2000)
        for (i in 0 until limit) {
            val ch = text[i]
            if (ch in targetSet) score += 3
            if (ch in '\u4E00'..'\u9FFF') score += 1
            if (ch in '\uE000'..'\uF8FF') score -= 10 // Private Use Area indicates wrong charset
        }
        return score
    }
}
