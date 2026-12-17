package org.lumiax.emulator.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PagedGuestMemoryTest {
    @Test
    fun `maps pages, enforces permissions and round-trips integers and strings`() {
        val mem = PagedGuestMemory()
        mem.mapRegion(0x00400000, 8192, PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE)
        mem.writeU32(0x00400FFC, 0x12345678) // crosses 4KB page boundary!
        assertEquals(0x12345678, mem.readU32(0x00400FFC))

        val heapPtr = mem.allocateHeap(128)
        mem.writeCStringAscii(heapPtr, "Lumia 930")
        assertEquals("Lumia 930", mem.readCStringAscii(heapPtr))

        val widePtr = mem.allocateHeap(128)
        mem.writeCStringUtf16Le(widePtr, "Windows Phone 8.1")
        assertEquals("Windows Phone 8.1", mem.readCStringUtf16Le(widePtr))

        mem.setPermissions(0x00400000, 4096, PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_EXEC)
        assertThrows(GuestMemoryFaultException::class.java) {
            mem.writeU32(0x00400000, 99)
        }
        assertThrows(GuestMemoryFaultException::class.java) {
            mem.readU32(0x00000004) // null page fault
        }
    }
}
