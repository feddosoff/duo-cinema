package com.duocinema.cast

import com.duocinema.domain.model.CastMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CompanionDiscoveryTest {

    @Test
    fun `parses valid companion UDP beacon JSON into ProjectorDevice`() {
        val json = """
            {"app":"DuoCinemaReceiver","id":"projector-1","name":"Living Room Projector","port":8765}
        """.trimIndent()

        val device = CompanionDiscovery.parseBeaconJson(json, senderHost = "192.168.1.88")
        assertNotNull(device)
        assertEquals("projector-1", device!!.id)
        assertEquals("Living Room Projector", device.name)
        assertEquals("192.168.1.88", device.host)
        assertEquals(8765, device.port)
        assertEquals(CastMode.COMPANION, device.mode)
    }

    @Test
    fun `ignores non-DuoCinema UDP packets gracefully`() {
        assertNull(CompanionDiscovery.parseBeaconJson("{\"app\":\"Other\"}", "192.168.1.2"))
        assertNull(CompanionDiscovery.parseBeaconJson("not json", "192.168.1.2"))
    }

    @Test
    fun `serializes beacon JSON safely when deviceName has quotes or CJK`() {
        val raw = CompanionDiscovery.encodeBeaconJson(
            deviceId = "id-\"quoted\"",
            deviceName = "客厅 \"Cinema\" 投影仪",
            serverPort = 9000,
            sessionToken = "tok1234567890abcdef"
        )
        val parsed = CompanionDiscovery.parseBeaconJson(raw, senderHost = "192.168.1.55")
        assertNotNull(parsed)
        assertEquals("id-\"quoted\"", parsed!!.id)
        assertEquals("客厅 \"Cinema\" 投影仪", parsed.name)
        assertEquals(9000, parsed.port)
        assertEquals("tok1234567890abcdef", parsed.sessionToken)
    }
}
