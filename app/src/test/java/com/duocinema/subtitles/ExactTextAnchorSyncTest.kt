package com.duocinema.subtitles

import com.duocinema.domain.model.SubtitleCue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToLong

class ExactTextAnchorSyncTest {

    @Test
    fun `locks exact millisecond offset from first live MKV embedded cue`() {
        val externalEnFromBilingual = listOf(
            SubtitleCue(1, 141_480L, 144_140L, "I'm Anna Troyev, the art therapy instructor."),
            SubtitleCue(2, 163_900L, 165_160L, "Arms up."),
            SubtitleCue(3, 173_860L, 176_170L, "I trust we won't go through this every day.")
        )

        val match = ExactTextAnchorSync.findExactOffsetFromLiveCue(
            liveCueText = "I'm Anna Troyev, the art therapy instructor.",
            livePosMs = 129_000L,
            externalCues = externalEnFromBilingual
        )

        assertNotNull(match)
        assertEquals(-12_480L, match!!.offsetMs)
        assertTrue(match.similarity >= 0.90)
    }

    @Test
    fun `solveTwoPointLinearDrift recovers 25fps to 23_976fps stretch plus studio bumper offset`() {
        val trueRate = 25.0 / (24000.0 / 1001.0) // ~1.042709 (25fps sub played on 23.976fps video)
        val trueBumperMs = 7_250L

        val extStart1 = 128_730L
        val livePos1 = (extStart1 * trueRate + trueBumperMs).roundToLong()

        val extStart2 = 620_000L // ~10 minutes into the movie
        val livePos2 = (extStart2 * trueRate + trueBumperMs).roundToLong()

        val a1 = TextAnchorMatch(
            offsetMs = livePos1 - extStart1,
            similarity = 0.95,
            matchedText = "First anchor sentence",
            livePosMs = livePos1,
            externalStartMs = extStart1
        )
        val a2 = TextAnchorMatch(
            offsetMs = livePos2 - extStart2,
            similarity = 0.92,
            matchedText = "Second anchor sentence ten minutes later",
            livePosMs = livePos2,
            externalStartMs = extStart2
        )

        val sol = ExactTextAnchorSync.solveTwoPointLinearDrift(a1, a2)
        assertNotNull(sol)
        assertEquals(trueRate, sol!!.rate, 0.0005)
        assertTrue("Expected base offset near +7250ms, got ${sol.baseOffsetMs}", abs(sol.baseOffsetMs - trueBumperMs) <= 40L)

        // Verify cue at 90 minutes (5,400,000ms in 25fps sub) lands within 50ms of true 23.976fps timestamp!
        val ext90Min = 5_400_000L
        val expectedLive90Min = (ext90Min * trueRate + trueBumperMs).roundToLong()
        val calibrated90Min = (ext90Min * sol.rate + sol.baseOffsetMs).roundToLong()
        assertTrue("90-min drift exceeded 50ms: ${abs(calibrated90Min - expectedLive90Min)}ms", abs(calibrated90Min - expectedLive90Min) <= 50L)
    }
}
