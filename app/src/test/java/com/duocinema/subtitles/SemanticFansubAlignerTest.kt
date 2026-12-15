package com.duocinema.subtitles

import com.duocinema.domain.model.SubtitleCue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.abs

class SemanticFansubAlignerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `rejects single generic 3-word filler phrase so subtitles never jump to a wrong scene`() {
        val externalCues = listOf(
            SubtitleCue(1, 20_000L, 22_000L, "Everything looks normal outside."),
            SubtitleCue(2, 110_000L, 112_000L, "Are you okay?"),
            SubtitleCue(3, 130_000L, 132_000L, "I don't know.")
        )

        // Live cue at 00:20 says "Are you okay?" while the external track only has "Are you okay?" at 01:50 (+90s away!)
        val singleMatch = ExactTextAnchorSync.findExactOffsetFromLiveCue("Are you okay?", 20_000L, externalCues)
        assertNull("Generic 3-word phrase must NOT trigger a -90s jump!", singleMatch)

        val multiSol = SemanticFansubAligner.solveSemanticTransform(
            groundTruthCues = listOf(SubtitleCue(1, 20_000L, 22_000L, "Are you okay?")),
            fansubRefCues = externalCues
        )
        assertNull("Single generic anchor must be rejected by RANSAC safety gate", multiSol)
    }

    @Test
    fun `grafts PAL 25fps shifted bilingual fansub onto 23_976fps ground truth preserving human Chinese and flagging extended-cut gaps`() {
        val ratePalToCinema = 25.0 / (24000.0 / 1001.0) // ~1.042708
        val studioIntroOffsetMs = 11_400L

        val dialogues = listOf(
            "Inspector Albright arrived at the Estonian psychiatric clinic." to "奥尔布赖特探长抵达了爱沙尼亚精神病院。",
            "Esther escaped through the frozen birch forest last night." to "艾丝特昨晚穿过结冰的白桦林逃走了。",
            "Please keep the basement door locked before midnight." to "午夜前请务必把地下室的门锁好。",
            "Remember the painting we finished together in Connecticut." to "还记得我们在康涅狄格州一起画完的那幅画吗。",
            "Detective Donnan found fingerprints on the porcelain vase." to "唐南警探在瓷花瓶上发现了指纹。",
            "Nobody leaves this mansion until the blizzard clears." to "暴风雪停之前谁也别想离开这座庄园。"
        )

        val fansubEn = ArrayList<SubtitleCue>()
        val fansubZh = ArrayList<SubtitleCue>()
        val groundTruthEn = ArrayList<SubtitleCue>()

        // Space anchors across 10 minutes + pad full track to 140 cues so full-track grafting activates
        for (i in 0 until 140) {
            val fanStartMs = 30_000L + i * 5_000L
            val fanEndMs = fanStartMs + 2_600L
            val trueStartMs = (fanStartMs * ratePalToCinema).toLong() + studioIntroOffsetMs
            val trueEndMs = (fanEndMs * ratePalToCinema).toLong() + studioIntroOffsetMs

            val basePair = dialogues[i % dialogues.size]
            val uniqueTag = "chapter${i + 100}"
            val enLine = "${basePair.first} $uniqueTag"
            val zhLine = "${basePair.second} (第${i + 1}句)"

            fansubEn.add(SubtitleCue(i + 1, fanStartMs, fanEndMs, enLine))
            fansubZh.add(SubtitleCue(i + 1, fanStartMs, fanEndMs, zhLine))
            groundTruthEn.add(SubtitleCue(i + 1, trueStartMs, trueEndMs, enLine))
        }

        // Add one extra Extended-Cut English line not present in the theatrical fansub
        val extendedCutExtra = SubtitleCue(
            index = 141,
            startMs = 950_000L,
            endMs = 953_000L,
            text = "This exclusive extended cut line never existed in the BluRay release."
        )
        groundTruthEn.add(extendedCutExtra)

        val grafted = SemanticFansubAligner.alignAndGraftBilingualFansub(
            groundTruthEn = groundTruthEn,
            fansubEn = fansubEn,
            fansubZh = fansubZh,
            isFullGroundTruth = true
        )

        assertNotNull("Expected RANSAC semantic grafting to lock!", grafted)
        assertTrue("Expected rate ~1.0427, got ${grafted!!.transform.rate}", abs(grafted.transform.rate - ratePalToCinema) < 0.002)
        assertTrue(
            "Expected offset ~+11400ms, got ${grafted.transform.baseOffsetMs}",
            abs(grafted.transform.baseOffsetMs - studioIntroOffsetMs) <= 250L
        )
        // Human fansubber Chinese text is 100% preserved and snapped to exact Ground-Truth timestamps!
        assertEquals(fansubZh.first().text, grafted.zhCues.first().text)
        assertTrue(abs(grafted.zhCues.first().startMs - groundTruthEn.first().startMs) <= 300L)
        assertTrue(abs(grafted.zhCues.last().startMs - groundTruthEn[139].startMs) <= 300L)
        // Missing Extended-Cut line is detected for targeted gap translation!
        assertTrue(grafted.missingTruthEnCues.any { it.startMs == extendedCutExtra.startMs })
    }

    @Test
    fun `cross-lingual CJK anchor RANSAC locks pure-Chinese fansub shifted by +15s`() {
        val translatedAnchors = listOf(
            SubtitleCue(1, 45_000L, 48_000L, "奥尔布赖特探长抵达了爱沙尼亚精神病院"),
            SubtitleCue(2, 120_000L, 123_000L, "艾丝特昨晚穿过结冰的白桦林逃走了"),
            SubtitleCue(3, 210_000L, 213_000L, "唐南警探在瓷花瓶上发现了指纹"),
            SubtitleCue(4, 300_000L, 303_000L, "暴风雪停之前谁也别想离开这座庄园")
        )
        // Pure-Chinese fansub is 15 seconds earlier than container truth, with slightly more idiomatic human phrasing!
        val pureChineseFansub = listOf(
            SubtitleCue(1, 30_000L, 33_000L, "奥尔布赖特探长赶到了爱沙尼亚精神病院。"),
            SubtitleCue(2, 105_000L, 108_000L, "艾丝特昨夜穿过冰封的白桦林逃跑了。"),
            SubtitleCue(3, 195_000L, 198_000L, "唐南警探在那个瓷花瓶上找到了指纹。"),
            SubtitleCue(4, 285_000L, 288_000L, "暴风雪停息前谁都别想离开这座庄园。")
        )

        val sol = SemanticFansubAligner.solveSemanticTransform(
            groundTruthCues = translatedAnchors,
            fansubRefCues = pureChineseFansub,
            inlierToleranceMs = 850L
        )
        assertNotNull("Expected CJK 2-gram cross-lingual anchor lock", sol)
        assertEquals(4, sol!!.inlierCount)
        assertTrue("Expected +15000ms shift, got ${sol.baseOffsetMs}", abs(sol.baseOffsetMs - 15_000L) <= 250L)
    }

    @Test
    fun `ContainerSubtitleExtractor cleans MKV ASS samples, MP4 tx3g payloads, and bundled sidecar SRT files`() {
        val assSample = "42,0,Default,Speaker,0,0,0,,{\\pos(320,400)}Hello there!\\NWelcome home.".toByteArray(Charsets.UTF_8)
        assertEquals("Hello there!\nWelcome home.", ContainerSubtitleExtractor.cleanContainerSamplePayload(assSample, "text/x-ssa"))

        val tx3gText = "Esther is back".toByteArray(Charsets.UTF_8)
        val tx3gSample = byteArrayOf(0x00, tx3gText.size.toByte()) + tx3gText + byteArrayOf(0x00, 0x00, 0x00, 0x08)
        assertEquals("Esther is back", ContainerSubtitleExtractor.cleanContainerSamplePayload(tx3gSample, "application/x-quicktime-tx3g"))

        val bundledBi = tempFolder.newFile("Orphan.First.Kill.2022.chs.eng.srt").apply {
            val sb = StringBuilder()
            for (i in 1..20) {
                val sec = i * 3
                sb.append("$i\n00:00:%02d,000 --> 00:00:%02d,500\nLine number $i in English\n第${i}句中文字幕\n\n".format(sec, sec + 2))
            }
            writeText(sb.toString(), Charsets.UTF_8)
        }
        val tracks = ContainerSubtitleExtractor.parseBundledSidecarFiles(listOf(bundledBi))
        assertEquals(1, tracks.size)
        assertEquals("zh", tracks.first().language)
        assertTrue(tracks.first().isBilingualHint)
        assertTrue(tracks.first().movieHashMatched)
    }
}
