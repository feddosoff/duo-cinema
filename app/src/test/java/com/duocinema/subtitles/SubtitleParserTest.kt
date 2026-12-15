package com.duocinema.subtitles

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset

class SubtitleParserTest {

    @Test
    fun `parses standard SRT with html tags and multiline cues`() {
        val srt = """
            1
            00:00:01,500 --> 00:00:04,250
            <i>Hello</i>, world!
            Second line.

            2
            00:01:05,000 --> 00:01:08,100
            Goodbye!
        """.trimIndent()

        val cues = SubtitleParser.parse(srt, "srt")
        assertEquals(2, cues.size)
        assertEquals(1500L, cues[0].startMs)
        assertEquals(4250L, cues[0].endMs)
        assertEquals("Hello, world!\nSecond line.", cues[0].text)
        assertEquals(65000L, cues[1].startMs)
        assertEquals(68100L, cues[1].endMs)
        assertEquals("Goodbye!", cues[1].text)
    }

    @Test
    fun `parses WebVTT with header, cue settings and short timestamps`() {
        val vtt = """
            WEBVTT
            Kind: captions
            Language: en

            00:10.500 --> 00:13.000 align:start position:0%
            <c.yellow>Short timestamp cue</c>

            01:00:00.250 --> 01:00:02.750
            Long timestamp cue
        """.trimIndent()

        val cues = SubtitleParser.parse(vtt, "vtt")
        assertEquals(2, cues.size)
        assertEquals(10500L, cues[0].startMs)
        assertEquals(13000L, cues[0].endMs)
        assertEquals("Short timestamp cue", cues[0].text)
        assertEquals(3600250L, cues[1].startMs)
        assertEquals(3602750L, cues[1].endMs)
    }

    @Test
    fun `parses ASS dialogue lines and strips override tags`() {
        val ass = """
            [Script Info]
            Title: Test
            ScriptType: v4.00+

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:02.50,0:00:05.75,Default,,0,0,0,,{\an8\i1}First line\NSecond line
            Dialogue: 0,0:00:06.00,0:00:08.00,Default,,0,0,0,,Simple, with comma
        """.trimIndent()

        val cues = SubtitleParser.parse(ass, "ass")
        assertEquals(2, cues.size)
        assertEquals(2500L, cues[0].startMs)
        assertEquals(5750L, cues[0].endMs)
        assertEquals("First line\nSecond line", cues[0].text)
        assertEquals("Simple, with comma", cues[1].text)
    }

    @Test
    fun `decodes UTF-8 BOM, UTF-16LE BOM, GB18030 and Big5 Chinese subtitles`() {
        val chineseSrt = "1\n00:00:01,000 --> 00:00:03,000\n你好世界，欢迎来到影院！\n"
        val tradSrt = "1\n00:00:01,000 --> 00:00:03,000\n歡迎來到電影院，測試繁體字幕。\n"

        // UTF-8 with BOM
        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            chineseSrt.toByteArray(Charsets.UTF_8)
        assertEquals("你好世界，欢迎来到影院！", SubtitleParser.parse(utf8Bom).first().text)

        // UTF-16LE with BOM
        val utf16LeBom = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            chineseSrt.toByteArray(Charsets.UTF_16LE)
        assertEquals("你好世界，欢迎来到影院！", SubtitleParser.parse(utf16LeBom).first().text)

        // GB18030 / GBK (no BOM)
        val gbBytes = chineseSrt.toByteArray(Charset.forName("GB18030"))
        val gbCues = SubtitleParser.parse(gbBytes)
        assertTrue(gbCues.isNotEmpty())
        assertEquals("你好世界，欢迎来到影院！", gbCues.first().text)

        // Big5 (Traditional Chinese, no BOM)
        val big5Bytes = tradSrt.toByteArray(Charset.forName("Big5"))
        val big5Cues = SubtitleParser.parse(big5Bytes)
        assertTrue(big5Cues.isNotEmpty())
        assertEquals("歡迎來到電影院，測試繁體字幕。", big5Cues.first().text)
    }

    @Test
    fun `strips ASS vector Bezier drawing paths and banner effects cleanly`() {
        val ass = """
            [Script Info]
            ScriptType: v4.00+

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:05.00,Default,,0,0,0,,{\p1}m 211 -8 b 217 -6 217 -4 217 -2 l 217 24 b 217 26 217 29 211 31{\p0}
            Dialogue: 0,0:00:01.00,0:00:05.00,Logo,,0,0,0,,{\p1}m 50 0 l 179 0 b 208 0 229 21 229 50
            Dialogue: 0,0:01:00.00,0:01:20.00,Default,,0,0,0,Banner;28;0;0,本字幕由CSEG提取组分享
            Dialogue: 0,0:02:21.48,0:02:24.14,Default,,0,0,0,,我叫安娜·特洛耶\N{\fn微软雅黑\fs14}I'm Anna Troyev.
        """.trimIndent()

        val cues = SubtitleParser.parse(ass, "ass")
        assertEquals(1, cues.size)
        assertEquals("我叫安娜·特洛耶\nI'm Anna Troyev.", cues[0].text)
    }

    @Test
    fun `parseSrt sorts out-of-order ASS-converted SRT blocks chronologically`() {
        val unsortedSrt = """
            1
            01:32:01,001 --> 01:32:23,000
            Late note

            2
            00:02:32,900 --> 00:02:34,160
            抬手\NArms up.

            3
            00:02:42,860 --> 00:02:45,170
            I trust we won't go through this every day.
        """.trimIndent()

        val cues = SubtitleParser.parse(unsortedSrt, "srt")
        assertEquals(3, cues.size)
        assertEquals(152_900L, cues[0].startMs)
        assertEquals("抬手\nArms up.", cues[0].text)
        assertEquals(162_860L, cues[1].startMs)
        assertEquals(5_521_001L, cues[2].startMs)
    }
}
