package com.duocinema.cast

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import okhttp3.OkHttpClient
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.TimeUnit

object NetworkUtils {

    private val VPN_OR_CELLULAR_IFACE_PREFIXES = listOf(
        "tun", "ppp", "wg", "utun", "tap", "ipsec",
        "rmnet", "ccmni", "v4-rmnet", "clat", "dummy", "sit", "lo"
    )

    fun getLocalLanIpAddress(): String = getLocalLanIpForPeer(null)

    /**
     * Resolves the phone's physical Wi-Fi / Ethernet LAN IPv4 address, strongly preferring the interface
     * in the exact same /24 (or /16) subnet as [peerHost] (e.g. `192.168.1.6` -> `192.168.1.X`) and
     * strictly excluding VPN `tun0` and cellular `rmnet` interfaces.
     */
    fun getLocalLanIpForPeer(peerHost: String?): String {
        val cleanPeer = peerHost?.trim()?.takeIf {
            Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(it) && !it.startsWith("127.")
        }
        val peerOctets = cleanPeer?.split('.')

        val candidates = mutableListOf<Pair<Int, String>>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual || iface.isPointToPoint) continue
                val nameLower = iface.name.orEmpty().lowercase()
                if (VPN_OR_CELLULAR_IFACE_PREFIXES.any { nameLower.startsWith(it) }) continue

                val ifaceBonus = when {
                    nameLower.startsWith("wlan") || nameLower.startsWith("swlan") -> 120
                    nameLower.startsWith("eth") -> 100
                    nameLower.startsWith("ap") || nameLower.contains("p2p") -> 80
                    else -> 20
                }

                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        val octets = ip.split('.')
                        var subnetBonus = 0
                        if (peerOctets != null && peerOctets.size == 4 && octets.size == 4) {
                            if (octets[0] == peerOctets[0] && octets[1] == peerOctets[1] && octets[2] == peerOctets[2]) {
                                subnetBonus = 1_000 // Exact /24 subnet match (e.g. 192.168.1.*)
                            } else if (octets[0] == peerOctets[0] && octets[1] == peerOctets[1]) {
                                subnetBonus = 500 // /16 subnet match (e.g. 192.168.*)
                            }
                        } else if (ip.startsWith("192.168.")) {
                            subnetBonus = 60
                        }
                        candidates.add((subnetBonus + ifaceBonus) to ip)
                    }
                }
            }
        }

        candidates.maxByOrNull { it.first }?.second?.let { return it }

        if (cleanPeer != null) {
            val probed = runCatching {
                DatagramSocket().use { sock ->
                    sock.connect(InetAddress.getByName(cleanPeer), 38400)
                    val local = sock.localAddress
                    if (local is Inet4Address && !local.isLoopbackAddress && local.isSiteLocalAddress) {
                        local.hostAddress
                    } else null
                }
            }.getOrNull()
            if (!probed.isNullOrBlank()) return probed
        }

        return "127.0.0.1"
    }

    /**
     * Acquires a temporary Wi-Fi MulticastLock during SSDP / UDP LAN discovery so Android Wi-Fi drivers
     * never filter incoming SSDP / broadcast replies from DLNA projectors (`QuickShare`, Smart TVs).
     */
    inline fun <T> withWifiMulticastLock(context: Context?, tag: String = "DuoCinemaLan", block: () -> T): T {
        val lock = runCatching {
            val wm = context?.applicationContext?.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wm?.createMulticastLock(tag)?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()
        return try {
            block()
        } finally {
            runCatching {
                if (lock?.isHeld == true) lock.release()
            }
        }
    }

    /**
     * Optional fallback Wi-Fi-bound OkHttpClient used ONLY if the normal default-routed socket fails
     * (because under Per-App VPN without `allowBypass()`, Android's `netd` throws EPERM on `bindSocket`!).
     */
    fun buildOptionalWifiFallbackHttpClient(context: Context?, baseClient: OkHttpClient): OkHttpClient? {
        val ctx = context?.applicationContext ?: return null
        val wifiNet: Network = runCatching {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return@runCatching null
            cm.allNetworks.firstOrNull { net ->
                val caps = cm.getNetworkCapabilities(net) ?: return@firstOrNull false
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            }
        }.getOrNull() ?: return null

        // Verify once whether netd allows binding a probe socket on this network (fails fast if Per-App VPN blocks it)
        val bindAllowed = runCatching {
            DatagramSocket().use { probe ->
                wifiNet.bindSocket(probe)
            }
            true
        }.getOrDefault(false)

        if (!bindAllowed) return null

        return runCatching {
            baseClient.newBuilder()
                .socketFactory(wifiNet.socketFactory)
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .build()
        }.getOrNull()
    }
}
