package com.duocinema.subtitles

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * Computes the exact 64-bit OpenSubtitles movie hash:
 * hash = fileSize + sum64(first 64KB, little-endian) + sum64(last 64KB, little-endian)
 */
object MovieHashCalculator {

    const val HASH_CHUNK_SIZE = 65536

    fun computeHash(fileSize: Long, first64Kb: ByteArray, last64Kb: ByteArray): String {
        val hash = fileSize + sum64LittleEndian(first64Kb) + sum64LittleEndian(last64Kb)
        return "%016x".format(hash)
    }

    fun computeHash(file: File): String {
        val fileSize = file.length()
        val chunkSize = min(HASH_CHUNK_SIZE.toLong(), fileSize).toInt()
        val first = ByteArray(chunkSize)
        val last = ByteArray(chunkSize)

        RandomAccessFile(file, "r").use { raf ->
            raf.seek(0L)
            raf.readFully(first)
            val tailOffset = (fileSize - chunkSize).coerceAtLeast(0L)
            raf.seek(tailOffset)
            raf.readFully(last)
        }
        return computeHash(fileSize, first, last)
    }

    fun computeHash(
        fileSize: Long,
        readRange: (offset: Long, length: Int) -> ByteArray?
    ): String? {
        if (fileSize <= 0L) return null
        val chunkSize = min(HASH_CHUNK_SIZE.toLong(), fileSize).toInt()
        val first = readRange(0L, chunkSize) ?: return null
        val tailOffset = (fileSize - chunkSize).coerceAtLeast(0L)
        val last = readRange(tailOffset, chunkSize) ?: return null
        return computeHash(fileSize, first, last)
    }

    private fun sum64LittleEndian(bytes: ByteArray): Long {
        val alignedSize = (bytes.size / 8) * 8
        var sum = 0L
        val buffer = ByteBuffer.wrap(bytes, 0, alignedSize).order(ByteOrder.LITTLE_ENDIAN)
        while (buffer.hasRemaining()) {
            sum += buffer.long
        }
        // Handle trailing <8 bytes if file was smaller than 64KB and not a multiple of 8
        val rem = bytes.size - alignedSize
        if (rem > 0) {
            var tailVal = 0L
            for (i in 0 until rem) {
                tailVal = tailVal or ((bytes[alignedSize + i].toLong() and 0xFFL) shl (i * 8))
            }
            sum += tailVal
        }
        return sum
    }
}
