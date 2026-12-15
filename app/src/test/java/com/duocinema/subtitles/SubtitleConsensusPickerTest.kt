package com.duocinema.subtitles

import com.duocinema.domain.model.SubtitleCue
import com.duocinema.domain.model.SubtitleSource
import com.duocinema.domain.model.SubtitleTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToLong

class SubtitleConsensusPickerTest {

    private fun buildCinema24Cues(offsetMs: Long = 0L): List<SubtitleCue> {
        return (0 until 160).map { i ->
            val start = 141_480L + offsetMs + i * 28_000L + (i % 5) * 900L
            SubtitleCue(i + 1, start, start + 2_300L, "Spoken dialogue line $i")
        }
    }

    private fun buildPal25SpeedupCues(): List<SubtitleCue> {
        val ratio = (24000.0 / 1001.0) / 25.0
        return buildCinema24Cues().map { cue ->
            val s = (cue.startMs * ratio - 6_950L).roundToLong().coerceAtLeast(1_000L)
            val e = (cue.endMs * ratio - 6_950L).roundToLong().coerceAtLeast(s + 500L)
            cue.copy(startMs = s, endMs = e)
        }
    }

    @Test
    fun `rejects PAL 25fps outlier even when its release title has 1080p WEB-DL keywords and picks 23_976fps consensus`() {
        val palOutlierMeta = SubtitleTrack(
            id = "osleg_pal25",
            language = "en",
            title = "1080p.AMZN.WEB-DL.DDP5.1.H.264-EVO",
            source = SubtitleSource.OPENSUBTITLES_TEXT,
            cues = buildPal25SpeedupCues(),
            fps = 25.0
        )
        val palOutlierBlindClone = SubtitleTrack(
            id = "stv3_pal25_clone",
            language = "en",
            title = "OpenSubtitles v3",
            source = SubtitleSource.OPENSUBTITLES_TEXT,
            cues = buildPal25SpeedupCues(),
            fps = null
        )
        val cinemaWebDl = SubtitleTrack(
            id = "osleg_24_webdl",
            language = "en",
            title = "2160p.AMZN.WEB-DL.DDP5.1.HDR.H.265-SMURF",
            source = SubtitleSource.OPENSUBTITLES_TEXT,
            cues = buildCinema24Cues(0L),
            fps = 23.976
        )
        val cinemaWebRip = SubtitleTrack(
            id = "osleg_24_webrip",
            language = "en",
            title = "Movie.2022.WEBRip.x264-NAISU",
            source = SubtitleSource.OPENSUBTITLES_TEXT,
            cues = buildCinema24Cues(-850L),
            fps = 23.976
        )
        val cinemaBlurayStremio = SubtitleTrack(
            id = "stv3_24_bluray",
            language = "en",
            title = "OpenSubtitles v3",
            source = SubtitleSource.OPENSUBTITLES_TEXT,
            cues = buildCinema24Cues(10L),
            fps = null
        )
        val bilingualEnCues = buildCinema24Cues(5L)

        val ranked = SubtitleConsensusPicker.rankCandidatesByConsensus(
            pool = listOf(palOutlierMeta, palOutlierBlindClone, cinemaWebDl, cinemaWebRip, cinemaBlurayStremio),
            torrentRelease = "Movie 2022 1080p WEBRip",
            videoFps = 23.976f,
            videoDurationMs = 5_945_000L,
            extraReferenceCues = bilingualEnCues
        )

        val winner = ranked.first().track
        assertTrue(
            "Expected 23.976fps consensus track to win, got ${winner.id}",
            winner.id in setOf("osleg_24_webdl", "osleg_24_webrip", "stv3_24_bluray")
        )
        assertTrue(ranked.first().consensusPeers >= 2)

        val bilingualZh = SubtitleTrack(
            id = "osleg_zh_bi",
            language = "zh",
            title = "Movie.2022.2160p.AMZN.WEB-DL-SMURF.简体.英文",
            source = SubtitleSource.OPENSUBTITLES_TEXT,
            cues = buildCinema24Cues(5L),
            fps = 23.976
        )
        assertFalse(
            "Must NOT warp consensus-backed bilingual track to external non-hash EN",
            SubtitleConsensusPicker.shouldWarpBilingualTrackToExternalEn(
                bilingualZhTrack = bilingualZh,
                bilingualEnCues = bilingualEnCues,
                rankedEnPool = ranked,
                torrentRelease = "Movie 2022 1080p WEBRip",
                videoFps = 23.976f
            )
        )
    }

