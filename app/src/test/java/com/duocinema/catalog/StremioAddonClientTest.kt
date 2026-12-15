package com.duocinema.catalog

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StremioAddonClientTest {

    private val client = StremioAddonClient(OkHttpClient())

    @Test
    fun `normalizes stremio scheme and trailing manifest urls`() {
        assertEquals(
            "https://addon.example.org/manifest.json",
            StremioAddonClient.normalizeManifestUrl("stremio://addon.example.org/manifest.json")
        )
        assertEquals(
            "https://addon.example.org/v1/manifest.json",
            StremioAddonClient.normalizeManifestUrl("https://addon.example.org/v1/")
        )
        assertNull(StremioAddonClient.normalizeManifestUrl("not-a-url"))
        assertNull(StremioAddonClient.normalizeManifestUrl(""))
    }

    @Test
    fun `parses valid Stremio manifest JSON`() {
        val json = """
            {
              "id": "org.example.openmovies",
              "name": "Open Archive Catalog",
              "version": "1.2.0",
              "description": "Public domain films",
              "resources": ["catalog", {"name": "stream", "types": ["movie"]}],
              "types": ["movie"],
              "catalogs": [
                {
                  "type": "movie",
                  "id": "open-movies",
                  "name": "Movies",
                  "extra": [{"name": "search", "isRequired": false}]
                }
              ]
            }
        """.trimIndent()
        val manifest = client.parseManifestJson(json, "https://addon.example.org/manifest.json")
        assertNotNull(manifest)
        assertEquals("Open Archive Catalog", manifest!!.name)
        assertEquals("https://addon.example.org", manifest.baseUrl)
        assertTrue(manifest.hasMovieStreams)
        assertEquals(1, manifest.searchableCatalogIds.size)
        assertEquals("open-movies", manifest.searchableCatalogIds.first().second)
    }

    @Test
    fun `parses Stremio catalog and direct HTTP plus infoHash streams`() {
        val catalogJson = """
            {
              "metas": [
                {
                  "id": "tt1727587",
                  "type": "movie",
                  "name": "Sintel",
                  "releaseInfo": "2010",
                  "poster": "https://example.org/sintel.jpg",
                  "imdbRating": "7.5",
                  "genres": ["Animation", "Fantasy"]
                }
              ]
            }
        """.trimIndent()
        val movies = client.parseCatalogJson(catalogJson)
        assertEquals(1, movies.size)
        assertEquals("Sintel", movies.first().title)
        assertEquals(2010, movies.first().year)
        assertEquals("tt1727587", movies.first().imdbId)

        val streamsJson = """
            {
              "streams": [
                {
                  "name": "OpenCDN 1080p",
                  "title": "Sintel.2010.1080p.H264.AAC.mp4",
                  "url": "https://cdn.example.org/sintel.mp4"
                },
                {
                  "name": "P2P Mirror",
                  "title": "Sintel.2010.1080p.WEB-DL.x264\n👤 42 💾 1.4 GB",
                  "infoHash": "0123456789abcdef0123456789abcdef01234567"
                }
              ]
            }
        """.trimIndent()
        val candidates = client.parseStreamsJson(streamsJson, "OpenArchive")
        assertEquals(2, candidates.size)
        assertEquals("https://cdn.example.org/sintel.mp4", candidates[0].magnetUri)
        assertEquals("0123456789abcdef0123456789abcdef01234567", candidates[1].infoHash)
        assertTrue(candidates[1].magnetUri.startsWith("magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567"))
        assertEquals(42, candidates[1].seeders)
    }

    @Test
    fun `builds and parses magnet links and cleans movie title plus year`() {
        val hash = "abcdef0123456789abcdef0123456789abcdef01"
        val magnet = StremioAddonClient.buildMagnetUri(hash, "Tears.of.Steel.2012.1080p.BluRay.x264")
        val parsed = StremioAddonClient.parseMagnetUri(magnet)
        assertNotNull(parsed)
        assertEquals(hash, parsed!!.infoHash)
        assertEquals("1080p", parsed.quality)

        val (title, year) = StremioAddonClient.extractCleanMovieTitleAndYear("Tears.of.Steel.2012.1080p.BluRay.x264.mkv")
        assertEquals("Tears of Steel", title)
        assertEquals(2012, year)
    }

    @Test
    fun `public domain demo catalog contains 4 playable open-license films`() {
        assertEquals(4, PublicDomainCatalog.DEMO_MOVIES.size)
        assertTrue(PublicDomainCatalog.DEMO_MOVIES.all { it.bestCandidate?.magnetUri?.startsWith("https://") == true })
    }
}
