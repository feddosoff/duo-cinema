package com.duocinema.cast

import android.content.Context
import com.duocinema.domain.model.CastMode
import com.duocinema.domain.model.ProjectorDevice
import com.duocinema.torrent.CompanionStatePayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

@Serializable
data class CompanionBeaconPayload(
    val app: String = CompanionDiscovery.APP_NAME,
    val id: String,
    val name: String,
    val port: Int = 8765,
    val token: String? = null
)

@Serializable
data class CompanionControlCommand(
    val action: String, // "load", "play", "pause", "seek", "sub_offset"
    val streamUrl: String? = null,
    val enSubUrl: String? = null,
    val zhSubUrl: String? = null,
    val title: String? = null,
    val positionMs: Long? = null,
    val subtitleOffsetMs: Long? = null
)

class CompanionDiscovery(
    private val httpClient: OkHttpClient = defaultClient(),
    private val appContext: Context? = null
) {

    suspend fun discoverReceivers(timeoutMs: Int = 2000): List<ProjectorDevice> =
        withContext(Dispatchers.IO) {
            val found = linkedMapOf<String, ProjectorDevice>()
            NetworkUtils.withWifiMulticastLock(appContext, "DuoCompanion") {
                runCatching {
                    DatagramSocket(null as SocketAddress?).use { socket ->
                        socket.reuseAddress = true
                        socket.broadcast = true
                        socket.soTimeout = 400
                        socket.bind(InetSocketAddress(BEACON_PORT))
                        val deadline = System.currentTimeMillis() + timeoutMs
                        val buf = ByteArray(2048)
                        while (System.currentTimeMillis() < deadline) {
                            try {
                                val packet = DatagramPacket(buf, buf.size)
                                socket.receive(packet)
                                val payload = String(packet.data, 0, packet.length, Charsets.UTF_8)
                                val host = packet.address.hostAddress ?: continue
                                val device = parseBeaconJson(payload, host) ?: continue
                                found[device.id] = device
                            } catch (_: SocketTimeoutException) {
                                // Continue listening until timeout
                            }
                        }
                    }
                }
            }
            found.values.toList()
        }

    suspend fun broadcastPresence(
        deviceId: String,
        deviceName: String,
        serverPort: Int = 8765,
        sessionToken: String? = null
    ) =
        withContext(Dispatchers.IO) {
            val payload = encodeBeaconJson(deviceId, deviceName, serverPort, sessionToken)
                .toByteArray(Charsets.UTF_8)
            runCatching {
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    val packet = DatagramPacket(
                        payload,
                        payload.size,
                        InetAddress.getByName("255.255.255.255"),
                        BEACON_PORT
                    )
                    socket.send(packet)
                }
            }
        }

    suspend fun sendCommand(device: ProjectorDevice, command: CompanionControlCommand): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = "http://${device.host}:${device.port}/companion/control"
                val body = json.encodeToString(command)
                    .toRequestBody("application/json".toMediaType())
                val reqBuilder = Request.Builder().url(url).post(body)
                device.sessionToken?.takeIf { it.isNotBlank() }?.let { tok ->
                    reqBuilder.header(com.duocinema.torrent.LocalMediaServer.TOKEN_HEADER, tok)
                }
                httpClient.newCall(reqBuilder.build()).execute().use { it.isSuccessful }
            }.getOrDefault(false)
        }

    suspend fun fetchState(host: String, port: Int = 8765, sessionToken: String? = null): CompanionStatePayload? =
        withContext(Dispatchers.IO) {
            runCatching {
                val reqBuilder = Request.Builder().url("http://$host:$port/companion/state")
                sessionToken?.takeIf { it.isNotBlank() }?.let { tok ->
                    reqBuilder.header(com.duocinema.torrent.LocalMediaServer.TOKEN_HEADER, tok)
                }
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body?.string() ?: return@use null
                    json.decodeFromString<CompanionStatePayload>(body)
                }
            }.getOrNull()
        }

    companion object {
        const val APP_NAME = "DuoCinemaReceiver"
        const val BEACON_PORT = 8766
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun encodeBeaconJson(
            deviceId: String,
            deviceName: String,
            serverPort: Int = 8765,
            sessionToken: String? = null
        ): String {
            return json.encodeToString(
                CompanionBeaconPayload(
                    app = APP_NAME,
                    id = deviceId,
                    name = deviceName,
                    port = serverPort,
                    token = sessionToken
                )
            )
        }

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()

        fun parseBeaconJson(rawJson: String, senderHost: String): ProjectorDevice? {
            val obj = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull()
                ?: return null
            if (obj["app"]?.jsonPrimitive?.content != "DuoCinemaReceiver") return null
            val id = obj["id"]?.jsonPrimitive?.content ?: return null
            val name = obj["name"]?.jsonPrimitive?.content ?: "DuoCinema Receiver"
            val port = obj["port"]?.jsonPrimitive?.intOrNull ?: 8765
            val token = obj["token"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            return ProjectorDevice(
                id = id,
                name = name,
                host = senderHost,
                port = port,
                mode = CastMode.COMPANION,
                sessionToken = token
            )
        }
    }
}
