package com.duocinema.torrent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpRangeParserTest {

    @Test
    fun `missing or blank range header returns FullContent`() {
        assertEquals(RangeParseResult.FullContent, HttpRangeParser.parse(null, 1000L))
        assertEquals(RangeParseResult.FullContent, HttpRangeParser.parse("   ", 1000L))
    }

    @Test
    fun `open ended range parses to end of file`() {
        val result = HttpRangeParser.parse("bytes=100-", 1000L)
        assertEquals(RangeParseResult.SingleRange(100L, 999L), result)
    }

    @Test
    fun `closed range clamps end to file size minus one`() {
        val result = HttpRangeParser.parse("bytes=0-5000", 1000L)
        assertEquals(RangeParseResult.SingleRange(0L, 999L), result)
    }

    @Test
    fun `exact closed range parses inclusive bounds`() {
        val result = HttpRangeParser.parse("bytes=250-499", 1000L)
        assertEquals(RangeParseResult.SingleRange(250L, 499L), result)
    }

    @Test
    fun `suffix byte range parses last N bytes`() {
        val result = HttpRangeParser.parse("bytes=-200", 1000L)
        assertEquals(RangeParseResult.SingleRange(800L, 999L), result)
    }

    @Test
    fun `suffix byte range larger than file clamps to zero`() {
        val result = HttpRangeParser.parse("bytes=-5000", 1000L)
        assertEquals(RangeParseResult.SingleRange(0L, 999L), result)
    }

    @Test
    fun `invalid or out of bounds ranges return Unsatisfiable`() {
        assertEquals(RangeParseResult.Unsatisfiable, HttpRangeParser.parse("bytes=1000-", 1000L))
        assertEquals(RangeParseResult.Unsatisfiable, HttpRangeParser.parse("bytes=500-200", 1000L))
        assertEquals(RangeParseResult.Unsatisfiable, HttpRangeParser.parse("bytes=-0", 1000L))
        assertEquals(RangeParseResult.Unsatisfiable, HttpRangeParser.parse("items=0-10", 1000L))
        assertEquals(RangeParseResult.Unsatisfiable, HttpRangeParser.parse("bytes=abc-def", 1000L))
        assertEquals(RangeParseResult.Unsatisfiable, HttpRangeParser.parse("bytes=0-10", 0L))
    }

    @Test
    fun `allowed endpoint check rejects path traversal and arbitrary paths`() {
        assertTrue(HttpRangeParser.isAllowedMediaPath("/stream"))
        assertTrue(HttpRangeParser.isAllowedMediaPath("/subs/dual.srt"))
        assertTrue(HttpRangeParser.isAllowedMediaPath("/subs/en.srt"))
        assertTrue(HttpRangeParser.isAllowedMediaPath("/subs/zh.srt"))
        assertTrue(HttpRangeParser.isAllowedMediaPath("/tv"))
        assertTrue(HttpRangeParser.isAllowedMediaPath("/companion/state"))

        assertFalse(HttpRangeParser.isAllowedMediaPath("/../../etc/passwd"))
        assertFalse(HttpRangeParser.isAllowedMediaPath("/file?path=/data/local"))
        assertFalse(HttpRangeParser.isAllowedMediaPath("/stream/../../secret"))
    }
}
