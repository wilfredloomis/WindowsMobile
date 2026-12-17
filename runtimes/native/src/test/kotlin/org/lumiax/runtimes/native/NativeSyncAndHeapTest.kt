package org.lumiax.runtimes.native

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.emulator.memory.GuestHeapAllocator
import org.lumiax.emulator.memory.PagedGuestMemory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class NativeSyncAndHeapTest {

    @Test
    fun `unsignaled event returns WAIT_TIMEOUT instead of succeeding immediately`() {
        val process = NativeProcess()
        val ev = process.createEvent(manualReset = false, initialSignaled = false)

        assertEquals(NativeProcess.WAIT_TIMEOUT, process.waitForSingleObject(ev, 0L))
        assertEquals(NativeProcess.WAIT_TIMEOUT, process.waitForSingleObject(ev, 25L))
        assertEquals(false, process.isEventSignaled(ev))
    }

    @Test
    fun `auto-reset event resets on wait while manual-reset event remains signaled`() {
        val process = NativeProcess()
        val autoEv = process.createEvent(manualReset = false, initialSignaled = true)
        val manualEv = process.createEvent(manualReset = true, initialSignaled = true)

        assertEquals(NativeProcess.WAIT_OBJECT_0, process.waitForSingleObject(autoEv, 0L))
        assertEquals(NativeProcess.WAIT_TIMEOUT, process.waitForSingleObject(autoEv, 0L))

        assertEquals(NativeProcess.WAIT_OBJECT_0, process.waitForSingleObject(manualEv, 0L))
        assertEquals(NativeProcess.WAIT_OBJECT_0, process.waitForSingleObject(manualEv, 0L))
        assertTrue(process.resetEvent(manualEv))
        assertEquals(NativeProcess.WAIT_TIMEOUT, process.waitForSingleObject(manualEv, 0L))
    }

    @Test
    fun `waitForSingleObject blocks and wakes up when another thread signals event`() {
        val process = NativeProcess().apply { allowBlockingInfiniteWait = true }
        val ev = process.createEvent(manualReset = false, initialSignaled = false)
        val started = CountDownLatch(1)
        var waitResult = -999

        val waiter = Thread {
            started.countDown()
            waitResult = process.waitForSingleObject(ev, NativeProcess.INFINITE_TIMEOUT)
        }
        waiter.start()
        assertTrue(started.await(1, TimeUnit.SECONDS))
        Thread.sleep(30)
        assertTrue(process.setEvent(ev))
        waiter.join(2000)

        assertEquals(NativeProcess.WAIT_OBJECT_0, waitResult)
    }

    @Test
    fun `invalid handle and closed handle return WAIT_FAILED and set ERROR_INVALID_HANDLE`() {
        val process = NativeProcess()
        assertEquals(NativeProcess.WAIT_FAILED, process.waitForSingleObject(0x9999, 0L))
        assertEquals(NativeProcess.ERROR_INVALID_HANDLE, process.lastError)

        val ev = process.createEvent(manualReset = true, initialSignaled = true)
        assertTrue(process.closeHandle(ev))
        assertEquals(NativeProcess.WAIT_FAILED, process.waitForSingleObject(ev, 0L))
        assertEquals(NativeProcess.ERROR_INVALID_HANDLE, process.lastError)
    }

    @Test
    fun `critical section tracks recursion count and delete clears ownership`() {
        val process = NativeProcess()
        val csAddr = 0x2000_0100
        process.initializeCriticalSection(csAddr)

        assertTrue(process.enterCriticalSection(csAddr))
        assertTrue(process.tryEnterCriticalSection(csAddr))
        assertEquals(2, process.criticalSectionRecursionCount(csAddr))

        assertTrue(process.leaveCriticalSection(csAddr))
        assertEquals(1, process.criticalSectionRecursionCount(csAddr))
        assertTrue(process.leaveCriticalSection(csAddr))
        assertEquals(0, process.criticalSectionRecursionCount(csAddr))
        assertTrue(process.deleteCriticalSection(csAddr))
    }

    @Test
    fun `guest heap allocator frees coalesces reuses blocks and rejects double free`() {
        val memory = PagedGuestMemory()
        val allocator = memory.heapAllocator

        val a = allocator.allocate(64)
        val b = allocator.allocate(64)
        val c = allocator.allocate(64)
        assertEquals(3, allocator.liveAllocationCount)

        // Free adjacent blocks a and b -> should coalesce into a single 128-byte free block
        assertTrue(allocator.free(a))
        assertFalse("Double-free must be rejected", allocator.free(a))
        assertFalse("Unknown pointer must be rejected", allocator.free(0x12345678))
        assertTrue(allocator.free(b))
        assertEquals(1, allocator.freeBlockCount)

        // A 128-byte allocation should reuse the coalesced [a..b+64) region at address `a`
        val reused = allocator.allocate(128)
        assertEquals(a, reused)
        assertEquals(2, allocator.liveAllocationCount)

        // Reallocate preserves existing payload
        memory.writeU32(reused, 0xCAFEBABE.toInt())
        val grown = allocator.reallocate(reused, 256)
        assertEquals(0xCAFEBABE.toInt(), memory.readU32(grown))
        assertTrue(allocator.free(c))
        assertTrue(allocator.free(grown))
        assertEquals(0, allocator.liveAllocationCount)
        assertEquals(GuestHeapAllocator.DEFAULT_HEAP_HANDLE, 0x1000)
    }

    @Test
    fun `virtualAlloc maps pages and virtualFree unmaps them`() {
        val memory = PagedGuestMemory()
        val base = memory.virtualAlloc(8192)
        assertTrue(base != 0)
        assertTrue(memory.isMapped(base, 8192))

        memory.writeU32(base, 42)
        assertEquals(42, memory.readU32(base))

        assertTrue(memory.virtualFree(base))
        assertFalse(memory.isMapped(base, 8192))
        assertFalse("Double VirtualFree must return false", memory.virtualFree(base))
    }

    @Test
    fun `createThread executes guest ARM worker thread and signals handle on exit`() {
        val process = NativeProcess()
        val codeBase = 0x0015_0000
        process.memory.mapRegion(
            codeBase,
            PagedGuestMemory.PAGE_SIZE,
            PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE or PagedGuestMemory.PERM_EXEC,
        )
        // A32 worker: ADD r0, r0, #7 (0xE2800007); BX lr (0xE12FFF1E)
        process.memory.writeU32(codeBase, 0xE2800007.toInt())
        process.memory.writeU32(codeBase + 4, 0xE12FFF1E.toInt())

        val (handle, tid) = process.createThread(startAddress = codeBase, parameter = 35)
        assertTrue(handle != 0)
        assertTrue(tid > 0)
        assertEquals(NativeProcess.WAIT_OBJECT_0, process.waitForSingleObject(handle, 2000L))
        assertEquals(42, process.getExitCodeThread(handle))
        assertTrue(process.closeHandle(handle))
    }
    @Test
    fun `wait all consumes no auto-reset event before every object is ready`() {
        val process = NativeProcess()
        val a = process.createEvent(false, true)
        val b = process.createEvent(false, false)
        assertEquals(NativeProcess.WAIT_TIMEOUT, process.waitForMultipleObjects(intArrayOf(a, b), true, 10))
        assertEquals(true, process.isEventSignaled(a))
        process.setEvent(b)
        assertEquals(NativeProcess.WAIT_OBJECT_0, process.waitForMultipleObjects(intArrayOf(a, b), true, 0))
        assertEquals(false, process.isEventSignaled(a))
        assertEquals(false, process.isEventSignaled(b))
        process.setEvent(b)
        assertEquals(NativeProcess.WAIT_OBJECT_0 + 1, process.waitForMultipleObjects(intArrayOf(a, b), false, 0))
    }

    @Test
    fun `closing one named handle does not close the shared event through its other handle`() {
        val process = NativeProcess()
        val a = process.createEvent(true, false, "FixtureEvent")
        val b = process.createEvent(false, true, "FixtureEvent")
        assertTrue(a != b)
        assertEquals(NativeProcess.ERROR_ALREADY_EXISTS, process.lastError)
        assertTrue(process.closeHandle(a))
        assertTrue(process.setEvent(b))
        assertEquals(NativeProcess.WAIT_FAILED, process.waitForSingleObject(a, 0))
        assertEquals(NativeProcess.WAIT_OBJECT_0, process.waitForSingleObject(b, 0))
    }

    @Test
    fun `interruption and closure finish coordinated waits without consuming other objects`() {
        val process = NativeProcess()
        val a = process.createEvent(false, true)
        val b = process.createEvent(false, false)
        fun waitThen(action: (Thread) -> Unit, expectedError: Int) {
            val result = java.util.concurrent.CompletableFuture<Pair<Int, Int>>()
            val waiter = Thread {
                val status = process.waitForMultipleObjects(intArrayOf(a, b), true, 1_500L)
                result.complete(status to process.lastError)
            }.apply { isDaemon = true; start() }
            action(waiter)
            assertEquals(NativeProcess.WAIT_FAILED to expectedError, result.get(2, TimeUnit.SECONDS))
            assertEquals(true, process.isEventSignaled(a))
        }
        waitThen({ it.interrupt() }, NativeProcess.ERROR_OPERATION_ABORTED)
        waitThen({ process.closeHandle(b) }, NativeProcess.ERROR_INVALID_HANDLE)
    }

    @Test
    fun `heap operations keep ownership and failed allocations preserve the live block`() {
        val process = NativeProcess()
        val a = process.createHeap()
        val b = process.createHeap()
        val ptr = process.heapAlloc(a, NativeProcess.HEAP_ZERO_MEMORY, 7)
        assertTrue(ptr != 0)
        process.memory.writeU8(ptr, 19)
        assertEquals(0, process.heapReAlloc(b, 0, ptr, 32))
        assertEquals(0, process.heapFree(b, ptr))
        assertEquals(-1, process.heapSize(b, ptr))
        assertEquals(0, process.heapReAlloc(a, 0, ptr, Int.MAX_VALUE))
        assertEquals(0, process.crtAllocate(1u shl 20, 1u shl 20, true))
        assertEquals(7, process.heapSize(a, ptr))
        assertEquals(19, process.memory.readU8(ptr))
        assertEquals(ptr, process.heapReAlloc(a, 0, ptr, 8))
        process.memory.writeU8(ptr + 7, 99)
        assertEquals(ptr, process.heapReAlloc(a, 0, ptr, 7))
        assertEquals(ptr, process.heapReAlloc(a, NativeProcess.HEAP_ZERO_MEMORY, ptr, 8))
        assertEquals(0, process.memory.readU8(ptr + 7))
        assertEquals(0, process.heapFree(a, ptr + 1))
        assertEquals(1, process.heapFree(a, ptr))
        assertEquals(1, process.destroyHeap(a))
        assertEquals(0, process.heapAlloc(a, 0, 8))
    }

    @Test
    fun `guest virtual memory separates reserve commit decommit protect and release`() {
        val process = NativeProcess()
        val rw = NativeProcess.PAGE_READWRITE
        val address = process.virtualAllocate(0x40101234, 4096, NativeProcess.MEM_RESERVE, rw)
        assertEquals(0x40100000, address)
        assertFalse(process.memory.isMapped(address, 1))
        assertEquals(address, process.virtualAllocate(address, 8192, NativeProcess.MEM_COMMIT, rw))
        process.memory.writeU8(address + 4096, 42)
        val prior = process.memory.allocateHeap(4)
        assertTrue(process.virtualProtect(address, 4, NativeProcess.PAGE_READONLY, prior))
        assertEquals(rw, process.memory.readU32(prior))
        org.junit.Assert.assertThrows(org.lumiax.emulator.memory.GuestMemoryFaultException::class.java) {
            process.memory.writeU8(address, 1)
        }
        assertTrue(process.virtualRelease(address + 4096, 4096, NativeProcess.MEM_DECOMMIT))
        assertFalse(process.memory.isMapped(address + 4096, 1))
        assertEquals(address + 4096, process.virtualAllocate(address + 4096, 4096, NativeProcess.MEM_COMMIT, rw))
        assertEquals(0, process.memory.readU8(address + 4096))
        assertFalse(process.virtualRelease(address + 4096, 0, NativeProcess.MEM_RELEASE))
        assertFalse(process.virtualRelease(address, 4096, NativeProcess.MEM_RELEASE))
        assertTrue(process.virtualRelease(address, 0, NativeProcess.MEM_RELEASE))
        assertFalse(process.memory.isMapped(address, 4096))
    }

    @Test
    fun `native diagnostics use the virtual OS collector while synchronization emits trace events`() {
        val trace = org.lumiax.runtime.RuntimeTrace()
        val virtualOs = org.lumiax.runtime.DefaultLumiaVirtualOs()
        val process = NativeProcess(virtualOs = virtualOs, trace = trace)
        org.junit.Assert.assertSame(virtualOs.diagnostics, process.diagnostics)
        val h = process.createEvent(true, false)
        assertTrue(process.setEvent(h))
        assertEquals(NativeProcess.WAIT_OBJECT_0, process.waitForSingleObject(h, 0))
        assertEquals(listOf(org.lumiax.runtime.TraceStage.EVENT_SIGNAL, org.lumiax.runtime.TraceStage.WAIT), trace.snapshot().events.map { it.stage })
    }

}
