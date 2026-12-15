package com.duocinema.subtitles

import com.duocinema.domain.model.SubtitleCue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BilingualCueSplitterTest {

    @Test
    fun `splits Chinese-English bilingual fansub track into pure ZH and pure EN with zero drift and strips credits`() {
        val rawCues = buildList {
            add(SubtitleCue(1, 1000L, 4000L, "人人影视字幕组 翻译:张三 校对:李四 QQ群:123456"))
            for (i in 1..25) {
                val start = i * 5000L
                add(
                    SubtitleCue(
                        index = i + 1,
                        startMs = start,
                        endMs = start + 3000L,
                        text = "复仇者集结！第${i}句\nAvengers, assemble! Line $i"
                    )
                )
            }
        }

        val result = BilingualCueSplitter.splitOrCleanChineseTrack(rawCues)
        assertTrue(result.isBilingualSource)
        assertEquals(25, result.zhCues.size)
        assertEquals(25, result.enCues.size)
        assertEquals("复仇者集结！第1句", result.zhCues[0].text)
        assertEquals("Avengers, assemble! Line 1", result.enCues[0].text)
        assertEquals(result.zhCues[0].startMs, result.enCues[0].startMs)
        assertFalse(result.zhCues.any { it.text.contains("Avengers") })
    }

    @Test
    fun `strips space-separated Chinese fansub staff credits without colons like Orphan First Kill`() {
        assertTrue(BilingualCueSplitter.isFansubCreditOrWatermark("翻译  阿迟 本清闲"))
        assertTrue(BilingualCueSplitter.isFansubCreditOrWatermark("校对  大鹅不吃滑子菇"))
        assertTrue(BilingualCueSplitter.isFansubCreditOrWatermark("提取  小沈@CSEG克隆字幕提取组"))
        assertFalse(BilingualCueSplitter.isFansubCreditOrWatermark("我叫安娜·特洛耶 艺术心理治疗师"))
    }

    @Test
    fun `parses and splits SRT files containing literal ASS backslash-N bilingual lines cleanly`() {
        val srt = buildString {
            for (i in 1..22) {
                val totalSec = 120 + i * 4
                val endSec = totalSec + 2
                append("$i\n")
                append("00:%02d:%02d,479 --> 00:%02d:%02d,140\n".format(totalSec / 60, totalSec % 60, endSec / 60, endSec % 60))
                append("我叫安娜·特洛耶 第${i}句\\N{\\fn微软雅黑\\fs14}I'm Anna Troyev, line $i.\n\n")
            }
        }

        val parsed = SubtitleParser.parse(srt, "srt")
        val split = BilingualCueSplitter.splitOrCleanChineseTrack(parsed)

        assertTrue("Expected SRT with literal \\N to be recognized as bilingual!", split.isBilingualSource)
        assertEquals(22, split.zhCues.size)
        assertEquals(22, split.enCues.size)
        assertEquals("我叫安娜·特洛耶 第1句", split.zhCues[0].text)
        assertEquals("I'm Anna Troyev, line 1.", split.enCues[0].text)
        assertFalse(split.zhCues.any { it.text.contains("Anna") || it.text.contains("\\N") })
    }
}
