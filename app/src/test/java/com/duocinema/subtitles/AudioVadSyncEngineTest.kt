package com.duocinema.subtitles

import com.duocinema.domain.model.SubtitleCue
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class AudioVadSyncEngineTest {

    @Test
    fun `estimates accurate audio speech offset when subtitles lag or lead real movie dialogue`() {
        val cues = listOf(
            SubtitleCue(1, 2_000L, 4_800L, "Whatever it takes."),
            SubtitleCue(2, 7_500L, 11_200L, "We only get one shot at this."),
            SubtitleCue(3, 15_000L, 18_500L, "Do you trust me? I do."),
            SubtitleCue(4, 23_000L, 27_400L, "On your left!"),
            SubtitleCue(5, 31_500L, 35_000L, "I am Iron Man.")
        )

        val trueShiftMs = 4_200L
        val voiceBins = HashMap<Int, Float>()
        for (bin in 0 until 450) {
            val timeMs = bin * AudioVadSyncEngine.BIN_MS
            val isSpeaking = cues.any { cue ->
                timeMs in (cue.startMs + trueShiftMs)..(cue.endMs + trueShiftMs)
            }
            voiceBins[bin] = if (isSpeaking) 0.35f else 0.02f
        }

        val estimate = AudioVadSyncEngine.estimateOffsetAgainstAudio(voiceBins, cues)
        assertNotNull(estimate)
        assertTrue(
            "Expected offset near +4200ms, got ${estimate!!.offsetMs}ms",
            abs(estimate.offsetMs - trueShiftMs) <= 200L
        )
        assertTrue(estimate.confidence >= 0.30)
    }

    @Test
    fun `never false-locks during 2-minute musical intro with title cards before real dialogue begins`() {
        // Movie has title/location cards & SDH music cues during 00:00..02:00, and real dialogue starting at 02:21.5
        val cues = listOf(
            SubtitleCue(1, 50_980L, 57_940L, "孤儿怨\n首杀"),
            SubtitleCue(2, 68_540L, 75_400L, "爱沙尼亚 2007年"),
            SubtitleCue(3, 85_000L, 90_000L, "[ominous orchestral music]"),
            SubtitleCue(4, 95_000L, 99_000L, "♪ Dark winter wind ♪"),
            SubtitleCue(5, 141_480L, 144_140L, "I'm Anna Troyev, the art therapy instructor."),
            SubtitleCue(6, 163_900L, 165_160L, "Arms up."),
            SubtitleCue(7, 173_860L, 176_170L, "I trust we won't go through this every day."),
            SubtitleCue(8, 177_170L, 178_430L, "Anna?"),
            SubtitleCue(9, 180_130L, 183_090L, "Welcome, are you ready for your first day?"),
            SubtitleCue(10, 183_350L, 185_050L, "- I think so. - Please."),
            SubtitleCue(11, 186_880L, 191_270L, "- Do you live far? - Somewhat, but it's worth it.")
        )

        val introVoiceBins = HashMap<Int, Float>()
        // At t = 01:58 (1180 bins), orchestral music crescendos occur at 50s..115s, ZERO human dialogue yet!
        for (bin in 0 until 1180) {
            val sec = bin / 10.0
            val musicBurst = (sec in 48.0..58.0) || (sec in 72.0..81.0) || (sec in 95.0..112.0)
            introVoiceBins[bin] = if (musicBurst) 0.28f else 0.03f
        }

        val introEstimate = AudioVadSyncEngine.estimateOffsetAgainstAudio(introVoiceBins, cues)
        assertNull("Must NOT false-lock onto intro music before real dialogue cues play!", introEstimate)

        // Now advance playback to 03:20 (2000 bins), where real actors actually speak +3_400ms later than nominal cues!
        val trueBumperDelayMs = 3_400L
        val spokenCues = cues.drop(4)
        for (bin in 1180 until 2000) {
            val timeMs = bin * AudioVadSyncEngine.BIN_MS
            val isSpeaking = spokenCues.any { cue ->
                timeMs in (cue.startMs + trueBumperDelayMs)..(cue.endMs + trueBumperDelayMs)
            }
            introVoiceBins[bin] = if (isSpeaking) 0.42f else 0.025f
        }

        val dialogueEstimate = AudioVadSyncEngine.estimateOffsetAgainstAudio(introVoiceBins, cues)
        assertNotNull("Expected clean lock once real dialogue scene plays", dialogueEstimate)
        assertTrue(
            "Expected +3400ms bumper offset, got ${dialogueEstimate!!.offsetMs}ms",
            abs(dialogueEstimate.offsetMs - trueBumperDelayMs) <= 200L
        )
    }

    @Test
    fun `locks onto quiet -31 dBFS 5_1 Hollywood dialogue and solves 25_to_23976 FPS speed drift across two scenes`() {
        // Build 12 spoken lines across an early scene (120s..155s) and a later scene (720s..760s)
        val movie23976TimesSec = listOf(122, 127, 133, 140, 146, 152, 722, 728, 735, 742, 749, 756)
        // Subtitle file was ripped from a 25.000fps PAL release (runs 4.27% faster than the 23.976fps movie!)
        val palCompression = (24000.0 / 1001.0) / 25.0
        val palSubCues = movie23976TimesSec.mapIndexed { idx, movieSec ->
            val movieStartMs = movieSec * 1_000L
            val movieEndMs = movieStartMs + 2_600L
            SubtitleCue(
                index = idx + 1,
                startMs = (movieStartMs * palCompression).toLong(),
                endMs = (movieEndMs * palCompression).toLong(),
                text = "Dialogue line $idx"
            )
        }

        // Simulate quiet -31 dBFS 5.1 center-channel voice energy (speech = 0.011f, room tone = 0.0018f)
        val voiceBins = HashMap<Int, Float>()
        for (bin in 1180..1600) {
            val tMs = bin * AudioVadSyncEngine.BIN_MS
            val speaking = movie23976TimesSec.take(6).any { s -> tMs in (s * 1_000L)..(s * 1_000L + 2_600L) }
            voiceBins[bin] = if (speaking) 0.011f else 0.0018f
        }
        for (bin in 7180..7620) {
            val tMs = bin * AudioVadSyncEngine.BIN_MS
            val speaking = movie23976TimesSec.drop(6).any { s -> tMs in (s * 1_000L)..(s * 1_000L + 2_600L) }
            voiceBins[bin] = if (speaking) 0.011f else 0.0018f
        }

        val solved = AudioVadSyncEngine.estimateOffsetAndRateAgainstAudio(
            voiceEnergyByBin = voiceBins,
            rawUnwarpedCues = palSubCues,
            baseRate = 1.0,
            allowFpsRateSolve = true,
            minObservedDialogueCues = 5
        )
        assertNotNull("Must detect quiet -31 dBFS dialogue and solve FPS drift!", solved)
        assertTrue(
            "Expected solved rate near 25/23.976 (1.0427), got ${solved!!.rate}",
            abs(solved.rate - SubtitleSyncEngine.RATE_25_TO_23976) <= 0.005
        )
        assertTrue(
            "Expected residual offset near 0ms after FPS stretch, got ${solved.offsetMs}ms",
            abs(solved.offsetMs) <= 400L
        )
    }

    @Test
    fun `catches +18s late subtitles in opening scene even when zero unshifted cues exist inside observed audio`() {
        // Actors speak 5 lines during 00:08..00:29, while late external subtitles sit at 00:26..00:47 (+18s late!)
        // In observed [0..25s] / [0..30s] there are 0..1 unshifted cues (< 5), yet all 5 lines match at -18,000ms!
        val lateCues = listOf(
            SubtitleCue(1, 31_000L, 33_600L, "Where did everybody go?"),
            SubtitleCue(2, 35_000L, 37_800L, "Check the corridor on the second floor."),
            SubtitleCue(3, 39_200L, 41_800L, "The security cameras just went offline."),
            SubtitleCue(4, 43_500L, 46_200L, "Stay right behind me and don't make a sound."),
            SubtitleCue(5, 47_500L, 50_000L, "I hear footsteps near the exit.")
        )
        val trueOffsetMs = -22_000L // Spoken audio occurs at 09s..28s -> ZERO unshifted cues inside [0..30s]!
        val voiceBins = HashMap<Int, Float>()
        for (bin in 0 until 300) {
            val tMs = bin * AudioVadSyncEngine.BIN_MS
            val speaking = lateCues.any { cue -> tMs in (cue.startMs + trueOffsetMs)..(cue.endMs + trueOffsetMs) }
            voiceBins[bin] = if (speaking) 0.36f else 0.015f
        }

        val est = AudioVadSyncEngine.estimateOffsetAgainstAudio(voiceBins, lateCues)
        assertNotNull("Opening scene late subtitles (+22s late) must be detected!", est)
        assertTrue(
            "Expected offset near -22000ms, got ${est!!.offsetMs}ms",
            abs(est.offsetMs - trueOffsetMs) <= 300L
        )
    }
}
