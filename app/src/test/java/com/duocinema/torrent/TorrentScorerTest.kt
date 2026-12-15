package com.duocinema.torrent

import com.duocinema.domain.model.TorrentCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TorrentScorerTest {

    private fun candidate(
        id: String = "1",
        title: String = "Movie.2024.1080p.WEB-DL.x264.AAC",
        seeders: Int = 80,
        leechers: Int = 20,
        sizeGb: Double = 3.0,
        quality: String = "1080p",
        videoCodec: String? = "H.264",
        audioCodec: String? = "AAC",
        releaseType: String? = "WEB-DL",
        hasSubtitlesTag: Boolean = true,
        hasOriginalAudioTag: Boolean = true
    ) = TorrentCandidate(
        id = id,
        title = title,
        magnetUri = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567",
        infoHash = "0123456789abcdef0123456789abcdef01234567",
        source = "Test",
        seeders = seeders,
        leechers = leechers,
        sizeBytes = (sizeGb * 1024.0 * 1024.0 * 1024.0).toLong(),
        quality = quality,
        videoCodec = videoCodec,
        audioCodec = audioCodec,
        releaseType = releaseType,
        hasSubtitlesTag = hasSubtitlesTag,
        hasOriginalAudioTag = hasOriginalAudioTag
    )

    @Test
    fun `score stays within 0 to 100 and component bounds`() {
        val extreme = candidate(seeders = 50000, leechers = 1, sizeGb = 2.5)
        val score = TorrentScorer.score(extreme)

        assertFalse(score.isDead)
        assertTrue(score.speedScore in 0.0..45.0)
        assertTrue(score.sizeScore in 0.0..30.0)
        assertTrue(score.compatibilityScore in 0.0..15.0)
        assertTrue(score.subtitleOriginalScore in 0.0..10.0)
        assertTrue(score.total in 0.0..100.0)
    }

    @Test
    fun `dead torrent with fewer than 3 seeders is flagged dead and excluded when live exists`() {
        val deadHighQuality = candidate(id = "dead", seeders = 2, leechers = 0, sizeGb = 3.0)
        val liveMedium = candidate(id = "live", seeders = 15, leechers = 5, sizeGb = 2.5)

        val deadScore = TorrentScorer.score(deadHighQuality)
        assertTrue(deadScore.isDead)
        assertEquals(0.0, deadScore.total, 0.001)

        val ranked = TorrentScorer.rank(listOf(deadHighQuality, liveMedium))
        assertEquals(1, ranked.size)
        assertEquals("live", ranked.first().id)
    }

    @Test
    fun `rank falls back to dead candidates sorted by seeders if no live candidates exist`() {
        val dead1 = candidate(id = "d1", seeders = 1)
        val dead2 = candidate(id = "d2", seeders = 2)

        val ranked = TorrentScorer.rank(listOf(dead1, dead2))
        assertEquals(listOf("d2", "d1"), ranked.map { it.id })
    }

    @Test
    fun `optimal 1080p size beats huge remux and tiny overcompressed file`() {
        val optimal = candidate(id = "optimal", sizeGb = 3.2, quality = "1080p")
        val remux = candidate(id = "remux", sizeGb = 32.0, quality = "1080p", releaseType = "REMUX")
        val tiny = candidate(id = "tiny", sizeGb = 0.35, quality = "1080p")

        val optimalScore = TorrentScorer.score(optimal)
        val remuxScore = TorrentScorer.score(remux)
        val tinyScore = TorrentScorer.score(tiny)

        assertTrue(optimalScore.sizeScore > remuxScore.sizeScore)
        assertTrue(optimalScore.sizeScore > tinyScore.sizeScore)
        assertTrue(optimalScore.total > remuxScore.total)
        assertTrue(optimalScore.total > tinyScore.total)
    }

    @Test
    fun `optimal 720p size between 0_8 and 2_5 GB scores higher than 6 GB 720p`() {
        val sweetSpot720 = candidate(id = "720ok", sizeGb = 1.4, quality = "720p")
        val bloated720 = candidate(id = "720big", sizeGb = 6.5, quality = "720p")

        assertTrue(
            TorrentScorer.score(sweetSpot720).sizeScore > TorrentScorer.score(bloated720).sizeScore
        )
    }

    @Test
    fun `projector codec compatibility rewards H264 AAC over HEVC and penalizes AV1 Dolby Vision`() {
        val h264Aac = candidate(title = "Movie.2024.1080p.WEB-DL.x264.AAC", videoCodec = "H.264", audioCodec = "AAC")
        val hevc = candidate(title = "Movie.2024.1080p.WEB-DL.x265.AAC", videoCodec = "HEVC", audioCodec = "AAC")
        val av1Dv = candidate(
            title = "Movie.2024.2160p.AV1.DV",
            videoCodec = "AV1",
            audioCodec = "DTS"
        )

        val h264Score = TorrentScorer.score(h264Aac).compatibilityScore
        val hevcScore = TorrentScorer.score(hevc).compatibilityScore
        val av1Score = TorrentScorer.score(av1Dv).compatibilityScore

        assertTrue(h264Score > hevcScore)
        assertTrue(hevcScore > av1Score)
    }

    @Test
    fun `subtitle and original tags plus web-dl release type give full 10 percent bonus`() {
        val tagged = candidate(
            hasSubtitlesTag = true,
            hasOriginalAudioTag = true,
            releaseType = "WEB-DL"
        )
        val untagged = candidate(
            title = "Movie.2024.CAM",
            hasSubtitlesTag = false,
            hasOriginalAudioTag = false,
            releaseType = "CAM"
        )

        val taggedScore = TorrentScorer.score(tagged).subtitleOriginalScore
        val untaggedScore = TorrentScorer.score(untagged).subtitleOriginalScore

        assertEquals(10.0, taggedScore, 0.01)
        assertTrue(untaggedScore < 2.0)
    }

    @Test
    fun `pickBest returns null on empty list and picks highest scored live torrent`() {
        assertNull(TorrentScorer.pickBest(emptyList()))

        val slow = candidate(id = "slow", seeders = 5, leechers = 50, sizeGb = 18.0, videoCodec = "AV1")
        val fast = candidate(id = "fast", seeders = 250, leechers = 20, sizeGb = 2.8, videoCodec = "x264")
        val best = TorrentScorer.pickBest(listOf(slow, fast))

        assertNotNull(best)
        assertEquals("fast", best!!.id)
        assertNotNull(best.score)
    }

    @Test
    fun `1080p SDR H264 AAC outranks 2160p 4K HDR10 HEVC DDP5_1 for budget LCD projector compatibility`() {
        val sdr1080 = candidate(
            id = "sdr1080",
            title = "Orphan.First.Kill.2022.1080p.WEB-DL.AAC2.0.H.264",
            seeders = 45,
            leechers = 5,
            sizeGb = 3.2,
            quality = "1080p",
            videoCodec = "H.264",
            audioCodec = "AAC"
        )
        val hdr4k = candidate(
            id = "hdr4k",
            title = "Orphan.First.Kill.2022.2160p.WEB-DL.DDP5.1.HDR10.HEVC",
            seeders = 50,
            leechers = 5,
            sizeGb = 12.5,
            quality = "2160p",
            videoCodec = "HEVC",
            audioCodec = "EAC3"
        )

        val sdrScore = TorrentScorer.score(sdr1080)
        val hdrScore = TorrentScorer.score(hdr4k)
        assertTrue("Expected 1080p SDR (${sdrScore.total}) > 4K HDR (${hdrScore.total})", sdrScore.total > hdrScore.total)
    }
}
