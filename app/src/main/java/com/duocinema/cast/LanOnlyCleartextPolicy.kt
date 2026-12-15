package com.duocinema.cast

import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress

/**
 * Enforces HTTPS for all public internet requests while permitting cleartext HTTP strictly
 * for loopback (`127.0.0.1`, `localhost`) and RFC 1918 private LAN addresses (`10.0.0.0/8`,
 * `172.16.0.0/12`, `192.168.0.0/16`, `169.254.0.0/16`) required by UPnP/DLNA TV renderers.
 */
object LanOnlyCleartextPolicy {

    fun isPrivateLanHost(rawHost: String): Boolean {
        val host = rawHost.trim().lowercase().removePrefix("[").removeSuffix("]")
        if (host.isEmpty()) return false
        if (host == "localhost" || host == "::1" || host.endsWith(".local")) return true

        val parts = host.split('.')
        if (parts.size == 4) {
            val o0 = parts[0].toIntOrNull() ?: return false
            val o1 = parts[1].toIntOrNull() ?: return false
            val o2 = parts[2].toIntOrNull() ?: return false
            val o3 = parts[3].toIntOrNull() ?: return false
            if (o0 !in 0..255 || o1 !in 0..255 || o2 !in 0..255 || o3 !in 0..255) return false
            return when {
                o0 == 127 -> true // 127.0.0.0/8 loopback
                o0 == 10 -> true // 10.0.0.0/8 private LAN
                o0 == 192 && o1 == 168 -> true // 192.168.0.0/16 private LAN
                o0 == 172 && o1 in 16..31 -> true // 172.16.0.0/12 private LAN
                o0 == 169 && o1 == 254 -> true // 169.254.0.0/16 link-local
                else -> false
            }
        }

        return runCatching {
            val addr = InetAddress.getByName(host)
            addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress
        }.getOrDefault(false)
    }

    fun isAllowedUrl(scheme: String, host: String): Boolean {
        if (scheme.equals("https", ignoreCase = true)) return true
        if (scheme.equals("http", ignoreCase = true)) return isPrivateLanHost(host)
        return false
    }

    fun createOkHttpInterceptor(): Interceptor = Interceptor { chain ->
        val req = chain.request()
        val url = req.url
        if (!isAllowedUrl(url.scheme, url.host)) {
            throw IOException("Blocked insecure cleartext HTTP outside private LAN: ${url.host}")
        }
        chain.proceed(req)
    }
}
