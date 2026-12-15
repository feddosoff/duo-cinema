package com.duocinema.subtitles

import com.duocinema.domain.model.DualSubtitleFrame
import com.duocinema.domain.model.SubtitleCue

object DualSubtitleMerger {

    fun merge(
        enCues: List<SubtitleCue>,
        zhCues: List<SubtitleCue>
    ): List<DualSubtitleFrame> {
        if (enCues.isEmpty() && zhCues.isEmpty()) return emptyList()

        val sortedEn = enCues.filter { it.endMs > it.startMs }.sortedBy { it.startMs }
        val sortedZh = zhCues.filter { it.endMs > it.startMs }.sortedBy { it.startMs }

        val boundaries = sortedSetOf<Long>()
        for (c in sortedEn) {
            boundaries.add(c.startMs)
            boundaries.add(c.endMs)
        }
        for (c in sortedZh) {
            boundaries.add(c.startMs)
            boundaries.add(c.endMs)
        }

        val points = boundaries.toList()
        if (points.size < 2) return emptyList()

        val frames = ArrayList<DualSubtitleFrame>(points.size)
        var ePtr = 0
        var zPtr = 0

        for (i in 0 until points.size - 1) {
            val start = points[i]
            val end = points[i + 1]
            if (end - start < 10L) continue
            val mid = start + (end - start) / 2L

            while (ePtr < sortedEn.size && sortedEn[ePtr].endMs <= start && sortedEn[ePtr].startMs < start - 120_000L) {
                ePtr++
            }
            while (zPtr < sortedZh.size && sortedZh[zPtr].endMs <= start && sortedZh[zPtr].startMs < start - 120_000L) {
                zPtr++
            }

            var activeEnBuilder: StringBuilder? = null
            var ei = ePtr
            while (ei < sortedEn.size) {
                val c = sortedEn[ei]
                if (c.startMs > mid) break
                if (mid < c.endMs && c.text.isNotBlank()) {
                    if (activeEnBuilder == null) activeEnBuilder = StringBuilder(c.text)
                    else activeEnBuilder.append('\n').append(c.text)
                }
                ei++
            }

            var activeZhBuilder: StringBuilder? = null
            var zi = zPtr
            while (zi < sortedZh.size) {
                val c = sortedZh[zi]
                if (c.startMs > mid) break
                if (mid < c.endMs && c.text.isNotBlank()) {
                    if (activeZhBuilder == null) activeZhBuilder = StringBuilder(c.text)
                    else activeZhBuilder.append('\n').append(c.text)
                }
                zi++
            }

            val activeEn = activeEnBuilder?.toString()
            val activeZh = activeZhBuilder?.toString()
            if (activeEn == null && activeZh == null) continue

            val prev = frames.lastOrNull()
            if (prev != null &&
                prev.endMs == start &&
                prev.enText == activeEn &&
                prev.zhText == activeZh
            ) {
                frames[frames.lastIndex] = prev.copy(endMs = end)
            } else {
                frames.add(
                    DualSubtitleFrame(
                        startMs = start,
                        endMs = end,
                        enText = activeEn,
                        zhText = activeZh
                    )
                )
            }
        }
        return frames
    }

    fun exportDualSrt(frames: List<DualSubtitleFrame>): String {
        if (frames.isEmpty()) return ""
        return buildString {
            var idx = 1
            for (frame in frames) {
                val lines = listOfNotNull(frame.enText, frame.zhText)
                if (lines.isEmpty()) continue
                append(idx++)
                append('\n')
                append(formatSrtTime(frame.startMs))
                append(" --> ")
                append(formatSrtTime(frame.endMs))
                append('\n')
                append(lines.joinToString("\n"))
                append("\n\n")
            }
        }.trimEnd() + "\n"
    }

    fun exportSingleSrt(cues: List<SubtitleCue>): String {
        if (cues.isEmpty()) return ""
        return buildString {
            cues.forEachIndexed { idx, cue ->
                append(idx + 1)
                append('\n')
                append(formatSrtTime(cue.startMs))
                append(" --> ")
                append(formatSrtTime(cue.endMs))
                append('\n')
                append(cue.text)
                append("\n\n")
            }
        }.trimEnd() + "\n"
    }

    private fun formatSrtTime(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val hours = safe / 3_600_000L
        val minutes = (safe % 3_600_000L) / 60_000L
        val seconds = (safe % 60_000L) / 1_000L
        val millis = safe % 1_000L
        return "%02d:%02d:%02d,%03d".format(hours, minutes, seconds, millis)
    }
}
