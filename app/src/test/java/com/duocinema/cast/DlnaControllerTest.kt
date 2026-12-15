package com.duocinema.cast

import com.duocinema.domain.model.CastMode
import com.duocinema.domain.model.ProjectorDevice
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DlnaControllerTest {

    @Test
    fun `parses AVTransport serviceType and controlURL including colon relative Rockchip CyberGarage paths`() {
        val xml = """
            <root xmlns="urn:schemas-upnp-org:device-1-0">
              <device>
                <friendlyName>QuickShare_1e93</friendlyName>
                <modelName>Rockchip Media Renderer</modelName>
                <serviceList>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                    <controlURL>/upnp/control/RenderingControl1</controlURL>
                  </service>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
                    <controlURL>_urn:schemas-upnp-org:service:AVTransport_control</controlURL>
                  </service>
                </serviceList>
              </device>
            </root>
        """.trimIndent()

        val device = DlnaController.parseDeviceDescription(xml, "http://192.168.1.6:38400")
        assertNotNull(device)
        assertEquals("QuickShare_1e93", device!!.name)
        assertEquals(
            "http://192.168.1.6:38400/_urn:schemas-upnp-org:service:AVTransport_control",
            device.controlUrl
        )
        assertEquals("urn:schemas-upnp-org:service:AVTransport:1", device.avTransportServiceType)
    }

    @Test
    fun `falls back to DEFAULT_AV_TRANSPORT_SERVICE when serviceType tag is blank`() {
        val xml = """
            <root>
              <device>
                <friendlyName>Old TV</friendlyName>
                <serviceList>
                  <service>
                    <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
                    <serviceType>   </serviceType>
                    <controlURL>/AVTransport/control</controlURL>
                  </service>
                </serviceList>
              </device>
            </root>
        """.trimIndent()

        val device = DlnaController.parseDeviceDescription(xml, "http://192.168.1.45:8080/desc.xml")
        assertNotNull(device)
        assertEquals(DlnaXml.DEFAULT_AV_TRANSPORT_SERVICE, device!!.avTransportServiceType)
        assertEquals("http://192.168.1.45:8080/AVTransport/control", device.controlUrl)
    }

    @Test
    fun `castMediaDetailed recovers when Rockchip QuickShare rejects video_x-matroska with UPnP 714 and Play returns 701 while TRANSITIONING`() = runBlocking {
        val actionsSeen = mutableListOf<String>()

        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                assertEquals("close", req.header("Connection"))
                val soapAction = req.header("SOAPAction").orEmpty()
                val bodyBuffer = Buffer()
                req.body?.writeTo(bodyBuffer)
                val bodyXml = bodyBuffer.readUtf8()

                val (code, respBody) = when {
                    soapAction.endsWith("#Stop\"") -> {
                        actionsSeen.add("Stop")
                        200 to "<s:Envelope><s:Body><u:StopResponse/></s:Body></s:Envelope>"
                    }
                    soapAction.endsWith("#SetAVTransportURI\"") -> {
                        if (bodyXml.contains("video/x-matroska")) {
                            actionsSeen.add("SetURI:mkv->714")
                            500 to """
                                <s:Envelope><s:Body><s:Fault><detail>
                                  <UPnPError><errorCode>714</errorCode><errorDescription>Illegal MIME-type</errorDescription></UPnPError>
                                </detail></s:Fault></s:Body></s:Envelope>
                            """.trimIndent()
                        } else {
                            actionsSeen.add("SetURI:mp4->200")
                            200 to "<s:Envelope><s:Body><u:SetAVTransportURIResponse/></s:Body></s:Envelope>"
                        }
                    }
                    soapAction.endsWith("#Play\"") -> {
                        actionsSeen.add("Play->701")
                        500 to """
                            <s:Envelope><s:Body><s:Fault><detail>
                              <UPnPError><errorCode>701</errorCode><errorDescription>Transition not available</errorDescription></UPnPError>
                            </detail></s:Fault></s:Body></s:Envelope>
                        """.trimIndent()
                    }
                    soapAction.endsWith("#GetTransportInfo\"") -> {
                        actionsSeen.add("GetTransportInfo->PLAYING")
                        200 to """
                            <s:Envelope><s:Body><u:GetTransportInfoResponse>
                              <CurrentTransportState>PLAYING</CurrentTransportState>
                            </u:GetTransportInfoResponse></s:Body></s:Envelope>
                        """.trimIndent()
                    }
                    else -> 400 to "Unexpected"
                }

                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "Internal Server Error")
                    .body(respBody.toResponseBody("text/xml; charset=utf-8".toMediaType()))
                    .build()
            })
            .build()

        val controller = DlnaController(httpClient = mockClient)
        val rockchipDevice = ProjectorDevice(
            id = "dlna_192.168.1.6_38400",
            name = "QuickShare_1e93",
            host = "192.168.1.6",
            port = 38400,
            mode = CastMode.DLNA,
            controlUrl = "http://192.168.1.6:38400/AVTransport/control",
            avTransportServiceType = DlnaXml.DEFAULT_AV_TRANSPORT_SERVICE,
            modelName = "Rockchip Media Renderer"
        )

        val result = controller.castMediaDetailed(
            device = rockchipDevice,
            title = "Avengers: Endgame",
            mediaUrl = "http://192.168.1.25:8765/stream/movie.mkv",
            mimeType = "video/x-matroska",
            subtitleUrl = "http://192.168.1.25:8765/subs/dual.srt"
        )

        assertTrue("Expected Rockchip fallback to succeed, got: ${result.message}", result.success)
        assertTrue(actionsSeen.contains("SetURI:mkv->714"))
        assertTrue(actionsSeen.contains("SetURI:mp4->200"))
        assertTrue(actionsSeen.contains("GetTransportInfo->PLAYING"))
    }

    @Test
    fun `live_ts burn-in stream sends DLNA live protocolInfo and falls back from video_mp2t to video_mpeg on 714`() = runBlocking {
        val seenMetadata = mutableListOf<String>()
        val mockClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val soapAction = req.header("SOAPAction").orEmpty()
                val bodyXml = Buffer().also { req.body?.writeTo(it) }.readUtf8()

                val (code, respBody) = when {
                    soapAction.endsWith("#Stop\"") ->
                        200 to "<s:Envelope><s:Body><u:StopResponse/></s:Body></s:Envelope>"
                    soapAction.endsWith("#SetAVTransportURI\"") -> {
                        seenMetadata.add(bodyXml)
                        if (bodyXml.contains("video/mp2t")) {
                            500 to "<s:Envelope><s:Body><s:Fault><detail><UPnPError><errorCode>714</errorCode></UPnPError></detail></s:Fault></s:Body></s:Envelope>"
                        } else {
                            200 to "<s:Envelope><s:Body><u:SetAVTransportURIResponse/></s:Body></s:Envelope>"
                        }
                    }
                    soapAction.endsWith("#Play\"") ->
                        200 to "<s:Envelope><s:Body><u:PlayResponse/></s:Body></s:Envelope>"
                    else -> 400 to "Unexpected"
                }

                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "Error")
                    .body(respBody.toResponseBody("text/xml; charset=utf-8".toMediaType()))
                    .build()
            })
            .build()

        val controller = DlnaController(httpClient = mockClient)
        val qiyiDevice = ProjectorDevice(
            id = "dlna_192.168.1.6_39620",
            name = "奇异果TV官方投屏-康佳(6)",
            host = "192.168.1.6",
            port = 39620,
            mode = CastMode.DLNA,
            controlUrl = "http://192.168.1.6:39620/upnp/control/AVTransport1",
            avTransportServiceType = DlnaXml.DEFAULT_AV_TRANSPORT_SERVICE,
            modelName = "Windows Media Player"
        )

        val result = controller.castMediaDetailed(
            device = qiyiDevice,
            title = "Orphan: First Kill",
            mediaUrl = "http://192.168.1.25:8765/stream/live.ts",
            mimeType = "video/mp2t",
            subtitleUrl = null,
            durationMs = 5_920_000L // 01:38:40
        )

        assertTrue("Expected live.ts DLNA cast to succeed, got: ${result.message}", result.success)
        assertEquals(2, seenMetadata.size)
        assertTrue(seenMetadata[0].contains("DLNA.ORG_OP=00;DLNA.ORG_CI=1"))
        assertTrue(seenMetadata[0].contains("duration=&quot;01:38:40&quot;"))
        assertTrue(seenMetadata[1].contains("video/mpeg"))
    }
}
