package com.duocinema.cast

object DlnaXml {

    const val DEFAULT_AV_TRANSPORT_SERVICE = "urn:schemas-upnp-org:service:AVTransport:1"

    fun escapeXml(input: String): String {
        val sb = StringBuilder(input.length + 16)
        for (ch in input) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun buildDidlLite(
        title: String,
        mediaUrl: String,
        mimeType: String = "video/x-matroska",
        subtitleUrl: String? = null,
        durationMs: Long = 0L
    ): String {
        val escTitle = escapeXml(title)
        val escMediaUrl = escapeXml(mediaUrl)
        val escMime = escapeXml(mimeType)
        val durationAttr = if (durationMs > 0L) " duration=\"${formatDurationHhMmSs(durationMs)}\"" else ""
        val subRes = if (!subtitleUrl.isNullOrBlank()) {
            val escSub = escapeXml(subtitleUrl)
            """
            <res protocolInfo="http-get:*:text/srt:*">$escSub</res>
            <sec:CaptionInfoEx sec:type="srt">$escSub</sec:CaptionInfoEx>
            <sec:CaptionInfo sec:type="srt">$escSub</sec:CaptionInfo>
            <pv:subtitleFileUri>$escSub</pv:subtitleFileUri>
            <pv:subtitleFileType>srt</pv:subtitleFileType>
            """.trimIndent()
        } else {
            ""
        }

        return """
            <DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns:sec="http://www.sec.co.kr/" xmlns:pv="http://www.pv.com/pvns/">
              <item id="0" parentID="-1" restricted="1">
                <dc:title>$escTitle</dc:title>
                <upnp:class>object.item.videoItem.movie</upnp:class>
                <res$durationAttr protocolInfo="http-get:*:$escMime:*">$escMediaUrl</res>
                $subRes
              </item>
            </DIDL-Lite>
        """.trimIndent()
    }

    /**
     * Compact single-line DIDL-Lite without custom vendor namespaces for strict CyberGarage / Rockchip UPnP parsers.
     */
    fun buildMinimalDidlLite(
        title: String,
        mediaUrl: String,
        mimeType: String = "video/*",
        isLiveStream: Boolean = false,
        durationMs: Long = 0L
    ): String {
        val escTitle = escapeXml(title)
        val escMediaUrl = escapeXml(mediaUrl)
        val escMime = escapeXml(mimeType)
        val dlnaFlags = if (isLiveStream) "DLNA.ORG_OP=00;DLNA.ORG_CI=1" else "DLNA.ORG_OP=01;DLNA.ORG_CI=0"
        val durationAttr = if (durationMs > 0L) " duration=\"${formatDurationHhMmSs(durationMs)}\"" else ""
        return """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"><item id="0" parentID="-1" restricted="1"><dc:title>$escTitle</dc:title><upnp:class>object.item.videoItem</upnp:class><res$durationAttr protocolInfo="http-get:*:$escMime:$dlnaFlags">$escMediaUrl</res></item></DIDL-Lite>"""
    }

    fun buildSetAvTransportUriSoap(
        instanceId: Int = 0,
        currentUri: String,
        didlMetadata: String,
        serviceType: String = DEFAULT_AV_TRANSPORT_SERVICE
    ): String {
        val escUri = escapeXml(currentUri)
        val escMeta = escapeXml(didlMetadata)
        val escSvc = escapeXml(serviceType)
        return """
            <?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
              <s:Body>
                <u:SetAVTransportURI xmlns:u="$escSvc">
                  <InstanceID>$instanceId</InstanceID>
                  <CurrentURI>$escUri</CurrentURI>
                  <CurrentURIMetaData>$escMeta</CurrentURIMetaData>
                </u:SetAVTransportURI>
              </s:Body>
            </s:Envelope>
        """.trimIndent()
    }

    fun buildPlaySoap(
        instanceId: Int = 0,
        speed: String = "1",
        serviceType: String = DEFAULT_AV_TRANSPORT_SERVICE
    ): String {
        val escSvc = escapeXml(serviceType)
        val escSpeed = escapeXml(speed)
        return """
            <?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
              <s:Body>
                <u:Play xmlns:u="$escSvc">
                  <InstanceID>$instanceId</InstanceID>
                  <Speed>$escSpeed</Speed>
                </u:Play>
              </s:Body>
            </s:Envelope>
        """.trimIndent()
    }

    fun buildPauseSoap(
        instanceId: Int = 0,
        serviceType: String = DEFAULT_AV_TRANSPORT_SERVICE
    ): String {
        val escSvc = escapeXml(serviceType)
        return """
            <?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
              <s:Body>
                <u:Pause xmlns:u="$escSvc">
                  <InstanceID>$instanceId</InstanceID>
                </u:Pause>
              </s:Body>
            </s:Envelope>
        """.trimIndent()
    }

    fun buildStopSoap(
        instanceId: Int = 0,
        serviceType: String = DEFAULT_AV_TRANSPORT_SERVICE
    ): String {
        val escSvc = escapeXml(serviceType)
        return """
            <?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
              <s:Body>
                <u:Stop xmlns:u="$escSvc">
                  <InstanceID>$instanceId</InstanceID>
                </u:Stop>
              </s:Body>
            </s:Envelope>
        """.trimIndent()
    }

    fun buildGetTransportInfoSoap(
        instanceId: Int = 0,
        serviceType: String = DEFAULT_AV_TRANSPORT_SERVICE
    ): String {
        val escSvc = escapeXml(serviceType)
        return """
            <?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
              <s:Body>
                <u:GetTransportInfo xmlns:u="$escSvc">
                  <InstanceID>$instanceId</InstanceID>
                </u:GetTransportInfo>
              </s:Body>
            </s:Envelope>
        """.trimIndent()
    }

    fun buildSeekSoap(
        instanceId: Int = 0,
        targetPositionHhMmSs: String,
        unit: String = "REL_TIME",
        serviceType: String = DEFAULT_AV_TRANSPORT_SERVICE
    ): String {
        val escSvc = escapeXml(serviceType)
        val escUnit = escapeXml(unit)
        val escTarget = escapeXml(targetPositionHhMmSs)
        return """
            <?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
              <s:Body>
                <u:Seek xmlns:u="$escSvc">
                  <InstanceID>$instanceId</InstanceID>
                  <Unit>$escUnit</Unit>
                  <Target>$escTarget</Target>
                </u:Seek>
              </s:Body>
            </s:Envelope>
        """.trimIndent()
    }

    fun formatDurationHhMmSs(positionMs: Long): String {
        val totalSec = (positionMs.coerceAtLeast(0L)) / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return String.format(java.util.Locale.US, "%02d:%02d:%02d", h, m, s)
    }
}
