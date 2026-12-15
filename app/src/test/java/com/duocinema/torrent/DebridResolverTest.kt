package com.duocinema.torrent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test

class DebridResolverTest {

    @Test
    fun `pickLargestVideoFileId prefers largest video file over larger non-video archives`() {
        val resolver = DebridResolver(OkHttpClient())
        val filesJson = """
            [
              {"id": 1, "path": "/Sample/sample.mkv", "bytes": 50000000},
              {"id": 2, "path": "/Movie.2024.1080p.WEB-DL.mkv", "bytes": 3200000000},
              {"id": 3, "path": "/Extras/bonus.iso", "bytes": 9000000000}
            ]
        """.trimIndent()
        val array = Json.parseToJsonElement(filesJson).jsonArray
        assertEquals("2", resolver.pickLargestVideoFileId(array))
    }
}
