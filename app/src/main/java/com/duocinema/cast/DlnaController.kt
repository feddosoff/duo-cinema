package com.duocinema.cast

import android.content.Context
import com.duocinema.domain.model.CastMode
import com.duocinema.domain.model.ProjectorDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.TimeUnit

data class DlnaCastResult(
    val success: Boolean,
    val message: String
)

internal data class SoapCallOutcome(
    val isSuccess: Boolean,
    val httpCode: Int = 0,
    val upnpErrorCode: String? = null,
    val upnpErrorDesc: String? = null,
    val responseBody: String = "",
    val networkError: String? = null
) {
    fun summary(): String = when {
        !upnpErrorCode.isNullOrBlank() -> "UPnP $upnpErrorCode${upnpErrorDesc?.let { " ($it)" } ?: ""}"
        httpCode > 0 -> "HTTP $httpCode"
        !networkError.isNullOrBlank() -> networkError
        else -> "нет ответа"
    }
}

class DlnaController(
    private val httpClient: OkHttpClient = defaultClient(),
    private val appContext: Context? = null
) {

    private val fastProbeHttpClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .connectTimeout(1800, TimeUnit.MILLISECONDS)
            .readTimeout(2800, TimeUnit.MILLISECONDS)
            .build()
    }

    suspend fun discoverRenderers(
        timeoutMs: Int = 2_800,
        knownHostsHint: List<String> = emptyList()
    ): List<ProjectorDevice> =
        withContext(Dispatchers.IO) {
            val locations = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
            val searchTargets = listOf(
                "urn:schemas-upnp-org:device:MediaRenderer:1",
                "urn:schemas-upnp-org:service:AVTransport:1",
                "upnp:rootdevice"
            )

            fun buildMSearchBytes(hostHeader: String, st: String): ByteArray = buildString {
                append("M-SEARCH * HTTP/1.1\r\n")
                append("HOST: $hostHeader\r\n")
                append("MAN: \"ssdp:discover\"\r\n")
                append("MX: 2\r\n")
                append("ST: $st\r\n")
                append("\r\n")
            }.toByteArray(Charsets.UTF_8)

            fun runSsdpQuery(
                destinations: List<InetAddress>,
                bindLocalIp: String?,
                durationMs: Long
            ) {
                if (destinations.isEmpty()) return
                runCatching {
                    val socket = if (bindLocalIp != null && bindLocalIp != "127.0.0.1") {
                        DatagramSocket(InetSocketAddress(InetAddress.getByName(bindLocalIp), 0))
                    } else {
                        DatagramSocket()
                    }
                    socket.use { sock ->
                        sock.broadcast = true
                        sock.soTimeout = 300

                        fun sendBurst() {
                            for (dest in destinations) {
                                val hostHeader = if (dest.isMulticastAddress) "239.255.255.250:1900" else "${dest.hostAddress}:1900"
                                for (st in searchTargets) {
                                    val bytes = buildMSearchBytes(hostHeader, st)
                                    runCatching { sock.send(DatagramPacket(bytes, bytes.size, dest, 1900)) }
                                }
                            }
                        }

                        val startMs = System.currentTimeMillis()
                        val deadline = startMs + durationMs
                        var sentSecond = false
                        sendBurst()

                        val buf = ByteArray(4096)
                        while (System.currentTimeMillis() < deadline) {
                            if (!sentSecond && System.currentTimeMillis() - startMs >= 750L) {
                                sentSecond = true
                                sendBurst()
                            }
                            try {
                                val respPacket = DatagramPacket(buf, buf.size)
                                sock.receive(respPacket)
                                val respText = String(respPacket.data, 0, respPacket.length, Charsets.UTF_8)
                                extractHeader(respText, "LOCATION")?.let { locations.add(it) }
                            } catch (_: SocketTimeoutException) {
                                // Continue polling until deadline
                            }
                        }
                    }
                }
            }

            val lanIp = NetworkUtils.getLocalLanIpAddress()
            val subnetPrefix = lanIp.takeIf { it.count { c -> c == '.' } == 3 && !it.startsWith("127.") }
                ?.substringBeforeLast('.')

            // Build multicast + LAN broadcast + known-host unicast SSDP destinations!
            // Under Per-App VPN (Hysteria2), multicast 239.255.255.250 is often swallowed by tun0,
            // while LAN unicast & /24 broadcast pass straight through Bypass-LAN!
            val primaryTargets = buildList {
                runCatching { add(InetAddress.getByName("239.255.255.250")) }
                if (subnetPrefix != null) {
                    runCatching { add(InetAddress.getByName("$subnetPrefix.255")) }
                }
                for (hintHost in knownHostsHint.distinct()) {
                    if (hintHost.isNotBlank() && hintHost != "127.0.0.1") {
                        runCatching { add(InetAddress.getByName(hintHost)) }
                    }
                }
            }

            val discoveredUnicastHosts = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
            knownHostsHint.filter { it.isNotBlank() && it != "127.0.0.1" }.forEach { discoveredUnicastHosts.add(it) }

            NetworkUtils.withWifiMulticastLock(appContext, "DuoSsdp") {
                coroutineScope {
                    val jobs = buildList {
                        // 1. SSDP over default socket (multicast + broadcast + known hosts)
                        add(async(Dispatchers.IO) { runSsdpQuery(primaryTargets, null, timeoutMs.toLong()) })
                        // 2. SSDP bound to physical Wi-Fi IPv4
                        if (lanIp != "127.0.0.1") {
                            add(async(Dispatchers.IO) { runSsdpQuery(primaryTargets, lanIp, timeoutMs.toLong()) })
                        }
                        // 3. VPN-proof /24 LAN TCP sweep for QuickShare (:38400) & 奇异果TV (:39620) in ~1.0s!
                        if (subnetPrefix != null) {
                            add(async(Dispatchers.IO) {
                                val tcpHosts = sweepSubnetForProjectorHosts(subnetPrefix, excludeIp = lanIp)
                                discoveredUnicastHosts.addAll(tcpHosts)
                                // Send direct Unicast SSDP M-SEARCH to every newly discovered projector IP on :1900
                                // so Platinum UPnP (奇异果TV / WMP) replies with its exact dynamic port & UUID XML URL!
                                val newlyFound = tcpHosts.filter { it !in knownHostsHint }
                                if (newlyFound.isNotEmpty()) {
                                    val addrs = newlyFound.mapNotNull { h -> runCatching { InetAddress.getByName(h) }.getOrNull() }
                                    runSsdpQuery(addrs, null, 1_100L)
                                }
                            })
                        }
                    }
                    jobs.awaitAll()
                }
            }

            val ssdpDevices = coroutineScope {
                locations.toList()
                    .map { loc -> async(Dispatchers.IO) { fetchDeviceDescription(loc) } }
                    .awaitAll()
                    .filterNotNull()
            }

            // Direct unicast port sweep on all discovered projector IPs (catches QuickShare + 奇异果TV even if UDP 1900 is quiet!)
            val allCandidateHosts = (ssdpDevices.map { it.host } + discoveredUnicastHosts).distinct()
            val extraDevices = if (allCandidateHosts.isNotEmpty()) {
                coroutineScope {
                    allCandidateHosts.flatMap { host ->
                        val alreadyFoundPorts = ssdpDevices.filter { it.host == host }.mapTo(HashSet()) { it.port }
                        CHINESE_TV_EXTRA_PORTS
                            .filter { it !in alreadyFoundPorts }
                            .map { port ->
                                async(Dispatchers.IO) { probeHostPortQuick(host, port) }
                            }
                    }.awaitAll().filterNotNull()
                }
            } else {
                emptyList()
            }

            (ssdpDevices + extraDevices)
                .distinctBy { "${it.host}:${it.port}" }
        }

    /**
     * Scans the local `/24` LAN subnet (`1..254`) via fast non-blocking TCP connects (180ms timeout, 48 workers)
     * for known projector ports (`38400` Rockchip QuickShare, `39620` 奇异果TV). Immune to VPN multicast blocking!
     */
    private suspend fun sweepSubnetForProjectorHosts(
        subnetPrefix: String,
        excludeIp: String
    ): List<String> = coroutineScope {
        val sem = Semaphore(48)
        val probePorts = intArrayOf(38400, 39620)
        (1..254).mapNotNull { lastOctet ->
            val ip = "$subnetPrefix.$lastOctet"
            if (ip == excludeIp) return@mapNotNull null
            async(Dispatchers.IO) {
                sem.withPermit {
                    for (p in probePorts) {
                        val open = runCatching {
                            java.net.Socket().use { s ->
                                s.connect(InetSocketAddress(ip, p), 180)
                                true
                            }
                        }.getOrDefault(false)
                        if (open) return@withPermit ip
                    }
                    null
                }
            }
        }.awaitAll().filterNotNull()
    }

    /**
     * Direct unicast discovery for a manually entered projector IP:
     * sends Unicast SSDP `M-SEARCH` directly to `host:1900` (catches 奇异果TV with any random port/UUID!)
     * AND probes standard ports (`39620`, `38400`, `49152..49154`, etc.), returning ALL renderers found on that host.
     */
    suspend fun probeDirectRenderers(host: String, explicitPort: Int? = null): List<ProjectorDevice> =
        withContext(Dispatchers.IO) {
            val found = ArrayList<ProjectorDevice>()
            if (explicitPort == null) {
                val unicastLocations = LinkedHashSet<String>()
                runCatching {
                    val dest = InetAddress.getByName(host)
                    DatagramSocket().use { sock ->
                        sock.soTimeout = 300
                        for (st in listOf(
                            "urn:schemas-upnp-org:device:MediaRenderer:1",
                            "urn:schemas-upnp-org:service:AVTransport:1",
                            "upnp:rootdevice"
                        )) {
                            val q = ("M-SEARCH * HTTP/1.1\r\nHOST: $host:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 1\r\nST: $st\r\n\r\n")
                                .toByteArray(Charsets.UTF_8)
                            runCatching { sock.send(DatagramPacket(q, q.size, dest, 1900)) }
                        }
                        val deadline = System.currentTimeMillis() + 1_200L
                        val buf = ByteArray(4096)
                        while (System.currentTimeMillis() < deadline) {
                            try {
                                val pkt = DatagramPacket(buf, buf.size)
                                sock.receive(pkt)
                                val txt = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                                extractHeader(txt, "LOCATION")?.let { unicastLocations.add(it) }
                            } catch (_: SocketTimeoutException) {
                            }
                        }
                    }
                }
                val fromSsdp = coroutineScope {
                    unicastLocations.map { loc -> async(Dispatchers.IO) { fetchDeviceDescription(loc) } }
                        .awaitAll()
                        .filterNotNull()
                }
                found.addAll(fromSsdp)
            }

            val alreadyPorts = found.mapTo(HashSet()) { it.port }
            val ports = if (explicitPort != null) listOf(explicitPort) else CHINESE_TV_EXTRA_PORTS.filter { it !in alreadyPorts }
            val fromPorts = coroutineScope {
                ports.map { p -> async(Dispatchers.IO) { probeHostPortQuick(host, p) } }
                    .awaitAll()
                    .filterNotNull()
            }
            found.addAll(fromPorts)
            found.distinctBy { "${it.host}:${it.port}" }
        }

    suspend fun probeDirectRenderer(host: String, explicitPort: Int? = null): ProjectorDevice? =
        probeDirectRenderers(host, explicitPort).firstOrNull()

    private fun probeHostPortQuick(host: String, port: Int): ProjectorDevice? {
        // Quick TCP reachability check (250ms) before trying XML paths so closed ports return instantly!
        val reachable = runCatching {
            java.net.Socket().use { s ->
                s.connect(InetSocketAddress(host, port), 250)
                true
            }
        }.getOrDefault(false)
        if (!reachable) return null

        val paths = listOf(
            "/description.xml",
            "/rootDesc.xml",
            "/DeviceDescription.xml",
            "/dlna/desc.xml",
            "/dmr/desc.xml",
            "/upnp/dev/desc.xml",
            "/dev/desc.xml",
            "/"
        )
        for (path in paths) {
            val dev = fetchDeviceDescription("http://$host:$port$path")
            if (dev != null) return dev
        }
        return null
    }

    suspend fun castMedia(
        device: ProjectorDevice,
        title: String,
        mediaUrl: String,
        mimeType: String = "video/x-matroska",
        subtitleUrl: String? = null,
        durationMs: Long = 0L
    ): Boolean = castMediaDetailed(device, title, mediaUrl, mimeType, subtitleUrl, durationMs).success

    /**
     * Multi-stage Rockchip QuickShare / CyberGarage / Platinum UPnP compatible cast handshake:
     * 1. Best-effort `Stop` to reset any stuck previous transport state (avoids UPnP 701).
     * 2. 4-stage `SetAVTransportURI` metadata fallback:
     *    - Stage 1: Full DIDL-Lite with original MIME + Samsung/LG/PV subtitle tags,
     *    - Stage 2: Full DIDL-Lite with universal `video/mp4` MIME (bypasses Rockchip UPnP 714 on `video/x-matroska`),
     *    - Stage 3: Minimal single-line wildcard video DIDL-Lite without vendor XML tags,
     *    - Stage 4: Empty `CurrentURIMetaData` (`""`) accepted unconditionally by all CyberGarage renderers.
     * 3. Settled `Play` (`Connection: close`) + retry/transport-state check if renderer auto-transitions (`701`).
     */
    suspend fun castMediaDetailed(
        device: ProjectorDevice,
        title: String,
        mediaUrl: String,
        mimeType: String = "video/x-matroska",
        subtitleUrl: String? = null,
        durationMs: Long = 0L
    ): DlnaCastResult = withContext(Dispatchers.IO) {
        val controlUrl = device.controlUrl
            ?: return@withContext DlnaCastResult(false, "У ${device.name} не найден AVTransport controlURL")
        val svc = device.avTransportServiceType ?: DlnaXml.DEFAULT_AV_TRANSPORT_SERVICE

        // Step 0: Best-effort Stop (clears stuck PLAYING/PAUSED state on Rockchip QuickShare / 奇异果TV)
        val stopOutcome = sendSoapDetailed(controlUrl, svc, "Stop", DlnaXml.buildStopSoap(serviceType = svc))
        if (stopOutcome.isSuccess) {
            delay(180L)
        }

        val isLiveTs = mediaUrl.substringBefore('?').endsWith(".ts", ignoreCase = true) ||
            mimeType.equals("video/mp2t", ignoreCase = true)
        val metadataCandidates = buildList {
            if (isLiveTs) {
                // Live MPEG-TS burn-in stream: subtitles are already rendered into H.264 frames, so use clean
                // standard UPnP videoItem metadata (`video/mp2t` -> `video/mpeg` -> `video/*` -> empty)
                add(DlnaXml.buildMinimalDidlLite(title, mediaUrl, "video/mp2t", isLiveStream = true, durationMs = durationMs))
                add(DlnaXml.buildMinimalDidlLite(title, mediaUrl, "video/mpeg", isLiveStream = true, durationMs = durationMs))
                add(DlnaXml.buildMinimalDidlLite(title, mediaUrl, "video/*", isLiveStream = true, durationMs = durationMs))
                add("")
            } else {
                add(DlnaXml.buildDidlLite(title, mediaUrl, mimeType, subtitleUrl, durationMs = durationMs))
                if (!mimeType.equals("video/mp4", ignoreCase = true)) {
                    add(DlnaXml.buildDidlLite(title, mediaUrl, "video/mp4", subtitleUrl, durationMs = durationMs))
                }
                add(DlnaXml.buildMinimalDidlLite(title, mediaUrl, "video/*", durationMs = durationMs))
                add("")
            }
        }.distinct()

        var setOutcome: SoapCallOutcome? = null
        for (didl in metadataCandidates) {
            val soap = DlnaXml.buildSetAvTransportUriSoap(
                currentUri = mediaUrl,
                didlMetadata = didl,
                serviceType = svc
            )
            val attempt = sendSoapDetailed(controlUrl, svc, "SetAVTransportURI", soap)
            setOutcome = attempt
            if (attempt.isSuccess) break
            // On hard TCP/network failure (e.g. unreachable socket), don't spam 4 timeouts
            if (attempt.httpCode == 0 && !attempt.networkError.isNullOrBlank()) break
        }

        if (setOutcome?.isSuccess != true) {
            val reason = setOutcome?.summary() ?: "нет ответа"
            return@withContext DlnaCastResult(
                success = false,
                message = "Не удалось передать ссылку на ${device.name} ($reason)"
            )
        }

        // Give Rockchip MediaPlayer a short beat to open the HTTP stream before Play
        delay(320L)
        val playSoap = DlnaXml.buildPlaySoap(serviceType = svc)
        var playOutcome = sendSoapDetailed(controlUrl, svc, "Play", playSoap)
        if (playOutcome.isSuccess) {
            return@withContext DlnaCastResult(true, "Трансляция на ${device.name} (DLNA)")
        }

        // Many Rockchip QuickShare / CyberGarage builds auto-enter TRANSITIONING/PLAYING right after SetAVTransportURI
        // and reply 701 (Transition not available) to an immediate Play! Verify transport state & retry once.
        delay(550L)
        val infoOutcome = sendSoapDetailed(controlUrl, svc, "GetTransportInfo", DlnaXml.buildGetTransportInfoSoap(serviceType = svc))
        val transportState = extractTag(infoOutcome.responseBody, "CurrentTransportState")?.uppercase().orEmpty()
        if (transportState == "PLAYING" || transportState == "TRANSITIONING") {
            return@withContext DlnaCastResult(true, "Трансляция на ${device.name} (DLNA)")
        }

        playOutcome = sendSoapDetailed(controlUrl, svc, "Play", playSoap)
        if (playOutcome.isSuccess) {
            return@withContext DlnaCastResult(true, "Трансляция на ${device.name} (DLNA)")
        }

        DlnaCastResult(
            success = false,
            message = "Ссылка принята ${device.name}, но старт отклонен (${playOutcome.summary()}). Попробуйте веб-ссылку /tv ниже."
        )
    }

    suspend fun play(device: ProjectorDevice): Boolean = withContext(Dispatchers.IO) {
        val controlUrl = device.controlUrl ?: return@withContext false
        val svc = device.avTransportServiceType ?: DlnaXml.DEFAULT_AV_TRANSPORT_SERVICE
        sendSoapDetailed(controlUrl, svc, "Play", DlnaXml.buildPlaySoap(serviceType = svc)).isSuccess
    }

    suspend fun pause(device: ProjectorDevice): Boolean = withContext(Dispatchers.IO) {
        val controlUrl = device.controlUrl ?: return@withContext false
        val svc = device.avTransportServiceType ?: DlnaXml.DEFAULT_AV_TRANSPORT_SERVICE
        sendSoapDetailed(controlUrl, svc, "Pause", DlnaXml.buildPauseSoap(serviceType = svc)).isSuccess
    }

    suspend fun stop(device: ProjectorDevice): Boolean = withContext(Dispatchers.IO) {
        val controlUrl = device.controlUrl ?: return@withContext false
        val svc = device.avTransportServiceType ?: DlnaXml.DEFAULT_AV_TRANSPORT_SERVICE
        sendSoapDetailed(controlUrl, svc, "Stop", DlnaXml.buildStopSoap(serviceType = svc)).isSuccess
    }

    suspend fun seek(device: ProjectorDevice, positionMs: Long): Boolean = withContext(Dispatchers.IO) {
        val controlUrl = device.controlUrl ?: return@withContext false
        val svc = device.avTransportServiceType ?: DlnaXml.DEFAULT_AV_TRANSPORT_SERVICE
        val target = DlnaXml.formatDurationHhMmSs(positionMs)
        sendSoapDetailed(
            controlUrl,
            svc,
            "Seek",
            DlnaXml.buildSeekSoap(targetPositionHhMmSs = target, serviceType = svc)
        ).isSuccess
    }

    private fun executeHttpWithLanFallback(req: Request, client: OkHttpClient = httpClient): okhttp3.Response {
        return try {
            client.newCall(req).execute()
        } catch (primaryErr: Exception) {
            val fallback = NetworkUtils.buildOptionalWifiFallbackHttpClient(appContext, client)
                ?: throw primaryErr
            fallback.newCall(req).execute()
        }
    }

    internal fun sendSoapDetailed(
        controlUrl: String,
        serviceType: String,
        action: String,
        soapBody: String
    ): SoapCallOutcome {
        return try {
            val req = Request.Builder()
                .url(controlUrl)
                .post(soapBody.toRequestBody("text/xml; charset=\"utf-8\"".toMediaType()))
                .header("SOAPAction", "\"$serviceType#$action\"")
                .header("Connection", "close")
                .header("User-Agent", "UPnP/1.0 DLNADOC/1.50 DuoCinema/1.0")
                .build()
            executeHttpWithLanFallback(req).use { resp ->
                val body = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
                if (resp.isSuccessful) {
                    SoapCallOutcome(isSuccess = true, httpCode = resp.code, responseBody = body)
                } else {
                    val errCode = extractTag(body, "errorCode")
                    val errDesc = extractTag(body, "errorDescription")
                    SoapCallOutcome(
                        isSuccess = false,
                        httpCode = resp.code,
                        upnpErrorCode = errCode,
                        upnpErrorDesc = errDesc,
                        responseBody = body
                    )
                }
            }
        } catch (e: Exception) {
            SoapCallOutcome(
                isSuccess = false,
                networkError = e.localizedMessage?.take(60) ?: e.javaClass.simpleName
            )
        }
    }

    private fun fetchDeviceDescription(locationUrl: String): ProjectorDevice? = runCatching {
        val req = Request.Builder()
            .url(locationUrl)
            .header("Connection", "close")
            .build()
        val xml = executeHttpWithLanFallback(req, client = fastProbeHttpClient).use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            resp.body?.string()
        } ?: return@runCatching null
        parseDeviceDescription(xml, locationUrl)
    }.getOrNull()

    private fun extractHeader(ssdpResponse: String, name: String): String? {
        return ssdpResponse.lines()
            .firstOrNull { it.startsWith("$name:", ignoreCase = true) }
            ?.substringAfter(":")?.trim()
    }

    internal data class AvTransportServiceInfo(
        val controlUrl: String,
        val serviceType: String
    )

    companion object {
        private val CHINESE_TV_EXTRA_PORTS = listOf(
            39620, 38400, 49152, 49153, 49154, 39621, 39622, 9958, 5201, 5200, 8200, 8080
        )

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        internal fun resolveControlUrl(locationUrl: String, rawControlUrl: String, urlBase: String? = null): String {
            val cleanControl = rawControlUrl.trim()
            if (cleanControl.startsWith("http://", ignoreCase = true) ||
                cleanControl.startsWith("https://", ignoreCase = true)
            ) {
                return cleanControl
            }
            val baseStr = urlBase?.trim()?.takeIf { it.startsWith("http", ignoreCase = true) } ?: locationUrl.trim()
            val baseUri = URI(baseStr)
            // Protect against relative UPnP paths containing colons (e.g. `_urn:schemas-upnp-org:service:AVTransport_control`)
            // which java.net.URI.resolve() otherwise misinterprets as a URI scheme!
            val safeRelative = if (cleanControl.startsWith("/")) {
                cleanControl
            } else {
                val basePath = baseUri.path.orEmpty()
                val dirPrefix = if (basePath.contains('/')) basePath.substringBeforeLast('/') + "/" else "/"
                dirPrefix + cleanControl
            }
            val portPart = if (baseUri.port > 0) ":${baseUri.port}" else ""
            return "${baseUri.scheme}://${baseUri.host}$portPart$safeRelative"
        }

        internal fun parseDeviceDescription(xml: String, locationUrl: String): ProjectorDevice? = runCatching {
            val uri = URI(locationUrl.trim())
            val friendlyName = extractTag(xml, "friendlyName") ?: uri.host
            val manufacturer = extractTag(xml, "manufacturer")
            val modelName = extractTag(xml, "modelName")
            val urlBase = extractTag(xml, "URLBase")
            val serviceInfo = extractAvTransportService(xml) ?: return@runCatching null
            val resolvedControl = resolveControlUrl(locationUrl, serviceInfo.controlUrl, urlBase)

            ProjectorDevice(
                id = "dlna_${uri.host}_${uri.port}",
                name = friendlyName,
                host = uri.host,
                port = if (uri.port > 0) uri.port else 80,
                mode = CastMode.DLNA,
                controlUrl = resolvedControl,
                avTransportServiceType = serviceInfo.serviceType,
                manufacturer = manufacturer,
                modelName = modelName
            )
        }.getOrNull()

        internal fun extractTag(xml: String, tag: String): String? {
            return Regex("<(?:[A-Za-z0-9_]+:)?$tag>(.*?)</(?:[A-Za-z0-9_]+:)?$tag>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                .find(xml)?.groupValues?.get(1)?.trim()
        }

        internal fun extractAvTransportService(xml: String): AvTransportServiceInfo? {
            val serviceRegex = Regex(
                "<service>(.*?)</service>",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
            )
            for (match in serviceRegex.findAll(xml)) {
                val block = match.groupValues[1]
                if (block.contains("AVTransport", ignoreCase = true)) {
                    val controlUrl = extractTag(block, "controlURL")?.takeIf { it.isNotBlank() } ?: continue
                    val serviceType = extractTag(block, "serviceType")
                        ?.takeIf { it.isNotBlank() }
                        ?: DlnaXml.DEFAULT_AV_TRANSPORT_SERVICE
                    return AvTransportServiceInfo(controlUrl = controlUrl, serviceType = serviceType)
                }
            }
            return null
        }
    }
}