    @Test
    fun `allows warping bilingual track when external EN is byte-exact moviehash matched`() {
        val hashMatchedEn = SubtitleTrack(
            id = "osleg_hash",
            language = "en",
            title = "Movie.2022.1080p.BluRay.x264",
            source = SubtitleSource.OPENSUBTITLES_HASH,
            cues = buildCinema24Cues(4_000L),
            movieHashMatched = true,
            fps = 23.976
        )
        val ranked = SubtitleConsensusPicker.rankCandidatesByConsensus(
            pool = listOf(hashMatchedEn),
            torrentRelease = "Movie.2022.1080p.BluRay.x264",
            videoFps = 23.976f
        )
        val bilingualZh = SubtitleTrack(
            id = "osleg_zh_bi",
            language = "zh",
            title = "Movie.2022.WEB-DL.中英",
            source = SubtitleSource.OPENSUBTITLES_TEXT,
            cues = buildCinema24Cues(0L)
        )

        assertTrue(
            SubtitleConsensusPicker.shouldWarpBilingualTrackToExternalEn(
                bilingualZhTrack = bilingualZh,
                bilingualEnCues = buildCinema24Cues(0L),
                rankedEnPool = ranked,
                torrentRelease = "Movie.2022.1080p.BluRay.x264",
                videoFps = 23.976f
            )
        )
    }

    @Test
    fun `ranks consensus-timed bilingual track ahead of early -11s bilingual upload and warps -11s bilingual when needed`() {
        val consensusEn1 = SubtitleTrack(
            id = "en_ref1",
            language = "en",
            title = "Movie.2022.2160p.WEB-DL.H264",
            source = SubtitleSource.OPENSUBTITLES_TEXT,
            cues = buildCinema24Cues(0L),
            fps = 23.976
        )
        val consensusEn2 = SubtitleTrack(
            id = "en_ref2",
            language = "en",
            title = "Movie.2022.1080p.BluRay.x264",
            source = SubtitleSource.OPENSUBTITLES_TEXT,
            cues = buildCinema24Cues(140L),
            fps = 23.976
        )
        val consensusEn3 = SubtitleTrack(
            id = "en_ref3",
            language = "en",
            title = "Movie (2022) (1080p BluRay x265)",
            source = SubtitleSource.OPENSUBTITLES_TEXT,
            cues = buildCinema24Cues(0L),
            fps = 23.976
        )
        val rankedEn = SubtitleConsensusPicker.rankCandidatesByConsensus(
            pool = listOf(consensusEn1, consensusEn2, consensusEn3),
            torrentRelease = "Movie 2022 1080p WEBRip",
            videoFps = 23.976f
        )

        val early11sZhe = SubtitleTrack(
            id = "zhe_early11s",
            language = "zh",
            title = "Movie.2022.2160p.BluRay-SWTYBLZ.zh",
            source = SubtitleSource.OPENSUBTITLES_TEXT,
            cues = buildCinema24Cues(-11_000L),
            fps = 23.976,
            isBilingualHint = true
        )
        val accurateChi = SubtitleTrack(
            id = "chi_accurate",
            language = "zh",
            title = "Movie.2022.2160p.AMZN.WEB-DL-SMURF.简体.英文",
            source = SubtitleSource.OPENSUBTITLES_TEXT,
            cues = buildCinema24Cues(0L),
            fps = 23.976,
            isBilingualHint = true
        )

        val rankedZh = SubtitleConsensusPicker.rankCandidatesByConsensus(
            pool = listOf(early11sZhe, accurateChi),
            torrentRelease = "Movie 2022 1080p WEBRip",
            videoFps = 23.976f,
            extraReferenceCues = rankedEn.first().track.cues
        )
        assertEquals("chi_accurate", rankedZh.first().track.id)

        // And if ONLY the -11s bilingual file existed, shouldWarpBilingualTrackToExternalEn must return true!
        assertTrue(
            SubtitleConsensusPicker.shouldWarpBilingualTrackToExternalEn(
                bilingualZhTrack = early11sZhe,
                bilingualEnCues = buildCinema24Cues(-11_000L),
                rankedEnPool = rankedEn,
                torrentRelease = "Movie 2022 1080p WEBRip",
                videoFps = 23.976f
            )
        )
    }
}
