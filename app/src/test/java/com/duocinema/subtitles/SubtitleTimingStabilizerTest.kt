package com.duocinema.subtitles

import com.duocinema.domain.model.SubtitleCue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SubtitleTimingStabilizerTest {

    @Test
    fun `snaps 1-second early rushing Chinese cues cleanly onto English dialogue timing`() {
        val enCues = listOf(
            SubtitleCue(1, 10_000L, 12_200L, "Where did you go last night?"),
            SubtitleCue(2, 14_000L, 16_500L, "I told you I was at Emma's house."),
            SubtitleCue(3, 18_000L, 20_300L, "You are lying to me again.")
        )
        // Chinese fansub rushes ~950ms early and cuts off prematurely
        val rushingZh = listOf(
            SubtitleCue(1, 9_050L, 10_800L, "你昨晚去哪儿了？"),
            SubtitleCue(2, 13_050L, 14_900L, "我告诉过你我在艾玛家。"),
            SubtitleCue(3, 17_100L, 18_700L, "你又在骗我。")
        )

        val locked = SubtitleTimingStabilizer.alignPiecewiseAndSnapSecondaryToAnchor(enCues, rushingZh)

        assertEquals(3, locked.size)
        for (i in enCues.indices) {
            assertEquals("Cue $i startMs should lock exactly to EN", enCues[i].startMs, locked[i].startMs)
            assertEquals("Cue $i endMs should lock to EN", enCues[i].endMs, locked[i].endMs)
        }
    }

    @Test
    fun `merges chaotic rapid micro-fragment Chinese cues inside one English line`() {
        val enCues = listOf(
            SubtitleCue(1, 30_000L, 32_800L, "Stop right there, don't move a muscle!")
        )
        // Two rushed 450ms fragments inside one English sentence
        val fragmentedZh = listOf(
            SubtitleCue(1, 29_500L, 30_300L, "站住别动，"),
            SubtitleCue(2, 30_350L, 31_100L, "一根手指都别动！")
        )

        val locked = SubtitleTimingStabilizer.alignPiecewiseAndSnapSecondaryToAnchor(enCues, fragmentedZh)

        assertEquals(1, locked.size)
        assertEquals(30_000L, locked[0].startMs)
        assertEquals(32_800L, locked[0].endMs)
        assertTrue(locked[0].text.contains("站住别动") && locked[0].text.contains("一根手指都别动"))
    }

    @Test
    fun `fixes TV-movie act break where Act 2 Chinese cues rush 1400ms early while Act 1 is synced`() {
        val enCues = ArrayList<SubtitleCue>()
        val zhCues = ArrayList<SubtitleCue>()
        var idx = 1
        // Act 1 (0..3 min): 0 ms offset
        for (sec in 10..170 step 5) {
            val s = sec * 1_000L
            enCues.add(SubtitleCue(idx, s, s + 2_200L, "Act one dialogue line $idx"))
            zhCues.add(SubtitleCue(idx, s, s + 2_200L, "第一幕台词 $idx"))
            idx++
        }
        // Act 2 (4..8 min): commercial break removed -> Chinese rushes -1400 ms early!
        for (sec in 240..470 step 5) {
            val s = sec * 1_000L
            enCues.add(SubtitleCue(idx, s, s + 2_200L, "Act two thriller line $idx"))
            zhCues.add(SubtitleCue(idx, s - 1_400L, s + 800L, "第二幕台词 $idx"))
            idx++
        }

        val locked = SubtitleTimingStabilizer.alignPiecewiseAndSnapSecondaryToAnchor(enCues, zhCues)

        // Check Act 1 remained at 0 ms error
        val act1Sample = locked.first { it.text == "第一幕台词 10" }
        val act1En = enCues.first { it.text == "Act one dialogue line 10" }
        assertTrue(abs(act1Sample.startMs - act1En.startMs) <= 100L)

        // Check Act 2 (-1400 ms rush) was fully healed and locked onto EN!
        val act2Sample = locked.first { it.text == "第二幕台词 60" }
        val act2En = enCues.first { it.text == "Act two thriller line 60" }
        assertTrue(
            "Expected Act 2 cue locked near ${act2En.startMs}, got ${act2Sample.startMs}",
            abs(act2Sample.startMs - act2En.startMs) <= 150L
        )
    }

    @Test
    fun `stabilizes readability by trimming overlaps and extending ultra-brief flashes without shifting starts`() {
        val messyZh = listOf(
            SubtitleCue(1, 5_000L, 5_350L, "快跑！"), // Ultra-brief 350ms flash with 2.65s free silence after
            SubtitleCue(2, 8_000L, 10_200L, "她还在楼上。"), // Overlaps next cue by 700ms
            SubtitleCue(3, 9_500L, 11_000L, "快去叫警察！"),
            SubtitleCue(4, 9_500L, 11_000L, "快去叫警察！") // Exact duplicate ASS layer
        )

        val clean = SubtitleTimingStabilizer.stabilizeReadability(messyZh, minDisplayMs = 1_150L)

        assertEquals(3, clean.size)
        // Cue 1 start preserved, end extended to >= 1150ms
        assertEquals(5_000L, clean[0].startMs)
        assertEquals(6_150L, clean[0].endMs)
        // Cue 2 trimmed cleanly at Cue 3 start so they never stack chaotically
        assertEquals(8_000L, clean[1].startMs)
        assertEquals(9_500L, clean[1].endMs)
        // Duplicate Cue 4 collapsed cleanly
        assertEquals(9_500L, clean[2].startMs)
        assertEquals("快去叫警察！", clean[2].text)
    }

    @Test
    fun `parseAss drops positioned sign overlays while keeping normal dialogue`() {
        val assBuilder = StringBuilder()
        assBuilder.appendLine("[Script Info]")
        assBuilder.appendLine("ScriptType: v4.00+")
        assBuilder.appendLine("[Events]")
        assBuilder.appendLine("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text")
        for (i in 1..15) {
            val s = String.format("0:00:%02d.00", i * 2)
            val e = String.format("0:00:%02d.80", i * 2 + 1)
            assBuilder.appendLine("Dialogue: 0,$s,$e,Default,,0,0,0,,正常台词第${i}句")
        }
        assBuilder.appendLine("Dialogue: 0,0:00:04.00,0:00:05.50,Sign,,0,0,0,,{\\pos(640,120)}医院急诊室")
        assBuilder.appendLine("Dialogue: 0,0:00:08.00,0:00:09.00,Default,,0,0,0,,{\\an8}译者注：俚语")

        val parsed = SubtitleParser.parse(assBuilder.toString(), "ass")

        assertEquals(15, parsed.size)
        assertTrue(parsed.none { it.text.contains("医院急诊室") || it.text.contains("译者注") })
    }

    @Test
    fun `SemanticFansubAligner grafts bilingual Chinese directly onto exact ground-truth English cue windows`() {
        val gtEn = (1..125).map { i ->
            val s = i * 4_000L
            SubtitleCue(i, s, s + 2_400L, "Distinctive thriller sentence number $i about Emma Grossman")
        }
        // Fansub is shifted +12s AND each Chinese cue individually rushes 750ms early with shorter 1.2s duration
        val fanEn = (1..125).map { i ->
            val s = i * 4_000L + 12_000L - 750L
            SubtitleCue(i, s, s + 1_200L, "Distinctive thriller sentence number $i about Emma Grossman")
        }
        val fanZh = (1..125).map { i ->
            val s = i * 4_000L + 12_000L - 750L
            SubtitleCue(i, s, s + 1_200L, "关于艾玛·格罗斯曼的第${i}句台词")
        }

        val grafted = SemanticFansubAligner.alignAndGraftBilingualFansub(
            groundTruthEn = gtEn,
            fansubEn = fanEn,
            fansubZh = fanZh,
            isFullGroundTruth = true
        )

        assertTrue(grafted != null)
        val midGt = gtEn[60]
        val midZh = grafted!!.zhCues.first { it.text == "关于艾玛·格罗斯曼的第61句台词" }
        assertEquals(midGt.startMs, midZh.startMs)
        assertEquals(midGt.endMs, midZh.endMs)
    }

    @Test
    fun `does not compress dense multi-line Chinese dialogue into rapid machine-gun bursts`() {
        val enCues = listOf(
            SubtitleCue(1, 50_000L, 52_000L, "You knew she pushed him off the cliff and you still covered for her!")
        )
        // Two full independent Chinese dialogue sentences (>= 1.2s each, > 28 chars total)
        val denseZh = listOf(
            SubtitleCue(1, 50_000L, 51_400L, "你明明知道是她把他推下悬崖的，"),
            SubtitleCue(2, 51_450L, 53_100L, "可你还是替她隐瞒了一切真相！")
        )

        val locked = SubtitleTimingStabilizer.alignPiecewiseAndSnapSecondaryToAnchor(enCues, denseZh)

        assertEquals(2, locked.size)
        // Both sentences MUST keep >= 1.15s calm reading duration (never compressed to 500ms bursts!)
        assertTrue("Sentence 1 duration too short: ${locked[0].endMs - locked[0].startMs}", locked[0].endMs - locked[0].startMs >= 1_150L)
        assertTrue("Sentence 2 duration too short: ${locked[1].endMs - locked[1].startMs}", locked[1].endMs - locked[1].startMs >= 1_150L)
    }
}
