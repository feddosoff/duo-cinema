package com.duocinema.subtitles

import com.duocinema.domain.model.SubtitleCue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SubtitleSyncEngineTest {

    private fun buildDialoguePattern(): List<SubtitleCue> {
        // Non-uniform dialogue rhythm over 25 minutes so offset & drift are uniquely identifiable
        val startTimesSec = listOf(
            12, 16, 21, 45, 49, 53, 120, 125, 190, 194,
            310, 315, 420, 424, 600, 605, 610, 890, 895, 1200,
            1204, 1450, 1455, 1500
        )
        return startTimesSec.mapIndexed { index, sec ->
            SubtitleCue(
                index = index + 1,
                startMs = sec * 1000L,
                endMs = sec * 1000L + 2200L,
                text = "Line $index"
            )
        }
    }

    @Test
    fun `detects constant time offset with 1_0 rate`() {
        val anchor = buildDialoguePattern()
        // Target is shifted +7500ms late relative to anchor
        val target = anchor.map {
            it.copy(startMs = it.startMs + 7500L, endMs = it.endMs + 7500L, text = "中文字幕 ${it.index}")
        }

        val result = SubtitleSyncEngine.align(anchor, target)

        // Offset to apply to target so it matches anchor is roughly -7500ms
        assertTrue("Expected offset near -7500ms, got ${result.offsetMs}", abs(result.offsetMs + 7500L) <= 250L)
        assertEquals(1.0, result.rate, 0.002)
        assertTrue("Expected high confidence, got ${result.confidence}", result.confidence >= 0.6)
        assertTrue(abs(result.alignedCues.first().startMs - anchor.first().startMs) <= 250L)
    }

    @Test
    fun `detects 25fps to 23_976fps drift plus offset`() {
        val anchor = buildDialoguePattern()
        val driftRatio = (24000.0 / 1001.0) / 25.0 // target timestamps run faster (25fps vs 23.976fps)
        val initialShiftMs = 4000L

        val target = anchor.map { cue ->
            val tStart = (cue.startMs * driftRatio + initialShiftMs).toLong()
            val tEnd = (cue.endMs * driftRatio + initialShiftMs).toLong()
            cue.copy(startMs = tStart, endMs = tEnd, text = "字幕 ${cue.index}")
        }

        val result = SubtitleSyncEngine.align(anchor, target)

        // Expected rate to multiply target by: 25.0 / 23.976 (~1.0427)
        val expectedRate = 25.0 / (24000.0 / 1001.0)
        assertEquals(expectedRate, result.rate, 0.01)
        assertTrue("Expected high confidence, got ${result.confidence}", result.confidence >= 0.55)
        // Last cue at 1500s should align within 500ms
        val lastDelta = abs(result.alignedCues.last().startMs - anchor.last().startMs)
        assertTrue("Last cue delta too large: ${lastDelta}ms", lastDelta <= 500L)
    }

    @Test
    fun `returns low confidence when target track has completely unrelated timing`() {
        val anchor = buildDialoguePattern()
        val unrelated = (0 until 10).map { i ->
            SubtitleCue(
                index = i + 1,
                startMs = 2_000_000L + i * 73_000L,
                endMs = 2_000_000L + i * 73_000L + 1000L,
                text = "Unrelated $i"
            )
        }

        val result = SubtitleSyncEngine.align(anchor, unrelated)
        assertTrue("Expected low confidence for unrelated track, got ${result.confidence}", result.confidence < 0.4)
    }

    @Test
    fun `never falsely warps rate away from 1_0 when two 23_976fps tracks differ only by studio bumper and SDH cues`() {
        val anchor = buildDialoguePattern()
        // Target is ALSO 23.976fps, shifted -11_000ms (BluRay vs Paramount+ streaming bumper) + extra SDH cues
        val shiftedDialogue = anchor.map {
            it.copy(startMs = (it.startMs - 11_000L).coerceAtLeast(500L), endMs = (it.endMs - 11_000L).coerceAtLeast(1_500L))
        }
        val extraSdh = listOf(
            SubtitleCue(901, 30_000L, 32_000L, "[door creaks]"),
            SubtitleCue(902, 250_000L, 252_500L, "[footsteps]"),
            SubtitleCue(903, 740_000L, 742_000L, "[wind howling]"),
            SubtitleCue(904, 1_100_000L, 1_102_500L, "[heavy breathing]")
        )
        val result = SubtitleSyncEngine.align(anchor, shiftedDialogue + extraSdh)
        assertEquals("Must preserve exact 1.0 rate without false FPS compression", 1.0, result.rate, 0.0001)
        assertTrue("Expected +11000ms shift, got ${result.offsetMs}", abs(result.offsetMs - 11_000L) <= 250L)
    }
}
