package com.duocinema.subtitles

import com.duocinema.domain.model.DualSubtitleFrame
import com.duocinema.domain.model.SubtitleCue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DualSubtitleMergerTest {

    @Test
    fun `merges overlapping and disjoint EN and ZH cues into ordered timeline frames`() {
        val en = listOf(
            SubtitleCue(1, 1000L, 4000L, "Hello there"),
            SubtitleCue(2, 6000L, 8000L, "English only")
        )
        val zh = listOf(
            SubtitleCue(1, 1500L, 4500L, "你好呀"),
            SubtitleCue(2, 9000L, 11000L, "仅中文")
        )

        val frames = DualSubtitleMerger.merge(en, zh)

        // Expected segments:
        // 1000..1500 -> EN="Hello there", ZH=null
        // 1500..4000 -> EN="Hello there", ZH="你好呀"
        // 4000..4500 -> EN=null, ZH="你好呀"
        // 6000..8000 -> EN="English only", ZH=null
        // 9000..11000 -> EN=null, ZH="仅中文"
        assertEquals(5, frames.size)
        assertEquals(DualSubtitleFrame(1000L, 1500L, "Hello there", null), frames[0])
        assertEquals(DualSubtitleFrame(1500L, 4000L, "Hello there", "你好呀"), frames[1])
        assertEquals(DualSubtitleFrame(4000L, 4500L, null, "你好呀"), frames[2])
        assertEquals(DualSubtitleFrame(6000L, 8000L, "English only", null), frames[3])
        assertEquals(DualSubtitleFrame(9000L, 11000L, null, "仅中文"), frames[4])
    }

    @Test
    fun `exports valid dual SRT with EN on top and ZH below`() {
        val frames = listOf(
            DualSubtitleFrame(1250L, 3500L, "Good morning", "早上好"),
            DualSubtitleFrame(4000L, 5000L, null, "只有中文")
        )

        val srt = DualSubtitleMerger.exportDualSrt(frames)
        assertTrue(srt.contains("1\n00:00:01,250 --> 00:00:03,500\nGood morning\n早上好"))
        assertTrue(srt.contains("2\n00:00:04,000 --> 00:00:05,000\n只有中文"))

        // Round-trip parse check
        val parsed = SubtitleParser.parse(srt, "srt")
        assertEquals(2, parsed.size)
        assertEquals("Good morning\n早上好", parsed[0].text)
        assertEquals("只有中文", parsed[1].text)
    }

    @Test
    fun `handles empty inputs safely`() {
        assertTrue(DualSubtitleMerger.merge(emptyList(), emptyList()).isEmpty())
        assertEquals("", DualSubtitleMerger.exportDualSrt(emptyList()))
        val singleEn = listOf(SubtitleCue(1, 0L, 1000L, "Hi"))
        val frames = DualSubtitleMerger.merge(singleEn, emptyList())
        assertEquals(1, frames.size)
        assertNull(frames[0].zhText)
    }
}
