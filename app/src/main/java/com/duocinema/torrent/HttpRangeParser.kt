package com.duocinema.torrent

sealed class RangeParseResult {
    data object FullContent : RangeParseResult()
    data class SingleRange(val start: Long, val endInclusive: Long) : RangeParseResult() {
        val contentLength: Long get() = endInclusive - start + 1L
    }
    data object Unsatisfiable : RangeParseResult()
}

object HttpRangeParser {

    private val ALLOWED_EXACT_PATHS = setOf(
        "/stream",
        "/subs/dual.srt",
        "/subs/en.srt",
        "/subs/zh.srt",
        "/tv",
        "/companion/state",
        "/companion/control"
    )

    fun parse(rangeHeader: String?, fileSize: Long): RangeParseResult {
        if (fileSize <= 0L) {
            return if (rangeHeader.isNullOrBlank()) RangeParseResult.FullContent else RangeParseResult.Unsatisfiable
        }
        if (rangeHeader.isNullOrBlank()) return RangeParseResult.FullContent

        val trimmed = rangeHeader.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) {
            return RangeParseResult.Unsatisfiable
        }

        val spec = trimmed.substringAfter("=").trim()
        // Reject multi-range or empty spec
        if (spec.isEmpty() || spec.contains(",")) {
            return RangeParseResult.Unsatisfiable
        }

        val dashIndex = spec.indexOf('-')
        if (dashIndex < 0) return RangeParseResult.Unsatisfiable

        val startPart = spec.substring(0, dashIndex).trim()
        val endPart = spec.substring(dashIndex + 1).trim()

        return if (startPart.isEmpty()) {
            // Suffix range: bytes=-500
            val suffixLen = endPart.toLongOrNull() ?: return RangeParseResult.Unsatisfiable
            if (suffixLen <= 0L) return RangeParseResult.Unsatisfiable
            val start = (fileSize - suffixLen).coerceAtLeast(0L)
            RangeParseResult.SingleRange(start, fileSize - 1L)
        } else {
            val start = startPart.toLongOrNull() ?: return RangeParseResult.Unsatisfiable
            if (start < 0L || start >= fileSize) return RangeParseResult.Unsatisfiable
            val end = if (endPart.isEmpty()) {
                fileSize - 1L
            } else {
                val parsedEnd = endPart.toLongOrNull() ?: return RangeParseResult.Unsatisfiable
                if (parsedEnd < start) return RangeParseResult.Unsatisfiable
                parsedEnd.coerceAtMost(fileSize - 1L)
            }
            RangeParseResult.SingleRange(start, end)
        }
    }

    /**
     * Strict allowlist check preventing path traversal and arbitrary file exposure.
     */
    fun isAllowedMediaPath(rawPath: String): Boolean {
        val cleanPath = rawPath.substringBefore('?').substringBefore('#')
        if (cleanPath.contains("..") || cleanPath.contains('\\')) return false
        return cleanPath in ALLOWED_EXACT_PATHS
    }
}
