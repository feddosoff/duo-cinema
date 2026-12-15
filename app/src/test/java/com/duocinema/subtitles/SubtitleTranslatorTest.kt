package com.duocinema.subtitles

import com.duocinema.domain.model.SubtitleCue
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class SubtitleTranslatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `translates cues using custom batch transport and caches result to disk`() = runTest {
        var remoteCalls = 0
        val translator = SubtitleTranslator(
            cacheDir = tempFolder.newFolder("sub_cache"),
            batchTranslateFn = { texts, _, _ ->
                remoteCalls++
                texts.map { "译:$it" }
            }
        )

        val cues = listOf(
            SubtitleCue(1, 1000L, 2500L, "Hello"),
            SubtitleCue(2, 3000L, 4500L, "World")
        )

        val first = translator.translateCues(cues, sourceLang = "en", targetLang = "zh", cacheKey = "movie_1")
        assertEquals(2, first.size)
        assertEquals("译:Hello", first[0].text)
        assertEquals(1000L, first[0].startMs)
        assertEquals(1, remoteCalls)

        // Second call with same cacheKey should hit disk cache without invoking remote batch
        val second = translator.translateCues(cues, sourceLang = "en", targetLang = "zh", cacheKey = "movie_1")
        assertEquals(first, second)
        assertEquals(1, remoteCalls)
    }

    @Test
    fun `preserves original cue text when translation fails gracefully`() = runTest {
        val translator = SubtitleTranslator(
            cacheDir = tempFolder.newFolder("sub_cache_err"),
            batchTranslateFn = { _, _, _ -> throw RuntimeException("network offline") }
        )

        val cues = listOf(SubtitleCue(1, 500L, 1500L, "Fallback text"))
        val result = translator.translateCues(cues, sourceLang = "en", targetLang = "zh", cacheKey = "err_1")
        assertTrue(result.size == 1)
        assertEquals("Fallback text", result.first().text)
    }

    @Test
    fun `splits batches when encoded query length exceeds 1500 chars`() = runTest {
        val batchSizes = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val translator = SubtitleTranslator(
            cacheDir = tempFolder.newFolder("sub_cache_split"),
            batchTranslateFn = { texts, _, _ ->
                batchSizes.add(texts.size)
                val joined = texts.joinToString(SubtitleTranslator.BATCH_SEPARATOR)
                val encodedLen = URLEncoder.encode(joined, StandardCharsets.UTF_8.name()).length
                assertTrue("Batch encoded length $encodedLen exceeded limit", encodedLen <= SubtitleTranslator.MAX_ENCODED_QUERY_LENGTH)
                texts.map { "译:$it" }
            }
        )

        val longLine = "A".repeat(250)
        val cues = (1..10).map { i ->
            SubtitleCue(i, i * 1000L, i * 1000L + 500L, "$longLine-$i")
        }

        val translated = translator.translateCues(cues, sourceLang = "en", targetLang = "zh", cacheKey = "split_1")
        assertEquals(10, translated.size)
        assertTrue("Expected multiple batches, got $batchSizes", batchSizes.size > 1)
        assertEquals(10, batchSizes.sum())
    }
}
