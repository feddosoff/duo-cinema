package com.duocinema.domain.model

import com.duocinema.player.AudioTrackCandidate
import com.duocinema.player.AudioTrackSelector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SupportedLanguagesTest {

    @Test
    fun `registry exposes 20 distinct world languages with valid codes`() {
        assertEquals(20, SupportedLanguages.ALL.size)
        assertEquals(20, SupportedLanguages.ALL.map { it.code }.toSet().size)
        assertTrue(SupportedLanguages.ALL.all { it.openSubtitlesIds.isNotEmpty() })
    }

    @Test
    fun `normalizes ISO-639-2, regional tags, and legacy aliases`() {
        assertEquals("zh", SupportedLanguages.normalize("zh-CN"))
        assertEquals("zh", SupportedLanguages.normalize("chi"))
        assertEquals("zh", SupportedLanguages.normalize("zho"))
        assertEquals("ru", SupportedLanguages.normalize("rus"))
        assertEquals("es", SupportedLanguages.normalize("es-419"))
        assertEquals("pt", SupportedLanguages.normalize("pt-BR"))
        assertEquals("he", SupportedLanguages.normalize("iw"))
        assertEquals("id", SupportedLanguages.normalize("in"))
        assertEquals("ja", SupportedLanguages.normalize("jpn"))
    }

    @Test
    fun `identifies RTL and CJK languages accurately`() {
        assertTrue(SupportedLanguages.isRtl("ar"))
        assertTrue(SupportedLanguages.isRtl("he"))
        assertFalse(SupportedLanguages.isRtl("en"))
        assertFalse(SupportedLanguages.isRtl("ru"))

        assertTrue(SupportedLanguages.isCjk("zh"))
        assertTrue(SupportedLanguages.isCjk("ja"))
        assertTrue(SupportedLanguages.isCjk("ko"))
        assertFalse(SupportedLanguages.isCjk("es"))
    }

    @Test
    fun `flexible audio selector picks user preferred dubbed language or falls back to original`() {
        val tracks = listOf(
            AudioTrackCandidate(
                id = "0:0", groupIndex = 0, trackIndex = 0, language = "en",
                label = "English Original", codec = "AAC", channels = 6,
                isDefaultFlag = true, isMainRole = true, isDubRole = false
            ),
            AudioTrackCandidate(
                id = "1:0", groupIndex = 1, trackIndex = 0, language = "ru",
                label = "Russian Dub", codec = "AC3", channels = 6,
                isDefaultFlag = false, isMainRole = false, isDubRole = true
            ),
            AudioTrackCandidate(
                id = "2:0", groupIndex = 2, trackIndex = 0, language = "es",
                label = "Spanish", codec = "AAC", channels = 2,
                isDefaultFlag = false, isMainRole = false, isDubRole = true
            )
        )

        val pickedRu = AudioTrackSelector.pickBestTrackForLanguage(tracks, "ru")
        assertEquals("1:0", pickedRu?.id)

        val pickedEs = AudioTrackSelector.pickBestTrackForLanguage(tracks, "es")
        assertEquals("2:0", pickedEs?.id)

        val pickedOrig = AudioTrackSelector.pickBestTrackForLanguage(tracks, SupportedLanguages.AUDIO_ORIGINAL)
        assertEquals("0:0", pickedOrig?.id)

        // When preferred language (Japanese) is absent, falls back cleanly to Original
        val pickedFallback = AudioTrackSelector.pickBestTrackForLanguage(tracks, "ja")
        assertEquals("0:0", pickedFallback?.id)
    }
}
