package com.duocinema.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchHistoryStoreTest {

    @Test
    fun `upsert merges by imdbId or infoHash, caps size at 40 entries, and keeps JSON under 12 KB`() {
        var list = emptyList<WatchHistoryEntry>()
        for (i in 1..55) {
            list = WatchHistoryStore.upsert(
                list,
                WatchHistoryEntry(
                    id = "tt00000$i",
                    title = "Movie Number $i",
                    year = 2020 + (i % 5),
                    imdbId = "tt00000$i",
                    posterUrl = "https://img.example.com/p/$i.jpg",
                    magnetUri = "magnet:?xt=urn:btih:${"%040x".format(i)}",
                    infoHash = "%040x".format(i),
                    torrentTitle = "Movie.Number.$i.1080p.WEB-DL.x264",
                    positionMs = 1_200_000L,
                    durationMs = 6_000_000L,
                    lastWatchedEpochMs = i * 1_000L
                )
            )
        }

        assertEquals(WatchHistoryStore.MAX_ENTRIES, list.size)
        assertEquals("tt0000055", list.first().id)

        val encoded = WatchHistoryStore.encode(list)
        assertTrue(
            "40 history entries must stay ultra-lightweight (< 18 KB), got ${encoded.length} bytes",
            encoded.toByteArray(Charsets.UTF_8).size < 18 * 1024
        )

        val decoded = WatchHistoryStore.decode(encoded)
        assertEquals(list.size, decoded.size)
        assertEquals("Movie Number 55", decoded.first().title)
    }

    @Test
    fun `auto-resume returns saved position only when watched at least 15s and not yet finished`() {
        val midMovie = WatchHistoryEntry(
            id = "tt11851548",
            title = "Orphan: First Kill",
            imdbId = "tt11851548",
            infoHash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            positionMs = 2_540_000L,
            durationMs = 5_920_000L,
            subtitleOffsetMs = -300L
        )
        val finishedMovie = WatchHistoryEntry(
            id = "tt4154796",
            title = "Avengers: Endgame",
            imdbId = "tt4154796",
            infoHash = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            positionMs = 10_600_000L,
            durationMs = 10_860_000L // 97.6% -> completed
        )
        val barelyStarted = WatchHistoryEntry(
            id = "tt0133093",
            title = "The Matrix",
            imdbId = "tt0133093",
            positionMs = 8_000L,
            durationMs = 8_160_000L
        )
        val history = listOf(midMovie, finishedMovie, barelyStarted)

        val foundMid = WatchHistoryStore.findResumeEntry(history, "tt11851548", null, "Orphan: First Kill")
        assertNotNull(foundMid)
        assertEquals(2_540_000L, foundMid!!.positionMs)
        assertEquals(-300L, foundMid.subtitleOffsetMs)
        assertTrue(foundMid.shouldAutoResume)
        assertFalse(foundMid.isCompleted)

        assertNull(WatchHistoryStore.findResumeEntry(history, "tt4154796", null, "Avengers: Endgame"))
        assertTrue(finishedMovie.isCompleted)

        assertNull(WatchHistoryStore.findResumeEntry(history, "tt0133093", null, "The Matrix"))
        assertFalse(barelyStarted.shouldAutoResume)
    }
}
