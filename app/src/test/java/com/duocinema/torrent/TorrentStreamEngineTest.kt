package com.duocinema.torrent

import com.duocinema.catalog.StremioAddonClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TorrentStreamEngineTest {

    @Test
    fun `computeInitialPriorityPieces selects immediate first 3 head pieces and final tail piece`() {
        val pieces = TorrentStreamEngine.computeInitialPriorityPieces(totalPieces = 1000)

        // Immediate startup requires ONLY first 3 pieces (head) + last 1 piece (tail/moov/Cues)
        assertTrue(0 in pieces)
        assertTrue(1 in pieces)
        assertTrue(2 in pieces)
        assertTrue(999 in pieces)
        assertEquals(4, pieces.size)
    }

    @Test
    fun `computeInitialPriorityPieces handles small piece counts without out of bounds`() {
        val small = TorrentStreamEngine.computeInitialPriorityPieces(totalPieces = 5)
        assertTrue(small.all { it in 0 until 5 })
        assertTrue(0 in small)
        assertTrue(4 in small)
        assertEquals(4, small.size)

        val tiny = TorrentStreamEngine.computeInitialPriorityPieces(totalPieces = 2)
        assertEquals(setOf(0, 1), tiny)

        assertTrue(TorrentStreamEngine.computeInitialPriorityPieces(0).isEmpty())
    }

    @Test
    fun `enrichMagnetUri appends HTTPS and UDP open trackers without duplicating existing ones`() {
        val bare = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=Test"
        val enriched = StremioAddonClient.enrichMagnetUri(bare)
        assertTrue(enriched.contains("https%3A%2F%2Ftracker.tamersunion.org"))
        assertTrue(enriched.contains("udp%3A%2F%2Ftracker.opentrackr.org"))

        // Calling enrichMagnetUri twice should not duplicate trackers
        val enrichedTwice = StremioAddonClient.enrichMagnetUri(enriched)
        assertEquals(enriched, enrichedTwice)
    }
}
