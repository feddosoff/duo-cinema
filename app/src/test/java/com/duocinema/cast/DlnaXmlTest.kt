package com.duocinema.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DlnaXmlTest {

    @Test
    fun `escapeXml escapes all special XML characters without double escaping`() {
        val raw = "Tom & Jerry <2024> \"Special\" 'Cut'"
        val escaped = DlnaXml.escapeXml(raw)
        assertEquals(
            "Tom &amp; Jerry &lt;2024&gt; &quot;Special&quot; &apos;Cut&apos;",
            escaped
        )
    }

    @Test
    fun `buildDidlLite includes properly escaped title, video res, and subtitle res`() {
        val didl = DlnaXml.buildDidlLite(
            title = "Lock, Stock & Two Smoking Barrels",
            mediaUrl = "http://192.168.1.50:8765/stream?a=1&b=2",
            mimeType = "video/x-matroska",
            subtitleUrl = "http://192.168.1.50:8765/subs/dual.srt"
        )

        assertTrue(didl.contains("<DIDL-Lite"))
        assertTrue(didl.contains("<dc:title>Lock, Stock &amp; Two Smoking Barrels</dc:title>"))
        assertTrue(didl.contains("protocolInfo=\"http-get:*:video/x-matroska:*\""))
        assertTrue(didl.contains("http://192.168.1.50:8765/stream?a=1&amp;b=2"))
        assertTrue(didl.contains("http://192.168.1.50:8765/subs/dual.srt"))
        assertTrue(didl.contains("text/srt"))
        assertFalse(didl.contains(" & "))
    }

    @Test
    fun `buildSetAvTransportUriSoap escapes DIDL metadata inside CurrentURIMetaData`() {
        val didl = DlnaXml.buildDidlLite(
            title = "Movie & Test",
            mediaUrl = "http://192.168.1.50:8765/stream"
        )
        val soap = DlnaXml.buildSetAvTransportUriSoap(
            currentUri = "http://192.168.1.50:8765/stream",
            didlMetadata = didl
        )

        assertTrue(soap.contains("<u:SetAVTransportURI"))
        assertTrue(soap.contains("<CurrentURI>http://192.168.1.50:8765/stream</CurrentURI>"))
        assertTrue(soap.contains("<CurrentURIMetaData>&lt;DIDL-Lite"))
        assertTrue(soap.contains("&amp;amp;")) // escaped DIDL inside SOAP
    }

    @Test
    fun `buildPlayPauseSeekSoap produce valid UPnP actions and formatted timestamps`() {
        val play = DlnaXml.buildPlaySoap()
        val pause = DlnaXml.buildPauseSoap()
        val seek = DlnaXml.buildSeekSoap(targetPositionHhMmSs = DlnaXml.formatDurationHhMmSs(3723_000L))

        assertTrue(play.contains("<u:Play"))
        assertTrue(play.contains("<Speed>1</Speed>"))
        assertTrue(pause.contains("<u:Pause"))
        assertTrue(seek.contains("<u:Seek"))
        assertTrue(seek.contains("<Target>01:02:03</Target>"))
    }
}
