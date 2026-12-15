package com.duocinema.cast

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class LanOnlyCleartextPolicyTest {

    @Test
    fun `allows RFC1918 private LAN and loopback hosts for DLNA cleartext`() {
        assertTrue(LanOnlyCleartextPolicy.isPrivateLanHost("127.0.0.1"))
        assertTrue(LanOnlyCleartextPolicy.isPrivateLanHost("localhost"))
        assertTrue(LanOnlyCleartextPolicy.isPrivateLanHost("192.168.1.6"))
        assertTrue(LanOnlyCleartextPolicy.isPrivateLanHost("10.0.0.12"))
        assertTrue(LanOnlyCleartextPolicy.isPrivateLanHost("172.16.4.20"))
        assertTrue(LanOnlyCleartextPolicy.isPrivateLanHost("172.31.255.1"))
        assertTrue(LanOnlyCleartextPolicy.isPrivateLanHost("projector.local"))
        assertTrue(LanOnlyCleartextPolicy.isAllowedUrl("https", "example.com"))
    }

    @Test
    fun `blocks public internet hosts over cleartext HTTP`() {
        assertFalse(LanOnlyCleartextPolicy.isPrivateLanHost("example.com"))
        assertFalse(LanOnlyCleartextPolicy.isPrivateLanHost("8.8.8.8"))
        assertFalse(LanOnlyCleartextPolicy.isPrivateLanHost("172.32.0.1"))
        assertFalse(LanOnlyCleartextPolicy.isPrivateLanHost("192.169.1.1"))
        assertFalse(LanOnlyCleartextPolicy.isAllowedUrl("http", "example.com"))
    }

    @Test
    fun `OkHttp interceptor rejects public HTTP requests with IOException`() {
        val client = OkHttpClient.Builder()
            .addInterceptor(LanOnlyCleartextPolicy.createOkHttpInterceptor())
            .build()

        var thrown: IOException? = null
        try {
            client.newCall(Request.Builder().url("http://example.com/test").build()).execute()
        } catch (e: IOException) {
            thrown = e
        }
        assertTrue(
            "Expected cleartext public HTTP to be blocked, got: ${thrown?.message}",
            thrown?.message?.contains("Blocked insecure cleartext HTTP") == true
        )
    }
}
