package com.duocinema.player

import com.duocinema.data.AudioPriority
import com.duocinema.domain.model.SubtitleCue
import com.duocinema.ui.CinemaViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CinemaPlayerLogicTest {

    private fun track(
        id: String,
        groupIndex: Int,
        language: String?,
        label: String? = null,
        isDub: Boolean = false,
        isMain: Boolean = false,
        isDefault: Boolean = false
    ) = AudioTrackCandidate(
        id = id,
        groupIndex = groupIndex,
        trackIndex = 0,
        language = language,
        label = label,
        codec = "aac",
        channels = 2,
        isDefaultFlag = isDefault,
        isMainRole = isMain,
        isDubRole = isDub
    )

    @Test
    fun `pickBestOriginalTrack skips Russian dub and selects English original`() {
        val tracks = listOf(
            track("ru_dub", groupIndex = 0, language = "rus", label = "Дубляж", isDefault = true),
            track("en_orig", groupIndex = 1, language = "eng", label = "Original")
        )
        val picked = AudioTrackSelector.pickBestOriginalTrack(tracks, AudioPriority.ORIGINAL)
        assertEquals("en_orig", picked?.id)
    }

    @Test
    fun `pickBestOriginalTrack selects first non-rus track when language is unspecified`() {
        val tracks = listOf(
            track("ru_track", groupIndex = 0, language = "ru", label = "Русский", isDefault = true),
            track("und_orig", groupIndex = 1, language = "und", label = "Track 2")
        )
        val picked = AudioTrackSelector.pickBestOriginalTrack(tracks, AudioPriority.ORIGINAL)
        assertEquals("und_orig", picked?.id)
    }

    @Test
    fun `pickBestOriginalTrack respects Chinese priority when requested`() {
        val tracks = listOf(
            track("en", groupIndex = 0, language = "en"),
            track("zh", groupIndex = 1, language = "zh-CN")
        )
        val picked = AudioTrackSelector.pickBestOriginalTrack(tracks, AudioPriority.CHINESE)
        assertEquals("zh", picked?.id)
    }

    @Test
    fun `findActiveCueText applies positive and negative subtitle offset accurately`() {
        val cues = listOf(
            SubtitleCue(1, 5_000L, 7_000L, "Hello"),
            SubtitleCue(2, 10_000L, 12_000L, "你好")
        )

        // No offset
        assertEquals("Hello", AudioTrackSelector.findActiveCueText(cues, 5_500L, 0L))
        assertNull(AudioTrackSelector.findActiveCueText(cues, 8_000L, 0L))

        // Positive offset (+500ms delays subtitles so 5000ms cue shows at 5500ms, not at 5100ms)
        assertNull(AudioTrackSelector.findActiveCueText(cues, 5_100L, 500L))
        assertEquals("Hello", AudioTrackSelector.findActiveCueText(cues, 5_500L, 500L))

        // Negative offset (-200ms advances subtitles so 10000ms cue shows at 9800ms)
        assertEquals("你好", AudioTrackSelector.findActiveCueText(cues, 9_800L, -200L))
    }

    @Test
    fun `mimeToSubtitleFormat maps ass ssa vtt and defaults to srt`() {
        assertEquals("ass", AudioTrackSelector.mimeToSubtitleFormat("text/x-ssa"))
        assertEquals("ass", AudioTrackSelector.mimeToSubtitleFormat("text/x-ass"))
        assertEquals("vtt", AudioTrackSelector.mimeToSubtitleFormat("text/vtt"))
        assertEquals("srt", AudioTrackSelector.mimeToSubtitleFormat("application/x-subrip"))
    }

    @Test
    fun `findActiveCueText handles overlapping long banner cues and unsorted SRT inputs without skipping lines`() {
        val overlappingSorted = listOf(
            SubtitleCue(1, 60_000L, 150_000L, "♪ Background Song ♪"),
            SubtitleCue(2, 70_000L, 73_000L, "Line A"),
            SubtitleCue(3, 85_000L, 88_000L, "Line B"),
            SubtitleCue(4, 130_000L, 134_000L, "Line C"),
            SubtitleCue(5, 160_000L, 163_000L, "After Song")
        )
        assertEquals("♪ Background Song ♪\nLine B", AudioTrackSelector.findActiveCueText(overlappingSorted, 86_000L, 0L))
        assertEquals("♪ Background Song ♪\nLine C", AudioTrackSelector.findActiveCueText(overlappingSorted, 132_000L, 0L))
        assertEquals("After Song", AudioTrackSelector.findActiveCueText(overlappingSorted, 161_000L, 0L))

        // Unsorted raw list (e.g. direct caller passing ASS-to-SRT out-of-order blocks)
        val unsorted = listOf(
            SubtitleCue(1, 5_460_000L, 5_470_000L, "End credit at 1h31m"),
            SubtitleCue(2, 152_900L, 154_160L, "抬手 / Arms up.")
        )
        assertEquals("抬手 / Arms up.", AudioTrackSelector.findActiveCueText(unsorted, 153_500L, 0L))
    }

    @Test
    fun `VideoFpsDetector accurately distinguishes Matroska 1ms-quantized 23_976fps from PAL 25_000fps`() {
        val mkv23976 = VideoFpsDetector()
        var detected23976: Float? = null
        for (i in 0 until 48) {
            // Simulate a dropped frame around frame 19 and Matroska 1ms rounding (multiples of 1000 us)
            if (i == 19) continue
            val exactMs = kotlin.math.round(i * (1001.0 / 24.0)).toLong()
            val update = mkv23976.onFrameRendered(exactMs * 1_000L)
            if (update != null) detected23976 = update
        }
        assertEquals(24000f / 1001f, detected23976 ?: 0f, 0.01f)

        val pal25 = VideoFpsDetector()
        var detected25: Float? = null
        for (i in 0 until 20) {
            val update = pal25.onFrameRendered(i * 40_000L)
            if (update != null) detected25 = update
        }
        assertEquals(25.000f, detected25 ?: 0f, 0.01f)
    }

    @Test
    fun `formatAutoFpsCalibrationDetail never throws UnknownFormatConversionException when existing detail contains percent signs`() {
        val withPercentSpace = CinemaViewModel.formatAutoFpsCalibrationDetail(
            existingDetail = "Сдвиг -7500 мс, FPS×1.0000, точность 84%",
            subFps = 23.976,
            videoFps = 25.000f,
            analyticalRate = 0.95904
        )
        assertTrue(withPercentSpace.contains("84% • Авто-FPS 23.976→25.000 (×0.9590)"))

        val withPercentParen = CinemaViewModel.formatAutoFpsCalibrationDetail(
            existingDetail = "Подогнано по голосу актёров: +0 мс (8 реплик, 15с звука, 72%)",
            subFps = 25.000,
            videoFps = 23.976f,
            analyticalRate = 1.0427
        )
        assertTrue(withPercentParen.contains("72%) • Авто-FPS 25.000→23.976 (×1.0427)"))
    }
}
