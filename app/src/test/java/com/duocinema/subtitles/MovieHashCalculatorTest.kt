package com.duocinema.subtitles

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MovieHashCalculatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `computes exact 64-bit little endian OpenSubtitles hash from byte chunks`() {
        val fileSize = 128L * 1024L // 128 KB
        val first = ByteArray(65536)
        val last = ByteArray(65536)

        // Put 1L in first chunk at offset 0 (little-endian), and 2L in last chunk at offset 0
        ByteBuffer.wrap(first).order(ByteOrder.LITTLE_ENDIAN).putLong(0, 1L)
        ByteBuffer.wrap(last).order(ByteOrder.LITTLE_ENDIAN).putLong(0, 2L)

        // Expected hash = fileSize + 1 + 2 = 131075 = 0x0000000000020003
        val hash = MovieHashCalculator.computeHash(fileSize, first, last)
        assertEquals("0000000000020003", hash)
    }

    @Test
    fun `handles unsigned 64-bit wraparound cleanly`() {
        val fileSize = 200_000L
        val first = ByteArray(65536)
        val last = ByteArray(65536)

        ByteBuffer.wrap(first).order(ByteOrder.LITTLE_ENDIAN).putLong(0, -1L) // 0xFFFFFFFFFFFFFFFF
        ByteBuffer.wrap(last).order(ByteOrder.LITTLE_ENDIAN).putLong(0, 5L)

        // Wrapping addition: 200_000 + (-1) + 5 = 200_004 = 0x0000000000030d44
        val hash = MovieHashCalculator.computeHash(fileSize, first, last)
        assertEquals("0000000000030d44", hash)
    }

    @Test
    fun `computes hash from file larger than 128KB matching byte array version`() {
        val file = tempFolder.newFile("sample.mkv")
        val content = ByteArray(150_000) { idx -> ((idx * 31) and 0xFF).toByte() }
        file.writeBytes(content)

        val first = content.copyOfRange(0, 65536)
        val last = content.copyOfRange(content.size - 65536, content.size)
        val expected = MovieHashCalculator.computeHash(content.size.toLong(), first, last)

        assertEquals(expected, MovieHashCalculator.computeHash(file))
    }

    @Test
    fun `handles files smaller than 64KB without throwing`() {
        val file = tempFolder.newFile("tiny.mkv")
        val content = ByteArray(1024) { 0x01 }
        file.writeBytes(content)

        val hash = MovieHashCalculator.computeHash(file)
        assertEquals(16, hash.length)
    }
}
