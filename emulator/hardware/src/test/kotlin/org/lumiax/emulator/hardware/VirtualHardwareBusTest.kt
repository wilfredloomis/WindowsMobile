package org.lumiax.emulator.hardware

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualHardwareBusTest {
    @Test
    fun `enforces manifest capabilities for network, location and sensors`() {
        val bus = VirtualHardwareBus(
            httpTransport = { method, url, _, _ ->
                HttpResponseData(200, "$method $url OK".toByteArray())
            },
        )

        // Without capabilities, calls are rejected
        assertFalse(bus.isNetworkAvailable(emptySet()))
        assertThrows(CapabilityDeniedException::class.java) {
            bus.httpRequest(emptySet(), "GET", "https://example.com/feed")
        }
        assertThrows(CapabilityDeniedException::class.java) {
            bus.readLocation(emptySet())
        }
        assertThrows(CapabilityDeniedException::class.java) {
            bus.readAccelerometer(emptySet())
        }

        // With declared Silverlight or WinRT capabilities, calls succeed
        val caps = setOf("ID_CAP_NETWORKING", "ID_CAP_LOCATION", "ID_CAP_SENSORS")
        assertTrue(bus.isNetworkAvailable(caps))
        val resp = bus.httpRequest(caps, "GET", "https://example.com/feed")
        assertEquals(200, resp.statusCode)
        assertEquals("GET https://example.com/feed OK", resp.bodyText())

        assertEquals(47.6423, bus.readLocation(caps).latitude, 0.0001)
        assertEquals(-1.0, bus.readAccelerometer(caps).y, 0.0001)

        // WinRT capability names also authorize access
        assertTrue(bus.isNetworkAvailable(setOf("internetClient")))
        assertEquals(200, bus.httpRequest(setOf("internetClient"), "GET", "https://example.com").statusCode)
    }
}
