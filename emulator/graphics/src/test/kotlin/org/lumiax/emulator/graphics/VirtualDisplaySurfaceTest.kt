package org.lumiax.emulator.graphics

import org.junit.Assert.assertEquals
import org.junit.Test

class VirtualDisplaySurfaceTest {
    @Test
    fun `clears and fills clipped rectangles accurately`() {
        val surface = VirtualDisplaySurface(120, 160)
        surface.clear(0xFF112233.toInt())
        assertEquals(0xFF112233.toInt(), surface.getPixel(10, 10))
        surface.fillRect(100, 140, 50, 50, 0xFF0078D7.toInt())
        assertEquals(0xFF0078D7.toInt(), surface.getPixel(119, 159))
        assertEquals(0xFF112233.toInt(), surface.getPixel(99, 139))
        assertEquals(2L, surface.frameCount)
    }
}
