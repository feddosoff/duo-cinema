package com.duocinema.subtitles

import com.duocinema.domain.model.SubtitleSource
import com.duocinema.domain.model.SubtitleTrack
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleSearchEngineTest {

    @Test
    fun `parses OpenSubtitles REST JSON prioritizing moviehash match`() {
        val json = """
            {
              "data": [
                {
                  "id": "101",
                  "attributes": {
                    "language": "en",
                    "release": "Inception.2010.1080p.WEB-DL",
                    "moviehash_match": true,
                    "download_count": 5000,
                    "files": [{"file_id": 9001, "file_name": "inception.en.srt"}]
                  }
                },
                {
                  "id": "102",
                  "attributes": {
                    "language": "zh-cn",
                    "release": "Inception.2010.BluRay",
                    "moviehash_match": false,
                    "download_count": 1200,
                    "files": [{"file_id": 9002, "file_name": "inception.zh.srt"}]
                  }
                }
              ]
            }
        """.trimIndent()

        val tracks = SubtitleSearchEngine.parseOpenSubtitlesJson(json)
        assertEquals(2, tracks.size)
        assertEquals("en", tracks[0].language)
        assertTrue(tracks[0].movieHashMatched)
        assertEquals(SubtitleSource.OPENSUBTITLES_HASH, tracks[0].source)
        assertEquals("zh", tracks[1].language)
        assertEquals(SubtitleSource.OPENSUBTITLES_TEXT, tracks[1].source)
    }

    @Test
    fun `normalizes Chinese language tags cleanly`() {
        assertEquals("zh", SubtitleSearchEngine.normalizeLanguage("chi"))
        assertEquals("zh", SubtitleSearchEngine.normalizeLanguage("zh-CN"))
        assertEquals("zh", SubtitleSearchEngine.normalizeLanguage("zho"))
        assertEquals("en", SubtitleSearchEngine.normalizeLanguage("eng"))
    }

    @Test
    fun `resolves ASSRT download URL via detail endpoint when token is provided`() {
        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val reqUrl = chain.request().url.toString()
                assertTrue(reqUrl.contains("/v1/sub/detail"))
                assertTrue(reqUrl.contains("token=test-token"))
                assertTrue(reqUrl.contains("id=4567"))
                val json = """
                    {
                      "status": 0,
                      "sub": {
                        "subs": [{
                          "id": 4567,
                          "url": "https://file.assrt.net/archive.zip",
                          "filelist": [
                            {"f": "movie.ass", "url": "https://file.assrt.net/movie.ass"},
                            {"f": "movie.chs.srt", "url": "https://file.assrt.net/movie.chs.srt"}
                          ]
                        }]
                      }
                    }
                """.trimIndent()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(json.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val engine = SubtitleSearchEngine(httpClient = mockClient)
        val track = SubtitleTrack(
            id = "assrt_4567",
            language = "zh",
            title = "Movie ZH",
            source = SubtitleSource.ASSRT
        )

        val resolved = engine.resolveDownloadUrl(track, SubtitleApiKeys(assrtToken = "test-token"))
        assertEquals("https://file.assrt.net/movie.chs.srt", resolved)
        assertNull(engine.resolveDownloadUrl(track, SubtitleApiKeys(assrtToken = null)))
    }

    @Test
    fun `downloadAndParseTrack resolves ASSRT chs ass file and parses Dialogue cues`() = runBlocking {
        val assBody = """
            [Script Info]
            Title: Test Movie
            ScriptType: v4.00+

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:03.50,Default,,0,0,0,,{\an8}你好，世界！
            Dialogue: 0,0:00:04.00,0:00:06.25,Default,,0,0,0,,第二行字幕\NHello world
        """.trimIndent()

        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val reqUrl = chain.request().url.toString()
                when {
                    reqUrl.contains("/v1/sub/detail") -> {
                        val json = """
                            {
                              "status": 0,
                              "sub": {
                                "subs": [{
                                  "id": 7890,
                                  "url": "https://file.assrt.net/archive.zip",
                                  "filelist": [
                                    {"f": "movie.chs.ass", "url": "https://file.assrt.net/movie.chs.ass?token=abc"}
                                  ]
                                }]
                              }
                            }
                        """.trimIndent()
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(json.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    reqUrl == "https://file.assrt.net/movie.chs.ass?token=abc" -> {
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(assBody.toResponseBody("text/plain; charset=utf-8".toMediaType()))
                            .build()
                    }
                    else -> error("Unexpected request URL: $reqUrl")
                }
            })
            .build()

        val engine = SubtitleSearchEngine(httpClient = mockClient)
        val track = SubtitleTrack(
            id = "assrt_7890",
            language = "zh",
            title = "Movie CHS ASS",
            source = SubtitleSource.ASSRT
        )

        val parsedTrack = engine.downloadAndParseTrack(track, SubtitleApiKeys(assrtToken = "test-token"))
        assertEquals("ass", parsedTrack.format)
        assertEquals(2, parsedTrack.cues.size)
        assertEquals(1000L, parsedTrack.cues[0].startMs)
        assertEquals(3500L, parsedTrack.cues[0].endMs)
        assertEquals("你好，世界！", parsedTrack.cues[0].text)
        assertEquals(4000L, parsedTrack.cues[1].startMs)
        assertEquals(6250L, parsedTrack.cues[1].endMs)
        assertEquals("第二行字幕\nHello world", parsedTrack.cues[1].text)
    }

    @Test
    fun `parseAssrtDetailUrl falls back to sub url when filelist is null`() {
        val json = """
            {
              "status": 0,
              "sub": {
                "subs": [{
                  "id": 9999,
                  "url": "https://file.assrt.net/direct.srt",
                  "filelist": null
                }]
              }
            }
        """.trimIndent()

        assertEquals("https://file.assrt.net/direct.srt", SubtitleSearchEngine.parseAssrtDetailUrl(json))
    }

    @Test
    fun `parses keyless Stremio OpenSubtitles v3 JSON and legacy OpenSubtitles Chinese JSON`() {
        val stremioJson = """
            {
              "subtitles": [
                {
                  "id": "7733458",
                  "url": "https://subs5.strem.io/en/download/subencoding-stremio-utf8/src-api/file/1956306563",
                  "lang": "eng",
                  "m": "h",
                  "movieReleaseName": "Avengers.Endgame.2019.1080p.BluRay.x264-SPARKS",
                  "subtitleFileName": "Avengers.Endgame.srt"
                },
                {
                  "id": "999",
                  "url": "https://subs5.strem.io/file/999",
                  "lang": "fra",
                  "m": "i",
                  "movieReleaseName": "French Sub"
                }
              ]
            }
        """.trimIndent()
        val stremioTracks = SubtitleSearchEngine.parseStremioOpenSubtitlesV3Json(stremioJson, setOf("en", "zh"))
        assertEquals(1, stremioTracks.size)
        assertEquals("en", stremioTracks[0].language)
        assertTrue(stremioTracks[0].movieHashMatched)

        val legacyJson = """
            [
              {
                "IDSubtitleFile": "1956421467",
                "SubLanguageID": "chi",
                "MovieReleaseName": "avengers.endgame.2019.1080p.bluray.x264-sparks.简体&英文",
                "SubDownloadLink": "https://dl.opensubtitles.org/en/download/src-api/vrf-19b50c56/filead/1956421467.gz",
                "SubFormat": "ssa",
                "MatchedBy": "imdbid"
              }
            ]
        """.trimIndent()
        val legacyTracks = SubtitleSearchEngine.parseLegacyOpenSubtitlesJson(legacyJson)
        assertEquals(1, legacyTracks.size)
        assertEquals("zh", legacyTracks[0].language)
        assertEquals("ssa", legacyTracks[0].format)
    }

    @Test
    fun `unwrapCompressedSubtitle decompresses gzip subtitle payloads`() {
        val srt = "1\n00:00:01,000 --> 00:00:03,000\n你好世界\n"
        val baos = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(baos).use { it.write(srt.toByteArray(Charsets.UTF_8)) }
        val (unwrapped, _) = SubtitleSearchEngine.unwrapCompressedSubtitle(baos.toByteArray(), "sub.gz")
        val cues = SubtitleParser.parse(unwrapped, "srt")
        assertEquals(1, cues.size)
        assertEquals("你好世界", cues[0].text)
    }

    @Test
    fun `scoreReleaseMatch penalizes CAM and PAL 25fps mismatch and preserves SubFileName bilingual tags`() {
        val release = "Avengers.Endgame.2019.1080p.BluRay.x264-SPARKS"
        val camScore = SubtitleSearchEngine.scoreReleaseMatch("Avengers Endgame 2019 720p HDCAM-iMaX", release)
        val bluraySparksScore = SubtitleSearchEngine.scoreReleaseMatch("Avengers.Endgame.2019.1080p.BluRay.x264-SPARKS", release)
        assertTrue(bluraySparksScore > camScore + 50)

        // PAL 25fps vs 23.976fps cinema stream
        val webRelease = "Movie 2022 1080p WEBRip"
        val pal25Score = SubtitleSearchEngine.scoreReleaseMatch(
            subTitle = "1080p.AMZN.WEB-DL.DDP5.1.H.264-EVO",
            torrentRelease = webRelease,
            subFps = 25.0,
            videoFps = 23.976f
        )
        val cinema24Score = SubtitleSearchEngine.scoreReleaseMatch(
            subTitle = "Movie.2022.WEBRip.x264-NAISU",
            torrentRelease = webRelease,
            subFps = 23.976,
            videoFps = 23.976f
        )
        assertTrue("Expected 23.976fps ($cinema24Score) >> 25.0fps PAL ($pal25Score)", cinema24Score > pal25Score + 40)

        // Legacy OpenSubtitles JSON preserves rich SubFileName when MovieReleaseName is generic and filters wrong IMDb / SubBad
        val legacyJson = """
            [
              {
                "IDSubtitleFile": "1001",
                "IDMovieImdb": "11851548",
                "SubBad": "0",
                "MovieFPS": "23.976",
                "SubDownloadsCnt": "3420",
                "SubLanguageID": "chi",
                "MovieReleaseName": "Generic Movie Title",
                "SubFileName": "Movie.2022.2160p.AMZN.WEB-DL.DDP5.1-SMURF.简体.英文.ass",
                "SubDownloadLink": "https://dl.opensubtitles.org/en/download/filead/1001.gz",
                "SubFormat": "ass",
                "MatchedBy": "imdbid"
              },
              {
                "IDSubtitleFile": "1002",
                "IDMovieImdb": "1148204",
                "SubBad": "0",
                "SubLanguageID": "chi",
                "MovieReleaseName": "Wrong Prequel Movie BluRay",
                "SubDownloadLink": "https://dl.opensubtitles.org/en/download/filead/1002.gz",
                "SubFormat": "srt"
              },
              {
                "IDSubtitleFile": "1003",
                "IDMovieImdb": "11851548",
                "SubBad": "1",
                "SubLanguageID": "chi",
                "MovieReleaseName": "Bad Corrupted Sub",
                "SubDownloadLink": "https://dl.opensubtitles.org/en/download/filead/1003.gz",
                "SubFormat": "srt"
              }
            ]
        """.trimIndent()
        val parsed = SubtitleSearchEngine.parseLegacyOpenSubtitlesJson(
            rawJson = legacyJson,
            hashMatched = false,
            expectedImdbNumericId = "11851548"
        )
        assertEquals(1, parsed.size)
        assertTrue(parsed[0].title.contains("AMZN.WEB-DL"))
        assertTrue(parsed[0].title.contains("简体.英文"))
        assertEquals(23.976, parsed[0].fps ?: 0.0, 0.001)
        assertEquals(3420, parsed[0].downloadCount)
    }

    @Test
    fun `parses Stremio v3 fpsMilli and zhe bilingual flag and deduplicates identical OpenSubtitles file IDs`() {
        val stremioJson = """
            {
              "subtitles": [
                {
                  "id": "9211023",
                  "url": "https://subs5.strem.io/en/download/subencoding-stremio-utf8/src-api/file/1957782142",
                  "lang": "eng",
                  "m": "i",
                  "fpsMilli": 25000,
                  "movieReleaseName": "1080p.AMZN.WEB-DL.DDP5.1.H.264-EVO",
                  "subtitleFileName": "Orphan.First.Kill.2022.1080p.AMZN.WEB-DL-EVO.srt"
                },
                {
                  "id": "9663112",
                  "url": "https://subs5.strem.io/en/download/subencoding-stremio-utf8/src-api/file/1958230933",
                  "lang": "zhe",
                  "m": "i",
                  "fpsMilli": 23976,
                  "movieReleaseName": "Orphan.First.Kill.2022.2160p.BluRay-SWTYBLZ",
                  "subtitleFileName": "Orphan.First.Kill.2022.2160p.BluRay-SWTYBLZ.zh.srt"
                }
              ]
            }
        """.trimIndent()

        val stTracks = SubtitleSearchEngine.parseStremioOpenSubtitlesV3Json(stremioJson, setOf("en", "zh"))
        assertEquals(2, stTracks.size)
        assertEquals(25.0, stTracks[0].fps ?: 0.0, 0.001)
        assertEquals(23.976, stTracks[1].fps ?: 0.0, 0.001)
        assertTrue(stTracks[1].isBilingualHint)

        val legacyDup = SubtitleTrack(
            id = "osleg_1958230933",
            language = "zh",
            title = "Orphan.First.Kill.2022.2160p.BluRay-SWTYBLZ.zh",
            source = SubtitleSource.OPENSUBTITLES_TEXT,
            format = "srt",
            downloadUrl = "https://dl.opensubtitles.org/en/download/src-api/vrf-123/filead/1958230933.gz",
            fps = 23.976,
            downloadCount = 591,
            isBilingualHint = true
        )
        val merged = SubtitleSearchEngine.deduplicateAndMergeTracks(listOf(stTracks[1], legacyDup))
        assertEquals("Must collapse identical OpenSubtitles file 1958230933 into 1 track", 1, merged.size)
        assertEquals("osleg_1958230933", merged[0].id)
        assertEquals(591, merged[0].downloadCount)
        assertEquals(23.976, merged[0].fps ?: 0.0, 0.001)
        assertTrue(merged[0].isBilingualHint)
    }
}
