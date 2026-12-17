package org.lumiax.runtimes.native

import org.lumiax.emulator.cpu.arm.ArmCpu
import org.lumiax.emulator.cpu.arm.ArmEmulationException
import org.lumiax.emulator.cpu.arm.GuestCxxException
import org.lumiax.emulator.memory.GuestMemoryFaultException
import org.lumiax.runtime.DefaultLumiaVirtualOs
import org.lumiax.runtime.LumiaVirtualOs
import org.lumiax.runtime.RuntimeTrace
import org.lumiax.runtime.TraceOutcome
import org.lumiax.runtime.TraceStage
import org.lumiax.emulator.memory.GuestHeapAllocator
import org.lumiax.emulator.memory.PagedGuestMemory
import org.lumiax.runtime.CompatibilityDiagnosticsCollector
import org.lumiax.runtime.DiagnosticCategory
import org.lumiax.runtime.DiagnosticSeverity
import org.lumiax.runtimes.native.pe.LoadedNativeModule
import org.lumiax.runtimes.native.pe.NativeImportResolver
import org.lumiax.runtimes.native.pe.NativeImportTarget
import org.lumiax.runtimes.native.pe.NativeModuleLoader
import org.lumiax.runtimes.native.pe.ResolvedImport
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.pow

/**
 * One guest native process for Phase 9: a sandboxed 32-bit ARM address space,
 * loaded PE modules, real Windows synchronization primitives, a coalescing
 * guest heap allocator, and a Win32 import table whose thunks re-enter host stubs.
 */
class NativeProcess(
    val memory: PagedGuestMemory = PagedGuestMemory(),
    diagnostics: CompatibilityDiagnosticsCollector = CompatibilityDiagnosticsCollector(),
    val virtualOs: LumiaVirtualOs = DefaultLumiaVirtualOs(diagnostics),
    private val trace: RuntimeTrace? = null,
    /**
     * Optional application storage root (for example `appdata/{productId}/LocalState`)
     * that all guest-visible virtual file paths are confined to. `null` keeps the
     * historical unscoped behavior used by headless probes and unit tests.
     */
    appStorageRoot: String? = null,
) {
    private val scopedStorageRoot: String? =
        appStorageRoot?.let { normalizeRelativePath(it).ifEmpty { "appdata/default" } }
    val diagnostics: CompatibilityDiagnosticsCollector get() = virtualOs.diagnostics
    private val waitMonitor = java.lang.Object()

    // All signal state, waiter selection and auto-reset consumption use the same monitor.
    private class Win32Event(val manualReset: Boolean, var signaled: Boolean, val name: String? = null) {
        var closed = false
    }

    /**
     * Win32 `CRITICAL_SECTION` state backed by a real [ReentrantLock] with
     * recursion depth and owner tracking.
     */
    class Win32CriticalSection(val address: Int) {
        private val lock = ReentrantLock()
        @Volatile var deleted: Boolean = false
            private set

        val recursionCount: Int get() = lock.holdCount
        val isHeldByCurrentThread: Boolean get() = lock.isHeldByCurrentThread

        fun enter(): Boolean {
            if (deleted) return false
            lock.lock()
            return true
        }

        fun tryEnter(): Boolean {
            if (deleted) return false
            return lock.tryLock()
        }

        fun leave(): Boolean {
            if (deleted || !lock.isHeldByCurrentThread) return false
            lock.unlock()
            return true
        }

        fun delete(): Boolean {
            if (deleted) return false
            deleted = true
            while (lock.isHeldByCurrentThread) {
                lock.unlock()
            }
            return true
        }
    }

    private inner class Win32Thread(
        val handle: Int,
        val threadId: Int,
        val entryAddress: Int,
        val parameter: Int,
        val stackBase: Int,
        val stackSize: Int,
        val completionEvent: Win32Event,
    ) {
        @Volatile var exitCode: Int = STILL_ACTIVE
        @Volatile var finished: Boolean = false
        @Volatile var started: Boolean = false
        @Volatile var hostThread: Thread? = null

        fun startIfNeeded() {
            if (started) return
            synchronized(this) {
                if (started) return
                started = true
                val worker = Thread({
                    currentGuestThread.set(this)
                    try {
                        dependencyService?.notifyThreadAttach()
                        val workerCpu = ArmCpu(memory)
                        workerCpu.reset(entryAddress, stackBase + stackSize - 16)
                        workerCpu.registers[0] = parameter
                        workerCpu.registers[14] = EXIT_THUNK_ADDRESS
                        workerCpu.onSupervisorCall = ::handleSupervisorCall
                        workerCpu.onCoprocessor = cpu.onCoprocessor
                        workerCpu.run(1_000_000) {
                            finished || workerCpu.registers[15] == EXIT_THUNK_ADDRESS
                        }
                        if (!finished) {
                            exitCode = workerCpu.registers[0]
                            finished = true
                        }
                    } catch (t: Throwable) {
                        onLog("Worker thread $threadId faulted: ${t.message}")
                        if (!finished) {
                            exitCode = -1
                            finished = true
                        }
                    } finally {
                        runCatching { dependencyService?.notifyThreadDetach() }
                        threadTlsMap.remove()
                        currentGuestThread.remove()
                        synchronized(waitMonitor) {
                            if (completionEvent.closed) memory.virtualFree(stackBase)
                            else completionEvent.signaled = true
                            waitMonitor.notifyAll()
                        }
                    }
                }, "LumiaX-GuestThread-$threadId")
                worker.isDaemon = true
                hostThread = worker
                worker.start()
            }
        }
    }

    private class OpenVirtualFile(
        val path: String,
        val buffer: java.io.ByteArrayOutputStream,
        var position: Int,
        val writable: Boolean,
    )

    var dependencyService: NativeDependencyService? = null

    private val allocatedTlsSlots = LinkedHashSet<Int>()
    private val threadTlsMap: ThreadLocal<MutableMap<Int, Int>> = ThreadLocal.withInitial { LinkedHashMap() }
    private var nextTlsSlot = 1
    private val openFiles = LinkedHashMap<Int, OpenVirtualFile>()
    private val events = LinkedHashMap<Int, Win32Event>()
    private val threads = LinkedHashMap<Int, Win32Thread>()
    private val currentGuestThread = ThreadLocal<Win32Thread?>()
    private val criticalSections = LinkedHashMap<Int, Win32CriticalSection>()
    private val heaps = LinkedHashSet<Int>().apply { add(GuestHeapAllocator.DEFAULT_HEAP_HANDLE) }
    private var nextHandle = 0x2000
    private var nextThreadId = 1001
    private var nextHeapHandle = GuestHeapAllocator.DEFAULT_HEAP_HANDLE + 0x10

    private val threadError = ThreadLocal.withInitial { ERROR_SUCCESS }
    var lastError: Int
        get() = threadError.get()
        internal set(value) = threadError.set(value)

    /**
     * When true, `WaitForSingleObject(..., INFINITE)` actually blocks waiting
     * for another thread to signal the event. Defaults to false for single-threaded
     * deterministic guest runs so an unsignaled INFINITE wait returns [WAIT_TIMEOUT]
     * with a diagnostic rather than hanging the caller forever.
     */
    @Volatile var allowBlockingInfiniteWait: Boolean = false

    internal fun currentThreadId(): Int = currentGuestThread.get()?.threadId ?: MAIN_THREAD_ID

    internal fun tlsAlloc(): Int = synchronized(allocatedTlsSlots) {
        if (allocatedTlsSlots.size >= MAX_TLS_SLOTS) {
            lastError = ERROR_NOT_ENOUGH_MEMORY
            return@synchronized TLS_OUT_OF_INDEXES
        }
        val slot = nextTlsSlot++
        allocatedTlsSlots.add(slot)
        threadTlsMap.get()[slot] = 0
        lastError = ERROR_SUCCESS
        slot
    }

    internal fun tlsGet(slot: Int): Int {
        val valid = synchronized(allocatedTlsSlots) { slot in allocatedTlsSlots }
        if (!valid) {
            lastError = ERROR_INVALID_PARAMETER
            return 0
        }
        lastError = ERROR_SUCCESS
        return threadTlsMap.get()[slot] ?: 0
    }

    internal fun tlsSet(slot: Int, value: Int): Int {
        val valid = synchronized(allocatedTlsSlots) { slot in allocatedTlsSlots }
        if (!valid) {
            lastError = ERROR_INVALID_PARAMETER
            return 0
        }
        threadTlsMap.get()[slot] = value
        lastError = ERROR_SUCCESS
        return 1
    }

    internal fun tlsFree(slot: Int): Int = synchronized(allocatedTlsSlots) {
        if (!allocatedTlsSlots.remove(slot)) {
            lastError = ERROR_INVALID_PARAMETER
            0
        } else {
            threadTlsMap.get().remove(slot)
            lastError = ERROR_SUCCESS
            1
        }
    }

    // --- Virtual-OS-backed Win32 File I/O ---

    fun createVirtualFile(path: String, desiredAccess: Int, creationDisposition: Int): Int {
        val normPath = normalizeVirtualPath(path)
        if (normPath.isBlank()) {
            lastError = ERROR_INVALID_PARAMETER
            return INVALID_HANDLE_VALUE
        }
        val exists = virtualOs.storage.exists(normPath)
        val writable = (desiredAccess and GENERIC_WRITE) != 0 || creationDisposition in setOf(CREATE_ALWAYS, CREATE_NEW, OPEN_ALWAYS, TRUNCATE_EXISTING)
        val initialBytes: ByteArray = when (creationDisposition) {
            CREATE_NEW -> {
                if (exists) {
                    lastError = ERROR_FILE_EXISTS
                    return INVALID_HANDLE_VALUE
                }
                ByteArray(0)
            }
            CREATE_ALWAYS -> ByteArray(0)
            OPEN_EXISTING -> {
                if (!exists) {
                    lastError = ERROR_FILE_NOT_FOUND
                    return INVALID_HANDLE_VALUE
                }
                virtualOs.storage.readBytes(normPath) ?: ByteArray(0)
            }
            OPEN_ALWAYS -> {
                if (exists) virtualOs.storage.readBytes(normPath) ?: ByteArray(0) else ByteArray(0)
            }
            TRUNCATE_EXISTING -> {
                if (!exists) {
                    lastError = ERROR_FILE_NOT_FOUND
                    return INVALID_HANDLE_VALUE
                }
                ByteArray(0)
            }
            else -> {
                lastError = ERROR_INVALID_PARAMETER
                return INVALID_HANDLE_VALUE
            }
        }
        val buf = java.io.ByteArrayOutputStream()
        if (initialBytes.isNotEmpty()) buf.write(initialBytes)
        if (creationDisposition == CREATE_NEW || creationDisposition == CREATE_ALWAYS ||
            (creationDisposition == OPEN_ALWAYS && !exists) || creationDisposition == TRUNCATE_EXISTING) {
            virtualOs.storage.writeBytes(normPath, initialBytes)
        }
        return synchronized(waitMonitor) {
            val h = nextHandle++
            openFiles[h] = OpenVirtualFile(normPath, buf, 0, writable)
            lastError = if (exists && (creationDisposition == CREATE_ALWAYS || creationDisposition == OPEN_ALWAYS)) {
                ERROR_ALREADY_EXISTS
            } else {
                ERROR_SUCCESS
            }
            h
        }
    }

    fun readVirtualFile(handle: Int, destAddr: Int, toRead: Int): Pair<Boolean, Int> {
        val file = synchronized(waitMonitor) { openFiles[handle] } ?: run {
            lastError = ERROR_INVALID_HANDLE
            return false to 0
        }
        synchronized(file) {
            val raw = file.buffer.toByteArray()
            val pos = file.position.coerceIn(0, raw.size)
            val count = minOf(toRead.coerceAtLeast(0), raw.size - pos)
            if (count > 0) {
                memory.writeBytes(destAddr, raw, pos, count)
                file.position = pos + count
            }
            lastError = ERROR_SUCCESS
            return true to count
        }
    }

    fun writeVirtualFile(handle: Int, srcAddr: Int, toWrite: Int): Pair<Boolean, Int> {
        val file = synchronized(waitMonitor) { openFiles[handle] } ?: run {
            lastError = ERROR_INVALID_HANDLE
            return false to 0
        }
        if (!file.writable) {
            lastError = ERROR_ACCESS_DENIED
            return false to 0
        }
        synchronized(file) {
            val count = toWrite.coerceAtLeast(0)
            val incoming = if (count > 0) memory.readBytes(srcAddr, count) else ByteArray(0)
            val existing = file.buffer.toByteArray()
            val endPos = file.position + count
            val merged = ByteArray(maxOf(existing.size, endPos))
            existing.copyInto(merged, 0, 0, existing.size)
            incoming.copyInto(merged, file.position, 0, count)
            file.buffer.reset()
            file.buffer.write(merged)
            file.position = endPos
            virtualOs.storage.writeBytes(file.path, merged)
            lastError = ERROR_SUCCESS
            return true to count
        }
    }

    fun seekVirtualFile(handle: Int, distance: Int, moveMethod: Int): Int {
        val file = synchronized(waitMonitor) { openFiles[handle] } ?: run {
            lastError = ERROR_INVALID_HANDLE
            return INVALID_SET_FILE_POINTER
        }
        synchronized(file) {
            val size = file.buffer.size()
            val next = when (moveMethod) {
                0 -> distance
                1 -> file.position + distance
                2 -> size + distance
                else -> {
                    lastError = ERROR_INVALID_PARAMETER
                    return INVALID_SET_FILE_POINTER
                }
            }.coerceAtLeast(0)
            file.position = next
            lastError = ERROR_SUCCESS
            return next
        }
    }

    fun virtualFileSize(handle: Int): Int {
        val file = synchronized(waitMonitor) { openFiles[handle] } ?: run {
            lastError = ERROR_INVALID_HANDLE
            return -1
        }
        synchronized(file) {
            lastError = ERROR_SUCCESS
            return file.buffer.size()
        }
    }

    fun deleteVirtualFile(path: String): Boolean {
        val ok = virtualOs.storage.delete(normalizeVirtualPath(path))
        lastError = if (ok) ERROR_SUCCESS else ERROR_FILE_NOT_FOUND
        return ok
    }

    fun virtualFileAttributes(path: String): Int {
        val exists = virtualOs.storage.exists(normalizeVirtualPath(path))
        if (!exists) {
            lastError = ERROR_FILE_NOT_FOUND
            return -1
        }
        lastError = ERROR_SUCCESS
        return 0x80 // FILE_ATTRIBUTE_NORMAL
    }

    private fun normalizeVirtualPath(raw: String): String {
        val relative = normalizeRelativePath(raw)
        val root = scopedStorageRoot ?: return relative
        if (relative.isEmpty()) return relative
        // Already-rooted paths are accepted without double-prefixing, but anything else is
        // forced beneath the app's storage root. `..` segments are collapsed first, so they
        // cannot walk out of the sandbox.
        if (relative == root || relative.startsWith("$root/")) return relative
        return "$root/$relative"
    }

    private fun normalizeRelativePath(raw: String): String {
        val parts = ArrayList<String>()
        for (segment in raw.trim().replace('\\', '/').split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts.add(segment)
            }
        }
        return parts.joinToString("/")
    }

    fun createEvent(manualReset: Boolean, initialSignaled: Boolean, name: String? = null): Int = synchronized(waitMonitor) {
        if (!name.isNullOrEmpty()) {
            val existing = events.values.firstOrNull { it.name == name }
            if (existing != null) {
                val h = nextHandle++
                events[h] = existing
                lastError = ERROR_ALREADY_EXISTS
                return h
            }
        }
        val h = nextHandle++
        events[h] = Win32Event(manualReset, initialSignaled, name)
        lastError = ERROR_SUCCESS
        h
    }

    fun setEvent(handle: Int): Boolean = changeEvent(handle, true)
    fun resetEvent(handle: Int): Boolean = changeEvent(handle, false)

    private fun changeEvent(handle: Int, signaled: Boolean): Boolean = synchronized(waitMonitor) {
        val event = events[handle]
        if (event == null) {
            lastError = ERROR_INVALID_HANDLE
            return@synchronized false
        }
        event.signaled = signaled
        if (signaled) waitMonitor.notifyAll()
        if (signaled) trace?.record(TraceStage.EVENT_SIGNAL, TraceOutcome.OK)
        true
    }

    fun isEventSignaled(handle: Int): Boolean? = synchronized(waitMonitor) { events[handle]?.signaled }
    private fun waitable(handle: Int): Win32Event? = events[handle] ?: threads[handle]?.completionEvent

    fun createThread(
        startAddress: Int,
        parameter: Int = 0,
        stackSize: Int = 0x10000,
        suspended: Boolean = false,
    ): Pair<Int, Int> {
        if (startAddress == 0) {
            lastError = ERROR_INVALID_PARAMETER
            return 0 to 0
        }
        if (stackSize < 0 || stackSize > 8 * 1024 * 1024) {
            lastError = ERROR_INVALID_PARAMETER
            return 0 to 0
        }
        val alignedStack = (stackSize.coerceAtLeast(0x4000) + PagedGuestMemory.PAGE_SIZE - 1) and -PagedGuestMemory.PAGE_SIZE
        val stackBase = memory.virtualAlloc(alignedStack)
        if (stackBase == 0) {
            lastError = ERROR_NOT_ENOUGH_MEMORY
            return 0 to 0
        }
        val thread = synchronized(waitMonitor) {
            val h = nextHandle++
            val tid = nextThreadId++
            val ev = Win32Event(manualReset = true, signaled = false)
            val t = Win32Thread(h, tid, startAddress, parameter, stackBase, alignedStack, ev)
            threads[h] = t
            lastError = ERROR_SUCCESS
            t
        }
        if (!suspended) {
            thread.startIfNeeded()
        }
        return thread.handle to thread.threadId
    }

    fun resumeThread(handle: Int): Int {
        return synchronized(waitMonitor) {
            val t = threads[handle] ?: run { lastError = ERROR_INVALID_HANDLE; return@synchronized -1 }
            val prevSuspendCount = if (t.started) 0 else 1
            t.startIfNeeded()
            lastError = ERROR_SUCCESS
            prevSuspendCount
        }
    }

    fun exitCurrentThread(exitCode: Int) {
        val current = currentGuestThread.get()
        if (current != null) {
            current.exitCode = exitCode
            current.finished = true
        } else {
            markFinished()
        }
    }

    fun getExitCodeThread(handle: Int): Int? {
        val t = synchronized(waitMonitor) { threads[handle] }
        if (t == null) {
            lastError = ERROR_INVALID_HANDLE
            return null
        }
        lastError = ERROR_SUCCESS
        return if (t.finished) t.exitCode else STILL_ACTIVE
    }

    fun waitForSingleObject(handle: Int, timeoutMs: Long): Int = waitForMultipleObjects(intArrayOf(handle), false, timeoutMs)

    fun waitForMultipleObjects(handles: IntArray, waitAll: Boolean, timeoutMs: Long): Int {
        val result = waitObjects(handles.copyOf(), waitAll, timeoutMs)
        trace?.record(TraceStage.WAIT, when (result) {
            WAIT_TIMEOUT -> TraceOutcome.TIMEOUT
            WAIT_FAILED -> TraceOutcome.FAILED
            else -> TraceOutcome.OK
        })
        return result
    }

    private fun waitObjects(handles: IntArray, waitAll: Boolean, timeoutMs: Long): Int {
        if (handles.size !in 1..64 || handles.toSet().size != handles.size || timeoutMs !in 0..INFINITE_TIMEOUT) {
            lastError = ERROR_INVALID_PARAMETER
            return WAIT_FAILED
        }
        val infinite = timeoutMs == INFINITE_TIMEOUT
        val deadline = if (infinite) 0L else System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        synchronized(waitMonitor) {
            val targets = handles.map { waitable(it) ?: run { lastError = ERROR_INVALID_HANDLE; return WAIT_FAILED } }
            if (waitAll && targets.toSet().size != targets.size) {
                lastError = ERROR_INVALID_PARAMETER
                return WAIT_FAILED
            }
            while (true) {
                if (handles.indices.any { waitable(handles[it]) !== targets[it] }) {
                    lastError = ERROR_INVALID_HANDLE
                    return WAIT_FAILED
                }
                if (waitAll) {
                    if (targets.all { it.signaled }) {
                        targets.forEach { if (!it.manualReset) it.signaled = false }
                        return WAIT_OBJECT_0
                    }
                } else {
                    val i = targets.indexOfFirst { it.signaled }
                    if (i >= 0) {
                        if (!targets[i].manualReset) targets[i].signaled = false
                        return WAIT_OBJECT_0 + i
                    }
                }
                try {
                    if (infinite) {
                        if (!allowBlockingInfiniteWait) return WAIT_TIMEOUT
                        waitMonitor.wait()
                    } else {
                        val left = deadline - System.nanoTime()
                        if (left <= 0L) return WAIT_TIMEOUT
                        TimeUnit.NANOSECONDS.timedWait(waitMonitor, left)
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    lastError = ERROR_OPERATION_ABORTED
                    return WAIT_FAILED
                }
            }
        }
    }

    fun closeHandle(handle: Int): Boolean = synchronized(waitMonitor) {
        if (openFiles.remove(handle) != null) {
            lastError = ERROR_SUCCESS
            return@synchronized true
        }
        if (events.remove(handle) != null) {
            waitMonitor.notifyAll()
            lastError = ERROR_SUCCESS
            return@synchronized true
        }
        val thread = threads.remove(handle)
        if (thread != null) {
            if (!thread.started || thread.completionEvent.signaled) memory.virtualFree(thread.stackBase)
            thread.completionEvent.closed = true
            waitMonitor.notifyAll()
            lastError = ERROR_SUCCESS
            return@synchronized true
        }
        lastError = ERROR_INVALID_HANDLE
        false
    }

    fun initializeCriticalSection(address: Int) = synchronized(criticalSections) {
        criticalSections[address] = Win32CriticalSection(address)
    }

    fun enterCriticalSection(address: Int): Boolean {
        val cs = synchronized(criticalSections) {
            criticalSections.getOrPut(address) { Win32CriticalSection(address) }
        }
        return cs.enter()
    }

    fun tryEnterCriticalSection(address: Int): Boolean {
        val cs = synchronized(criticalSections) {
            criticalSections.getOrPut(address) { Win32CriticalSection(address) }
        }
        return cs.tryEnter()
    }

    fun leaveCriticalSection(address: Int): Boolean {
        val cs = synchronized(criticalSections) { criticalSections[address] } ?: return false
        return cs.leave()
    }

    fun deleteCriticalSection(address: Int): Boolean = synchronized(criticalSections) {
        val cs = criticalSections.remove(address) ?: return false
        cs.delete()
    }

    fun criticalSectionRecursionCount(address: Int): Int = synchronized(criticalSections) {
        criticalSections[address]?.recursionCount ?: 0
    }

    internal fun createHeap(): Int = synchronized(heaps) {
        val h = nextHeapHandle
        nextHeapHandle += 0x10
        heaps.add(h)
        h
    }

    internal fun destroyHeap(handle: Int): Int = synchronized(heaps) {
        if (handle == GuestHeapAllocator.DEFAULT_HEAP_HANDLE || !heaps.remove(handle)) {
            lastError = ERROR_INVALID_HANDLE
            0
        } else {
            memory.heapAllocator.destroyHeap(handle)
            1
        }
    }

    internal fun heapAlloc(heapHandle: Int, flags: Int, size: Int): Int = synchronized(heaps) {
        val allowedFlags = 0x0D // HEAP_NO_SERIALIZE (0x1) | HEAP_GENERATE_EXCEPTIONS (0x4) | HEAP_ZERO_MEMORY (0x8)
        when {
            heapHandle !in heaps -> { lastError = ERROR_INVALID_HANDLE; 0 }
            size < 0 || flags and allowedFlags.inv() != 0 -> { lastError = ERROR_INVALID_PARAMETER; 0 }
            else -> memory.heapAllocator.allocate(size.coerceAtLeast(1), true, heapHandle)
                .also { if (it == 0) lastError = ERROR_NOT_ENOUGH_MEMORY }
        }.also { trace?.record(TraceStage.ALLOCATE, if (it == 0) TraceOutcome.FAILED else TraceOutcome.OK) }
    }

    internal fun heapReAlloc(heapHandle: Int, flags: Int, address: Int, newSize: Int): Int = synchronized(heaps) {
        val allowedFlags = 0x0D
        when {
            heapHandle !in heaps -> { lastError = ERROR_INVALID_HANDLE; 0 }
            newSize < 0 || flags and allowedFlags.inv() != 0 || memory.heapBlockSize(address, heapHandle) < 0 -> {
                lastError = ERROR_INVALID_PARAMETER; 0
            }
            else -> memory.reallocateHeap(address, newSize.coerceAtLeast(1), true, heapHandle)
                .also { if (it == 0) lastError = ERROR_NOT_ENOUGH_MEMORY }
        }.also { trace?.record(TraceStage.ALLOCATE, if (it == 0) TraceOutcome.FAILED else TraceOutcome.OK) }
    }

    internal fun heapFree(heapHandle: Int, address: Int): Int = synchronized(heaps) {
        when {
            heapHandle !in heaps -> { lastError = ERROR_INVALID_HANDLE; 0 }
            !memory.freeHeap(address, heapHandle) -> { lastError = ERROR_INVALID_PARAMETER; 0 }
            else -> 1
        }.also { trace?.record(TraceStage.FREE, if (it == 0) TraceOutcome.FAILED else TraceOutcome.OK) }
    }

    internal fun heapSize(heapHandle: Int, address: Int): Int = synchronized(heaps) {
        if (heapHandle !in heaps) {
            lastError = ERROR_INVALID_HANDLE
            -1
        } else memory.heapBlockSize(address, heapHandle).also { if (it < 0) lastError = ERROR_INVALID_PARAMETER }
    }

    internal fun crtAllocate(count: UInt, size: UInt, zeroInitialize: Boolean): Int {
        val total = count.toULong() * size.toULong()
        if (total > Int.MAX_VALUE.toULong()) {
            lastError = ERROR_NOT_ENOUGH_MEMORY
            trace?.record(TraceStage.ALLOCATE, TraceOutcome.FAILED)
            return 0
        }
        return heapAlloc(GuestHeapAllocator.DEFAULT_HEAP_HANDLE, if (zeroInitialize) HEAP_ZERO_MEMORY else 0, total.toInt())
    }

    internal fun virtualAllocate(address: Int, size: Int, flags: Int, protection: Int): Int {
        val permissions = toGuestPermissions(protection)
        val result = if (permissions == null || flags == 0 || flags and (MEM_RESERVE or MEM_COMMIT).inv() != 0) 0 else
            memory.allocateVirtual(address, size, flags and MEM_RESERVE != 0, flags and MEM_COMMIT != 0, permissions)
        if (result == 0) lastError = ERROR_INVALID_PARAMETER
        trace?.record(TraceStage.ALLOCATE, if (result == 0) TraceOutcome.FAILED else TraceOutcome.OK)
        return result
    }

    internal fun virtualRelease(address: Int, size: Int, flags: Int): Boolean {
        val ok = when (flags) {
            MEM_RELEASE -> size == 0 && memory.releaseVirtual(address)
            MEM_DECOMMIT -> size > 0 && memory.decommitVirtual(address, size)
            else -> false
        }
        if (!ok) lastError = ERROR_INVALID_PARAMETER
        trace?.record(TraceStage.FREE, if (ok) TraceOutcome.OK else TraceOutcome.FAILED)
        return ok
    }

    internal fun virtualProtect(address: Int, size: Int, protection: Int, oldProtection: Int): Boolean {
        val permissions = toGuestPermissions(protection)
        val ok = permissions != null && oldProtection != 0 && memory.protectVirtual(address, size, permissions,
            oldProtection to { old -> when (old) {
                0 -> PAGE_NOACCESS
                PagedGuestMemory.PERM_READ -> PAGE_READONLY
                else -> PAGE_READWRITE
            } }) != null
        if (!ok) lastError = ERROR_INVALID_PARAMETER
        return ok
    }

    private fun toGuestPermissions(protection: Int): Int? = when (protection) {
        PAGE_NOACCESS -> 0
        PAGE_READONLY -> PagedGuestMemory.PERM_READ
        PAGE_READWRITE -> PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE
        else -> null // No guest JIT or executable dynamic pages in this subset.
    }

    internal fun markFinished() { finished = true }

    val cpu = ArmCpu(memory)
    val loader = NativeModuleLoader(memory)

    private val modules = ArrayList<LoadedNativeModule>()
    private val thunks = LinkedHashMap<Int, ResolvedImport>()
    private var finished = false

    var elapsedMillis: Long = 0
        private set
    var onLog: (String) -> Unit = {}

    init {
        memory.heapAllocator.freedScrubByte = 0
        memory.mapRegion(
            PagedGuestMemory.DEFAULT_STACK_BASE,
            PagedGuestMemory.DEFAULT_STACK_SIZE,
            PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE,
        )
        ensureExitThunk()
        cpu.reset(0, PagedGuestMemory.DEFAULT_STACK_TOP)
        cpu.onSupervisorCall = ::handleSupervisorCall
        cpu.onCoprocessor = { _, access ->
            // Windows Phone 8.1 ARMNT TEB/TLS pointer via CP15 TPIDRURW (op2=2) / TPIDRURO (op2=3)
            if (access.coprocessor == 15 && access.crn == 13 && access.crm == 0 && (access.opcode2 == 2 || access.opcode2 == 3)) {
                val teb = ensureGuestTeb()
                if (access.isRead) {
                    teb
                } else {
                    guestTebAddress = access.rtValue
                    0
                }
            } else {
                onLog("Unimplemented coprocessor access: cp${access.coprocessor} CRn=${access.crn} CRm=${access.crm} op2=${access.opcode2}")
                null
            }
        }
    }

    val loadedModules: List<LoadedNativeModule> get() = modules.toList()
    val isFinished: Boolean get() = finished

    fun loadModule(
        bytes: ByteArray,
        resolver: NativeImportResolver? = null,
        moduleName: String? = null,
    ): LoadedNativeModule {
        val module = try {
            loader.load(bytes, resolver ?: Win32ImportResolver(this), moduleName = moduleName)
        } catch (e: Exception) {
            trace?.record(TraceStage.NATIVE_IMAGE, TraceOutcome.FAILED)
            throw e
        }
        trace?.record(TraceStage.NATIVE_IMAGE, TraceOutcome.OK)
        modules += module
        thunks.putAll(module.importThunks)
        return module
    }

    fun findModule(name: String?): LoadedNativeModule? {
        if (name.isNullOrBlank()) return modules.firstOrNull()
        val clean = name.substringAfterLast('\\').substringAfterLast('/').removeSuffix(".dll").removeSuffix(".DLL")
        return modules.firstOrNull { it.moduleName.equals(clean, ignoreCase = true) }
    }

    fun findModuleByBase(base: Int): LoadedNativeModule? = modules.firstOrNull { it.baseAddress == base }

    /** Prepares the CPU to call a DLL entry point (DllMain). */
    fun start(module: LoadedNativeModule, reason: Int = DLL_PROCESS_ATTACH) {
        finished = false
        cpu.reset(module.entryPoint, PagedGuestMemory.DEFAULT_STACK_TOP)
        cpu.registers[14] = EXIT_THUNK_ADDRESS
        cpu.registers[0] = module.baseAddress
        cpu.registers[1] = reason
        cpu.registers[2] = 0
    }

    /** Starts an executable module: entry point with no DllMain arguments. */
    fun startExecutable(module: LoadedNativeModule) {
        finished = false
        cpu.reset(module.entryPoint, PagedGuestMemory.DEFAULT_STACK_TOP)
        cpu.registers[14] = EXIT_THUNK_ADDRESS
    }

    /** Calls an exported ARM function with up to 4 register arguments and returns r0. */
    fun callExport(entryAddress: Int, args: List<Int> = emptyList(), maxInstructions: Int = 200_000): Int {
        finished = false
        cpu.reset(entryAddress, PagedGuestMemory.DEFAULT_STACK_TOP)
        cpu.registers[14] = EXIT_THUNK_ADDRESS
        for (i in 0 until minOf(4, args.size)) {
            cpu.registers[i] = args[i]
        }
        run(maxInstructions)
        return cpu.registers[0]
    }

    /**
     * Executes an ARM callback/export (such as `DllMain` or a TLS callback) on
     * an isolated CPU + temporary stack so it is safe to invoke re-entrantly
     * from any guest thread without disturbing the caller's registers or stack.
     */
    fun callExportOnCurrentThread(
        entryAddress: Int,
        args: List<Int> = emptyList(),
        maxInstructions: Int = 200_000,
    ): Int {
        val stackSize = 0x10000
        val stackBase = memory.virtualAlloc(stackSize)
        if (stackBase == 0) throw ArmEmulationException("Out of guest memory allocating callback stack")
        try {
            val localCpu = ArmCpu(memory)
            localCpu.reset(entryAddress, stackBase + stackSize - 16)
            localCpu.registers[14] = EXIT_THUNK_ADDRESS
            for (i in 0 until minOf(4, args.size)) {
                localCpu.registers[i] = args[i]
            }
            if (args.size > 4) {
                val extra = args.size - 4
                localCpu.registers[13] -= extra * 4
                for (i in 4 until args.size) {
                    memory.writeU32(localCpu.registers[13] + (i - 4) * 4, args[i])
                }
            }
            var done = false
            var lastSvcLabel = "none"
            localCpu.onSupervisorCall = { c, id ->
                if (id == EXIT_SVC_ID) {
                    done = true
                } else {
                    thunks[id]?.let { lastSvcLabel = it.label }
                    handleSupervisorCallForCpu(c, id) { done = true }
                }
            }
            localCpu.onCoprocessor = cpu.onCoprocessor
            try {
                val executed = localCpu.run(maxInstructions) { done || localCpu.registers[15] == EXIT_THUNK_ADDRESS }
                if (!done && localCpu.registers[15] != EXIT_THUNK_ADDRESS && executed >= maxInstructions) {
                    // run() stops silently when the budget is spent, leaving the callee half-executed.
                    diagnostics.record(
                        category = DiagnosticCategory.UNSUPPORTED_OS_SERVICE,
                        symbol = "guest-budget@0x${entryAddress.toUInt().toString(16)}",
                        detail = "Guest call stopped after $maxInstructions instructions at pc=0x${localCpu.registers[15].toUInt().toString(16)}; " +
                            "its side effects (globals, singletons) are incomplete",
                        severity = DiagnosticSeverity.WARNING,
                    )
                }
            } catch (e: org.lumiax.emulator.memory.GuestMemoryFaultException) {
                throw ArmEmulationException("${e.message} ${faultContext(localCpu, lastSvcLabel, e.message)}")
            } catch (e: GuestCxxException) {
                // C++/CX ABI entry points wrap their bodies in a catch-all that returns the
                // exception's HRESULT. We can't unwind guest frames, so approximate it here.
                diagnostics.record(
                    category = DiagnosticCategory.UNSUPPORTED_OS_SERVICE,
                    symbol = "guest-exception@0x${entryAddress.toUInt().toString(16)}",
                    detail = "${e.message}; returned to host as HRESULT",
                    severity = DiagnosticSeverity.WARNING,
                )
                return e.hresult
            } catch (e: ArmEmulationException) {
                // C++/CX `ActivateInstance` for a class without a default constructor does
                // `throw ref new Platform::NotImplementedException()`. We cannot unwind guest frames,
                // so a fetch from an invalid PC right after that exception was constructed is the
                // unwound throw: report it to the host as E_NOTIMPL, like the catch-all in the ABI shim.
                if (lastSvcLabel.contains("NotImplementedException") &&
                    e.message?.contains("Cannot fetch") == true &&
                    (localCpu.registers[15].toLong() and 0xFFFFFFFFL) >= 0xFFFFFFF0L
                ) {
                    diagnostics.record(
                        category = DiagnosticCategory.UNSUPPORTED_OS_SERVICE,
                        symbol = "guest-exception@0x${entryAddress.toUInt().toString(16)}",
                        detail = "Platform::NotImplementedException (class has no default constructor); returned to host as E_NOTIMPL",
                        severity = DiagnosticSeverity.INFO,
                    )
                    return E_NOTIMPL
                }
                // Re-throw with register context so a jump to a bad address (e.g. 0xfffffffe) can be traced.
                if (e.message?.contains("[pc=") == true) throw e
                throw ArmEmulationException("${e.message} ${faultContext(localCpu, lastSvcLabel, e.message)}")
            }
            return localCpu.registers[0]
        } finally {
            memory.virtualFree(stackBase)
        }
    }

    /** Builds `[pc=..., lr=..., ...]` context for guest faults, naming a thunk when the fault address is one. */
    private fun faultContext(c: ArmCpu, lastSvcLabel: String, message: String?): String {
        fun hex(v: Int) = "0x" + v.toUInt().toString(16)
        val sb = StringBuilder("[pc=${hex(c.registers[15])}, lr=${hex(c.registers[14])}, sp=${hex(c.registers[13])}")
        sb.append(", r0=${hex(c.registers[0])}, r1=${hex(c.registers[1])}, r2=${hex(c.registers[2])}, r3=${hex(c.registers[3])}")
        sb.append(", lastSvc=$lastSvcLabel")
        // Module-relative locations and the raw halfwords around pc let a fault be matched to a disassembly
        // of the original DLL without re-running the guest.
        fun rva(addr: Int): String? {
            val a = addr and 1.inv()
            val m = modules.firstOrNull {
                val off = (a.toLong() and 0xFFFFFFFFL) - (it.baseAddress.toLong() and 0xFFFFFFFFL)
                off >= 0 && off < (it.mappedSize.toLong() and 0xFFFFFFFFL)
            } ?: return null
            return "${m.moduleName}+0x" + (a - m.baseAddress).toUInt().toString(16)
        }
        rva(c.registers[15])?.let { sb.append(", pcAt=").append(it) }
        rva(c.registers[14])?.let { sb.append(", lrAt=").append(it) }
        runCatching {
            val pc = c.registers[15] and 1.inv()
            val words = (-4..2).joinToString(" ") { i ->
                "%04x".format(memory.readU16(pc + i * 2))
            }
            sb.append(", code@pc-8..pc+4=[").append(words).append(']')
        }
        val faultAddr = Regex("0x([0-9a-fA-F]{1,8})").find(message ?: "")?.groupValues?.get(1)?.toLong(16)?.toInt()
        if (faultAddr != null) thunkLabelAt(faultAddr)?.let { sb.append(", faultThunk=").append(it) }
        return sb.append(']').toString()
    }

    /** Label of the import thunk occupying [address], or null when it is outside the thunk region. */
    internal fun thunkLabelAt(address: Int): String? {
        val adj = (address.toLong() and 0xFFFFFFFFL) - (PagedGuestMemory.THUNK_REGION_BASE.toLong() and 0xFFFFFFFFL)
        if (adj < 0 || adj >= PagedGuestMemory.PAGE_SIZE.toLong() * 16) return null
        val perPage = PagedGuestMemory.PAGE_SIZE / 4 - 1
        val page = (adj / PagedGuestMemory.PAGE_SIZE).toInt()
        val slot = page * perPage + ((adj % PagedGuestMemory.PAGE_SIZE) / 4).toInt()
        return synchronized(thunks) { thunks[slot]?.label }
    }

    /** Unmaps [module] and removes its registered import thunks. */
    fun unloadModule(module: LoadedNativeModule) {
        modules.remove(module)
        for (thunkId in module.importThunks.keys) {
            thunks.remove(thunkId)
        }
        loader.unload(module)
    }

    /** Installs a standalone SVC thunk for a dynamic host target and returns its executable address. */
    fun installStandaloneThunk(target: NativeImportTarget): Int {
        val (resolved, address) = loader.installStandaloneThunk(target)
        thunks[resolved.thunkId] = resolved
        return address
    }

    fun run(maxInstructions: Int = 1_000_000): Int {
        trace?.record(TraceStage.NATIVE_RUN, TraceOutcome.BEGIN)
        val executed = try {
            cpu.run(maxInstructions) { finished }
        } catch (e: Exception) {
            if (e is GuestMemoryFaultException || e.cause is GuestMemoryFaultException) trace?.record(TraceStage.MEMORY_FAULT, TraceOutcome.FAILED)
            trace?.record(TraceStage.NATIVE_RUN, TraceOutcome.FAILED)
            if (e is GuestMemoryFaultException) {
                throw ArmEmulationException("${e.message} ${faultContext(cpu, "n/a", e.message)}")
            }
            throw e
        }
        if (finished) trace?.record(TraceStage.NATIVE_RUN, TraceOutcome.OK)
        if (!finished) onLog("Execution paused after $executed instructions (no return)")
        return executed
    }

    fun advanceClock(millis: Long) {
        elapsedMillis += millis.coerceAtLeast(0)
    }

    private fun ensureExitThunk() {
        memory.mapRegion(
            PagedGuestMemory.THUNK_REGION_BASE,
            PagedGuestMemory.PAGE_SIZE,
            PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_EXEC,
        )
        memory.setPermissions(
            PagedGuestMemory.THUNK_REGION_BASE,
            PagedGuestMemory.PAGE_SIZE,
            PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE or PagedGuestMemory.PERM_EXEC,
        )
        memory.writeU32(EXIT_THUNK_ADDRESS, 0xEF000000.toInt() or EXIT_SVC_ID)
        memory.setPermissions(
            PagedGuestMemory.THUNK_REGION_BASE,
            PagedGuestMemory.PAGE_SIZE,
            PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_EXEC,
        )
    }

    private fun handleSupervisorCall(cpu: ArmCpu, id: Int) {
        if (id == EXIT_SVC_ID) {
            finished = true
            return
        }
        handleSupervisorCallForCpu(cpu, id) { finished = true }
    }

    private fun handleSupervisorCallForCpu(targetCpu: ArmCpu, id: Int, onExit: () -> Unit) {
        if (id == EXIT_SVC_ID) {
            onExit()
            return
        }
        val target = thunks[id]
            ?: throw ArmEmulationException("Unresolved import thunk #$id (no module registered it)")
        trace?.record(TraceStage.NATIVE_IMPORT, TraceOutcome.BEGIN)
        // `finished` is process-wide and stays true after DllMain/entry-point completion. Only a
        // transition caused by this very handler (ExitProcess etc.) may suppress the return;
        // otherwise every import called from a later re-entrant guest call (WinRT activation,
        // callbacks) would fall through into the next thunk slot instead of returning to LR.
        val finishedBefore = finished
        target.handler(targetCpu)
        val finishedByHandler = finished && !finishedBefore
        val threadDone = currentGuestThread.get()?.finished == true
        if (!finishedByHandler && !threadDone) targetCpu.branchExchangeTarget(targetCpu.registers[14])
    }

    /**
     * Optional WinRT activation callback wired by `WinRtComponentActivator` so native
     * ARM DLLs calling `Platform::Details::GetActivationFactory` or `RoGetActivationFactory`
     * resolve through the same WinRT component activation broker.
     * Returns a guest-memory `IActivationFactory*` pointer, or `0` when unavailable.
     */
    @Volatile
    var winRtActivationFactoryCallback: ((className: String) -> Int)? = null

    /**
     * Reads a guest-memory WinRT HSTRING using the shared layout:
     * `[0] = refCount (u32)`, `[4] = length (u32 UTF-16 code units)`, `[8..] = UTF-16LE chars + NUL`.
     */
    fun readGuestHString(hstr: Int): String? {
        if (hstr == 0) return ""
        if (!memory.isMapped(hstr, 8)) return null
        val len = memory.readU32(hstr + 4)
        if (len < 0 || len > 1_048_576) return null
        if (len == 0) return ""
        val byteLen = len * 2
        if (!memory.isMapped(hstr + 8, byteLen)) return null
        return String(memory.readBytes(hstr + 8, byteLen), Charsets.UTF_16LE)
    }

    private var guestTebAddress: Int = 0
    private var guestPebAddress: Int = 0

    /**
     * Lazily allocates a Windows Phone 8.1 ARMNT Thread Environment Block (TEB) + PEB
     * in guest memory so `MRC p15, 0, Rt, c13, c0, 2` (`NtCurrentTeb()`) works natively.
     */
    private fun ensureGuestTeb(): Int {
        if (guestTebAddress != 0) return guestTebAddress
        val teb = memory.virtualAlloc(0x2000)
        val peb = memory.virtualAlloc(0x1000)
        val tlsArray = memory.virtualAlloc(0x1000)
        if (teb == 0 || peb == 0 || tlsArray == 0) return 0
        guestTebAddress = teb
        guestPebAddress = peb
        // Standard 32-bit Windows ARM TEB offsets:
        memory.writeU32(teb + 0x00, -1) // NtTib.ExceptionList = EXCEPTION_CHAIN_END
        memory.writeU32(teb + 0x04, PagedGuestMemory.DEFAULT_STACK_TOP) // StackBase
        memory.writeU32(teb + 0x08, PagedGuestMemory.DEFAULT_STACK_TOP - 0x40000) // StackLimit
        memory.writeU32(teb + 0x18, teb) // NtTib.Self
        memory.writeU32(teb + 0x20, 1) // ClientId.UniqueProcess
        memory.writeU32(teb + 0x24, currentThreadId()) // ClientId.UniqueThread
        memory.writeU32(teb + 0x2C, tlsArray) // ThreadLocalStoragePointer
        memory.writeU32(teb + 0x30, peb) // ProcessEnvironmentBlock
        memory.writeU32(teb + 0x34, lastError) // LastErrorValue
        // PEB basics:
        memory.writeU32(peb + 0x08, modules.firstOrNull()?.baseAddress ?: 0) // ImageBaseAddress
        memory.writeU32(peb + 0x18, GuestHeapAllocator.DEFAULT_HEAP_HANDLE) // ProcessHeap
        return teb
    }

    private val hostComVtables = HashMap<String, Int>()
    private var hostComQiThunk: Int = 0
    private var hostComAddRefThunk: Int = 0
    private var hostComReleaseThunk: Int = 0
    private var hostComNotImplThunk: Int = 0

    /** Installs a standalone host thunk into the guest executable thunk region and returns its ARM address. */
    fun installHostThunk(label: String, handler: (ArmCpu) -> Unit): Int {
        val (resolved, addr) = loader.installStandaloneThunk(NativeImportTarget(label, handler))
        thunks[resolved.thunkId] = resolved
        return addr
    }

    /**
     * Allocates a genuine guest-memory COM object (`[0] = vtablePtr`, `[4] = refCount = 1`)
     * with real `IUnknown::QueryInterface`, `AddRef`, and `Release` thunks and honest
     * `E_NOTIMPL` slots for unimplemented interface methods.
     */
    /** Shared vtable (QI/AddRef/Release + E_NOTIMPL slots) for a host interface, created on first use. */
    fun hostComVtable(interfaceName: String, vtableSlots: Int = 48): Int {
        return synchronized(hostComVtables) {
            hostComVtables.getOrPut("$interfaceName:$vtableSlots") {
                if (hostComQiThunk == 0) {
                    hostComQiThunk = installHostThunk("com!IUnknown::QueryInterface") { cpu ->
                        val self = cpu.registers[0]
                        val riid = cpu.registers[1]
                        val outPtr = cpu.registers[2]
                        if (outPtr == 0) {
                            cpu.registers[0] = E_INVALIDARG
                        } else {
                            // Accept IUnknown, IMarshal ({00000003-...}), and IAgileObject ({94EA2B94-...})
                            val isKnownIid = if (riid != 0 && memory.isMapped(riid, 16)) {
                                val d0 = memory.readU32(riid)
                                val d1 = memory.readU32(riid + 4)
                                val d2 = memory.readU32(riid + 8)
                                val d3 = memory.readU32(riid + 12)
                                ((d0 == 0 || d0 == 3) && d1 == 0 && d2 == 0x000000C0 && d3 == 0x46000000) ||
                                    (d0 == 0x94EA2B94.toInt() && d1 == 0x49E0E9CC && d2 == 0x64EEFFC0 && d3 == 0x905B8FCA.toInt())
                            } else {
                                false
                            }
                            if (isKnownIid && self != 0 && memory.isMapped(self, 8)) {
                                val rc = memory.readU32(self + 4) + 1
                                memory.writeU32(self + 4, rc)
                                memory.writeU32(outPtr, self)
                                cpu.registers[0] = S_OK
                            } else {
                                memory.writeU32(outPtr, 0)
                                cpu.registers[0] = 0x80004002.toInt() // E_NOINTERFACE
                            }
                        }
                    }
                    hostComAddRefThunk = installHostThunk("com!IUnknown::AddRef") { cpu ->
                        val self = cpu.registers[0]
                        if (self != 0 && memory.isMapped(self, 8)) {
                            val rc = memory.readU32(self + 4) + 1
                            memory.writeU32(self + 4, rc)
                            cpu.registers[0] = rc
                        } else {
                            cpu.registers[0] = 1
                        }
                    }
                    hostComReleaseThunk = installHostThunk("com!IUnknown::Release") { cpu ->
                        val self = cpu.registers[0]
                        if (self != 0 && memory.isMapped(self, 8)) {
                            val rc = (memory.readU32(self + 4) - 1).coerceAtLeast(0)
                            memory.writeU32(self + 4, rc)
                            if (rc == 0) {
                                heapFree(GuestHeapAllocator.DEFAULT_HEAP_HANDLE, self)
                            }
                            cpu.registers[0] = rc
                        } else {
                            cpu.registers[0] = 0
                        }
                    }
                    hostComNotImplThunk = installHostThunk("com!HostInterface::NotImpl") { cpu ->
                        diagnostics.record(
                            category = DiagnosticCategory.UNSUPPORTED_OS_SERVICE,
                            symbol = "com!HostInterface::NotImpl",
                            detail = "Host COM slot returned E_NOTIMPL (self=0x${cpu.registers[0].toUInt().toString(16)}, " +
                                "lr=0x${cpu.registers[14].toUInt().toString(16)}) - implement this method",
                            severity = DiagnosticSeverity.WARNING,
                        )
                        cpu.registers[0] = E_NOTIMPL
                    }
                }
                val vt = crtAllocate(1u, (vtableSlots * 4).toUInt(), true)
                if (vt != 0) {
                    memory.writeU32(vt + 0, hostComQiThunk)
                    memory.writeU32(vt + 4, hostComAddRefThunk)
                    memory.writeU32(vt + 8, hostComReleaseThunk)
                    for (slot in 3 until vtableSlots) {
                        memory.writeU32(vt + slot * 4, hostComNotImplThunk)
                    }
                }
                vt
            }
        }
    }

    /**
     * Gives an object the guest allocated itself (e.g. `ref new Platform::NotImplementedException`)
     * a valid vtable pointer at offset 0 without touching the rest of its layout.
     */
    /** Most recent `Platform::NotImplementedException` object constructed by guest code. */
    @Volatile
    internal var lastNotImplementedExceptionPtr: Int = 0

    /**
     * `_CxxThrowException(pObject, pThrowInfo)`: for C++/CX `throw ref new X()` pObject is the address
     * of a local holding the exception handle, so accept either the handle or a pointer to it.
     */
    internal fun isNotImplementedThrow(mem: PagedGuestMemory, thrown: Int): Boolean {
        val target = lastNotImplementedExceptionPtr
        if (thrown == 0 || target == 0) return false
        if (thrown == target) return true
        return mem.isMapped(thrown, 4) && mem.readU32(thrown) == target
    }

    fun initHostObjectVtable(self: Int, interfaceName: String, vtableSlots: Int = 16) {
        if (self == 0 || !memory.isMapped(self, 4)) return
        val vt = hostComVtable(interfaceName, vtableSlots)
        if (vt != 0) memory.writeU32(self, vt)
    }

    fun allocateHostComObject(interfaceName: String, vtableSlots: Int = 48): Int {
        val vtable = hostComVtable(interfaceName, vtableSlots)
        if (vtable == 0) return 0
        val obj = crtAllocate(1u, 16u, true)
        if (obj == 0) return 0
        memory.writeU32(obj + 0, vtable)
        memory.writeU32(obj + 4, 1)
        return obj
    }

    private val hostDataExports = HashMap<String, Int>()
    private var hostNoOpThunk: Int = 0
    private var nextLocaleFacetId: Int = 1
    private var hostGlobalLocaleImp: Int = 0
    private var hostInlineDepthAddr: Int = 0
    internal var nextEventRegistrationToken: Long = 1L
    internal var nextConcurrencyAsyncId: Int = 1
    internal val hostEventSources = HashMap<Int, MutableList<Pair<Long, Int>>>()
    internal val hostWeakRefs = HashMap<Int, Int>()
    internal val hostComStreams = HashMap<Int, Int>()
    internal val hostRegistryKeys = HashMap<Int, String>()
    internal val hostRegistryValues = HashMap<Pair<String, String>, Pair<Int, ByteArray>>()
    internal var nextRegistryKeyHandle: Int = 0x10010000
    internal var nextComStreamHandle: Int = 0x20010000

    internal fun ensureGlobalLocaleImp(): Int {
        if (hostGlobalLocaleImp != 0 && memory.isMapped(hostGlobalLocaleImp, 64)) return hostGlobalLocaleImp
        val vt = resolveHostDataExport("??_7facet@locale@std@@6B@") ?: 0
        val imp = crtAllocate(1u, 64u, true)
        if (imp != 0) {
            memory.writeU32(imp + 0, vt)
            memory.writeU32(imp + 4, 1) // refcount
            hostGlobalLocaleImp = imp
        }
        return imp
    }

    internal fun ensureInlineDepthAddr(): Int {
        if (hostInlineDepthAddr != 0 && memory.isMapped(hostInlineDepthAddr, 4)) return hostInlineDepthAddr
        hostInlineDepthAddr = crtAllocate(1u, 4u, true)
        return hostInlineDepthAddr
    }

    /**
     * Resolves imported C++ data symbols (vtables `??_7...`, `std::locale::id` statics `?id@...`,
     * and `std::_BADOFF`) to real mapped guest memory addresses instead of executable SVC thunks.
     */
    internal fun resolveHostDataExport(name: String): Int? = synchronized(hostDataExports) {
        hostDataExports[name]?.let { return@synchronized it }
        val addr = when {
            name == "?_BADOFF@std@@3_JB" -> {
                val p = crtAllocate(1u, 8u, true)
                if (p != 0) {
                    memory.writeU32(p, -1)
                    memory.writeU32(p + 4, -1)
                }
                p
            }
            name == "?id@?\$codecvt@_WDH@std@@2V0locale@2@A" ||
                name == "?id@?\$ctype@_W@std@@2V0locale@2@A" -> {
                val p = crtAllocate(1u, 16u, true)
                if (p != 0) {
                    memory.writeU32(p, nextLocaleFacetId++)
                }
                p
            }
            name in CRT_DATA_EXPORTS -> crtAllocate(1u, 256u, true)
            name.startsWith("??_7") || name.startsWith("??_8") -> {
                if (hostNoOpThunk == 0) {
                    hostNoOpThunk = installHostThunk("crt!HostVtableNoOp") { cpu ->
                        cpu.registers[0] = 0
                    }
                }
                val slots = 32
                val vt = crtAllocate(1u, (slots * 4).toUInt(), true)
                if (vt != 0) {
                    for (i in 0 until slots) {
                        memory.writeU32(vt + i * 4, hostNoOpThunk)
                    }
                }
                vt
            }
            name.startsWith("?") && (name.contains("@@2") || name.contains("@@3")) -> {
                crtAllocate(1u, 64u, true)
            }
            else -> return@synchronized null
        }
        if (addr != 0) {
            hostDataExports[name] = addr
            addr
        } else {
            null
        }
    }

    companion object {
        /**
         * CRT/runtime *data* imports. Resolving these to executable SVC thunks makes the first guest
         * store fault with a write-permission violation inside the thunk region.
         */
        internal val CRT_DATA_EXPORTS: Set<String> = setOf(
            "_environ", "_wenviron", "__argc", "__argv", "__wargv", "_acmdln", "_wcmdln", "_fmode", "_commode",
            "_timezone", "_daylight", "_dstbias", "_tzname", "_sys_errlist", "_sys_nerr", "_osver", "_winver",
            "_winmajor", "_winminor", "__mb_cur_max", "_pctype", "_wctype", "_pwctype", "_iob", "__iob_func_data",
            "_HUGE", "_pgmptr", "_wpgmptr", "__initenv", "__winitenv", "_Init_thread_epoch", "__security_cookie",
            "_tls_index", "__dyn_tls_init_callback", "_CrtDbgFlag", "_crtAssertBusy", "_Thrd_data",
        )

        const val DLL_PROCESS_DETACH = 0
        const val DLL_PROCESS_ATTACH = 1
        const val DLL_THREAD_ATTACH = 2
        const val DLL_THREAD_DETACH = 3
        const val MAIN_THREAD_ID = 1000
        const val MAX_TLS_SLOTS = 1088
        const val TLS_OUT_OF_INDEXES = -1
        const val INVALID_HANDLE_VALUE = -1
        const val INVALID_SET_FILE_POINTER = -1
        const val GENERIC_READ = 0x80000000.toInt()
        const val GENERIC_WRITE = 0x40000000
        const val CREATE_NEW = 1
        const val CREATE_ALWAYS = 2
        const val OPEN_EXISTING = 3
        const val OPEN_ALWAYS = 4
        const val TRUNCATE_EXISTING = 5
        const val E_NOTIMPL = 0x80004001.toInt()
        const val S_OK = 0
        const val E_FAIL = 0x80004005.toInt()
        const val E_INVALIDARG = 0x80070057.toInt()
        const val CLASS_E_CLASSNOTAVAILABLE = 0x80040111.toInt()
        const val REGDB_E_CLASSNOTREG = 0x80040154.toInt()
        const val HSTRING_FAST_PASS_REF = 0x7FFFFFFF
        const val E_OUTOFMEMORY = 0x8007000E.toInt()
        const val EXIT_SVC_ID = 0xFFFFFF
        val EXIT_THUNK_ADDRESS: Int = PagedGuestMemory.THUNK_REGION_BASE + PagedGuestMemory.PAGE_SIZE - 4

        const val WAIT_OBJECT_0 = 0x00000000
        const val WAIT_TIMEOUT = 0x00000102
        const val WAIT_FAILED = -1 // 0xFFFFFFFF
        const val INFINITE_TIMEOUT = 0xFFFFFFFFL

        const val MEM_COMMIT = 0x1000
        const val MEM_RESERVE = 0x2000
        const val MEM_DECOMMIT = 0x4000
        const val MEM_RELEASE = 0x8000
        const val PAGE_NOACCESS = 1
        const val PAGE_READONLY = 2
        const val PAGE_READWRITE = 4

        const val HEAP_ZERO_MEMORY = 0x00000008

        const val ERROR_SUCCESS = 0
        const val ERROR_FILE_NOT_FOUND = 2
        const val ERROR_ACCESS_DENIED = 5
        const val ERROR_INVALID_HANDLE = 6
        const val ERROR_NOT_ENOUGH_MEMORY = 8
        const val ERROR_FILE_EXISTS = 80
        const val ERROR_INVALID_PARAMETER = 87
        const val ERROR_CALL_NOT_IMPLEMENTED = 120
        const val ERROR_MOD_NOT_FOUND = 126
        const val ERROR_PROC_NOT_FOUND = 127
        const val ERROR_ALREADY_EXISTS = 183
        const val ERROR_BAD_EXE_FORMAT = 193
        const val ERROR_OPERATION_ABORTED = 995
        const val STILL_ACTIVE = 259
    }
}

/**
 * Default Win32/CRT import implementation. Windows APIs follow stdcall (the
 * callee pops stack arguments); CRT functions follow cdecl (the caller does).
 */
class Win32ImportResolver(private val process: NativeProcess) : NativeImportResolver {
    override fun resolve(module: String, name: String?, ordinal: Int?): NativeImportTarget {
        val canonicalMod = NativeApiSetResolver.canonicalModuleName(module)
        val label = "$canonicalMod!${name ?: "#$ordinal"}"
        // Check if another loaded guest module exports this symbol (by name, ordinal, or forwarder)
        val loadedMod = process.findModule(module) ?: process.findModule(canonicalMod)
        if (loadedMod != null) {
            val depSvc = process.dependencyService
            val exportAddr = when {
                name != null && depSvc != null -> depSvc.getProcAddress(loadedMod.baseAddress, name)
                ordinal != null && depSvc != null -> depSvc.getProcAddressByOrdinal(loadedMod.baseAddress, ordinal)
                name != null -> loadedMod.exportAddress(name) ?: 0
                ordinal != null -> loadedMod.exportAddressByOrdinal(ordinal) ?: 0
                else -> 0
            }
            if (exportAddr != 0) {
                return NativeImportTarget(label) { cpu ->
                    cpu.branchExchangeTarget(exportAddr)
                }
            }
        }
        val effectiveName = when {
            name != null -> name
            canonicalMod == "d2d1" && ordinal == 1 -> "D2D1CreateFactory"
            else -> null
        }
        if (effectiveName != null) {
            val dataAddr = process.resolveHostDataExport(effectiveName)
            if (dataAddr != null) {
                return NativeImportTarget(label, handler = {}, dataAddress = dataAddr)
            }
        }
        if (canHandleGenericHostExport(effectiveName, canonicalMod)) {
            return NativeImportTarget(label) { cpu -> handleGenericHostExport(cpu, effectiveName, canonicalMod) }
        }
        val handler: (ArmCpu) -> Unit = when (effectiveName) {
            "Sleep" -> { cpu ->
                process.advanceClock(arg(cpu, 0).toLong() and 0xFFFFFFFFL)
                stdcall(cpu, 1)
            }
            "GetTickCount" -> { cpu -> stdcall(cpu, 0, process.elapsedMillis.toInt()) }
            "GetTickCount64" -> { cpu ->
                cpu.registers[0] = process.elapsedMillis.toInt()
                cpu.registers[1] = (process.elapsedMillis ushr 32).toInt()
                stdcall(cpu, 0)
            }
            "GetLastError" -> { cpu -> stdcall(cpu, 0, process.lastError) }
            "SetLastError" -> { cpu ->
                process.lastError = arg(cpu, 0)
                stdcall(cpu, 1)
            }
            "GetProcessHeap" -> { cpu -> stdcall(cpu, 0, GuestHeapAllocator.DEFAULT_HEAP_HANDLE) }
            "HeapCreate" -> { cpu -> stdcall(cpu, 3, process.createHeap()) }
            "HeapDestroy" -> { cpu -> stdcall(cpu, 1, process.destroyHeap(arg(cpu, 0))) }
            "HeapAlloc" -> { cpu ->
                val heap = arg(cpu, 0)
                val flags = arg(cpu, 1)
                val size = arg(cpu, 2)
                stdcall(cpu, 3, process.heapAlloc(heap, flags, size))
            }
            "HeapReAlloc" -> { cpu ->
                val heap = arg(cpu, 0)
                val flags = arg(cpu, 1)
                val ptr = arg(cpu, 2)
                val size = arg(cpu, 3)
                stdcall(cpu, 4, process.heapReAlloc(heap, flags, ptr, size))
            }
            "HeapFree" -> { cpu ->
                val heap = arg(cpu, 0)
                val ptr = arg(cpu, 2)
                stdcall(cpu, 3, process.heapFree(heap, ptr))
            }
            "HeapSize" -> { cpu ->
                stdcall(cpu, 3, process.heapSize(arg(cpu, 0), arg(cpu, 2)))
            }
            "VirtualAlloc" -> { cpu -> stdcall(cpu, 4, process.virtualAllocate(arg(cpu, 0), arg(cpu, 1), arg(cpu, 2), arg(cpu, 3))) }
            "VirtualFree" -> { cpu -> stdcall(cpu, 3, if (process.virtualRelease(arg(cpu, 0), arg(cpu, 1), arg(cpu, 2))) 1 else 0) }
            "VirtualProtect" -> { cpu -> stdcall(cpu, 4, if (process.virtualProtect(arg(cpu, 0), arg(cpu, 1), arg(cpu, 2), arg(cpu, 3))) 1 else 0) }
            "InterlockedIncrement" -> { cpu ->
                stdcall(cpu, 1, process.memory.atomicAddU32(arg(cpu, 0), 1))
            }
            "InterlockedDecrement" -> { cpu ->
                stdcall(cpu, 1, process.memory.atomicAddU32(arg(cpu, 0), -1))
            }
            "InterlockedExchange" -> { cpu ->
                stdcall(cpu, 2, process.memory.atomicExchangeU32(arg(cpu, 0), arg(cpu, 1)))
            }
            "InterlockedExchangeAdd" -> { cpu ->
                val delta = arg(cpu, 1)
                val updated = process.memory.atomicAddU32(arg(cpu, 0), delta)
                stdcall(cpu, 2, updated - delta)
            }
            "InterlockedCompareExchange" -> { cpu ->
                // Win32 signature: (Destination, Exchange, Comparand)
                val addr = arg(cpu, 0)
                val exchange = arg(cpu, 1)
                val comparand = arg(cpu, 2)
                stdcall(cpu, 3, process.memory.atomicCompareExchangeU32(addr, comparand, exchange))
            }
            "InterlockedOr" -> { cpu -> stdcall(cpu, 2, process.memory.atomicOrU32(arg(cpu, 0), arg(cpu, 1))) }
            "InterlockedAnd" -> { cpu -> stdcall(cpu, 2, process.memory.atomicAndU32(arg(cpu, 0), arg(cpu, 1))) }
            "InterlockedXor" -> { cpu -> stdcall(cpu, 2, process.memory.atomicXorU32(arg(cpu, 0), arg(cpu, 1))) }
            "InitializeCriticalSection", "InitializeCriticalSectionEx" -> { cpu ->
                process.initializeCriticalSection(arg(cpu, 0))
                stdcall(cpu, if (name == "InitializeCriticalSectionEx") 3 else 1, 1)
            }
            "EnterCriticalSection" -> { cpu ->
                process.enterCriticalSection(arg(cpu, 0))
                stdcall(cpu, 1)
            }
            "TryEnterCriticalSection" -> { cpu ->
                stdcall(cpu, 1, if (process.tryEnterCriticalSection(arg(cpu, 0))) 1 else 0)
            }
            "LeaveCriticalSection" -> { cpu ->
                process.leaveCriticalSection(arg(cpu, 0))
                stdcall(cpu, 1)
            }
            "DeleteCriticalSection" -> { cpu ->
                process.deleteCriticalSection(arg(cpu, 0))
                stdcall(cpu, 1)
            }
            "CloseHandle" -> { cpu ->
                stdcall(cpu, 1, if (process.closeHandle(arg(cpu, 0))) 1 else 0)
            }
            "QueryPerformanceCounter" -> { cpu ->
                val address = arg(cpu, 0)
                process.memory.writeU32(address, process.elapsedMillis.toInt())
                process.memory.writeU32(address + 4, 0)
                stdcall(cpu, 1, 1)
            }
            "QueryPerformanceFrequency" -> { cpu ->
                val address = arg(cpu, 0)
                process.memory.writeU32(address, 1000)
                process.memory.writeU32(address + 4, 0)
                stdcall(cpu, 1, 1)
            }
            "OutputDebugStringA" -> { cpu ->
                process.onLog(process.memory.readCStringAscii(arg(cpu, 0)))
                stdcall(cpu, 1)
            }
            "GetModuleHandleA", "GetModuleHandleW" -> { cpu ->
                val nameAddress = arg(cpu, 0)
                val modName = if (nameAddress == 0) null else readName(cpu, nameAddress, wide = (effectiveName ?: "").contains('W'))
                stdcall(cpu, 1, process.findModule(modName)?.baseAddress ?: 0)
            }
            "LoadLibraryA", "LoadLibraryW", "LoadLibraryExA", "LoadLibraryExW" -> { cpu ->
                val modName = readName(cpu, arg(cpu, 0), wide = effectiveName.endsWith('W'))
                val argCount = if ((effectiveName ?: "").contains("Ex")) 3 else 1
                val base = process.dependencyService?.loadLibrary(modName)?.baseAddress
                    ?: process.findModule(modName)?.baseAddress
                    ?: 0
                stdcall(cpu, argCount, base)
            }
            "FreeLibrary" -> { cpu ->
                val base = arg(cpu, 0)
                val ok = process.dependencyService?.freeLibrary(base) ?: false
                stdcall(cpu, 1, if (ok) 1 else 0)
            }
            "GetModuleHandleExA", "GetModuleHandleExW" -> { cpu ->
                val nameAddr = arg(cpu, 1)
                val outPtr = arg(cpu, 2)
                val modName = if (nameAddr == 0) null else readName(cpu, nameAddr, wide = effectiveName.endsWith('W'))
                val base = process.findModule(modName)?.baseAddress ?: 0
                if (outPtr != 0) process.memory.writeU32(outPtr, base)
                stdcall(cpu, 3, if (base != 0) 1 else 0)
            }
            "GetProcAddress" -> { cpu ->
                val base = arg(cpu, 0)
                val procArg = arg(cpu, 1)
                val isOrdinal = (procArg ushr 16) == 0 && procArg != 0
                val depSvc = process.dependencyService
                val resolved = if (isOrdinal) {
                    val ord = procArg and 0xFFFF
                    depSvc?.getProcAddressByOrdinal(base, ord)
                        ?: process.findModuleByBase(base)?.exportAddressByOrdinal(ord)
                        ?: 0
                } else {
                    val symName = readName(cpu, procArg, wide = false)
                    depSvc?.getProcAddress(base, symName)
                        ?: process.findModuleByBase(base)?.exportAddress(symName)
                        ?: 0
                }
                stdcall(cpu, 2, resolved)
            }
            "memcpy", "memmove" -> { cpu -> // cdecl
                val destination = arg(cpu, 0)
                val source = arg(cpu, 1)
                val count = arg(cpu, 2)
                val buffer = ByteArray(count) { index -> process.memory.readU8(source + index).toByte() }
                for (index in 0 until count) process.memory.writeU8(destination + index, buffer[index].toInt() and 0xFF)
                cpu.registers[0] = destination
            }
            "memset" -> { cpu -> // cdecl
                val destination = arg(cpu, 0)
                val value = arg(cpu, 1) and 0xFF
                val count = arg(cpu, 2)
                for (index in 0 until count) process.memory.writeU8(destination + index, value)
                cpu.registers[0] = destination
            }
            "strlen" -> { cpu -> // cdecl
                val address = arg(cpu, 0)
                var length = 0
                while (process.memory.readU8(address + length) != 0 && length < 1_000_000) length++
                cpu.registers[0] = length
            }
            "strcmp" -> { cpu -> // cdecl
                val left = process.memory.readCStringAscii(arg(cpu, 0))
                val right = process.memory.readCStringAscii(arg(cpu, 1))
                cpu.registers[0] = left.compareTo(right)
            }
            "GetCurrentThreadId" -> { cpu -> stdcall(cpu, 0, process.currentThreadId()) }
            "CreateThread" -> { cpu ->
                val stackSize = arg(cpu, 1)
                val startAddress = arg(cpu, 2)
                val parameter = arg(cpu, 3)
                val creationFlags = arg(cpu, 4)
                val threadIdPtr = arg(cpu, 5)
                val suspended = (creationFlags and 0x4) != 0
                val (handle, tid) = process.createThread(startAddress, parameter, stackSize, suspended)
                if (threadIdPtr != 0 && handle != 0) {
                    process.memory.writeU32(threadIdPtr, tid)
                }
                stdcall(cpu, 6, handle)
            }
            "ResumeThread" -> { cpu -> stdcall(cpu, 1, process.resumeThread(arg(cpu, 0))) }
            "ExitThread" -> { cpu ->
                process.exitCurrentThread(arg(cpu, 0))
                stdcall(cpu, 1)
            }
            "GetExitCodeThread" -> { cpu ->
                val handle = arg(cpu, 0)
                val outPtr = arg(cpu, 1)
                val code = process.getExitCodeThread(handle)
                if (code != null && outPtr != 0) {
                    process.memory.writeU32(outPtr, code)
                    stdcall(cpu, 2, 1)
                } else {
                    stdcall(cpu, 2, 0)
                }
            }
            "GetCurrentProcessId" -> { cpu -> stdcall(cpu, 0, 100) }
            "TlsAlloc" -> { cpu -> stdcall(cpu, 0, process.tlsAlloc()) }
            "TlsGetValue" -> { cpu -> stdcall(cpu, 1, process.tlsGet(arg(cpu, 0))) }
            "TlsSetValue" -> { cpu -> stdcall(cpu, 2, process.tlsSet(arg(cpu, 0), arg(cpu, 1))) }
            "TlsFree" -> { cpu -> stdcall(cpu, 1, process.tlsFree(arg(cpu, 0))) }
            "CreateEventW", "CreateEventA" -> { cpu ->
                val manualReset = arg(cpu, 1) != 0
                val initialSignaled = arg(cpu, 2) != 0
                val nameAddr = arg(cpu, 3)
                val evName = if (nameAddr == 0) null else readName(cpu, nameAddr, wide = name == "CreateEventW")
                stdcall(cpu, 4, process.createEvent(manualReset, initialSignaled, evName))
            }
            "CreateEventExW" -> { cpu ->
                val nameAddr = arg(cpu, 1)
                val flags = arg(cpu, 2)
                val manualReset = (flags and 0x1) != 0
                val initialSignaled = (flags and 0x2) != 0
                val evName = if (nameAddr == 0) null else readName(cpu, nameAddr, wide = true)
                stdcall(cpu, 4, process.createEvent(manualReset, initialSignaled, evName))
            }
            "SetEvent" -> { cpu -> stdcall(cpu, 1, if (process.setEvent(arg(cpu, 0))) 1 else 0) }
            "ResetEvent" -> { cpu -> stdcall(cpu, 1, if (process.resetEvent(arg(cpu, 0))) 1 else 0) }
            "WaitForSingleObject", "WaitForSingleObjectEx" -> { cpu ->
                val handle = arg(cpu, 0)
                val timeoutMs = arg(cpu, 1).toLong() and 0xFFFFFFFFL
                val argCount = if (name == "WaitForSingleObjectEx") 3 else 2
                stdcall(cpu, argCount, process.waitForSingleObject(handle, timeoutMs))
            }
            "WaitForMultipleObjects", "WaitForMultipleObjectsEx" -> { cpu ->
                val count = arg(cpu, 0)
                val arrayAddr = arg(cpu, 1)
                val waitAll = arg(cpu, 2) != 0
                val timeoutMs = arg(cpu, 3).toLong() and 0xFFFFFFFFL
                val argCount = if (name == "WaitForMultipleObjectsEx") 5 else 4
                val result = if (count !in 1..64 || (arrayAddr.toUInt().toLong() + count * 4 > 0x1_0000_0000L)) {
                    process.lastError = NativeProcess.ERROR_INVALID_PARAMETER
                    NativeProcess.WAIT_FAILED
                } else try {
                    val handles = IntArray(count) { idx -> process.memory.readU32(arrayAddr + idx * 4) }
                    process.waitForMultipleObjects(handles, waitAll, timeoutMs)
                } catch (_: GuestMemoryFaultException) {
                    process.lastError = NativeProcess.ERROR_INVALID_PARAMETER
                    NativeProcess.WAIT_FAILED
                }
                stdcall(cpu, argCount, result)
            }
            "IsProcessorFeaturePresent" -> { cpu -> stdcall(cpu, 1, 1) }
            "ExitProcess" -> { cpu ->
                process.markFinished()
                stdcall(cpu, 1)
            }
            "malloc", "calloc" -> { cpu -> // cdecl
                val isCalloc = name == "calloc"
                cpu.registers[0] = process.crtAllocate(arg(cpu, 0).toUInt(), if (isCalloc) arg(cpu, 1).toUInt() else 1u, true)
            }
            "realloc" -> { cpu -> // cdecl
                val address = arg(cpu, 0)
                val size = arg(cpu, 1)
                val heap = GuestHeapAllocator.DEFAULT_HEAP_HANDLE
                cpu.registers[0] = when {
                    address == 0 -> process.crtAllocate(1u, size.toUInt(), true)
                    size == 0 -> { process.heapFree(heap, address); 0 }
                    else -> process.heapReAlloc(heap, 0, address, size)
                }
            }
            "free" -> { cpu -> // cdecl
                val ptr = arg(cpu, 0)
                if (ptr != 0) process.heapFree(GuestHeapAllocator.DEFAULT_HEAP_HANDLE, ptr)
            }
            "wcslen" -> { cpu -> // cdecl
                val s = process.memory.readCStringUtf16Le(arg(cpu, 0))
                cpu.registers[0] = s.length
            }
            "memcmp" -> { cpu -> // cdecl
                val a = arg(cpu, 0); val b = arg(cpu, 1); val n = arg(cpu, 2)
                var cmp = 0
                for (i in 0 until n) {
                    val va = process.memory.readU8(a + i)
                    val vb = process.memory.readU8(b + i)
                    if (va != vb) { cmp = va - vb; break }
                }
                cpu.registers[0] = cmp
            }
            "strncmp" -> { cpu -> // cdecl
                val left = process.memory.readCStringAscii(arg(cpu, 0))
                val right = process.memory.readCStringAscii(arg(cpu, 1))
                val n = arg(cpu, 2).coerceAtLeast(0)
                cpu.registers[0] = left.take(n).compareTo(right.take(n))
            }
            "wcscmp" -> { cpu -> // cdecl
                val left = process.memory.readCStringUtf16Le(arg(cpu, 0))
                val right = process.memory.readCStringUtf16Le(arg(cpu, 1))
                cpu.registers[0] = left.compareTo(right)
            }
            "strcpy" -> { cpu -> // cdecl
                val dst = arg(cpu, 0)
                val s = process.memory.readCStringAscii(arg(cpu, 1))
                val bytes = s.toByteArray(Charsets.US_ASCII)
                process.memory.writeBytes(dst, bytes)
                process.memory.writeU8(dst + bytes.size, 0)
                cpu.registers[0] = dst
            }
            "strncpy" -> { cpu -> // cdecl
                val dst = arg(cpu, 0)
                val s = process.memory.readCStringAscii(arg(cpu, 1))
                val n = arg(cpu, 2).coerceAtLeast(0)
                val bytes = s.toByteArray(Charsets.US_ASCII)
                for (i in 0 until n) {
                    process.memory.writeU8(dst + i, if (i < bytes.size) bytes[i].toInt() and 0xFF else 0)
                }
                cpu.registers[0] = dst
            }
            "strchr" -> { cpu -> // cdecl
                val base = arg(cpu, 0)
                val ch = arg(cpu, 1) and 0xFF
                var offset = 0
                var found = 0
                while (offset < 1_000_000) {
                    val cur = process.memory.readU8(base + offset)
                    if (cur == ch) { found = base + offset; break }
                    if (cur == 0) break
                    offset++
                }
                cpu.registers[0] = found
            }
            "atoi" -> { cpu -> // cdecl
                val s = process.memory.readCStringAscii(arg(cpu, 0)).trim()
                val num = Regex("^[+-]?\\d+").find(s)?.value?.toIntOrNull() ?: 0
                cpu.registers[0] = num
            }
            "_aligned_malloc" -> { cpu -> // cdecl
                cpu.registers[0] = process.crtAllocate(1u, arg(cpu, 0).toUInt(), true)
            }
            "_aligned_free" -> { cpu -> // cdecl
                val ptr = arg(cpu, 0)
                if (ptr != 0) process.heapFree(GuestHeapAllocator.DEFAULT_HEAP_HANDLE, ptr)
            }
            // --- Virtual-OS-backed Win32 File I/O ---
            "CreateFileA", "CreateFileW" -> { cpu ->
                val path = readName(cpu, arg(cpu, 0), wide = effectiveName.endsWith('W'))
                val access = arg(cpu, 1)
                val disposition = arg(cpu, 4)
                stdcall(cpu, 7, process.createVirtualFile(path, access, disposition))
            }
            "CreateFile2" -> { cpu ->
                val path = readName(cpu, arg(cpu, 0), wide = true)
                val access = arg(cpu, 1)
                val disposition = arg(cpu, 3)
                stdcall(cpu, 5, process.createVirtualFile(path, access, disposition))
            }
            "ReadFile" -> { cpu ->
                val handle = arg(cpu, 0)
                val bufAddr = arg(cpu, 1)
                val toRead = arg(cpu, 2)
                val bytesReadPtr = arg(cpu, 3)
                val (ok, count) = process.readVirtualFile(handle, bufAddr, toRead)
                if (bytesReadPtr != 0) process.memory.writeU32(bytesReadPtr, count)
                stdcall(cpu, 5, if (ok) 1 else 0)
            }
            "WriteFile" -> { cpu ->
                val handle = arg(cpu, 0)
                val bufAddr = arg(cpu, 1)
                val toWrite = arg(cpu, 2)
                val bytesWrittenPtr = arg(cpu, 3)
                val (ok, count) = process.writeVirtualFile(handle, bufAddr, toWrite)
                if (bytesWrittenPtr != 0) process.memory.writeU32(bytesWrittenPtr, count)
                stdcall(cpu, 5, if (ok) 1 else 0)
            }
            "SetFilePointer" -> { cpu ->
                val res = process.seekVirtualFile(arg(cpu, 0), arg(cpu, 1), arg(cpu, 3))
                stdcall(cpu, 4, res)
            }
            "GetFileSize" -> { cpu ->
                val sz = process.virtualFileSize(arg(cpu, 0))
                val hiPtr = arg(cpu, 1)
                if (sz >= 0 && hiPtr != 0) process.memory.writeU32(hiPtr, 0)
                stdcall(cpu, 2, sz)
            }
            "GetFileSizeEx" -> { cpu ->
                val sz = process.virtualFileSize(arg(cpu, 0))
                val outPtr = arg(cpu, 1)
                if (sz >= 0 && outPtr != 0) {
                    process.memory.writeU64(outPtr, sz.toLong())
                    stdcall(cpu, 2, 1)
                } else {
                    stdcall(cpu, 2, 0)
                }
            }
            "DeleteFileA", "DeleteFileW" -> { cpu ->
                val path = readName(cpu, arg(cpu, 0), wide = effectiveName.endsWith('W'))
                stdcall(cpu, 1, if (process.deleteVirtualFile(path)) 1 else 0)
            }
            "GetFileAttributesA", "GetFileAttributesW" -> { cpu ->
                val path = readName(cpu, arg(cpu, 0), wide = effectiveName.endsWith('W'))
                stdcall(cpu, 1, process.virtualFileAttributes(path))
            }
            // --- COM / WinRT Base ---
            "CoInitializeEx", "RoInitialize" -> { cpu -> stdcall(cpu, if (name == "CoInitializeEx") 2 else 1, NativeProcess.S_OK) }
            "CoUninitialize", "RoUninitialize" -> { cpu -> stdcall(cpu, 0) }
            "CoTaskMemAlloc" -> { cpu -> stdcall(cpu, 1, process.crtAllocate(1u, arg(cpu, 0).toUInt(), true)) }
            "CoTaskMemRealloc" -> { cpu ->
                val ptr = arg(cpu, 0); val sz = arg(cpu, 1)
                val out = when {
                    ptr == 0 -> process.crtAllocate(1u, sz.toUInt(), false)
                    sz == 0 -> { process.heapFree(GuestHeapAllocator.DEFAULT_HEAP_HANDLE, ptr); 0 }
                    else -> process.heapReAlloc(GuestHeapAllocator.DEFAULT_HEAP_HANDLE, 0, ptr, sz)
                }
                stdcall(cpu, 2, out)
            }
            // --- WinRT HSTRING (combase.dll) ---
            "WindowsCreateString" -> { cpu ->
                val srcPtr = arg(cpu, 0)
                val len = arg(cpu, 1).coerceAtLeast(0)
                val outPtr = arg(cpu, 2)
                if (outPtr == 0) {
                    stdcall(cpu, 3, NativeProcess.E_INVALIDARG)
                } else if (len == 0) {
                    cpu.memory.writeU32(outPtr, 0)
                    stdcall(cpu, 3, NativeProcess.S_OK)
                } else {
                    // Header: [0]=refCount(u32), [4]=length(u32), [8..]=UTF-16LE chars + NUL
                    val block = process.crtAllocate(1u, (8 + (len + 1) * 2).toUInt(), true)
                    if (block == 0) {
                        stdcall(cpu, 3, NativeProcess.E_OUTOFMEMORY)
                    } else {
                        cpu.memory.writeU32(block, 1)
                        cpu.memory.writeU32(block + 4, len)
                        if (srcPtr != 0) {
                            val bytes = cpu.memory.readBytes(srcPtr, len * 2)
                            cpu.memory.writeBytes(block + 8, bytes)
                        }
                        cpu.memory.writeU16(block + 8 + len * 2, 0)
                        cpu.memory.writeU32(outPtr, block)
                        stdcall(cpu, 3, NativeProcess.S_OK)
                    }
                }
            }
            "WindowsCreateStringReference" -> { cpu ->
                val srcPtr = arg(cpu, 0)
                val len = arg(cpu, 1).coerceAtLeast(0)
                val hdrPtr = arg(cpu, 2)
                val outPtr = arg(cpu, 3)
                if (outPtr == 0) {
                    stdcall(cpu, 4, NativeProcess.E_INVALIDARG)
                } else if (len == 0) {
                    cpu.memory.writeU32(outPtr, 0)
                    stdcall(cpu, 4, NativeProcess.S_OK)
                } else {
                    val block = process.crtAllocate(1u, (8 + (len + 1) * 2).toUInt(), true)
                    if (block == 0) {
                        stdcall(cpu, 4, NativeProcess.E_OUTOFMEMORY)
                    } else {
                        cpu.memory.writeU32(block, NativeProcess.HSTRING_FAST_PASS_REF)
                        cpu.memory.writeU32(block + 4, len)
                        if (srcPtr != 0 && cpu.memory.isMapped(srcPtr, len * 2)) {
                            cpu.memory.writeBytes(block + 8, cpu.memory.readBytes(srcPtr, len * 2))
                        }
                        cpu.memory.writeU16(block + 8 + len * 2, 0)
                        if (hdrPtr != 0 && cpu.memory.isMapped(hdrPtr, 4)) cpu.memory.writeU32(hdrPtr, block)
                        cpu.memory.writeU32(outPtr, block)
                        stdcall(cpu, 4, NativeProcess.S_OK)
                    }
                }
            }
            "WindowsDuplicateString" -> { cpu ->
                val hstr = arg(cpu, 0)
                val outPtr = arg(cpu, 1)
                if (outPtr == 0) {
                    stdcall(cpu, 2, NativeProcess.E_INVALIDARG)
                } else if (hstr == 0) {
                    cpu.memory.writeU32(outPtr, 0)
                    stdcall(cpu, 2, NativeProcess.S_OK)
                } else if (!cpu.memory.isMapped(hstr, 8)) {
                    cpu.memory.writeU32(outPtr, 0)
                    stdcall(cpu, 2, NativeProcess.E_INVALIDARG)
                } else {
                    val rc = cpu.memory.readU32(hstr)
                    if (rc == NativeProcess.HSTRING_FAST_PASS_REF) {
                        val len = cpu.memory.readU32(hstr + 4).coerceAtLeast(0)
                        val copyBlock = process.crtAllocate(1u, (8 + (len + 1) * 2).toUInt(), true)
                        if (copyBlock == 0) {
                            stdcall(cpu, 2, NativeProcess.E_OUTOFMEMORY)
                        } else {
                            cpu.memory.writeU32(copyBlock, 1)
                            cpu.memory.writeU32(copyBlock + 4, len)
                            if (len > 0 && cpu.memory.isMapped(hstr + 8, len * 2)) {
                                cpu.memory.writeBytes(copyBlock + 8, cpu.memory.readBytes(hstr + 8, len * 2))
                            }
                            cpu.memory.writeU16(copyBlock + 8 + len * 2, 0)
                            cpu.memory.writeU32(outPtr, copyBlock)
                            stdcall(cpu, 2, NativeProcess.S_OK)
                        }
                    } else {
                        cpu.memory.writeU32(hstr, rc + 1)
                        cpu.memory.writeU32(outPtr, hstr)
                        stdcall(cpu, 2, NativeProcess.S_OK)
                    }
                }
            }
            "WindowsDeleteString" -> { cpu ->
                val hstr = arg(cpu, 0)
                if (hstr != 0 && cpu.memory.isMapped(hstr, 8)) {
                    val rc = cpu.memory.readU32(hstr)
                    if (rc != NativeProcess.HSTRING_FAST_PASS_REF) {
                        val rem = rc - 1
                        if (rem <= 0) {
                            process.heapFree(GuestHeapAllocator.DEFAULT_HEAP_HANDLE, hstr)
                        } else {
                            cpu.memory.writeU32(hstr, rem)
                        }
                    }
                }
                stdcall(cpu, 1, NativeProcess.S_OK)
            }
            "WindowsGetStringRawBuffer" -> { cpu ->
                val hstr = arg(cpu, 0)
                val lenOut = arg(cpu, 1)
                if (hstr == 0 || !cpu.memory.isMapped(hstr, 8)) {
                    if (lenOut != 0) cpu.memory.writeU32(lenOut, 0)
                    stdcall(cpu, 2, 0)
                } else {
                    val len = cpu.memory.readU32(hstr + 4)
                    if (lenOut != 0) cpu.memory.writeU32(lenOut, len)
                    stdcall(cpu, 2, hstr + 8)
                }
            }
            "WindowsGetStringLen" -> { cpu ->
                val hstr = arg(cpu, 0)
                val len = if (hstr == 0 || !cpu.memory.isMapped(hstr, 8)) 0 else cpu.memory.readU32(hstr + 4)
                stdcall(cpu, 1, len)
            }
            "WindowsIsStringEmpty" -> { cpu ->
                val hstr = arg(cpu, 0)
                val empty = hstr == 0 || !cpu.memory.isMapped(hstr, 8) || cpu.memory.readU32(hstr + 4) == 0
                stdcall(cpu, 1, if (empty) 1 else 0)
            }
            // --- Win32 SRWLock & Directory / File Helpers ---
            "InitializeSRWLock" -> { cpu ->
                val ptr = arg(cpu, 0)
                if (ptr != 0) cpu.memory.writeU32(ptr, 0)
                stdcall(cpu, 1)
            }
            "AcquireSRWLockExclusive", "AcquireSRWLockShared" -> { cpu ->
                val ptr = arg(cpu, 0)
                if (ptr != 0) cpu.memory.writeU32(ptr, 1)
                stdcall(cpu, 1)
            }
            "ReleaseSRWLockExclusive", "ReleaseSRWLockShared" -> { cpu ->
                val ptr = arg(cpu, 0)
                if (ptr != 0) cpu.memory.writeU32(ptr, 0)
                stdcall(cpu, 1)
            }
            "CreateDirectoryW", "CreateDirectoryA" -> { cpu ->
                val path = readName(cpu, arg(cpu, 0), wide = effectiveName.endsWith('W'))
                val norm = "/" + path.replace('\\', '/').trim('/')
                val ok = runCatching {
                    process.virtualOs.storage.writeBytes("$norm/.lumiax_dir", ByteArray(0))
                    true
                }.getOrDefault(false)
                stdcall(cpu, 2, if (ok) 1 else 0)
            }
            "CopyFile2" -> { cpu ->
                val src = "/" + readName(cpu, arg(cpu, 0), wide = true).replace('\\', '/').trimStart('/')
                val dst = "/" + readName(cpu, arg(cpu, 1), wide = true).replace('\\', '/').trimStart('/')
                val ok = runCatching {
                    val data = process.virtualOs.storage.readBytes(src) ?: return@runCatching false
                    process.virtualOs.storage.writeBytes(dst, data)
                    true
                }.getOrDefault(false)
                stdcall(cpu, 3, if (ok) NativeProcess.S_OK else NativeProcess.E_FAIL)
            }
            "FindFirstFileExW" -> { cpu ->
                // Return INVALID_HANDLE_VALUE with ERROR_FILE_NOT_FOUND when no match
                process.lastError = 2
                stdcall(cpu, 6, -1)
            }
            "FindNextFileW" -> { cpu ->
                process.lastError = 18 // ERROR_NO_MORE_FILES
                stdcall(cpu, 2, 0)
            }
            "FindClose" -> { cpu -> stdcall(cpu, 1, 1) }
            // --- MSVC CRT / C++ Runtime / C++/CX Platform::Details ---
            "_initterm", "_initterm_e" -> { cpu -> // cdecl
                val first = arg(cpu, 0)
                val last = arg(cpu, 1)
                var rc = 0
                if (first != 0 && last > first) {
                    var p = first
                    while (p < last && rc == 0) {
                        val fn = cpu.memory.readU32(p)
                        if (fn != 0) {
                            val r = try {
                                process.callExportOnCurrentThread(fn, emptyList(), maxInstructions = 5_000_000)
                            } catch (e: Exception) {
                                // A failed static initializer leaves its globals null; surface it instead of hiding it.
                                process.diagnostics.record(
                                    category = DiagnosticCategory.UNSUPPORTED_OS_SERVICE,
                                    symbol = "static-initializer@0x${fn.toUInt().toString(16)}",
                                    detail = "C++ static initializer failed: ${e.message}",
                                    severity = DiagnosticSeverity.WARNING,
                                )
                                0
                            }
                            if (name == "_initterm_e" && r != 0) rc = r
                        }
                        p += 4
                    }
                }
                cpu.registers[0] = rc
            }
            "_malloc_crt", "??2@YAPAXI@Z", "??_U@YAPAXI@Z", "?Allocate@Heap@Details@Platform@@SAPAXII@Z" -> { cpu -> // cdecl
                cpu.registers[0] = process.crtAllocate(1u, arg(cpu, 0).toUInt(), true)
            }
            "_calloc_crt" -> { cpu -> // cdecl
                cpu.registers[0] = process.crtAllocate(arg(cpu, 0).toUInt(), arg(cpu, 1).toUInt(), true)
            }
            "??3@YAXPAX@Z", "??_V@YAXPAX@Z", "?AlignedFree@Heap@Details@Platform@@SAXPAX@Z" -> { cpu -> // cdecl
                val ptr = arg(cpu, 0)
                if (ptr != 0) process.heapFree(GuestHeapAllocator.DEFAULT_HEAP_HANDLE, ptr)
            }
            "_lock", "_unlock", "__clean_type_info_names_internal", "??1type_info@@UAA@XZ",
            "?UninitializeData@Details@Platform@@YAXH@Z" -> { _ -> }
            "_onexit", "__dllonexit" -> { cpu -> cpu.registers[0] = arg(cpu, 0) }
            "_amsg_exit", "_purecall", "?terminate@@YAXXZ" -> { cpu ->
                process.markFinished()
                cpu.registers[0] = 0
            }
            "__C_specific_handler", "__CxxFrameHandler3", "__CppXcptFilter" -> { cpu -> cpu.registers[0] = 1 }
            "?InitializeData@Details@Platform@@YAJH@Z" -> { cpu -> cpu.registers[0] = NativeProcess.S_OK }
            "?TerminateModule@Details@Platform@@YA_NPAVModuleBase@1WRL@Microsoft@@@Z" -> { cpu -> cpu.registers[0] = 1 }
            "atol" -> { cpu ->
                val s = readName(cpu, arg(cpu, 0), wide = false).trim()
                val m = Regex("""^[+-]?\d+""").find(s)
                cpu.registers[0] = m?.value?.toLongOrNull()?.toInt() ?: 0
            }
            "strstr" -> { cpu ->
                val hayPtr = arg(cpu, 0)
                val needlePtr = arg(cpu, 1)
                if (hayPtr == 0 || needlePtr == 0) {
                    cpu.registers[0] = 0
                } else {
                    val hay = readName(cpu, hayPtr, wide = false)
                    val needle = readName(cpu, needlePtr, wide = false)
                    val idx = hay.indexOf(needle)
                    cpu.registers[0] = if (idx < 0) 0 else hayPtr + idx
                }
            }
            "strrchr" -> { cpu ->
                val strPtr = arg(cpu, 0)
                val ch = (arg(cpu, 1) and 0xFF).toChar()
                if (strPtr == 0) {
                    cpu.registers[0] = 0
                } else {
                    val s = readName(cpu, strPtr, wide = false)
                    val idx = s.lastIndexOf(ch)
                    cpu.registers[0] = if (idx < 0) 0 else strPtr + idx
                }
            }
            "GetSystemTimeAsFileTime" -> { cpu ->
                val outPtr = arg(cpu, 0)
                if (outPtr != 0) {
                    val fileTime = (System.currentTimeMillis() + 11644473600000L) * 10000L
                    cpu.memory.writeU32(outPtr, (fileTime and 0xFFFFFFFFL).toInt())
                    cpu.memory.writeU32(outPtr + 4, (fileTime ushr 32).toInt())
                }
                stdcall(cpu, 1)
            }
            "DisableThreadLibraryCalls" -> { cpu -> stdcall(cpu, 1, 1) }
            "EncodePointer", "DecodePointer" -> { cpu ->
                val ptr = arg(cpu, 0)
                stdcall(cpu, 1, ptr xor 0x5A3C9E17)
            }
            "WideCharToMultiByte" -> { cpu ->
                val srcPtr = arg(cpu, 2)
                val srcLen = arg(cpu, 3)
                val dstPtr = arg(cpu, 4)
                val dstCap = arg(cpu, 5)
                val text = if (srcPtr == 0) "" else if (srcLen < 0) {
                    cpu.memory.readCStringUtf16Le(srcPtr) + "\u0000"
                } else {
                    val raw = cpu.memory.readBytes(srcPtr, srcLen * 2)
                    String(raw, Charsets.UTF_16LE)
                }
                val encoded = text.toByteArray(Charsets.UTF_8)
                if (dstPtr != 0 && dstCap > 0) {
                    val toWrite = minOf(encoded.size, dstCap)
                    cpu.memory.writeBytes(dstPtr, encoded, 0, toWrite)
                    stdcall(cpu, 8, toWrite)
                } else {
                    stdcall(cpu, 8, encoded.size)
                }
            }
            "MultiByteToWideChar" -> { cpu ->
                val srcPtr = arg(cpu, 2)
                val srcLen = arg(cpu, 3)
                val dstPtr = arg(cpu, 4)
                val dstCap = arg(cpu, 5)
                val text = if (srcPtr == 0) "" else if (srcLen < 0) {
                    cpu.memory.readCStringAscii(srcPtr) + "\u0000"
                } else {
                    String(cpu.memory.readBytes(srcPtr, srcLen), Charsets.UTF_8)
                }
                val encoded = text.toByteArray(Charsets.UTF_16LE)
                val charCount = encoded.size / 2
                if (dstPtr != 0 && dstCap > 0) {
                    val toWriteChars = minOf(charCount, dstCap)
                    cpu.memory.writeBytes(dstPtr, encoded, 0, toWriteChars * 2)
                    stdcall(cpu, 6, toWriteChars)
                } else {
                    stdcall(cpu, 6, charCount)
                }
            }
            "VirtualQuery" -> { cpu ->
                val addr = arg(cpu, 0)
                val bufPtr = arg(cpu, 1)
                val bufLen = arg(cpu, 2)
                if (bufPtr == 0 || bufLen < 28) {
                    stdcall(cpu, 3, 0)
                } else {
                    val pageBase = addr and -PagedGuestMemory.PAGE_SIZE
                    val mapped = cpu.memory.isMapped(pageBase, PagedGuestMemory.PAGE_SIZE)
                    cpu.memory.writeU32(bufPtr + 0, pageBase)
                    cpu.memory.writeU32(bufPtr + 4, pageBase)
                    cpu.memory.writeU32(bufPtr + 8, if (mapped) 0x04 else 0x01)
                    cpu.memory.writeU32(bufPtr + 12, PagedGuestMemory.PAGE_SIZE)
                    cpu.memory.writeU32(bufPtr + 16, if (mapped) 0x1000 else 0x10000)
                    cpu.memory.writeU32(bufPtr + 20, if (mapped) 0x04 else 0x01)
                    cpu.memory.writeU32(bufPtr + 24, if (mapped) 0x20000 else 0)
                    stdcall(cpu, 3, 28)
                }
            }
            "WindowsCompareStringOrdinal" -> { cpu ->
                val h1 = arg(cpu, 0)
                val h2 = arg(cpu, 1)
                val outPtr = arg(cpu, 2)
                val s1 = process.readGuestHString(h1) ?: ""
                val s2 = process.readGuestHString(h2) ?: ""
                val cmp = s1.compareTo(s2).coerceIn(-1, 1)
                if (outPtr != 0) cpu.memory.writeU32(outPtr, cmp)
                stdcall(cpu, 3, NativeProcess.S_OK)
            }
            "WindowsConcatString" -> { cpu ->
                val h1 = arg(cpu, 0)
                val h2 = arg(cpu, 1)
                val outPtr = arg(cpu, 2)
                if (outPtr == 0) {
                    stdcall(cpu, 3, NativeProcess.E_INVALIDARG)
                } else {
                    val s1 = process.readGuestHString(h1) ?: ""
                    val s2 = process.readGuestHString(h2) ?: ""
                    val combined = s1 + s2
                    if (combined.isEmpty()) {
                        cpu.memory.writeU32(outPtr, 0)
                        stdcall(cpu, 3, NativeProcess.S_OK)
                    } else {
                        val utf16 = combined.toByteArray(Charsets.UTF_16LE)
                        val block = process.crtAllocate(1u, (8 + utf16.size + 2).toUInt(), true)
                        if (block == 0) {
                            stdcall(cpu, 3, NativeProcess.E_OUTOFMEMORY)
                        } else {
                            cpu.memory.writeU32(block, 1)
                            cpu.memory.writeU32(block + 4, combined.length)
                            cpu.memory.writeBytes(block + 8, utf16)
                            cpu.memory.writeU16(block + 8 + utf16.size, 0)
                            cpu.memory.writeU32(outPtr, block)
                            stdcall(cpu, 3, NativeProcess.S_OK)
                        }
                    }
                }
            }
            // --- WinRT & C++/CX Activation (combase.dll / vccorlib120) ---
            "RoGetActivationFactory" -> { cpu ->
                val hstr = arg(cpu, 0)
                val outFactory = arg(cpu, 2)
                if (outFactory != 0 && cpu.memory.isMapped(outFactory, 4)) {
                    cpu.memory.writeU32(outFactory, 0)
                }
                val className = process.readGuestHString(hstr)
                if (className.isNullOrEmpty() || outFactory == 0) {
                    stdcall(cpu, 3, NativeProcess.E_INVALIDARG)
                } else {
                    val factoryPtr = process.winRtActivationFactoryCallback?.invoke(className) ?: 0
                    if (factoryPtr != 0) {
                        cpu.memory.writeU32(outFactory, factoryPtr)
                        stdcall(cpu, 3, NativeProcess.S_OK)
                    } else {
                        process.diagnostics.record(
                            category = DiagnosticCategory.UNSUPPORTED_OS_SERVICE,
                            symbol = "RoGetActivationFactory($className)",
                            detail = "WinRT activation factory not available for native caller",
                            severity = DiagnosticSeverity.WARNING,
                        )
                        stdcall(cpu, 3, NativeProcess.REGDB_E_CLASSNOTREG)
                    }
                }
            }
            "RoActivateInstance" -> { cpu ->
                val hstr = arg(cpu, 0)
                val outInstance = arg(cpu, 1)
                if (outInstance != 0 && cpu.memory.isMapped(outInstance, 4)) {
                    cpu.memory.writeU32(outInstance, 0)
                }
                val className = process.readGuestHString(hstr)
                if (className.isNullOrEmpty() || outInstance == 0) {
                    stdcall(cpu, 2, NativeProcess.E_INVALIDARG)
                } else {
                    val factoryPtr = process.winRtActivationFactoryCallback?.invoke(className) ?: 0
                    if (factoryPtr != 0 && cpu.memory.isMapped(factoryPtr, 4)) {
                        val vtable = cpu.memory.readU32(factoryPtr)
                        val activateFn = if (vtable != 0 && cpu.memory.isMapped(vtable + 24, 4)) {
                            cpu.memory.readU32(vtable + 24)
                        } else 0
                        if (activateFn != 0) {
                            val hr = process.callExportOnCurrentThread(activateFn, listOf(factoryPtr, outInstance))
                            stdcall(cpu, 2, hr)
                        } else {
                            stdcall(cpu, 2, NativeProcess.E_NOTIMPL)
                        }
                    } else {
                        process.diagnostics.record(
                            category = DiagnosticCategory.UNSUPPORTED_OS_SERVICE,
                            symbol = "RoActivateInstance($className)",
                            detail = "WinRT runtime class not available for native activation",
                            severity = DiagnosticSeverity.WARNING,
                        )
                        stdcall(cpu, 2, NativeProcess.REGDB_E_CLASSNOTREG)
                    }
                }
            }
            "?GetActivationFactory@Details@Platform@@YAJPAVModuleBase@1WRL@Microsoft@@PAUHSTRING__@@PAPAUIActivationFactory@@@Z" -> { cpu ->
                // C++/CX Platform::Details::GetActivationFactory(ModuleBase*, HSTRING, IActivationFactory**)
                val modulePtr = arg(cpu, 0)
                val hstr = arg(cpu, 1)
                val outFactory = arg(cpu, 2)
                if (outFactory != 0 && cpu.memory.isMapped(outFactory, 4)) {
                    cpu.memory.writeU32(outFactory, 0)
                }
                val className = process.readGuestHString(hstr)
                if (className.isNullOrEmpty() || outFactory == 0) {
                    cpu.registers[0] = NativeProcess.E_INVALIDARG
                } else {
                    // 1. Walk WRL ModuleBase CreatorMap table [GetMidEntryPointer(), GetLastEntryPointer())
                    var resolvedHr: Int? = null
                    val wrlTrace = ArrayList<String>()
                    wrlTrace += "mod=0x${modulePtr.toUInt().toString(16)}"
                    if (modulePtr != 0 && cpu.memory.isMapped(modulePtr, 4)) {
                        val vtable = cpu.memory.readU32(modulePtr)
                        wrlTrace += "vt=0x${vtable.toUInt().toString(16)}"
                        // VC12 ARM WRL ModuleBase vtable (wrl/module.h, non-virtual destructor):
                        // [0]=IncrementObjectCount, [1]=DecrementObjectCount, [2]=GetObjectCount,
                        // [3]=GetFirstEntryPointer (+12), [4]=GetMidEntryPointer (+16), [5]=GetLastEntryPointer (+20)
                        if (vtable != 0 && cpu.memory.isMapped(vtable, 28)) {
                            val slotPairs = listOf(20 to 24, 16 to 20, 12 to 20)
                            for ((startOff, endOff) in slotPairs) {
                                if (resolvedHr != null) break
                                val getStartFn = cpu.memory.readU32(vtable + startOff)
                                val getEndFn = cpu.memory.readU32(vtable + endOff)
                                if (getStartFn == 0 || getEndFn == 0) continue
                                val startRes = runCatching { process.callExportOnCurrentThread(getStartFn, listOf(modulePtr)) }
                                val endRes = runCatching { process.callExportOnCurrentThread(getEndFn, listOf(modulePtr)) }
                                val startPtr = startRes.getOrDefault(0)
                                val endPtr = endRes.getOrDefault(0)
                                val startU = startPtr.toUInt()
                                val endU = endPtr.toUInt()
                                if (startRes.isFailure || endRes.isFailure) {
                                    wrlTrace += "off$startOff/$endOff=err(${startRes.exceptionOrNull()?.message ?: endRes.exceptionOrNull()?.message})"
                                    continue
                                }
                                if (startPtr == 0 || endPtr == 0 || endU <= startU || (endU - startU) > 0x100000u) {
                                    wrlTrace += "off$startOff/$endOff=0x${startU.toString(16)}..0x${endU.toString(16)}"
                                    continue
                                }
                                var curU = startU
                                var scanned = 0
                                val foundNames = ArrayList<String>()
                                while (curU < endU && scanned < 4096) {
                                    val curAddr = curU.toInt()
                                    curU += 4u
                                    scanned++
                                    if (!cpu.memory.isMapped(curAddr, 4)) break
                                    val entryPtr = cpu.memory.readU32(curAddr)
                                    if (entryPtr == 0 || !cpu.memory.isMapped(entryPtr, 16)) continue
                                    val factoryCreatorFn = cpu.memory.readU32(entryPtr)
                                    val getRuntimeNameFn = cpu.memory.readU32(entryPtr + 4)
                                    if (factoryCreatorFn == 0 || getRuntimeNameFn == 0) continue
                                    val nameRes = runCatching {
                                        process.callExportOnCurrentThread(getRuntimeNameFn, emptyList())
                                    }
                                    val nameWPtr = nameRes.getOrDefault(0)
                                    val candidateName = when {
                                        nameWPtr != 0 && cpu.memory.isMapped(nameWPtr, 2) ->
                                            cpu.memory.readCStringUtf16Le(nameWPtr)
                                        (getRuntimeNameFn and 1) == 0 && cpu.memory.isMapped(getRuntimeNameFn, 2) ->
                                            cpu.memory.readCStringUtf16Le(getRuntimeNameFn)
                                        else -> ""
                                    }
                                    if (candidateName.isNotEmpty() && foundNames.size < 4) foundNames += candidateName
                                    if (candidateName == className) {
                                        val scratch = process.crtAllocate(1u, 20u, true)
                                        if (scratch != 0) {
                                            cpu.memory.writeU32(scratch, 1) // ModuleType::InProc
                                            // IID_IActivationFactory = {00000035-0000-0000-C000-000000000046}
                                            cpu.memory.writeU32(scratch + 4, 0x00000035)
                                            cpu.memory.writeU16(scratch + 8, 0x0000)
                                            cpu.memory.writeU16(scratch + 10, 0x0000)
                                            cpu.memory.writeBytes(
                                                scratch + 12,
                                                byteArrayOf(0xC0.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x46),
                                            )
                                            val fcRes = runCatching {
                                                process.callExportOnCurrentThread(
                                                    factoryCreatorFn,
                                                    listOf(scratch, entryPtr, scratch + 4, outFactory),
                                                )
                                            }
                                            resolvedHr = fcRes.getOrElse {
                                                wrlTrace += "fcErr=${it.message}"
                                                NativeProcess.E_FAIL
                                            }
                                            wrlTrace += "matched!fcHr=0x${resolvedHr!!.toUInt().toString(16)}"
                                            process.heapFree(GuestHeapAllocator.DEFAULT_HEAP_HANDLE, scratch)
                                        }
                                        break
                                    }
                                }
                                wrlTrace += "off$startOff/$endOff(n=$scanned,names=$foundNames)"
                            }
                        }
                    }

                    if (resolvedHr != null) {
                        if (resolvedHr < 0) {
                            process.diagnostics.record(
                                category = DiagnosticCategory.UNSUPPORTED_OS_SERVICE,
                                symbol = "Platform::Details::GetActivationFactory($className)",
                                detail = "WRL CreatorMap matched but factoryCreator failed: ${wrlTrace.joinToString("; ")}",
                                severity = DiagnosticSeverity.WARNING,
                            )
                        }
                        cpu.registers[0] = resolvedHr
                    } else {
                        // 2. Fallback to WinRtComponentActivator broker for cross-module activations
                        val factoryPtr = process.winRtActivationFactoryCallback?.invoke(className) ?: 0
                        if (factoryPtr != 0) {
                            cpu.memory.writeU32(outFactory, factoryPtr)
                            cpu.registers[0] = NativeProcess.S_OK
                        } else {
                            process.diagnostics.record(
                                category = DiagnosticCategory.UNSUPPORTED_OS_SERVICE,
                                symbol = "Platform::Details::GetActivationFactory($className)",
                                detail = "WRL CreatorMap miss [${wrlTrace.joinToString("; ")}]",
                                severity = DiagnosticSeverity.WARNING,
                            )
                            cpu.registers[0] = NativeProcess.CLASS_E_CLASSNOTAVAILABLE
                        }
                    }
                }
            }
            // --- VC12 C++/CX Runtime (vccorlib120_app) & CRT setjmp/longjmp/C++ exceptions ---
            "setjmp" -> { cpu ->
                val buf = arg(cpu, 0)
                if (buf != 0 && cpu.memory.isMapped(buf, 48)) {
                    for (r in 4..11) cpu.memory.writeU32(buf + (r - 4) * 4, cpu.registers[r])
                    cpu.memory.writeU32(buf + 32, cpu.registers[13]) // SP
                    cpu.memory.writeU32(buf + 36, cpu.registers[14]) // LR
                }
                cpu.registers[0] = 0
            }
            "longjmp" -> { cpu ->
                val buf = arg(cpu, 0)
                val retVal = arg(cpu, 1).let { if (it == 0) 1 else it }
                if (buf != 0 && cpu.memory.isMapped(buf, 48)) {
                    for (r in 4..11) cpu.registers[r] = cpu.memory.readU32(buf + (r - 4) * 4)
                    cpu.registers[13] = cpu.memory.readU32(buf + 32)
                    val targetLr = cpu.memory.readU32(buf + 36)
                    cpu.registers[14] = targetLr
                    cpu.registers[0] = retVal
                    cpu.branchExchangeTarget(targetLr)
                } else {
                    throw ArmEmulationException("longjmp called with unmapped jmp_buf 0x${buf.toUInt().toString(16)}")
                }
            }
            "_CxxThrowException",
            "?_Xout_of_range@std@@YAXPBD@Z",
            "?_Xlength_error@std@@YAXPBD@Z",
            "?_Xbad_alloc@std@@YAXXZ",
            "?__abi_FailFast@@YAXXZ",
            "?__abi_WinRTraiseNotImplementedException@@YAXXZ",
            "?__abi_WinRTraiseInvalidCastException@@YAXXZ",
            "?__abi_WinRTraiseNullReferenceException@@YAXXZ",
            "?__abi_WinRTraiseOperationCanceledException@@YAXXZ",
            "?__abi_WinRTraiseFailureException@@YAXXZ",
            "?__abi_WinRTraiseAccessDeniedException@@YAXXZ",
            "?__abi_WinRTraiseOutOfMemoryException@@YAXXZ",
            "?__abi_WinRTraiseInvalidArgumentException@@YAXXZ",
            "?__abi_WinRTraiseOutOfBoundsException@@YAXXZ",
            "?__abi_WinRTraiseChangedStateException@@YAXXZ",
            "?__abi_WinRTraiseClassNotRegisteredException@@YAXXZ",
            "?__abi_WinRTraiseWrongThreadException@@YAXXZ",
            "?__abi_WinRTraiseDisconnectedException@@YAXXZ",
            "?__abi_WinRTraiseObjectDisposedException@@YAXXZ",
            "?__abi_WinRTraiseCOMException@@YAXJ@Z" -> { cpu ->
                val extra = if (effectiveName == "?__abi_WinRTraiseCOMException@@YAXJ@Z") {
                    " (HR=0x${arg(cpu, 0).toUInt().toString(16)})"
                } else ""
                process.diagnostics.record(
                    category = DiagnosticCategory.UNSUPPORTED_OS_SERVICE,
                    symbol = "$effectiveName$extra",
                    detail = "Guest C++/WinRT exception raised",
                    severity = DiagnosticSeverity.WARNING,
                )
                val hr = when {
                    effectiveName == "_CxxThrowException" ->
                        if (process.isNotImplementedThrow(cpu.memory, arg(cpu, 0))) NativeProcess.E_NOTIMPL
                        else 0x80004005.toInt() // E_FAIL
                    (effectiveName ?: "").contains("NotImplemented") -> NativeProcess.E_NOTIMPL
                    (effectiveName ?: "").contains("InvalidArgument") -> 0x80070057.toInt()
                    (effectiveName ?: "").contains("OutOfMemory") || (effectiveName ?: "").contains("_Xbad_alloc") -> 0x8007000E.toInt()
                    (effectiveName ?: "").contains("AccessDenied") -> 0x80070005.toInt()
                    (effectiveName ?: "").contains("NullReference") -> 0x80004003.toInt()
                    (effectiveName ?: "").contains("InvalidCast") -> 0x80004002.toInt()
                    (effectiveName ?: "").contains("OperationCanceled") -> 0x80004004.toInt()
                    (effectiveName ?: "").contains("ClassNotRegistered") -> 0x80040154.toInt()
                    (effectiveName ?: "").contains("OutOfBounds") -> 0x8000000B.toInt()
                    (effectiveName ?: "").contains("ChangedState") -> 0x8000000C.toInt()
                    (effectiveName ?: "").contains("WrongThread") -> 0x8001010E.toInt()
                    (effectiveName ?: "").contains("Disconnected") -> 0x80010108.toInt()
                    (effectiveName ?: "").contains("ObjectDisposed") -> 0x80000013.toInt()
                    (effectiveName ?: "").contains("COMException") -> arg(cpu, 0)
                    else -> 0x80004005.toInt()
                }
                throw GuestCxxException(
                    hr,
                    "Guest C++/WinRT exception: $effectiveName$extra -> HR=0x${hr.toUInt().toString(16)} " +
                        "(lr=0x${cpu.registers[14].toUInt().toString(16)})",
                )
            }
            "?GetIidsFn@@YAJHPAKPBU__s_GUID@@PAPAVGuid@Platform@@@Z" -> { cpu ->
                val iidCount = arg(cpu, 0).coerceAtLeast(0)
                val outCountPtr = arg(cpu, 1)
                val srcIidsPtr = arg(cpu, 2)
                val outIidsPtr = arg(cpu, 3)
                if (outCountPtr == 0 || outIidsPtr == 0) {
                    cpu.registers[0] = NativeProcess.E_INVALIDARG
                } else if (iidCount == 0) {
                    cpu.memory.writeU32(outCountPtr, 0)
                    cpu.memory.writeU32(outIidsPtr, 0)
                    cpu.registers[0] = NativeProcess.S_OK
                } else {
                    val byteLen = iidCount * 16
                    val buf = process.crtAllocate(1u, byteLen.toUInt(), true)
                    if (buf == 0) {
                        cpu.registers[0] = NativeProcess.E_OUTOFMEMORY
                    } else {
                        if (srcIidsPtr != 0 && cpu.memory.isMapped(srcIidsPtr, byteLen)) {
                            cpu.memory.writeBytes(buf, cpu.memory.readBytes(srcIidsPtr, byteLen))
                        }
                        cpu.memory.writeU32(outCountPtr, iidCount)
                        cpu.memory.writeU32(outIidsPtr, buf)
                        cpu.registers[0] = NativeProcess.S_OK
                    }
                }
            }
            "??0Object@Platform@@Q\$AAA@XZ",
            "??0NotImplementedException@Platform@@Q\$AAA@XZ" -> { cpu ->
                // Return `this`, but give it a real vtable: guest code reads [this] / [vtable+4]
                // right after construction, and a null vtable faults at 0x00000004.
                val self = arg(cpu, 0)
                process.initHostObjectVtable(self, "Platform.Object", 16)
                if ((effectiveName ?: "").contains("NotImplementedException")) process.lastNotImplementedExceptionPtr = self
                cpu.registers[0] = self
            }
            "?ReleaseTarget@ControlBlock@Details@Platform@@AAAXXZ" -> { cpu ->
                val cb = arg(cpu, 0)
                if (cb != 0 && cpu.memory.isMapped(cb, 4)) {
                    cpu.memory.writeU32(cb, 0)
                }
            }
            "?GetIBoxVtable@Details@Platform@@YAPAXPAX@Z",
            "?GetIBoxArrayVtable@Details@Platform@@YAPAXPAX@Z" -> { cpu ->
                val obj = process.allocateHostComObject("Platform.IBox", vtableSlots = 16)
                cpu.registers[0] = if (obj != 0) cpu.memory.readU32(obj) else 0
            }
            "?CreateValue@Details@Platform@@YAP\$AAVObject@2@W4TypeCode@2@PBX@Z" -> { cpu ->
                cpu.registers[0] = process.allocateHostComObject("Platform.BoxedValue", vtableSlots = 16)
            }
            "?__abi_make_type_id@@YAP\$AAVType@Platform@@ABU__abi_type_descriptor@@@Z" -> { cpu ->
                cpu.registers[0] = process.allocateHostComObject("Platform.Type", vtableSlots = 16)
            }
            "?GetTypeCode@Type@Platform@@SA?AW4TypeCode@2@P\$AAV12@@Z" -> { cpu ->
                cpu.registers[0] = 0
            }
            "?__abi_cast_String_to_Object@__abi_details@@YAP\$AAVObject@Platform@@P\$AAVString@3@@Z" -> { cpu ->
                val hstr = arg(cpu, 0)
                cpu.registers[0] = if (hstr == 0) 0 else process.allocateHostComObject("Platform.BoxedString", vtableSlots = 16)
            }
            "?__abi_ObjectToString@__abi_details@@YAP\$AAVString@Platform@@P\$AAVObject@3@_N@Z" -> { cpu ->
                cpu.registers[0] = 0
            }
            "?ReCreateFromException@Details@Platform@@YAJP\$AAVException@2@@Z" -> { cpu ->
                cpu.registers[0] = NativeProcess.E_FAIL
            }

            // --- Standard C stdio / qsort / sprintf / C++ error helpers ---
            "_wfopen", "fopen" -> { cpu ->
                val wide = name == "_wfopen"
                val path = readName(cpu, arg(cpu, 0), wide = wide)
                val mode = readName(cpu, arg(cpu, 1), wide = wide)
                val write = mode.contains('w') || mode.contains('a') || mode.contains('+')
                val access = if (write) (NativeProcess.GENERIC_READ or NativeProcess.GENERIC_WRITE) else NativeProcess.GENERIC_READ
                val disp = when {
                    mode.startsWith("w") -> NativeProcess.CREATE_ALWAYS
                    mode.startsWith("a") -> NativeProcess.OPEN_ALWAYS
                    else -> NativeProcess.OPEN_EXISTING
                }
                val h = process.createVirtualFile(path, access, disp)
                cpu.registers[0] = if (h == NativeProcess.INVALID_HANDLE_VALUE) 0 else h
            }
            "fread" -> { cpu ->
                val buf = arg(cpu, 0)
                val elemSize = arg(cpu, 1).coerceAtLeast(0)
                val count = arg(cpu, 2).coerceAtLeast(0)
                val stream = arg(cpu, 3)
                if (buf == 0 || elemSize == 0 || count == 0 || stream == 0) {
                    cpu.registers[0] = 0
                } else {
                    val (ok, readBytes) = process.readVirtualFile(stream, buf, elemSize * count)
                    cpu.registers[0] = if (ok) (readBytes / elemSize) else 0
                }
            }
            "fseek" -> { cpu ->
                val stream = arg(cpu, 0)
                val offset = arg(cpu, 1)
                val origin = arg(cpu, 2)
                val pos = if (stream == 0) NativeProcess.INVALID_SET_FILE_POINTER else process.seekVirtualFile(stream, offset, origin)
                cpu.registers[0] = if (pos == NativeProcess.INVALID_SET_FILE_POINTER) -1 else 0
            }
            "ftell" -> { cpu ->
                val stream = arg(cpu, 0)
                cpu.registers[0] = if (stream == 0) -1 else process.seekVirtualFile(stream, 0, 1)
            }
            "fclose" -> { cpu ->
                val stream = arg(cpu, 0)
                cpu.registers[0] = if (stream != 0 && process.closeHandle(stream)) 0 else -1
            }
            "qsort" -> { cpu ->
                val base = arg(cpu, 0)
                val num = arg(cpu, 1).coerceAtLeast(0)
                val elemSize = arg(cpu, 2).coerceAtLeast(0)
                val cmpFn = arg(cpu, 3)
                if (base != 0 && num > 1 && elemSize > 0 && cmpFn != 0 && cpu.memory.isMapped(base, num * elemSize)) {
                    // Insertion sort using guest comparator (safe, bounded, no extra heap needed)
                    val tmp = ByteArray(elemSize)
                    val scratch = process.crtAllocate(1u, elemSize.toUInt(), true)
                    if (scratch != 0) {
                        try {
                            for (i in 1 until num) {
                                val keyBytes = cpu.memory.readBytes(base + i * elemSize, elemSize)
                                cpu.memory.writeBytes(scratch, keyBytes)
                                var j = i - 1
                                while (j >= 0) {
                                    val cmp = process.callExportOnCurrentThread(cmpFn, listOf(base + j * elemSize, scratch))
                                    if (cmp <= 0) break
                                    val prev = cpu.memory.readBytes(base + j * elemSize, elemSize)
                                    cpu.memory.writeBytes(base + (j + 1) * elemSize, prev)
                                    j--
                                }
                                cpu.memory.writeBytes(base + (j + 1) * elemSize, keyBytes)
                            }
                        } finally {
                            process.heapFree(GuestHeapAllocator.DEFAULT_HEAP_HANDLE, scratch)
                        }
                    }
                    @Suppress("UNUSED_VARIABLE")
                    val unusedTmp = tmp
                }
            }
            "sprintf" -> { cpu ->
                val dst = arg(cpu, 0)
                val fmtPtr = arg(cpu, 1)
                if (dst == 0 || fmtPtr == 0) {
                    cpu.registers[0] = -1
                } else {
                    val fmt = cpu.memory.readCStringAscii(fmtPtr)
                    val out = StringBuilder()
                    var argIdx = 2
                    var i = 0
                    while (i < fmt.length) {
                        val ch = fmt[i]
                        if (ch == '%' && i + 1 < fmt.length) {
                            i++
                            // Skip optional flags/width/precision/length
                            while (i < fmt.length && fmt[i] in "-+ #0123456789.*lhL") i++
                            val spec = if (i < fmt.length) fmt[i] else '%'
                            when (spec) {
                                '%' -> out.append('%')
                                'd', 'i' -> out.append(arg(cpu, argIdx++))
                                'u' -> out.append(arg(cpu, argIdx++).toUInt().toString())
                                'x' -> out.append(arg(cpu, argIdx++).toUInt().toString(16))
                                'X' -> out.append(arg(cpu, argIdx++).toUInt().toString(16).uppercase())
                                'p' -> out.append("0x").append(arg(cpu, argIdx++).toUInt().toString(16).padStart(8, '0'))
                                'c' -> out.append((arg(cpu, argIdx++) and 0xFF).toChar())
                                's' -> {
                                    val sp = arg(cpu, argIdx++)
                                    out.append(if (sp != 0 && cpu.memory.isMapped(sp, 1)) cpu.memory.readCStringAscii(sp) else "(null)")
                                }
                                else -> out.append(spec)
                            }
                        } else {
                            out.append(ch)
                        }
                        i++
                    }
                    val bytes = out.toString().toByteArray(Charsets.ISO_8859_1)
                    cpu.memory.writeBytes(dst, bytes)
                    cpu.memory.writeU8(dst + bytes.size, 0)
                    cpu.registers[0] = bytes.size
                }
            }
            "?_Syserror_map@std@@YAPBDH@Z",
            "?_Winerror_map@std@@YAPBDH@Z" -> { cpu ->
                val msg = "system error".toByteArray(Charsets.US_ASCII)
                val ptr = process.crtAllocate(1u, (msg.size + 1).toUInt(), true)
                if (ptr != 0) {
                    cpu.memory.writeBytes(ptr, msg)
                    cpu.memory.writeU8(ptr + msg.size, 0)
                }
                cpu.registers[0] = ptr
            }
            "fwrite" -> { cpu ->
                val buf = arg(cpu, 0)
                val elemSize = arg(cpu, 1).coerceAtLeast(0)
                val count = arg(cpu, 2).coerceAtLeast(0)
                val stream = arg(cpu, 3)
                if (buf == 0 || elemSize == 0 || count == 0 || stream == 0) {
                    cpu.registers[0] = 0
                } else {
                    val (ok, written) = process.writeVirtualFile(stream, buf, elemSize * count)
                    cpu.registers[0] = if (ok) (written / elemSize) else 0
                }
            }
            "feof" -> { cpu ->
                val stream = arg(cpu, 0)
                val cur = if (stream == 0) -1 else process.seekVirtualFile(stream, 0, 1)
                val sz = if (stream == 0) -1 else process.virtualFileSize(stream)
                cpu.registers[0] = if (cur >= 0 && sz >= 0 && cur >= sz) 1 else 0
            }
            "ferror" -> { cpu -> cpu.registers[0] = 0 }
            "_errno" -> { cpu ->
                val ptr = process.crtAllocate(1u, 4u, true)
                cpu.registers[0] = ptr
            }
            "strerror" -> { cpu ->
                val msg = "error".toByteArray(Charsets.US_ASCII)
                val ptr = process.crtAllocate(1u, (msg.size + 1).toUInt(), true)
                if (ptr != 0) {
                    cpu.memory.writeBytes(ptr, msg)
                    cpu.memory.writeU8(ptr + msg.size, 0)
                }
                cpu.registers[0] = ptr
            }
            "_unlink" -> { cpu ->
                val path = readName(cpu, arg(cpu, 0), wide = false)
                cpu.registers[0] = if (process.deleteVirtualFile(path)) 0 else -1
            }
            "_access" -> { cpu ->
                val path = readName(cpu, arg(cpu, 0), wide = false)
                val attr = process.virtualFileAttributes(path)
                cpu.registers[0] = if (attr != -1) 0 else -1
            }
            "rename" -> { cpu ->
                val oldPath = "/" + readName(cpu, arg(cpu, 0), wide = false).replace('\\', '/').trim('/')
                val newPath = "/" + readName(cpu, arg(cpu, 1), wide = false).replace('\\', '/').trim('/')
                val ok = runCatching {
                    val data = process.virtualOs.storage.readBytes(oldPath) ?: return@runCatching false
                    process.virtualOs.storage.writeBytes(newPath, data)
                    process.virtualOs.storage.delete(oldPath)
                    true
                }.getOrDefault(false)
                cpu.registers[0] = if (ok) 0 else -1
            }
            "tolower" -> { cpu ->
                val ch = arg(cpu, 0) and 0xFF
                cpu.registers[0] = if (ch in 'A'.code..'Z'.code) ch + 32 else ch
            }
            "isdigit" -> { cpu ->
                val ch = arg(cpu, 0) and 0xFF
                cpu.registers[0] = if (ch in '0'.code..'9'.code) 1 else 0
            }
            "isspace" -> { cpu ->
                val ch = arg(cpu, 0) and 0xFF
                cpu.registers[0] = if (ch == 0x20 || ch in 0x09..0x0D) 1 else 0
            }
            "strncat" -> { cpu ->
                val dst = arg(cpu, 0)
                val srcPtr = arg(cpu, 1)
                val maxN = arg(cpu, 2).coerceAtLeast(0)
                if (dst != 0 && srcPtr != 0) {
                    val existing = cpu.memory.readCStringAscii(dst)
                    val append = cpu.memory.readCStringAscii(srcPtr).take(maxN)
                    val combined = (existing + append).toByteArray(Charsets.ISO_8859_1)
                    cpu.memory.writeBytes(dst, combined)
                    cpu.memory.writeU8(dst + combined.size, 0)
                }
                cpu.registers[0] = dst
            }
            "_strdup" -> { cpu ->
                val srcPtr = arg(cpu, 0)
                if (srcPtr == 0) {
                    cpu.registers[0] = 0
                } else {
                    val bytes = cpu.memory.readCStringAscii(srcPtr).toByteArray(Charsets.ISO_8859_1)
                    val dst = process.crtAllocate(1u, (bytes.size + 1).toUInt(), true)
                    if (dst != 0) {
                        cpu.memory.writeBytes(dst, bytes)
                        cpu.memory.writeU8(dst + bytes.size, 0)
                    }
                    cpu.registers[0] = dst
                }
            }
            "rand" -> { cpu ->
                cpu.registers[0] = (java.util.concurrent.ThreadLocalRandom.current().nextInt() and 0x7FFF)
            }
            "srand" -> { _ -> }
            "floorf" -> { cpu ->
                val v = Float.fromBits(cpu.registers[0])
                cpu.registers[0] = kotlin.math.floor(v).toRawBits()
            }
            "ceilf" -> { cpu ->
                val v = Float.fromBits(cpu.registers[0])
                cpu.registers[0] = kotlin.math.ceil(v).toRawBits()
            }
            "roundf" -> { cpu ->
                val v = Float.fromBits(cpu.registers[0])
                cpu.registers[0] = kotlin.math.round(v).toRawBits()
            }
            "ldiv" -> { cpu ->
                val num = arg(cpu, 0)
                val den = arg(cpu, 1)
                if (den != 0) {
                    cpu.registers[0] = num / den
                    cpu.registers[1] = num % den
                } else {
                    cpu.registers[0] = 0
                    cpu.registers[1] = 0
                }
            }
            "SetFilePointerEx" -> { cpu ->
                val h = arg(cpu, 0)
                val distLo = arg(cpu, 1)
                val newPosOut = arg(cpu, 3)
                val moveMethod = arg(cpu, 4)
                val res = process.seekVirtualFile(h, distLo, moveMethod)
                if (res != NativeProcess.INVALID_SET_FILE_POINTER && newPosOut != 0 && cpu.memory.isMapped(newPosOut, 8)) {
                    cpu.memory.writeU64(newPosOut, res.toLong())
                }
                stdcall(cpu, 5, if (res == NativeProcess.INVALID_SET_FILE_POINTER) 0 else 1)
            }
            "GetFileAttributesExW" -> { cpu ->
                val path = readName(cpu, arg(cpu, 0), wide = true)
                val infoPtr = arg(cpu, 2)
                val attr = process.virtualFileAttributes(path)
                if (attr == -1 || infoPtr == 0) {
                    stdcall(cpu, 3, 0)
                } else {
                    val bytes = runCatching {
                        process.virtualOs.storage.readBytes("/" + path.replace('\\', '/').trim('/'))
                    }.getOrNull()
                    cpu.memory.writeU32(infoPtr, attr)
                    val sz = (bytes?.size ?: 0).toLong()
                    cpu.memory.writeU32(infoPtr + 28, (sz ushr 32).toInt())
                    cpu.memory.writeU32(infoPtr + 32, sz.toInt())
                    stdcall(cpu, 3, 1)
                }
            }
            "MoveFileExW" -> { cpu ->
                val oldPath = "/" + readName(cpu, arg(cpu, 0), wide = true).replace('\\', '/').trim('/')
                val newPath = "/" + readName(cpu, arg(cpu, 1), wide = true).replace('\\', '/').trim('/')
                val ok = runCatching {
                    val data = process.virtualOs.storage.readBytes(oldPath) ?: return@runCatching false
                    process.virtualOs.storage.writeBytes(newPath, data)
                    process.virtualOs.storage.delete(oldPath)
                    true
                }.getOrDefault(false)
                stdcall(cpu, 3, if (ok) 1 else 0)
            }
            "GetTimeZoneInformation", "GetDynamicTimeZoneInformation" -> { cpu ->
                val outPtr = arg(cpu, 0)
                if (outPtr != 0 && cpu.memory.isMapped(outPtr, 4)) {
                    val offsetMin = -(java.util.TimeZone.getDefault().rawOffset / 60000)
                    cpu.memory.writeU32(outPtr, offsetMin)
                }
                stdcall(cpu, 1, 1) // TIME_ZONE_ID_STANDARD
            }
            "CoGetApartmentType" -> { cpu ->
                val aptTypePtr = arg(cpu, 0)
                val qualPtr = arg(cpu, 1)
                if (aptTypePtr != 0) cpu.memory.writeU32(aptTypePtr, 1) // APTTYPE_MTA
                if (qualPtr != 0) cpu.memory.writeU32(qualPtr, 0)
                stdcall(cpu, 2, NativeProcess.S_OK)
            }
            "CoGetContextToken" -> { cpu ->
                val outPtr = arg(cpu, 0)
                if (outPtr != 0) cpu.memory.writeU32(outPtr, 1)
                stdcall(cpu, 1, NativeProcess.S_OK)
            }
            "RoOriginateError" -> { cpu -> stdcall(cpu, 2, 1) }
            "SetRestrictedErrorInfo", "RoReportUnhandledError" -> { cpu -> stdcall(cpu, 1, NativeProcess.S_OK) }
            "_Mtx_init", "_Mtx_lock", "_Mtx_unlock", "_Mtx_destroy",
            "_Cnd_init", "_Cnd_signal", "_Cnd_destroy" -> { cpu ->
                cpu.registers[0] = 0 // _Thrd_success
            }
            "_Thrd_yield" -> { _ -> Thread.yield() }
            "_Thrd_current" -> { cpu -> cpu.registers[0] = Thread.currentThread().id.toInt() }
            "_Thrd_equal" -> { cpu -> cpu.registers[0] = if (arg(cpu, 0) == arg(cpu, 1)) 1 else 0 }
            "??0_Lockit@std@@QAA@H@Z" -> { cpu -> cpu.registers[0] = arg(cpu, 0) }
            "??1_Lockit@std@@QAA@XZ" -> { _ -> }
            "??8type_info@@QBA_NABV0@@Z" -> { cpu ->
                cpu.registers[0] = if (arg(cpu, 0) == arg(cpu, 1)) 1 else 0
            }
            "?GetActivationFactoryByPCWSTR@@YAJPAXAAVGuid@Platform@@PAPAX@Z" -> { cpu ->
                val nameWPtr = arg(cpu, 0)
                val outFactory = arg(cpu, 2)
                if (outFactory != 0 && cpu.memory.isMapped(outFactory, 4)) {
                    cpu.memory.writeU32(outFactory, 0)
                }
                val className = if (nameWPtr != 0 && cpu.memory.isMapped(nameWPtr, 2)) {
                    cpu.memory.readCStringUtf16Le(nameWPtr)
                } else null
                if (className.isNullOrEmpty() || outFactory == 0) {
                    cpu.registers[0] = NativeProcess.E_INVALIDARG
                } else {
                    val factoryPtr = process.winRtActivationFactoryCallback?.invoke(className) ?: 0
                    if (factoryPtr != 0) {
                        cpu.memory.writeU32(outFactory, factoryPtr)
                        cpu.registers[0] = NativeProcess.S_OK
                    } else {
                        cpu.registers[0] = NativeProcess.REGDB_E_CLASSNOTREG
                    }
                }
            }
            "?__abi_translateCurrentException@@YAJ_N@Z" -> { cpu ->
                cpu.registers[0] = NativeProcess.E_FAIL
            }
            // --- Direct3D 11 / Direct2D / DirectWrite / PhoneAppModelHost COM host layers ---
            "D3D11CreateDevice" -> { cpu ->
                // (pAdapter, DriverType, Software, Flags, pFeatureLevels, FeatureLevels, SDKVersion, ppDevice, pFeatureLevel, ppImmediateContext)
                val ppDevice = arg(cpu, 7)
                val pFeatureLevel = arg(cpu, 8)
                val ppContext = arg(cpu, 9)
                val dev = process.allocateHostComObject("ID3D11Device", vtableSlots = 64)
                val ctx = if (ppContext != 0) process.allocateHostComObject("ID3D11DeviceContext", vtableSlots = 120) else 0
                if (dev == 0) {
                    stdcall(cpu, 10, NativeProcess.E_OUTOFMEMORY)
                } else {
                    if (ppDevice != 0 && cpu.memory.isMapped(ppDevice, 4)) cpu.memory.writeU32(ppDevice, dev)
                    if (pFeatureLevel != 0 && cpu.memory.isMapped(pFeatureLevel, 4)) cpu.memory.writeU32(pFeatureLevel, 0x9300) // D3D_FEATURE_LEVEL_9_3
                    if (ppContext != 0 && cpu.memory.isMapped(ppContext, 4)) cpu.memory.writeU32(ppContext, ctx)
                    stdcall(cpu, 10, NativeProcess.S_OK)
                }
            }
            "D3D11CreateDeviceAndSwapChain" -> { cpu ->
                val ppSwapChain = arg(cpu, 8)
                val ppDevice = arg(cpu, 9)
                val pFeatureLevel = arg(cpu, 10)
                val ppContext = arg(cpu, 11)
                val dev = process.allocateHostComObject("ID3D11Device", vtableSlots = 64)
                val ctx = if (ppContext != 0) process.allocateHostComObject("ID3D11DeviceContext", vtableSlots = 120) else 0
                val sc = if (ppSwapChain != 0) process.allocateHostComObject("IDXGISwapChain", vtableSlots = 32) else 0
                if (dev == 0) {
                    stdcall(cpu, 12, NativeProcess.E_OUTOFMEMORY)
                } else {
                    if (ppSwapChain != 0 && cpu.memory.isMapped(ppSwapChain, 4)) cpu.memory.writeU32(ppSwapChain, sc)
                    if (ppDevice != 0 && cpu.memory.isMapped(ppDevice, 4)) cpu.memory.writeU32(ppDevice, dev)
                    if (pFeatureLevel != 0 && cpu.memory.isMapped(pFeatureLevel, 4)) cpu.memory.writeU32(pFeatureLevel, 0x9300)
                    if (ppContext != 0 && cpu.memory.isMapped(ppContext, 4)) cpu.memory.writeU32(ppContext, ctx)
                    stdcall(cpu, 12, NativeProcess.S_OK)
                }
            }
            "D2D1CreateFactory" -> { cpu ->
                // (factoryType, riid, pFactoryOptions, ppIFactory)
                val ppFactory = arg(cpu, 3)
                val factory = process.allocateHostComObject("ID2D1Factory", vtableSlots = 32)
                if (factory == 0) {
                    stdcall(cpu, 4, NativeProcess.E_OUTOFMEMORY)
                } else {
                    if (ppFactory != 0 && cpu.memory.isMapped(ppFactory, 4)) cpu.memory.writeU32(ppFactory, factory)
                    stdcall(cpu, 4, NativeProcess.S_OK)
                }
            }
            "DWriteCreateFactory" -> { cpu ->
                // (factoryType, iid, factory)
                val ppFactory = arg(cpu, 2)
                val factory = process.allocateHostComObject("IDWriteFactory", vtableSlots = 32)
                if (factory == 0) {
                    stdcall(cpu, 3, NativeProcess.E_OUTOFMEMORY)
                } else {
                    if (ppFactory != 0 && cpu.memory.isMapped(ppFactory, 4)) cpu.memory.writeU32(ppFactory, factory)
                    stdcall(cpu, 3, NativeProcess.S_OK)
                }
            }
            "CaptureUiThreadContext" -> { cpu ->
                val outPtr = arg(cpu, 0)
                val ctx = process.allocateHostComObject("IUiThreadContext", vtableSlots = 16)
                if (outPtr != 0 && cpu.memory.isMapped(outPtr, 4)) cpu.memory.writeU32(outPtr, ctx)
                stdcall(cpu, 1, if (ctx != 0) NativeProcess.S_OK else NativeProcess.E_OUTOFMEMORY)
            }
            "CoGetObjectContext" -> { cpu ->
                val outPtr = arg(cpu, 1)
                val ctx = process.allocateHostComObject("IContextCallback", vtableSlots = 16)
                if (outPtr != 0 && cpu.memory.isMapped(outPtr, 4)) cpu.memory.writeU32(outPtr, ctx)
                stdcall(cpu, 2, if (ctx != 0) NativeProcess.S_OK else NativeProcess.E_OUTOFMEMORY)
            }
            "?GetObjectContext@Details@Platform@@YAPAUIUnknown@@XZ" -> { cpu ->
                cpu.registers[0] = process.allocateHostComObject("IContextCallback", vtableSlots = 16)
            }
            "CoCreateInstanceFromApp" -> { cpu ->
                stdcall(cpu, 6, NativeProcess.REGDB_E_CLASSNOTREG)
            }
            "CoCreateFreeThreadedMarshaler" -> { cpu ->
                val outPtr = arg(cpu, 1)
                val ftm = process.allocateHostComObject("IMarshal", vtableSlots = 12)
                if (outPtr != 0 && cpu.memory.isMapped(outPtr, 4)) cpu.memory.writeU32(outPtr, ftm)
                stdcall(cpu, 2, if (ftm != 0) NativeProcess.S_OK else NativeProcess.E_OUTOFMEMORY)
            }
            "?Allocate@Heap@Details@Platform@@SAPAXI@Z",
            "?AllocateException@Heap@Details@Platform@@SAPAXI@Z",
            "?AllocateException@Heap@Details@Platform@@SAPAXII@Z" -> { cpu ->
                cpu.registers[0] = process.crtAllocate(1u, arg(cpu, 0).toUInt(), true)
            }
            "?Free@Heap@Details@Platform@@SAXPAX@Z",
            "?FreeException@Heap@Details@Platform@@SAXPAX@Z" -> { cpu ->
                val ptr = arg(cpu, 0)
                if (ptr != 0) process.heapFree(GuestHeapAllocator.DEFAULT_HEAP_HANDLE, ptr)
            }
            "CoTaskMemFree" -> { cpu ->
                val ptr = arg(cpu, 0)
                if (ptr != 0) process.heapFree(GuestHeapAllocator.DEFAULT_HEAP_HANDLE, ptr)
                stdcall(cpu, 1)
            }
            "CoCreateGuid" -> { cpu ->
                val outAddr = arg(cpu, 0)
                if (outAddr == 0) {
                    stdcall(cpu, 1, 0x80070057.toInt()) // E_INVALIDARG
                } else {
                    val u = java.util.UUID.randomUUID()
                    process.memory.writeU64(outAddr, u.mostSignificantBits)
                    process.memory.writeU64(outAddr + 8, u.leastSignificantBits)
                    stdcall(cpu, 1, NativeProcess.S_OK)
                }
            }
            // --- Win32 / COM extended runtime support ---
            "GetFileInformationByHandleEx" -> { cpu ->
                // (hFile, FileInformationClass, lpFileInformation, dwBufferSize)
                val infoClass = arg(cpu, 1)
                val buf = arg(cpu, 2)
                val bufSize = arg(cpu, 3)
                if (buf == 0 || bufSize <= 0 || !cpu.memory.isMapped(buf, bufSize)) {
                    process.lastError = NativeProcess.ERROR_INVALID_PARAMETER
                    stdcall(cpu, 4, 0)
                } else {
                    for (i in 0 until bufSize) cpu.memory.writeU8(buf + i, 0)
                    if (infoClass == 0 && bufSize >= 40) {
                        cpu.memory.writeU32(buf + 32, 0x80) // FILE_ATTRIBUTE_NORMAL
                    }
                    process.lastError = NativeProcess.ERROR_SUCCESS
                    stdcall(cpu, 4, 1)
                }
            }
            "RoFailFastWithErrorContext" -> { cpu ->
                val hr = arg(cpu, 0)
                process.lastError = hr
                stdcall(cpu, 1, 0)
            }
            // --- VC12 C++/CX vccorlib120_app (EventSource, WeakReference, Proxy, Exceptions) ---
            "?EventSourceInitialize@Details@Platform@@YAXPAPAX@Z" -> { cpu ->
                val ppTarget = arg(cpu, 0)
                if (ppTarget != 0 && cpu.memory.isMapped(ppTarget, 4)) {
                    cpu.memory.writeU32(ppTarget, 0)
                    synchronized(process.hostEventSources) { process.hostEventSources.remove(ppTarget) }
                }
            }
            "?EventSourceUninitialize@Details@Platform@@YAXPAPAX@Z" -> { cpu ->
                val ppTarget = arg(cpu, 0)
                if (ppTarget != 0 && cpu.memory.isMapped(ppTarget, 4)) {
                    cpu.memory.writeU32(ppTarget, 0)
                    synchronized(process.hostEventSources) { process.hostEventSources.remove(ppTarget) }
                }
            }
            "?EventSourceAdd@Details@Platform@@YA?AVEventRegistrationToken@Foundation@Windows@@PAPAXPAUEventLock@12@P\$AAVDelegate@2@@Z" -> { cpu ->
                val ppTarget = arg(cpu, 0)
                val delegatePtr = arg(cpu, 2)
                val token = synchronized(process.hostEventSources) {
                    val tok = process.nextEventRegistrationToken++
                    if (ppTarget != 0) {
                        process.hostEventSources.getOrPut(ppTarget) { mutableListOf() }.add(tok to delegatePtr)
                    }
                    tok
                }
                cpu.registers[0] = token.toInt()
                cpu.registers[1] = (token ushr 32).toInt()
            }
            "?EventSourceRemove@Details@Platform@@YAXPAPAXPAUEventLock@12@VEventRegistrationToken@Foundation@Windows@@@Z" -> { cpu ->
                val ppTarget = arg(cpu, 0)
                val tokLo = arg(cpu, 2).toLong() and 0xFFFFFFFFL
                val tokHi = arg(cpu, 3).toLong() and 0xFFFFFFFFL
                val token = tokLo or (tokHi shl 32)
                synchronized(process.hostEventSources) {
                    process.hostEventSources[ppTarget]?.removeAll { it.first == token }
                }
            }
            "?EventSourceGetTargetArray@Details@Platform@@YAPAXPAXPAUEventLock@12@@Z" -> { cpu ->
                cpu.registers[0] = arg(cpu, 0)
            }
            "?EventSourceGetTargetArraySize@Details@Platform@@YAIPAX@Z" -> { cpu ->
                val targetKey = arg(cpu, 0)
                val count = synchronized(process.hostEventSources) {
                    process.hostEventSources[targetKey]?.size ?: 0
                }
                cpu.registers[0] = count
            }
            "?EventSourceGetTargetArrayEvent@Details@Platform@@YAPAXPAXIPBXPA_J@Z" -> { cpu ->
                val targetKey = arg(cpu, 0)
                val index = arg(cpu, 1)
                val outToken = arg(cpu, 3)
                val entry = synchronized(process.hostEventSources) {
                    process.hostEventSources[targetKey]?.getOrNull(index)
                }
                if (entry != null) {
                    if (outToken != 0 && cpu.memory.isMapped(outToken, 8)) {
                        cpu.memory.writeU32(outToken, entry.first.toInt())
                        cpu.memory.writeU32(outToken + 4, (entry.first ushr 32).toInt())
                    }
                    cpu.registers[0] = entry.second
                } else {
                    cpu.registers[0] = 0
                }
            }
            "?GetWeakReference@Details@Platform@@YAPAU__abi_IUnknown@@Q\$ADVObject@2@@Z" -> { cpu ->
                val target = arg(cpu, 0)
                val weakObj = process.allocateHostComObject("IWeakReference", vtableSlots = 8)
                if (weakObj != 0) {
                    synchronized(process.hostWeakRefs) { process.hostWeakRefs[weakObj] = target }
                }
                cpu.registers[0] = weakObj
            }
            "?ResolveWeakReference@Details@Platform@@YAP\$AAVObject@2@ABU_GUID@@PAPAU__abi_IUnknown@@@Z" -> { cpu ->
                val ppWeak = arg(cpu, 1)
                val weakObj = if (ppWeak != 0 && cpu.memory.isMapped(ppWeak, 4)) cpu.memory.readU32(ppWeak) else 0
                val target = synchronized(process.hostWeakRefs) { process.hostWeakRefs[weakObj] ?: 0 }
                cpu.registers[0] = target
            }
            "?ReleaseInContextImpl@Details@Platform@@YAJPAUIUnknown@@0@Z" -> { cpu ->
                cpu.registers[0] = NativeProcess.S_OK
            }
            "?GetProxyImpl@Details@Platform@@YAJPAUIUnknown@@ABU_GUID@@0PAPAU3@@Z" -> { cpu ->
                val target = arg(cpu, 0)
                val outProxy = arg(cpu, 3)
                if (outProxy != 0 && cpu.memory.isMapped(outProxy, 4)) cpu.memory.writeU32(outProxy, target)
                cpu.registers[0] = NativeProcess.S_OK
            }
            "?ReferenceEquals@Object@Platform@@SA_NP\$AAV12@0@Z" -> { cpu ->
                cpu.registers[0] = if (arg(cpu, 0) == arg(cpu, 1)) 1 else 0
            }
            "??0Delegate@Platform@@Q\$AAA@XZ",
            "??0DisconnectedException@Platform@@Q\$AAA@XZ",
            "??0FailureException@Platform@@Q\$AAA@XZ",
            "??0OutOfMemoryException@Platform@@Q\$AAA@XZ",
            "??0ChangedStateException@Platform@@Q\$AAA@XZ",
            "??0OutOfBoundsException@Platform@@Q\$AAA@XZ" -> { cpu ->
                cpu.registers[0] = arg(cpu, 0)
            }
            "?CreateException@Exception@Platform@@SAP\$AAV12@H@Z",
            "?ReCreateException@Exception@Platform@@SAP\$AAV12@H@Z" -> { cpu ->
                val hr = arg(cpu, 0)
                val ex = process.allocateHostComObject("Platform.Exception", vtableSlots = 16)
                if (ex != 0 && cpu.memory.isMapped(ex + 8, 4)) cpu.memory.writeU32(ex + 8, hr)
                cpu.registers[0] = ex
            }
            // --- VC12 C++ Standard Library msvcp120_app (Locale, Facets, Codecvt, Ctype) ---
            "?_Init@locale@std@@CAPAV_Locimp@12@_N@Z",
            "?_Getgloballocale@locale@std@@CAPAV_Locimp@12@XZ" -> { cpu ->
                cpu.registers[0] = process.ensureGlobalLocaleImp()
            }
            "?_New_Locimp@_Locimp@locale@std@@CAPAV123@ABV123@@Z" -> { cpu ->
                val vt = process.resolveHostDataExport("??_7facet@locale@std@@6B@") ?: 0
                val imp = process.crtAllocate(1u, 64u, true)
                if (imp != 0) {
                    cpu.memory.writeU32(imp, vt)
                    cpu.memory.writeU32(imp + 4, 1)
                }
                cpu.registers[0] = imp
            }
            "?_Addfac@_Locimp@locale@std@@AAAXPAVfacet@23@I@Z" -> { _ -> }
            "??Bid@locale@std@@QAAIXZ" -> { cpu ->
                val self = arg(cpu, 0)
                val idVal = if (self != 0 && cpu.memory.isMapped(self, 4)) {
                    val cur = cpu.memory.readU32(self)
                    if (cur != 0) cur else 1.also { cpu.memory.writeU32(self, it) }
                } else {
                    1
                }
                cpu.registers[0] = idVal
            }
            "?_Incref@facet@locale@std@@UAAXXZ" -> { cpu ->
                val self = arg(cpu, 0)
                if (self != 0 && cpu.memory.isMapped(self + 4, 4)) {
                    cpu.memory.writeU32(self + 4, cpu.memory.readU32(self + 4) + 1)
                }
            }
            "?_Decref@facet@locale@std@@UAAPAV_Facet_base@3@XZ" -> { cpu ->
                val self = arg(cpu, 0)
                if (self != 0 && cpu.memory.isMapped(self + 4, 4)) {
                    val rc = (cpu.memory.readU32(self + 4) - 1).coerceAtLeast(0)
                    cpu.memory.writeU32(self + 4, rc)
                    cpu.registers[0] = if (rc == 0) self else 0
                } else {
                    cpu.registers[0] = 0
                }
            }
            "??4?\$_Yarn@D@std@@QAAAAV01@PBD@Z" -> { cpu ->
                val self = arg(cpu, 0)
                val cstr = arg(cpu, 1)
                if (self != 0 && cpu.memory.isMapped(self, 4)) {
                    cpu.memory.writeU32(self, cstr)
                }
                cpu.registers[0] = self
            }
            "??0?\$codecvt@_WDH@std@@QAA@I@Z" -> { cpu ->
                val self = arg(cpu, 0)
                val refs = arg(cpu, 1)
                if (self != 0 && cpu.memory.isMapped(self, 8)) {
                    val vt = process.resolveHostDataExport("??_7?\$codecvt@_WDH@std@@6B@") ?: 0
                    cpu.memory.writeU32(self, vt)
                    cpu.memory.writeU32(self + 4, refs)
                }
                cpu.registers[0] = self
            }
            "?_Getcat@?\$codecvt@_WDH@std@@SAIPAPBVfacet@locale@2@PBV42@@Z",
            "?_Getcat@?\$ctype@_W@std@@SAIPAPBVfacet@locale@2@PBV42@@Z" -> { cpu ->
                val ppFacet = arg(cpu, 0)
                if (ppFacet != 0 && cpu.memory.isMapped(ppFacet, 4)) {
                    val facet = process.crtAllocate(1u, 32u, true)
                    if (facet != 0) {
                        val vt = process.resolveHostDataExport("??_7?\$codecvt@_WDH@std@@6B@") ?: 0
                        cpu.memory.writeU32(facet, vt)
                        cpu.memory.writeU32(facet + 4, 1)
                    }
                    cpu.memory.writeU32(ppFacet, facet)
                }
                cpu.registers[0] = 2 // LC_CTYPE
            }
            "?in@?\$codecvt@_WDH@std@@QBAHAAHPBD1AAPBDPA_W3AAPA_W@Z" -> { cpu ->
                var src = arg(cpu, 2)
                val srcEnd = arg(cpu, 3)
                val mid1Out = arg(cpu, 4)
                var dst = arg(cpu, 5)
                val dstEnd = arg(cpu, 6)
                val mid2Out = arg(cpu, 7)
                while (src < srcEnd && dst + 2 <= dstEnd) {
                    val b = cpu.memory.readU8(src++)
                    cpu.memory.writeU16(dst, b)
                    dst += 2
                }
                if (mid1Out != 0 && cpu.memory.isMapped(mid1Out, 4)) cpu.memory.writeU32(mid1Out, src)
                if (mid2Out != 0 && cpu.memory.isMapped(mid2Out, 4)) cpu.memory.writeU32(mid2Out, dst)
                cpu.registers[0] = 0
            }
            "?out@?\$codecvt@_WDH@std@@QBAHAAHPB_W1AAPB_WPAD3AAPAD@Z" -> { cpu ->
                var src = arg(cpu, 2)
                val srcEnd = arg(cpu, 3)
                val mid1Out = arg(cpu, 4)
                var dst = arg(cpu, 5)
                val dstEnd = arg(cpu, 6)
                val mid2Out = arg(cpu, 7)
                while (src + 2 <= srcEnd && dst < dstEnd) {
                    val ch = cpu.memory.readU16(src)
                    src += 2
                    cpu.memory.writeU8(dst++, ch and 0xFF)
                }
                if (mid1Out != 0 && cpu.memory.isMapped(mid1Out, 4)) cpu.memory.writeU32(mid1Out, src)
                if (mid2Out != 0 && cpu.memory.isMapped(mid2Out, 4)) cpu.memory.writeU32(mid2Out, dst)
                cpu.registers[0] = 0
            }
            "?widen@?\$ctype@_W@std@@QBA_WD@Z" -> { cpu ->
                cpu.registers[0] = arg(cpu, 1) and 0xFF
            }
            // --- VC12 Wide I/O Streams (basic_streambuf / basic_ostream / basic_ios) ---
            "??0?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@IAA@XZ",
            "??0?\$basic_ostream@_WU?\$char_traits@_W@std@@@std@@QAA@PAV?\$basic_streambuf@_WU?\$char_traits@_W@std@@@1@_N@Z",
            "??0?\$basic_ios@_WU?\$char_traits@_W@std@@@std@@IAA@XZ",
            "?flush@?\$basic_ostream@_WU?\$char_traits@_W@std@@@std@@QAAAAV12@XZ",
            "??6?\$basic_ostream@_WU?\$char_traits@_W@std@@@std@@QAAAAV01@H@Z",
            "??6?\$basic_ostream@_WU?\$char_traits@_W@std@@@std@@QAAAAV01@G@Z",
            "??6?\$basic_ostream@_WU?\$char_traits@_W@std@@@std@@QAAAAV01@P6AAAVios_base@1@AAV21@@Z@Z" -> { cpu ->
                cpu.registers[0] = arg(cpu, 0)
            }
            "??1?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@UAA@XZ",
            "??1?\$basic_ostream@_WU?\$char_traits@_W@std@@@std@@UAA@XZ",
            "??1?\$basic_ios@_WU?\$char_traits@_W@std@@@std@@UAA@XZ",
            "?setp@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@IAAXPA_W0@Z",
            "?setg@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@IAAXPA_W00@Z",
            "?imbue@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@MAAXABVlocale@2@@Z",
            "?_Unlock@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@UAAXXZ",
            "?_Lock@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@UAAXXZ",
            "?_Osfx@?\$basic_ostream@_WU?\$char_traits@_W@std@@@std@@QAAXXZ",
            "?setstate@?\$basic_ios@_WU?\$char_traits@_W@std@@@std@@QAAXH_N@Z" -> { _ -> }
            "?sputn@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@QAA_JPB_W_J@Z",
            "?xsputn@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@MAA_JPB_W_J@Z" -> { cpu ->
                cpu.registers[0] = arg(cpu, 2)
                cpu.registers[1] = arg(cpu, 3)
            }
            "?sputc@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@QAAG_W@Z" -> { cpu ->
                cpu.registers[0] = arg(cpu, 1) and 0xFFFF
            }
            "?_Pninc@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@IAAPA_WXZ",
            "?setbuf@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@MAAPAV12@PA_W_J@Z" -> { cpu ->
                cpu.registers[0] = arg(cpu, 0)
            }
            "?sync@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@MAAHXZ" -> { cpu ->
                cpu.registers[0] = 0
            }
            "?xsgetn@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@MAA_JPA_W_J@Z",
            "?showmanyc@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@MAA_JXZ" -> { cpu ->
                cpu.registers[0] = 0
                cpu.registers[1] = 0
            }
            "?uflow@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@MAAGXZ" -> { cpu ->
                cpu.registers[0] = 0xFFFF
            }
            "?getloc@ios_base@std@@QBA?AVlocale@2@XZ" -> { cpu ->
                val sret = arg(cpu, 1)
                val imp = process.ensureGlobalLocaleImp()
                if (sret != 0 && cpu.memory.isMapped(sret, 4)) cpu.memory.writeU32(sret, imp)
                cpu.registers[0] = if (sret != 0) sret else imp
            }
            // --- VC12 Threads, Sync, Exceptions, Containers ---
            "_Thrd_join",
            "_Cnd_wait" -> { cpu ->
                cpu.registers[0] = 0
            }
            "??0_Pad@std@@QAA@XZ",
            "??0exception@std@@QAA@ABQBD@Z",
            "??0exception@std@@QAA@ABQBDH@Z",
            "??0exception@std@@QAA@ABV01@@Z",
            "??0bad_cast@std@@QAA@PBD@Z",
            "??0bad_cast@std@@QAA@ABV01@@Z" -> { cpu ->
                cpu.registers[0] = arg(cpu, 0)
            }
            "??1_Pad@std@@QAA@XZ",
            "?_Launch@_Pad@std@@QAAXPAU_Thrd_imp_t@@@Z",
            "?_Release@_Pad@std@@QAAXXZ",
            "?_Swap_all@_Container_base0@std@@QAAXAAU12@@Z",
            "??1exception@std@@UAA@XZ",
            "??1bad_cast@std@@UAA@XZ",
            "?__ExceptionPtrCreate@@YAXPAX@Z",
            "?__ExceptionPtrCopy@@YAXPAXPBX@Z",
            "?__ExceptionPtrDestroy@@YAXPAX@Z",
            "?__ExceptionPtrCurrentException@@YAXPAX@Z" -> { _ -> }
            "?_Throw_Cpp_error@std@@YAXH@Z",
            "?_Throw_C_error@std@@YAXH@Z",
            "?_Xbad_function_call@std@@YAXXZ",
            "?__ExceptionPtrRethrow@@YAXPBX@Z" -> { _ ->
                throw ArmEmulationException("Guest C++ exception thrown ($effectiveName)")
            }
            "?uncaught_exception@std@@YA_NXZ" -> { cpu ->
                cpu.registers[0] = 0
            }
            "?what@exception@std@@UBAPBDXZ" -> { cpu ->
                val msg = "std::exception".toByteArray(Charsets.UTF_8)
                val ptr = process.crtAllocate(1u, (msg.size + 1).toUInt(), true)
                if (ptr != 0) {
                    cpu.memory.writeBytes(ptr, msg)
                    cpu.memory.writeU8(ptr + msg.size, 0)
                }
                cpu.registers[0] = ptr
            }
            // --- VC12 Concurrency / PPL Runtime ---
            "?Alloc@Concurrency@@YAPAXI@Z" -> { cpu ->
                cpu.registers[0] = process.crtAllocate(1u, arg(cpu, 0).toUInt(), true)
            }
            "?Free@Concurrency@@YAXPAX@Z" -> { cpu ->
                val ptr = arg(cpu, 0)
                if (ptr != 0) process.heapFree(GuestHeapAllocator.DEFAULT_HEAP_HANDLE, ptr)
            }
            "??0critical_section@Concurrency@@QAA@XZ" -> { cpu ->
                val self = arg(cpu, 0)
                if (self != 0) process.initializeCriticalSection(self)
                cpu.registers[0] = self
            }
            "??1critical_section@Concurrency@@QAA@XZ" -> { cpu ->
                val self = arg(cpu, 0)
                if (self != 0) process.deleteCriticalSection(self)
            }
            "??0scoped_lock@critical_section@Concurrency@@QAA@AAV12@@Z" -> { cpu ->
                val self = arg(cpu, 0)
                val cs = arg(cpu, 1)
                if (self != 0 && cpu.memory.isMapped(self, 4)) cpu.memory.writeU32(self, cs)
                if (cs != 0) process.enterCriticalSection(cs)
                cpu.registers[0] = self
            }
            "??1scoped_lock@critical_section@Concurrency@@QAA@XZ" -> { cpu ->
                val self = arg(cpu, 0)
                val cs = if (self != 0 && cpu.memory.isMapped(self, 4)) cpu.memory.readU32(self) else 0
                if (cs != 0) process.leaveCriticalSection(cs)
            }
            "??0event@Concurrency@@QAA@XZ",
            "??0task_canceled@Concurrency@@QAA@XZ",
            "??0invalid_operation@Concurrency@@QAA@PBD@Z" -> { cpu ->
                cpu.registers[0] = arg(cpu, 0)
            }
            "??1event@Concurrency@@QAA@XZ",
            "?set@event@Concurrency@@QAAXXZ",
            "?_Cancel@_TaskCollection@details@Concurrency@@QAAXXZ",
            "?_Schedule@_TaskCollection@details@Concurrency@@QAAXPAV_UnrealizedChore@23@@Z",
            "?_ScheduleTask@_CurrentScheduler@details@Concurrency@@SAXP6AXPAX@Z0@Z",
            "?_ReportUnobservedException@details@Concurrency@@YAXXZ",
            "?_Yield@_Context@details@Concurrency@@SAXXZ" -> { _ -> }
            "?wait@event@Concurrency@@QAAII@Z",
            "?_RunAndWait@_TaskCollection@details@Concurrency@@QAA?AW4_TaskCollectionStatus@23@PAV_UnrealizedChore@23@@Z" -> { cpu ->
                cpu.registers[0] = 0
            }
            "?_GetCurrentInlineDepth@_StackGuard@details@Concurrency@@CAAAIXZ" -> { cpu ->
                cpu.registers[0] = process.ensureInlineDepthAddr()
            }
            "?GetCurrentThreadId@platform@details@Concurrency@@YAJXZ" -> { cpu ->
                cpu.registers[0] = NativeProcess.MAIN_THREAD_ID
            }
            "?GetNextAsyncId@platform@details@Concurrency@@YAIXZ" -> { cpu ->
                cpu.registers[0] = process.nextConcurrencyAsyncId++
            }
            "?_NewCollection@_AsyncTaskCollection@details@Concurrency@@SAPAV123@PAV_CancellationTokenState@23@@Z" -> { cpu ->
                cpu.registers[0] = process.crtAllocate(1u, 64u, true)
            }
            "?_Id@_CurrentScheduler@details@Concurrency@@SAIXZ" -> { cpu ->
                cpu.registers[0] = 1
            }
            // --- VC12 CRT extended ---
            "_vsnprintf" -> { cpu ->
                val buf = arg(cpu, 0)
                val count = arg(cpu, 1)
                val fmtPtr = arg(cpu, 2)
                val fmt = if (fmtPtr != 0) process.memory.readCStringAscii(fmtPtr) else ""
                val bytes = fmt.toByteArray(Charsets.UTF_8)
                val toWrite = if (count > 0) minOf(bytes.size, count - 1) else 0
                if (buf != 0 && toWrite > 0 && cpu.memory.isMapped(buf, toWrite + 1)) {
                    for (i in 0 until toWrite) cpu.memory.writeU8(buf + i, bytes[i].toInt() and 0xFF)
                    cpu.memory.writeU8(buf + toWrite, 0)
                }
                cpu.registers[0] = toWrite
            }
            "_vsnprintf_s" -> { cpu ->
                val buf = arg(cpu, 0)
                val bufSize = arg(cpu, 1)
                val fmtPtr = arg(cpu, 3)
                val fmt = if (fmtPtr != 0) process.memory.readCStringAscii(fmtPtr) else ""
                val bytes = fmt.toByteArray(Charsets.UTF_8)
                val toWrite = if (bufSize > 0) minOf(bytes.size, bufSize - 1) else 0
                if (buf != 0 && toWrite > 0 && cpu.memory.isMapped(buf, toWrite + 1)) {
                    for (i in 0 until toWrite) cpu.memory.writeU8(buf + i, bytes[i].toInt() and 0xFF)
                    cpu.memory.writeU8(buf + toWrite, 0)
                }
                cpu.registers[0] = toWrite
            }
            "_stat64i32" -> { cpu ->
                val pathPtr = arg(cpu, 0)
                val statBuf = arg(cpu, 1)
                val rawPath = if (pathPtr != 0) process.memory.readCStringAscii(pathPtr) else ""
                val normPath = "/" + rawPath.replace('\\', '/').trim('/')
                val data = runCatching { process.virtualOs.storage.readBytes(normPath) }.getOrNull()
                if (data != null && statBuf != 0 && cpu.memory.isMapped(statBuf, 48)) {
                    for (i in 0 until 48) cpu.memory.writeU8(statBuf + i, 0)
                    cpu.memory.writeU16(statBuf + 6, 0x81B6)
                    cpu.memory.writeU32(statBuf + 20, data.size)
                    cpu.registers[0] = 0
                } else {
                    cpu.registers[0] = -1
                }
            }
            // --- Windows Phone camera/imaging companion imports ---
            "OutputDebugStringW" -> { cpu ->
                process.onLog("guest: " + readName(cpu, arg(cpu, 0), wide = true))
                stdcall(cpu, 1)
            }
            "RegOpenKeyExW" -> { cpu ->
                val path = registryPath(arg(cpu, 0), readName(cpu, arg(cpu, 1), wide = true))
                val outPtr = arg(cpu, 4)
                val h = process.nextRegistryKeyHandle++
                process.hostRegistryKeys[h] = path
                if (outPtr != 0 && cpu.memory.isMapped(outPtr, 4)) cpu.memory.writeU32(outPtr, h)
                stdcall(cpu, 5, NativeProcess.ERROR_SUCCESS)
            }
            "RegCreateKeyExW" -> { cpu ->
                val path = registryPath(arg(cpu, 0), readName(cpu, arg(cpu, 1), wide = true))
                val outPtr = arg(cpu, 7)
                val dispositionPtr = arg(cpu, 8)
                val h = process.nextRegistryKeyHandle++
                process.hostRegistryKeys[h] = path
                if (outPtr != 0 && cpu.memory.isMapped(outPtr, 4)) cpu.memory.writeU32(outPtr, h)
                if (dispositionPtr != 0 && cpu.memory.isMapped(dispositionPtr, 4)) cpu.memory.writeU32(dispositionPtr, 1)
                stdcall(cpu, 9, NativeProcess.ERROR_SUCCESS)
            }
            "RegCloseKey" -> { cpu ->
                process.hostRegistryKeys.remove(arg(cpu, 0))
                stdcall(cpu, 1, NativeProcess.ERROR_SUCCESS)
            }
            "RegGetValueW", "RegQueryValueExW" -> { cpu ->
                val isQuery = effectiveName == "RegQueryValueExW"
                val key = registryPath(arg(cpu, 0), if (isQuery) null else readName(cpu, arg(cpu, 1), wide = true))
                val valueName = if (isQuery) readName(cpu, arg(cpu, 1), wide = true) else readName(cpu, arg(cpu, 2), wide = true)
                val typePtr = if (isQuery) arg(cpu, 3) else arg(cpu, 4)
                val dataPtr = if (isQuery) arg(cpu, 4) else arg(cpu, 5)
                val sizePtr = if (isQuery) arg(cpu, 5) else arg(cpu, 6)
                val stored = process.hostRegistryValues[key to valueName]
                if (stored == null) {
                    stdcall(cpu, if (isQuery) 6 else 7, NativeProcess.ERROR_FILE_NOT_FOUND)
                } else {
                    val (type, data) = stored
                    if (typePtr != 0 && cpu.memory.isMapped(typePtr, 4)) cpu.memory.writeU32(typePtr, type)
                    val capacity = if (sizePtr != 0 && cpu.memory.isMapped(sizePtr, 4)) cpu.memory.readU32(sizePtr) else data.size
                    val toCopy = minOf(capacity, data.size)
                    if (dataPtr != 0 && toCopy > 0 && cpu.memory.isMapped(dataPtr, toCopy)) {
                        cpu.memory.writeBytes(dataPtr, data.copyOf(toCopy))
                    }
                    if (sizePtr != 0 && cpu.memory.isMapped(sizePtr, 4)) cpu.memory.writeU32(sizePtr, data.size)
                    stdcall(cpu, if (isQuery) 6 else 7, NativeProcess.ERROR_SUCCESS)
                }
            }
            "RegSetValueExW" -> { cpu ->
                val key = registryPath(arg(cpu, 0), null)
                val valueName = readName(cpu, arg(cpu, 1), wide = true)
                val type = arg(cpu, 3)
                val dataPtr = arg(cpu, 4)
                val size = arg(cpu, 5).coerceAtLeast(0)
                val data = if (dataPtr != 0 && size > 0 && cpu.memory.isMapped(dataPtr, size)) {
                    ByteArray(size) { cpu.memory.readU8(dataPtr + it).toByte() }
                } else ByteArray(0)
                process.hostRegistryValues[key to valueName] = type to data
                stdcall(cpu, 6, NativeProcess.ERROR_SUCCESS)
            }
            "GetSystemTime", "GetLocalTime" -> { cpu ->
                val outPtr = arg(cpu, 0)
                if (outPtr != 0 && cpu.memory.isMapped(outPtr, 16)) {
                    val cal = java.util.Calendar.getInstance()
                    if (effectiveName == "GetSystemTime") {
                        cal.timeInMillis = System.currentTimeMillis()
                    }
                    val fields = intArrayOf(
                        cal.get(java.util.Calendar.YEAR),
                        cal.get(java.util.Calendar.MONTH) + 1,
                        cal.get(java.util.Calendar.DAY_OF_WEEK) - 1,
                        cal.get(java.util.Calendar.DAY_OF_MONTH),
                        cal.get(java.util.Calendar.HOUR_OF_DAY),
                        cal.get(java.util.Calendar.MINUTE),
                        cal.get(java.util.Calendar.SECOND),
                        cal.get(java.util.Calendar.MILLISECOND),
                    )
                    for (i in fields.indices) cpu.memory.writeU16(outPtr + i * 2, fields[i])
                }
                stdcall(cpu, 1)
            }
            "GetDiskFreeSpaceExW" -> { cpu ->
                val freePtr = arg(cpu, 1)
                val totalPtr = arg(cpu, 2)
                val totalFreePtr = arg(cpu, 3)
                val total = 32L * 1024 * 1024 * 1024
                val free = 24L * 1024 * 1024 * 1024
                for ((ptr, value) in listOf(freePtr to free, totalPtr to total, totalFreePtr to free)) {
                    if (ptr != 0 && cpu.memory.isMapped(ptr, 8)) {
                        cpu.memory.writeU32(ptr, (value and 0xFFFFFFFFL).toInt())
                        cpu.memory.writeU32(ptr + 4, (value ushr 32).toInt())
                    }
                }
                stdcall(cpu, 4, 1)
            }
            "GlobalMemoryStatusEx" -> { cpu ->
                val ptr = arg(cpu, 0)
                if (ptr != 0 && cpu.memory.isMapped(ptr, 64)) {
                    val totalPhys = 1024L * 1024 * 1024
                    val availPhys = 512L * 1024 * 1024
                    cpu.memory.writeU32(ptr, 64)
                    cpu.memory.writeU32(ptr + 4, 50)
                    cpu.memory.writeU32(ptr + 8, (totalPhys and 0xFFFFFFFFL).toInt())
                    cpu.memory.writeU32(ptr + 12, (totalPhys ushr 32).toInt())
                    cpu.memory.writeU32(ptr + 16, (availPhys and 0xFFFFFFFFL).toInt())
                    cpu.memory.writeU32(ptr + 20, (availPhys ushr 32).toInt())
                    cpu.memory.writeU32(ptr + 24, 0x7FFFFFFF)
                    cpu.memory.writeU32(ptr + 28, 0)
                    cpu.memory.writeU32(ptr + 32, 0x7FFFFFFF)
                    cpu.memory.writeU32(ptr + 36, 0)
                    cpu.memory.writeU32(ptr + 40, 0xFFFFFFFF.toInt())
                    cpu.memory.writeU32(ptr + 44, 0)
                    cpu.memory.writeU32(ptr + 48, 0xFFFFFFFF.toInt())
                    cpu.memory.writeU32(ptr + 52, 0)
                    cpu.memory.writeU32(ptr + 56, 0)
                    cpu.memory.writeU32(ptr + 60, 0)
                }
                stdcall(cpu, 1, 1)
            }
            "GetCurrentProcess" -> { cpu -> stdcall(cpu, 0, -1) }
            "GetCurrentThread" -> { cpu -> stdcall(cpu, 0, process.currentThreadId()) }
            "SetThreadPriority", "TerminateThread" -> { cpu -> stdcall(cpu, 2, 1) }
            "DuplicateHandle" -> { cpu ->
                val outPtr = arg(cpu, 3)
                if (outPtr != 0 && cpu.memory.isMapped(outPtr, 4)) cpu.memory.writeU32(outPtr, arg(cpu, 1))
                stdcall(cpu, 7, 1)
            }
            "GetOverlappedResult" -> { cpu ->
                val bytesPtr = arg(cpu, 2)
                if (bytesPtr != 0 && cpu.memory.isMapped(bytesPtr, 4)) cpu.memory.writeU32(bytesPtr, 0)
                stdcall(cpu, 4, 0)
            }
            "DeviceIoControl" -> { cpu ->
                process.lastError = 1 // ERROR_INVALID_FUNCTION
                stdcall(cpu, 8, 0)
            }
            "FlushFileBuffers" -> { cpu -> stdcall(cpu, 1, 1) }
            "CreateMutexExW" -> { cpu ->
                val name = readName(cpu, arg(cpu, 1), wide = true)
                val h = process.createEvent(manualReset = false, initialSignaled = false, name = name.ifEmpty { null })
                stdcall(cpu, 4, h)
            }
            "CreateSemaphoreExW" -> { cpu ->
                val name = readName(cpu, arg(cpu, 3), wide = true)
                val initial = arg(cpu, 1)
                val h = process.createEvent(manualReset = false, initialSignaled = initial > 0, name = name.ifEmpty { null })
                stdcall(cpu, 6, h)
            }
            "ReleaseMutex" -> { cpu -> stdcall(cpu, 1, if (process.setEvent(arg(cpu, 0))) 1 else 0) }
            "RaiseException" -> { cpu ->
                process.diagnostics.record(
                    category = DiagnosticCategory.UNSUPPORTED_OS_SERVICE,
                    symbol = "kernelbase!RaiseException",
                    detail = "Guest SEH raise observed (code=0x${arg(cpu, 0).toUInt().toString(16)})",
                    severity = DiagnosticSeverity.INFO,
                )
                stdcall(cpu, 4, 0)
            }
            "CoCreateInstance" -> { cpu ->
                val outPtr = arg(cpu, 4)
                val obj = process.allocateHostComObject("IUnknown", vtableSlots = 32)
                if (outPtr != 0 && cpu.memory.isMapped(outPtr, 4)) cpu.memory.writeU32(outPtr, obj)
                stdcall(cpu, 5, if (obj != 0) NativeProcess.S_OK else NativeProcess.E_OUTOFMEMORY)
            }
            "CoMarshalInterThreadInterfaceInStream" -> { cpu ->
                val outPtr = arg(cpu, 2)
                val stream = process.nextComStreamHandle++
                process.hostComStreams[stream] = arg(cpu, 1)
                if (outPtr != 0 && cpu.memory.isMapped(outPtr, 4)) cpu.memory.writeU32(outPtr, stream)
                stdcall(cpu, 3, NativeProcess.S_OK)
            }
            "CoGetInterfaceAndReleaseStream" -> { cpu ->
                val stream = arg(cpu, 0)
                val outPtr = arg(cpu, 2)
                val target = process.hostComStreams.remove(stream)
                    ?: process.allocateHostComObject("IUnknown", vtableSlots = 32)
                if (outPtr != 0 && cpu.memory.isMapped(outPtr, 4)) cpu.memory.writeU32(outPtr, target)
                stdcall(cpu, 3, if (target != 0) NativeProcess.S_OK else NativeProcess.E_OUTOFMEMORY)
            }
            "CoInitializeSecurity" -> { cpu -> stdcall(cpu, 7, NativeProcess.S_OK) }
            "CoGetClassObject" -> { cpu ->
                val outPtr = arg(cpu, 4)
                val obj = process.allocateHostComObject("IClassFactory", vtableSlots = 16)
                if (outPtr != 0 && cpu.memory.isMapped(outPtr, 4)) cpu.memory.writeU32(outPtr, obj)
                stdcall(cpu, 5, if (obj != 0) NativeProcess.S_OK else NativeProcess.E_OUTOFMEMORY)
            }
            "fopen_s", "_wfopen_s" -> { cpu ->
                val wide = effectiveName == "_wfopen_s"
                val outPtr = arg(cpu, 0)
                val path = readName(cpu, arg(cpu, 1), wide = wide)
                val mode = readName(cpu, arg(cpu, 2), wide = wide)
                val write = mode.contains('w') || mode.contains('a') || mode.contains('+')
                val access = if (write) (NativeProcess.GENERIC_READ or NativeProcess.GENERIC_WRITE) else NativeProcess.GENERIC_READ
                val disp = when {
                    mode.startsWith("w") -> NativeProcess.CREATE_ALWAYS
                    mode.startsWith("a") -> NativeProcess.OPEN_ALWAYS
                    else -> NativeProcess.OPEN_EXISTING
                }
                val h = process.createVirtualFile(path, access, disp)
                val ok = h != NativeProcess.INVALID_HANDLE_VALUE
                if (outPtr != 0 && cpu.memory.isMapped(outPtr, 4)) cpu.memory.writeU32(outPtr, if (ok) h else 0)
                cpu.registers[0] = if (ok) 0 else 2
            }
            "fgetc" -> { cpu ->
                val stream = arg(cpu, 0)
                val bytePtr = 0x1000
                val (ok, read) = process.readVirtualFile(stream, bytePtr, 1)
                cpu.registers[0] = if (ok && read == 1) cpu.memory.readU8(bytePtr) else -1
            }
            "fputc" -> { cpu ->
                val ch = arg(cpu, 0)
                val stream = arg(cpu, 1)
                val bytePtr = 0x1000
                cpu.memory.writeU8(bytePtr, ch)
                val (ok, written) = process.writeVirtualFile(stream, bytePtr, 1)
                cpu.registers[0] = if (ok && written == 1) ch else -1
            }
            "ungetc" -> { cpu ->
                val ch = arg(cpu, 0)
                val stream = arg(cpu, 1)
                process.seekVirtualFile(stream, -1, 1)
                cpu.registers[0] = ch
            }
            "fflush", "setvbuf" -> { cpu -> cpu.registers[0] = 0 }
            "fgetpos" -> { cpu ->
                val stream = arg(cpu, 0)
                val posPtr = arg(cpu, 1)
                val pos = process.seekVirtualFile(stream, 0, 1)
                if (posPtr != 0 && cpu.memory.isMapped(posPtr, 8)) {
                    cpu.memory.writeU32(posPtr, pos)
                    cpu.memory.writeU32(posPtr + 4, 0)
                }
                cpu.registers[0] = if (pos < 0) -1 else 0
            }
            "fsetpos" -> { cpu ->
                val stream = arg(cpu, 0)
                val posPtr = arg(cpu, 1)
                val pos = if (posPtr != 0 && cpu.memory.isMapped(posPtr, 4)) cpu.memory.readU32(posPtr) else 0
                cpu.registers[0] = if (process.seekVirtualFile(stream, pos, 0) < 0) -1 else 0
            }
            "_fseeki64" -> { cpu ->
                val stream = arg(cpu, 0)
                val low = arg(cpu, 1)
                val high = arg(cpu, 2)
                val origin = arg(cpu, 3)
                val offset = ((high.toLong() shl 32) or (low.toLong() and 0xFFFFFFFFL)).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                cpu.registers[0] = if (process.seekVirtualFile(stream, offset, origin) < 0) -1 else 0
            }
            "_ftelli64" -> { cpu ->
                val pos = process.seekVirtualFile(arg(cpu, 0), 0, 1).toLong()
                cpu.registers[0] = (pos and 0xFFFFFFFFL).toInt()
                cpu.registers[1] = (pos ushr 32).toInt()
            }
            "rewind" -> { cpu -> process.seekVirtualFile(arg(cpu, 0), 0, 0) }
            "_close" -> { cpu -> cpu.registers[0] = if (process.closeHandle(arg(cpu, 0))) 0 else -1 }
            "_fstat64i32" -> { cpu ->
                val stream = arg(cpu, 0)
                val statBuf = arg(cpu, 1)
                val pos = process.seekVirtualFile(stream, 0, 1)
                val end = process.seekVirtualFile(stream, 0, 2)
                process.seekVirtualFile(stream, pos, 0)
                if (statBuf != 0 && cpu.memory.isMapped(statBuf, 48)) {
                    for (i in 0 until 48) cpu.memory.writeU8(statBuf + i, 0)
                    cpu.memory.writeU16(statBuf + 6, 0x81B6)
                    cpu.memory.writeU32(statBuf + 20, end.coerceAtLeast(0))
                    cpu.registers[0] = 0
                } else {
                    cpu.registers[0] = -1
                }
            }
            "_wunlink" -> { cpu ->
                val path = readName(cpu, arg(cpu, 0), wide = true)
                cpu.registers[0] = if (process.deleteVirtualFile(path)) 0 else -1
            }
            "_lock_file", "_unlock_file", "_wassert" -> { _ -> }
            "memcpy_s" -> { cpu ->
                val dest = arg(cpu, 0)
                val destSize = arg(cpu, 1)
                val src = arg(cpu, 2)
                val count = arg(cpu, 3)
                if (count <= destSize && dest != 0 && src != 0 && cpu.memory.isMapped(dest, count) && cpu.memory.isMapped(src, count)) {
                    for (i in 0 until count) cpu.memory.writeU8(dest + i, cpu.memory.readU8(src + i))
                    cpu.registers[0] = 0
                } else cpu.registers[0] = 22
            }
            "memmove_s" -> { cpu ->
                val dest = arg(cpu, 0)
                val destSize = arg(cpu, 1)
                val src = arg(cpu, 2)
                val count = arg(cpu, 3)
                if (count <= destSize && dest != 0 && src != 0) {
                    val bytes = ByteArray(count) { cpu.memory.readU8(src + it).toByte() }
                    cpu.memory.writeBytes(dest, bytes)
                    cpu.registers[0] = 0
                } else cpu.registers[0] = 22
            }
            "wcsncpy_s", "wcscpy_s" -> { cpu ->
                val dest = arg(cpu, 0)
                val destSize = arg(cpu, 1)
                val src = arg(cpu, 2)
                val count = if (effectiveName == "wcsncpy_s") arg(cpu, 3) else Int.MAX_VALUE
                if (dest == 0 || destSize <= 0) {
                    cpu.registers[0] = 22
                } else {
                    var written = 0
                    while (written < destSize - 1 && written < count && src != 0 && cpu.memory.isMapped(src + written * 2, 2)) {
                        val ch = cpu.memory.readU16(src + written * 2)
                        if (ch == 0) break
                        cpu.memory.writeU16(dest + written * 2, ch)
                        written++
                    }
                    cpu.memory.writeU16(dest + written * 2, 0)
                    cpu.registers[0] = 0
                }
            }
            "wcsncpy" -> { cpu ->
                val dest = arg(cpu, 0)
                val src = arg(cpu, 1)
                val count = arg(cpu, 2).coerceAtLeast(0)
                var written = 0
                while (written < count && src != 0 && cpu.memory.isMapped(src + written * 2, 2)) {
                    val ch = cpu.memory.readU16(src + written * 2)
                    cpu.memory.writeU16(dest + written * 2, ch)
                    written++
                    if (ch == 0) break
                }
                cpu.registers[0] = dest
            }
            "wcsnlen" -> { cpu ->
                val src = arg(cpu, 0)
                val max = arg(cpu, 1)
                var len = 0
                while (len < max && cpu.memory.isMapped(src + len * 2, 2) && cpu.memory.readU16(src + len * 2) != 0) len++
                cpu.registers[0] = len
            }
            "wcsncat" -> { cpu ->
                val dest = arg(cpu, 0)
                val src = arg(cpu, 1)
                val count = arg(cpu, 2)
                var len = 0
                while (len < 0x10000 && cpu.memory.isMapped(dest + len * 2, 2) && cpu.memory.readU16(dest + len * 2) != 0) len++
                var i = 0
                while (i < count && cpu.memory.isMapped(src + i * 2, 2)) {
                    val ch = cpu.memory.readU16(src + i * 2)
                    if (ch == 0) break
                    cpu.memory.writeU16(dest + (len + i) * 2, ch)
                    i++
                }
                cpu.memory.writeU16(dest + (len + i) * 2, 0)
                cpu.registers[0] = dest
            }
            "wcsncmp", "_wcsicmp" -> { cpu ->
                val a = arg(cpu, 0)
                val b = arg(cpu, 1)
                val count = if (effectiveName == "wcsncmp") arg(cpu, 2) else Int.MAX_VALUE
                var i = 0
                var result = 0
                while (i < count) {
                    val ca = cpu.memory.readU16(a + i * 2)
                    val cb = cpu.memory.readU16(b + i * 2)
                    val ea = if (effectiveName == "_wcsicmp") ca.toChar().lowercaseChar().code else ca
                    val eb = if (effectiveName == "_wcsicmp") cb.toChar().lowercaseChar().code else cb
                    if (ea != eb) { result = ea - eb; break }
                    if (ca == 0) break
                    i++
                }
                cpu.registers[0] = result
            }
            "wcsstr" -> { cpu ->
                val hay = readName(cpu, arg(cpu, 0), wide = true)
                val needle = readName(cpu, arg(cpu, 1), wide = true)
                val idx = hay.indexOf(needle)
                cpu.registers[0] = if (idx < 0) 0 else arg(cpu, 0) + idx * 2
            }
            "strcspn" -> { cpu ->
                val str = readName(cpu, arg(cpu, 0), wide = false)
                val reject = readName(cpu, arg(cpu, 1), wide = false)
                cpu.registers[0] = str.indexOfFirst { it in reject }.let { if (it < 0) str.length else it }
            }
            "sprintf_s", "vsprintf_s" -> { cpu ->
                val dst = arg(cpu, 0)
                val size = if (effectiveName == "sprintf_s") arg(cpu, 1) else Int.MAX_VALUE
                val fmtPtr = if (effectiveName == "sprintf_s") arg(cpu, 2) else arg(cpu, 1)
                val startArg = if (effectiveName == "sprintf_s") 3 else 2
                if (dst == 0 || fmtPtr == 0 || size <= 0) {
                    cpu.registers[0] = -1
                } else {
                    val out = formatPrintfArgs(cpu, cpu.memory.readCStringAscii(fmtPtr), startArg)
                    val bytes = out.toByteArray(Charsets.ISO_8859_1)
                    val toWrite = minOf(bytes.size, size - 1)
                    cpu.memory.writeBytes(dst, bytes.copyOf(toWrite))
                    cpu.memory.writeU8(dst + toWrite, 0)
                    cpu.registers[0] = toWrite
                }
            }
            "swprintf_s", "_swprintf_c", "fwprintf_s", "_vswprintf_c_l", "printf" -> { cpu ->
                cpu.registers[0] = 0
            }
            "wcstombs_s" -> { cpu ->
                val retPtr = arg(cpu, 0)
                val dest = arg(cpu, 1)
                val destSize = arg(cpu, 2)
                val src = arg(cpu, 3)
                val text = readName(cpu, src, wide = true)
                val bytes = text.toByteArray(Charsets.UTF_8)
                val toWrite = minOf(bytes.size, (destSize - 1).coerceAtLeast(0))
                if (dest != 0 && toWrite > 0) {
                    cpu.memory.writeBytes(dest, bytes.copyOf(toWrite))
                    cpu.memory.writeU8(dest + toWrite, 0)
                }
                if (retPtr != 0 && cpu.memory.isMapped(retPtr, 4)) cpu.memory.writeU32(retPtr, toWrite)
                cpu.registers[0] = 0
            }
            "mbstowcs_s" -> { cpu ->
                val retPtr = arg(cpu, 0)
                val dest = arg(cpu, 1)
                val destSize = arg(cpu, 2)
                val src = arg(cpu, 3)
                val text = readName(cpu, src, wide = false)
                val toWrite = minOf(text.length, (destSize - 1).coerceAtLeast(0))
                for (i in 0 until toWrite) cpu.memory.writeU16(dest + i * 2, text[i].code)
                if (dest != 0) cpu.memory.writeU16(dest + toWrite * 2, 0)
                if (retPtr != 0 && cpu.memory.isMapped(retPtr, 4)) cpu.memory.writeU32(retPtr, toWrite)
                cpu.registers[0] = 0
            }
            "_itow_s" -> { cpu ->
                val value = arg(cpu, 0)
                val buf = arg(cpu, 1)
                val size = arg(cpu, 2)
                val radix = arg(cpu, 3).coerceIn(2, 36)
                val text = value.toString(radix)
                val chars = text.take((size - 1).coerceAtLeast(0))
                for (i in chars.indices) cpu.memory.writeU16(buf + i * 2, chars[i].code)
                cpu.memory.writeU16(buf + chars.length * 2, 0)
                cpu.registers[0] = 0
            }
            "_wtoi", "wcstod", "wcstol" -> { cpu ->
                val text = readName(cpu, arg(cpu, 0), wide = true).trim()
                val match = Regex("""^[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?""").find(text)?.value
                if (effectiveName == "wcstod") {
                    val bits = (match?.toDoubleOrNull() ?: 0.0).toRawBits()
                    cpu.registers[0] = (bits and 0xFFFFFFFFL).toInt()
                    cpu.registers[1] = (bits ushr 32).toInt()
                } else {
                    cpu.registers[0] = match?.toLongOrNull()?.toInt() ?: (match?.toDoubleOrNull()?.toInt() ?: 0)
                }
            }
            "sinf", "cosf", "sin", "cos", "powf", "logf", "expf", "acosf", "asinf", "atan2f", "floor", "fmod", "pow", "log", "exp" -> { cpu ->
                fun f(index: Int) = Float.fromBits(arg(cpu, index))
                fun d(index: Int): Double {
                    val lo = arg(cpu, index).toLong() and 0xFFFFFFFFL
                    val hi = arg(cpu, index + 1).toLong() shl 32
                    return Double.fromBits(hi or lo)
                }
                when (effectiveName) {
                    "sinf" -> cpu.registers[0] = kotlin.math.sin(f(0)).toRawBits()
                    "cosf" -> cpu.registers[0] = kotlin.math.cos(f(0)).toRawBits()
                    "sin" -> { val bits = kotlin.math.sin(d(0)).toRawBits(); cpu.registers[0] = (bits and 0xFFFFFFFFL).toInt(); cpu.registers[1] = (bits ushr 32).toInt() }
                    "cos" -> { val bits = kotlin.math.cos(d(0)).toRawBits(); cpu.registers[0] = (bits and 0xFFFFFFFFL).toInt(); cpu.registers[1] = (bits ushr 32).toInt() }
                    "powf" -> cpu.registers[0] = f(0).pow(f(1)).toRawBits()
                    "logf" -> cpu.registers[0] = kotlin.math.ln(f(0)).toRawBits()
                    "expf" -> cpu.registers[0] = kotlin.math.exp(f(0)).toRawBits()
                    "acosf" -> cpu.registers[0] = kotlin.math.acos(f(0)).toRawBits()
                    "asinf" -> cpu.registers[0] = kotlin.math.asin(f(0)).toRawBits()
                    "atan2f" -> cpu.registers[0] = kotlin.math.atan2(f(0), f(1)).toRawBits()
                    "floor" -> { val bits = kotlin.math.floor(d(0)).toRawBits(); cpu.registers[0] = (bits and 0xFFFFFFFFL).toInt(); cpu.registers[1] = (bits ushr 32).toInt() }
                    "fmod" -> { val bits = (d(0) % d(1)).toRawBits(); cpu.registers[0] = (bits and 0xFFFFFFFFL).toInt(); cpu.registers[1] = (bits ushr 32).toInt() }
                    "pow" -> { val bits = d(0).pow(d(1)).toRawBits(); cpu.registers[0] = (bits and 0xFFFFFFFFL).toInt(); cpu.registers[1] = (bits ushr 32).toInt() }
                    "log" -> { val bits = kotlin.math.ln(d(0)).toRawBits(); cpu.registers[0] = (bits and 0xFFFFFFFFL).toInt(); cpu.registers[1] = (bits ushr 32).toInt() }
                    "exp" -> { val bits = kotlin.math.exp(d(0)).toRawBits(); cpu.registers[0] = (bits and 0xFFFFFFFFL).toInt(); cpu.registers[1] = (bits ushr 32).toInt() }
                }
            }
            "frexp" -> { cpu ->
                val expPtr = arg(cpu, 2)
                if (expPtr != 0 && cpu.memory.isMapped(expPtr, 4)) cpu.memory.writeU32(expPtr, 0)
                cpu.registers[0] = arg(cpu, 0)
                cpu.registers[1] = arg(cpu, 1)
            }
            "_isnan" -> { cpu ->
                val lo = arg(cpu, 0).toLong() and 0xFFFFFFFFL
                val hi = arg(cpu, 1).toLong() shl 32
                cpu.registers[0] = if (Double.fromBits(hi or lo).isNaN()) 1 else 0
            }
            "_Mbrtowc" -> { cpu -> cpu.registers[0] = 0 }
            "localeconv" -> { cpu ->
                val p = process.crtAllocate(1u, 64u, true)
                cpu.registers[0] = p
            }
            "_mktime64" -> { cpu -> cpu.registers[0] = -1; cpu.registers[1] = -1 }
            "_gmtime64_s" -> { cpu -> cpu.registers[0] = 0 }
            "_fileno" -> { cpu -> cpu.registers[0] = arg(cpu, 0) }
            "_Mtx_trylock" -> { cpu -> cpu.registers[0] = 0 } // thrd_success
            "_Thrd_detach" -> { cpu -> cpu.registers[0] = 0 } // thrd_success
            "__uncaught_exception" -> { cpu -> cpu.registers[0] = 0 }
            "__RTDynamicCast" -> { cpu ->
                // __RTDynamicCast(pv, vfDelta, pVBTable, pTargetType, isReference):
                // return the source object for non-null pointers; host projections have no RTTI tables.
                cpu.registers[0] = arg(cpu, 0)
            }
            "_sopen_s" -> { cpu ->
                // _sopen_s(pfd, path, oflag, shflag, pmode): map to the virtual file layer.
                val outPtr = arg(cpu, 0)
                val path = readName(cpu, arg(cpu, 1), wide = false)
                val oflag = arg(cpu, 2)
                val write = (oflag and 0x0003) != 0 // _O_WRONLY / _O_RDWR
                val access = if (write) (NativeProcess.GENERIC_READ or NativeProcess.GENERIC_WRITE) else NativeProcess.GENERIC_READ
                val disp = if ((oflag and 0x0100) != 0) NativeProcess.CREATE_ALWAYS else NativeProcess.OPEN_EXISTING
                val h = process.createVirtualFile(path, access, disp)
                val ok = h != NativeProcess.INVALID_HANDLE_VALUE
                if (outPtr != 0 && cpu.memory.isMapped(outPtr, 4)) cpu.memory.writeU32(outPtr, if (ok) h else -1)
                cpu.registers[0] = if (ok) 0 else 2 // errno_t: ENOENT
            }
            "_wsplitpath_s" -> { cpu ->
                val path = readName(cpu, arg(cpu, 0), wide = true)
                val drive = arg(cpu, 1); val driveLen = arg(cpu, 2)
                val dir = arg(cpu, 3); val dirLen = arg(cpu, 4)
                val name = arg(cpu, 5); val nameLen = arg(cpu, 6)
                val ext = arg(cpu, 7); val extLen = arg(cpu, 8)
                fun putWide(ptr: Int, len: Int, text: String) {
                    if (ptr == 0 || len <= 0) return
                    val chars = text.take((len - 1).coerceAtLeast(0))
                    for (i in chars.indices) cpu.memory.writeU16(ptr + i * 2, chars[i].code)
                    cpu.memory.writeU16(ptr + chars.length * 2, 0)
                }
                val normalized = path.replace('\\', '/')
                val drivePart = if (normalized.length >= 2 && normalized[1] == ':') normalized.substring(0, 2) else ""
                val withoutDrive = if (drivePart.isEmpty()) normalized else normalized.substring(2)
                val slash = withoutDrive.lastIndexOf('/')
                val dirPart = if (slash >= 0) withoutDrive.substring(0, slash + 1) else ""
                val fileName = if (slash >= 0) withoutDrive.substring(slash + 1) else withoutDrive
                val dot = fileName.lastIndexOf('.')
                val stem = if (dot > 0) fileName.substring(0, dot) else fileName
                val extension = if (dot > 0) fileName.substring(dot) else ""
                putWide(drive, driveLen, drivePart)
                putWide(dir, dirLen, dirPart)
                putWide(name, nameLen, stem)
                putWide(ext, extLen, extension)
                cpu.registers[0] = 0 // errno_t
            }
            "GetSystemTimePreciseAsFileTime" -> { cpu ->
                val outPtr = arg(cpu, 0)
                if (outPtr != 0) {
                    val fileTime = (System.currentTimeMillis() + 11644473600000L) * 10000L
                    cpu.memory.writeU32(outPtr, (fileTime and 0xFFFFFFFFL).toInt())
                    cpu.memory.writeU32(outPtr + 4, (fileTime ushr 32).toInt())
                }
                stdcall(cpu, 1)
            }
            else -> { cpu ->
                val isComOrWinRt = canonicalMod == "combase" || canonicalMod == "ole32" ||
                    (name != null && (name.startsWith("Co") || name.startsWith("Ro") || name.startsWith("Windows")))
                process.lastError = NativeProcess.ERROR_CALL_NOT_IMPLEMENTED
                process.diagnostics.record(
                    category = DiagnosticCategory.MISSING_NATIVE_DEPENDENCY,
                    symbol = label,
                    detail = if (isComOrWinRt) "Unsupported COM/WinRT native API (returned E_NOTIMPL)"
                        else "Unsupported native Win32/CRT API (ERROR_CALL_NOT_IMPLEMENTED)",
                    severity = DiagnosticSeverity.ERROR,
                )
                process.onLog("Unsupported native import: $label")
                cpu.registers[0] = if (isComOrWinRt) NativeProcess.E_NOTIMPL else 0
            }
        }
        return NativeImportTarget(label, handler)
    }

    /** Reads argument [index]: r0-r3 first, then the guest stack. */
    private fun arg(cpu: ArmCpu, index: Int): Int =
        if (index < 4) cpu.registers[index]
        else cpu.memory.readU32(cpu.registers[13] + (index - 4) * 4)

    private fun canHandleGenericHostExport(name: String?, canonicalMod: String): Boolean =
        (canonicalMod == "ucrtbase" && name?.startsWith("?") == true) ||
            canonicalMod in setOf(
                "vcomp110",
                "securityruntime",
                "cfgmgr32",
                "phoneaudioses",
                "zmedialib_client",
                "avreadwrite",
                "rpcrt4",
                "mfplat",
            )

    /**
     * Handles wide families of VC++ runtime/image-stack imports that do not need a
     * symbol-by-symbol implementation. These are neutral compatibility shims: objects
     * receive a valid host vtable so virtual dispatch cannot jump through null, and
     * stream/enumeration methods return empty or zero results instead of faulting.
     */
    private fun handleGenericHostExport(cpu: ArmCpu, name: String?, canonicalMod: String): Boolean {
        if (name == null) return false
        if (canonicalMod == "ucrtbase" && name.startsWith("?")) {
            handleCppRuntime(cpu, name)
            return true
        }
        when (canonicalMod) {
            "vcomp110" -> {
                when {
                    name.contains("omp_get_thread_num") -> cpu.registers[0] = 0
                    name.contains("omp_get_max_threads") || name.contains("omp_get_num_threads") -> cpu.registers[0] = 1
                    name.contains("omp_get_num_procs") -> cpu.registers[0] = Runtime.getRuntime().availableProcessors()
                    else -> cpu.registers[0] = 0
                }
            }
            "securityruntime" -> {
                // The app only probes whether it may access a transient object. Treat
                // it as granted so optional imaging features can initialize.
                cpu.registers[0] = if (name.startsWith("Query")) 1 else NativeProcess.S_OK
            }
            "cfgmgr32" -> {
                // No camera/audio device interfaces exist in the emulated device set.
                val sizeOrList = name.contains("List_Size")
                if (sizeOrList) {
                    val sizePtr = arg(cpu, 3)
                    if (sizePtr != 0 && cpu.memory.isMapped(sizePtr, 4)) cpu.memory.writeU32(sizePtr, 1)
                }
                cpu.registers[0] = 0 // CR_SUCCESS / ERROR_SUCCESS
            }
            "phoneaudioses" -> {
                val outPtr = arg(cpu, 0)
                if (outPtr != 0 && cpu.memory.isMapped(outPtr, 4)) cpu.memory.writeU32(outPtr, 0)
                cpu.registers[0] = NativeProcess.S_OK
            }
            "zmedialib_client" -> {
                // The media library is empty. Creation calls return a non-null opaque
                // handle; enumeration/count calls report zero.
                cpu.registers[0] = when {
                    name.contains("CreateList") || name.contains("RequireLibrary") -> process.crtAllocate(1u, 32u, true)
                    name.contains("GetItemCount") || name.contains("GetItem") -> 0
                    else -> NativeProcess.S_OK
                }
            }
            "avreadwrite" -> {
                // No hardware encoder/decoder pipeline. Return a stable failure HRESULT
                // so callers fall back instead of dereferencing an uninitialized writer.
                cpu.registers[0] = 0x80004005.toInt() // E_FAIL
            }
            "rpcrt4" -> {
                when (name) {
                    "RpcBindingCreateW" -> {
                        val outPtr = arg(cpu, 3)
                        val binding = process.crtAllocate(1u, 16u, true)
                        if (outPtr != 0 && cpu.memory.isMapped(outPtr, 4)) cpu.memory.writeU32(outPtr, binding)
                        cpu.registers[0] = if (binding != 0) 0 else 14 // RPC_S_OUT_OF_MEMORY
                    }
                    "I_RpcExceptionFilter" -> cpu.registers[0] = 1 // EXCEPTION_EXECUTE_HANDLER
                    "NdrClientCall2" -> cpu.registers[0] = 0
                    else -> cpu.registers[0] = 0 // RPC_S_OK
                }
            }
            "mfplat" -> {
                when {
                    name == "MFStartup" || name == "MFShutdown" -> cpu.registers[0] = NativeProcess.S_OK
                    name.startsWith("MFCreate") -> {
                        val outPtr = arg(cpu, if (name == "MFCreateDXGIDeviceManager" || name == "MFCreateMemoryBuffer") 1 else 0)
                        val obj = process.allocateHostComObject("IMFAttributes", vtableSlots = 32)
                        if (outPtr != 0 && cpu.memory.isMapped(outPtr, 4)) cpu.memory.writeU32(outPtr, obj)
                        cpu.registers[0] = if (obj != 0) NativeProcess.S_OK else NativeProcess.E_OUTOFMEMORY
                    }
                    else -> cpu.registers[0] = NativeProcess.S_OK
                }
            }
            else -> return false
        }
        return true
    }

    private fun formatPrintfArgs(cpu: ArmCpu, fmt: String, startArg: Int): String {
        val out = StringBuilder()
        var argIdx = startArg
        var i = 0
        while (i < fmt.length) {
            val ch = fmt[i]
            if (ch == '%' && i + 1 < fmt.length) {
                i++
                while (i < fmt.length && fmt[i] in "-+ #0123456789.*lhL") i++
                val spec = if (i < fmt.length) fmt[i] else '%'
                when (spec) {
                    '%' -> out.append('%')
                    'd', 'i' -> out.append(arg(cpu, argIdx++))
                    'u' -> out.append(arg(cpu, argIdx++).toUInt().toString())
                    'x' -> out.append(arg(cpu, argIdx++).toUInt().toString(16))
                    'X' -> out.append(arg(cpu, argIdx++).toUInt().toString(16).uppercase())
                    'p' -> out.append("0x").append(arg(cpu, argIdx++).toUInt().toString(16).padStart(8, '0'))
                    'c' -> out.append((arg(cpu, argIdx++) and 0xFF).toChar())
                    's' -> {
                        val sp = arg(cpu, argIdx++)
                        out.append(if (sp != 0 && cpu.memory.isMapped(sp, 1)) cpu.memory.readCStringAscii(sp) else "(null)")
                    }
                    else -> out.append(spec)
                }
            } else {
                out.append(ch)
            }
            i++
        }
        return out.toString()
    }

    private fun registryPath(handle: Int, subKey: String?): String {
        val base = process.hostRegistryKeys[handle] ?: when (handle.toUInt()) {
            0x80000000u -> "HKEY_CLASSES_ROOT"
            0x80000001u -> "HKEY_CURRENT_USER"
            0x80000002u -> "HKEY_LOCAL_MACHINE"
            0x80000003u -> "HKEY_USERS"
            0x80000005u -> "HKEY_CURRENT_CONFIG"
            else -> "HKEY_LOCAL_MACHINE"
        }
        val sub = subKey?.trim()?.replace('\\', '/').orEmpty()
        return if (sub.isEmpty()) base else "$base/$sub"
    }

    private fun handleCppRuntime(cpu: ArmCpu, name: String) {
        val self = arg(cpu, 0)
        when {
            name.startsWith("??0") -> {
                if (self != 0 && cpu.memory.isMapped(self, 4)) {
                    val vtName = when {
                        name.contains("basic_streambuf@D") -> "??_7?\$basic_streambuf@DU?\$char_traits@D@std@@@std@@6B@"
                        name.contains("basic_istream@D") -> "??_7?\$basic_istream@DU?\$char_traits@D@std@@@std@@6B@"
                        name.contains("basic_ostream@D") -> "??_7?\$basic_ostream@DU?\$char_traits@D@std@@@std@@6B@"
                        name.contains("basic_iostream@D") -> "??_7?\$basic_iostream@DU?\$char_traits@D@std@@@std@@6B@"
                        name.contains("basic_ios@D") -> "??_7?\$basic_ios@DU?\$char_traits@D@std@@@std@@6B@"
                        name.contains("basic_streambuf@_W") -> "??_7?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@6B@"
                        name.contains("basic_istream@_W") -> "??_7?\$basic_istream@_WU?\$char_traits@_W@std@@@std@@6B@"
                        name.contains("basic_ostream@_W") -> "??_7?\$basic_ostream@_WU?\$char_traits@_W@std@@@std@@6B@"
                        name.contains("basic_iostream@_W") -> "??_7?\$basic_iostream@_WU?\$char_traits@_W@std@@@std@@6B@"
                        name.contains("basic_ios@_W") -> "??_7?\$basic_ios@_WU?\$char_traits@_W@std@@@std@@6B@"
                        name.contains("codecvt@D") -> "??_7?\$codecvt@DDH@std@@6B@"
                        else -> "??_7generic@std@@6B@"
                    }
                    val vt = process.resolveHostDataExport(vtName)
                    if (vt != null) cpu.memory.writeU32(self, vt)
                    // MSVC 11 (msvcp110) lays basic_streambuf out as:
                    //   +0x00 vfptr   +0x04 rbuf    +0x08 wbuf
                    //   +0x0C prbuf   +0x10 pwbuf   +0x14 rpos
                    //   +0x18 wpos    +0x1C prpos   +0x20 pwpos
                    //   +0x24 rsize   +0x28 wsize   +0x2C prsize
                    //   +0x30 pwsize  +0x34 locale*
                    // The real constructor runs _Init_empty(), which points every
                    // pr*/pw* member at its in-object slot and clears the buffer
                    // areas. Derived buffers (e.g. Nokia::Debug::BasicDebugBuffer)
                    // then write their own storage through those pointers directly
                    // after the import returns. Leaving them null faults at address 0.
                    if (name.contains("basic_streambuf")) {
                        val linkSlots = intArrayOf(
                            0x0C, 0x04,
                            0x10, 0x08,
                            0x1C, 0x14,
                            0x20, 0x18,
                            0x2C, 0x24,
                            0x30, 0x28,
                        )
                        var i = 0
                        while (i < linkSlots.size) {
                            val slot = self + linkSlots[i]
                            if (cpu.memory.isMapped(slot, 4)) {
                                cpu.memory.writeU32(slot, self + linkSlots[i + 1])
                            }
                            i += 2
                        }
                        for (area in intArrayOf(0x04, 0x08, 0x14, 0x18, 0x24, 0x28)) {
                            if (cpu.memory.isMapped(self + area, 4)) {
                                cpu.memory.writeU32(self + area, 0)
                            }
                        }
                        val localeImp = process.ensureGlobalLocaleImp()
                        if (localeImp != 0 && cpu.memory.isMapped(self + 0x34, 4)) {
                            cpu.memory.writeU32(self + 0x34, localeImp)
                        }
                    }
                }
                cpu.registers[0] = self
            }
            name.startsWith("??1") -> cpu.registers[0] = 0
            name.startsWith("?getloc@") -> {
                val sret = arg(cpu, 1)
                val imp = process.ensureGlobalLocaleImp()
                if (sret != 0 && cpu.memory.isMapped(sret, 4)) cpu.memory.writeU32(sret, imp)
                cpu.registers[0] = if (sret != 0) sret else imp
            }
            name.startsWith("??6?\$basic_ostream") -> cpu.registers[0] = self
            name.startsWith("?sputn@") -> { cpu.registers[0] = arg(cpu, 2); cpu.registers[1] = arg(cpu, 3) }
            name.startsWith("?sputc@") -> cpu.registers[0] = arg(cpu, 1)
            name.startsWith("?_Pninc@") || name.startsWith("?setbuf@") -> cpu.registers[0] = self
            name.startsWith("?sync@") -> cpu.registers[0] = 0
            name.startsWith("?xsgetn@") || name.startsWith("?showmanyc@") -> { cpu.registers[0] = 0; cpu.registers[1] = 0 }
            name.startsWith("?uflow@") || name.startsWith("?underflow@") || name.startsWith("?pbackfail@") ->
                cpu.registers[0] = -1
            name.startsWith("?seekpos@") || name.startsWith("?seekoff@") -> {
                // Non-trivial pos_type return: this is r0, hidden return buffer is r1.
                val sret = arg(cpu, 1)
                if (sret != 0 && cpu.memory.isMapped(sret, 16)) {
                    for (i in 0 until 16) cpu.memory.writeU8(sret + i, 0)
                }
                cpu.registers[0] = sret
            }
            name.startsWith("?_Getcat@") -> {
                val ppFacet = arg(cpu, 0)
                if (ppFacet != 0 && cpu.memory.isMapped(ppFacet, 4)) {
                    val facet = process.crtAllocate(1u, 32u, true)
                    if (facet != 0) {
                        val vt = process.resolveHostDataExport(
                            if (name.contains("codecvt@D")) "??_7?\$codecvt@DDH@std@@6B@" else "??_7?\$codecvt@_WDH@std@@6B@"
                        ) ?: 0
                        cpu.memory.writeU32(facet, vt)
                        cpu.memory.writeU32(facet + 4, 1)
                    }
                    cpu.memory.writeU32(ppFacet, facet)
                }
                cpu.registers[0] = 2 // LC_CTYPE
            }
            name.startsWith("?unshift@") || name.startsWith("?always_noconv@") -> cpu.registers[0] = 0
            name.startsWith("?in@?\$codecvt@DD") -> {
                var src = arg(cpu, 2)
                val srcEnd = arg(cpu, 3)
                val mid1Out = arg(cpu, 4)
                val dst = arg(cpu, 5)
                val dstEnd = arg(cpu, 6)
                val mid2Out = arg(cpu, 7)
                var out = dst
                while (src < srcEnd && out < dstEnd) cpu.memory.writeU8(out++, cpu.memory.readU8(src++))
                if (mid1Out != 0 && cpu.memory.isMapped(mid1Out, 4)) cpu.memory.writeU32(mid1Out, src)
                if (mid2Out != 0 && cpu.memory.isMapped(mid2Out, 4)) cpu.memory.writeU32(mid2Out, out)
                cpu.registers[0] = 0
            }
            name.startsWith("?out@?\$codecvt@DD") -> {
                var src = arg(cpu, 2)
                val srcEnd = arg(cpu, 3)
                val mid1Out = arg(cpu, 4)
                val dst = arg(cpu, 5)
                val dstEnd = arg(cpu, 6)
                val mid2Out = arg(cpu, 7)
                var out = dst
                while (src < srcEnd && out < dstEnd) cpu.memory.writeU8(out++, cpu.memory.readU8(src++))
                if (mid1Out != 0 && cpu.memory.isMapped(mid1Out, 4)) cpu.memory.writeU32(mid1Out, src)
                if (mid2Out != 0 && cpu.memory.isMapped(mid2Out, 4)) cpu.memory.writeU32(mid2Out, out)
                cpu.registers[0] = 0
            }
            name.startsWith("?name@type_info") -> {
                val text = ByteArray(1)
                val ptr = process.crtAllocate(1u, 1u, true)
                if (ptr != 0) cpu.memory.writeBytes(ptr, text)
                cpu.registers[0] = ptr
            }
            name.startsWith("??0exception@std@@") -> cpu.registers[0] = self
            else -> cpu.registers[0] = 0
        }
    }

    /** stdcall epilogue: optional return value and callee stack cleanup. */
    private fun stdcall(cpu: ArmCpu, argCount: Int, returnValue: Int? = null) {
        if (returnValue != null) cpu.registers[0] = returnValue
        val stackArgs = (argCount - 4).coerceAtLeast(0)
        if (stackArgs > 0) cpu.registers[13] += stackArgs * 4
    }

    private fun readName(cpu: ArmCpu, address: Int, wide: Boolean): String =
        if (wide) cpu.memory.readCStringUtf16Le(address) else cpu.memory.readCStringAscii(address)

    companion object {
        /** Exact set of Win32/CRT/COM host exports implemented by [Win32ImportResolver]. */
        val IMPLEMENTED_HOST_EXPORTS: Set<String> = setOf(
            "Sleep",
            "GetTickCount",
            "GetTickCount64",
            "GetLastError",
            "SetLastError",
            "GetProcessHeap",
            "HeapCreate",
            "HeapDestroy",
            "HeapAlloc",
            "HeapReAlloc",
            "HeapFree",
            "HeapSize",
            "VirtualAlloc",
            "VirtualFree",
            "VirtualProtect",
            "InterlockedIncrement",
            "InterlockedDecrement",
            "InterlockedExchange",
            "InterlockedExchangeAdd",
            "InterlockedCompareExchange",
            "InterlockedOr",
            "InterlockedAnd",
            "InterlockedXor",
            "InitializeCriticalSection",
            "InitializeCriticalSectionEx",
            "EnterCriticalSection",
            "TryEnterCriticalSection",
            "LeaveCriticalSection",
            "DeleteCriticalSection",
            "CloseHandle",
            "QueryPerformanceCounter",
            "QueryPerformanceFrequency",
            "OutputDebugStringA",
            "GetModuleHandleA",
            "GetModuleHandleW",
            "LoadLibraryA",
            "LoadLibraryW",
            "LoadLibraryExA",
            "LoadLibraryExW",
            "FreeLibrary",
            "GetModuleHandleExA",
            "GetModuleHandleExW",
            "GetProcAddress",
            "memcpy",
            "memmove",
            "memset",
            "strlen",
            "strcmp",
            "GetCurrentThreadId",
            "CreateThread",
            "ResumeThread",
            "ExitThread",
            "GetExitCodeThread",
            "GetCurrentProcessId",
            "TlsAlloc",
            "TlsGetValue",
            "TlsSetValue",
            "TlsFree",
            "CreateEventW",
            "CreateEventA",
            "CreateEventExW",
            "SetEvent",
            "ResetEvent",
            "WaitForSingleObject",
            "WaitForSingleObjectEx",
            "WaitForMultipleObjects",
            "WaitForMultipleObjectsEx",
            "IsProcessorFeaturePresent",
            "ExitProcess",
            "malloc",
            "calloc",
            "realloc",
            "free",
            "wcslen",
            "memcmp",
            "strncmp",
            "wcscmp",
            "strcpy",
            "strncpy",
            "strchr",
            "atoi",
            "_aligned_malloc",
            "_aligned_free",
            "CreateFileA",
            "CreateFileW",
            "CreateFile2",
            "ReadFile",
            "WriteFile",
            "SetFilePointer",
            "GetFileSize",
            "GetFileSizeEx",
            "DeleteFileA",
            "DeleteFileW",
            "GetFileAttributesA",
            "GetFileAttributesW",
            "CoInitializeEx",
            "RoInitialize",
            "CoUninitialize",
            "RoUninitialize",
            "CoTaskMemAlloc",
            "CoTaskMemRealloc",
            "WindowsCreateString",
            "WindowsCreateStringReference",
            "WindowsDuplicateString",
            "WindowsDeleteString",
            "WindowsGetStringRawBuffer",
            "WindowsGetStringLen",
            "WindowsIsStringEmpty",
            "InitializeSRWLock",
            "AcquireSRWLockExclusive",
            "AcquireSRWLockShared",
            "ReleaseSRWLockExclusive",
            "ReleaseSRWLockShared",
            "CreateDirectoryW",
            "CreateDirectoryA",
            "CopyFile2",
            "FindFirstFileExW",
            "FindNextFileW",
            "FindClose",
            "_initterm",
            "_initterm_e",
            "_malloc_crt",
            "??2@YAPAXI@Z",
            "??_U@YAPAXI@Z",
            "?Allocate@Heap@Details@Platform@@SAPAXII@Z",
            "_calloc_crt",
            "??3@YAXPAX@Z",
            "??_V@YAXPAX@Z",
            "?AlignedFree@Heap@Details@Platform@@SAXPAX@Z",
            "_lock",
            "_unlock",
            "__clean_type_info_names_internal",
            "??1type_info@@UAA@XZ",
            "?UninitializeData@Details@Platform@@YAXH@Z",
            "_onexit",
            "__dllonexit",
            "_amsg_exit",
            "_purecall",
            "?terminate@@YAXXZ",
            "__C_specific_handler",
            "__CxxFrameHandler3",
            "__CppXcptFilter",
            "?InitializeData@Details@Platform@@YAJH@Z",
            "?TerminateModule@Details@Platform@@YA_NPAVModuleBase@1WRL@Microsoft@@@Z",
            "atol",
            "strstr",
            "strrchr",
            "GetSystemTimeAsFileTime",
            "DisableThreadLibraryCalls",
            "EncodePointer",
            "DecodePointer",
            "WideCharToMultiByte",
            "MultiByteToWideChar",
            "VirtualQuery",
            "WindowsCompareStringOrdinal",
            "WindowsConcatString",
            "RoGetActivationFactory",
            "RoActivateInstance",
            "?GetActivationFactory@Details@Platform@@YAJPAVModuleBase@1WRL@Microsoft@@PAUHSTRING__@@PAPAUIActivationFactory@@@Z",
            "_wfopen",
            "fopen",
            "fread",
            "fseek",
            "ftell",
            "fclose",
            "qsort",
            "sprintf",
            "?_Syserror_map@std@@YAPBDH@Z",
            "?_Winerror_map@std@@YAPBDH@Z",
            "fwrite",
            "feof",
            "ferror",
            "_errno",
            "strerror",
            "_unlink",
            "_access",
            "rename",
            "tolower",
            "isdigit",
            "isspace",
            "strncat",
            "_strdup",
            "rand",
            "srand",
            "floorf",
            "ceilf",
            "roundf",
            "ldiv",
            "SetFilePointerEx",
            "GetFileAttributesExW",
            "MoveFileExW",
            "GetTimeZoneInformation",
            "GetDynamicTimeZoneInformation",
            "CoGetApartmentType",
            "CoGetContextToken",
            "RoOriginateError",
            "SetRestrictedErrorInfo",
            "RoReportUnhandledError",
            "_Mtx_init",
            "_Mtx_lock",
            "_Mtx_unlock",
            "_Mtx_destroy",
            "_Cnd_init",
            "_Cnd_signal",
            "_Cnd_destroy",
            "_Thrd_yield",
            "_Thrd_current",
            "_Thrd_equal",
            "??0_Lockit@std@@QAA@H@Z",
            "??1_Lockit@std@@QAA@XZ",
            "??8type_info@@QBA_NABV0@@Z",
            "?GetActivationFactoryByPCWSTR@@YAJPAXAAVGuid@Platform@@PAPAX@Z",
            "?__abi_translateCurrentException@@YAJ_N@Z",
            "D3D11CreateDevice",
            "D3D11CreateDeviceAndSwapChain",
            "D2D1CreateFactory",
            "DWriteCreateFactory",
            "CaptureUiThreadContext",
            "CoGetObjectContext",
            "?GetObjectContext@Details@Platform@@YAPAUIUnknown@@XZ",
            "CoCreateInstanceFromApp",
            "setjmp",
            "longjmp",
            "_CxxThrowException",
            "?_Xout_of_range@std@@YAXPBD@Z",
            "?_Xlength_error@std@@YAXPBD@Z",
            "?_Xbad_alloc@std@@YAXXZ",
            "?__abi_FailFast@@YAXXZ",
            "?__abi_WinRTraiseNotImplementedException@@YAXXZ",
            "?__abi_WinRTraiseInvalidCastException@@YAXXZ",
            "?__abi_WinRTraiseNullReferenceException@@YAXXZ",
            "?__abi_WinRTraiseOperationCanceledException@@YAXXZ",
            "?__abi_WinRTraiseFailureException@@YAXXZ",
            "?__abi_WinRTraiseAccessDeniedException@@YAXXZ",
            "?__abi_WinRTraiseOutOfMemoryException@@YAXXZ",
            "?__abi_WinRTraiseInvalidArgumentException@@YAXXZ",
            "?__abi_WinRTraiseOutOfBoundsException@@YAXXZ",
            "?__abi_WinRTraiseChangedStateException@@YAXXZ",
            "?__abi_WinRTraiseClassNotRegisteredException@@YAXXZ",
            "?__abi_WinRTraiseWrongThreadException@@YAXXZ",
            "?__abi_WinRTraiseDisconnectedException@@YAXXZ",
            "?__abi_WinRTraiseObjectDisposedException@@YAXXZ",
            "?__abi_WinRTraiseCOMException@@YAXJ@Z",
            "?GetIidsFn@@YAJHPAKPBU__s_GUID@@PAPAVGuid@Platform@@@Z",
            "??0Object@Platform@@Q\$AAA@XZ",
            "??0NotImplementedException@Platform@@Q\$AAA@XZ",
            "?ReleaseTarget@ControlBlock@Details@Platform@@AAAXXZ",
            "?GetIBoxVtable@Details@Platform@@YAPAXPAX@Z",
            "?GetIBoxArrayVtable@Details@Platform@@YAPAXPAX@Z",
            "?CreateValue@Details@Platform@@YAP\$AAVObject@2@W4TypeCode@2@PBX@Z",
            "?__abi_make_type_id@@YAP\$AAVType@Platform@@ABU__abi_type_descriptor@@@Z",
            "?GetTypeCode@Type@Platform@@SA?AW4TypeCode@2@P\$AAV12@@Z",
            "?__abi_cast_String_to_Object@__abi_details@@YAP\$AAVObject@Platform@@P\$AAVString@3@@Z",
            "?__abi_ObjectToString@__abi_details@@YAP\$AAVString@Platform@@P\$AAVObject@3@_N@Z",
            "?ReCreateFromException@Details@Platform@@YAJP\$AAVException@2@@Z",
            "CoCreateFreeThreadedMarshaler",
            "?Allocate@Heap@Details@Platform@@SAPAXI@Z",
            "?AllocateException@Heap@Details@Platform@@SAPAXI@Z",
            "?AllocateException@Heap@Details@Platform@@SAPAXII@Z",
            "?Free@Heap@Details@Platform@@SAXPAX@Z",
            "?FreeException@Heap@Details@Platform@@SAXPAX@Z",
            "CoTaskMemFree",
            "CoCreateGuid",
            "GetFileInformationByHandleEx",
            "RoFailFastWithErrorContext",
            "?EventSourceInitialize@Details@Platform@@YAXPAPAX@Z",
            "?EventSourceUninitialize@Details@Platform@@YAXPAPAX@Z",
            "?EventSourceAdd@Details@Platform@@YA?AVEventRegistrationToken@Foundation@Windows@@PAPAXPAUEventLock@12@P\$AAVDelegate@2@@Z",
            "?EventSourceRemove@Details@Platform@@YAXPAPAXPAUEventLock@12@VEventRegistrationToken@Foundation@Windows@@@Z",
            "?EventSourceGetTargetArray@Details@Platform@@YAPAXPAXPAUEventLock@12@@Z",
            "?EventSourceGetTargetArraySize@Details@Platform@@YAIPAX@Z",
            "?EventSourceGetTargetArrayEvent@Details@Platform@@YAPAXPAXIPBXPA_J@Z",
            "?GetWeakReference@Details@Platform@@YAPAU__abi_IUnknown@@Q\$ADVObject@2@@Z",
            "?ResolveWeakReference@Details@Platform@@YAP\$AAVObject@2@ABU_GUID@@PAPAU__abi_IUnknown@@@Z",
            "?ReleaseInContextImpl@Details@Platform@@YAJPAUIUnknown@@0@Z",
            "?GetProxyImpl@Details@Platform@@YAJPAUIUnknown@@ABU_GUID@@0PAPAU3@@Z",
            "?ReferenceEquals@Object@Platform@@SA_NP\$AAV12@0@Z",
            "??0Delegate@Platform@@Q\$AAA@XZ",
            "??0DisconnectedException@Platform@@Q\$AAA@XZ",
            "??0FailureException@Platform@@Q\$AAA@XZ",
            "??0OutOfMemoryException@Platform@@Q\$AAA@XZ",
            "??0ChangedStateException@Platform@@Q\$AAA@XZ",
            "??0OutOfBoundsException@Platform@@Q\$AAA@XZ",
            "?CreateException@Exception@Platform@@SAP\$AAV12@H@Z",
            "?ReCreateException@Exception@Platform@@SAP\$AAV12@H@Z",
            "?_Init@locale@std@@CAPAV_Locimp@12@_N@Z",
            "?_New_Locimp@_Locimp@locale@std@@CAPAV123@ABV123@@Z",
            "?_Getgloballocale@locale@std@@CAPAV_Locimp@12@XZ",
            "?_Addfac@_Locimp@locale@std@@AAAXPAVfacet@23@I@Z",
            "??Bid@locale@std@@QAAIXZ",
            "?_Incref@facet@locale@std@@UAAXXZ",
            "?_Decref@facet@locale@std@@UAAPAV_Facet_base@3@XZ",
            "??4?\$_Yarn@D@std@@QAAAAV01@PBD@Z",
            "??_7_Facet_base@std@@6B@",
            "??_7codecvt_base@std@@6B@",
            "??_7?\$codecvt@_WDH@std@@6B@",
            "??_7facet@locale@std@@6B@",
            "?id@?\$codecvt@_WDH@std@@2V0locale@2@A",
            "?id@?\$ctype@_W@std@@2V0locale@2@A",
            "??0?\$codecvt@_WDH@std@@QAA@I@Z",
            "?_Getcat@?\$codecvt@_WDH@std@@SAIPAPBVfacet@locale@2@PBV42@@Z",
            "?in@?\$codecvt@_WDH@std@@QBAHAAHPBD1AAPBDPA_W3AAPA_W@Z",
            "?out@?\$codecvt@_WDH@std@@QBAHAAHPB_W1AAPB_WPAD3AAPAD@Z",
            "?_Getcat@?\$ctype@_W@std@@SAIPAPBVfacet@locale@2@PBV42@@Z",
            "?widen@?\$ctype@_W@std@@QBA_WD@Z",
            "??_7?\$basic_ostream@_WU?\$char_traits@_W@std@@@std@@6B@",
            "?_BADOFF@std@@3_JB",
            "??0?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@IAA@XZ",
            "??1?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@UAA@XZ",
            "??0?\$basic_ostream@_WU?\$char_traits@_W@std@@@std@@QAA@PAV?\$basic_streambuf@_WU?\$char_traits@_W@std@@@1@_N@Z",
            "??1?\$basic_ostream@_WU?\$char_traits@_W@std@@@std@@UAA@XZ",
            "??0?\$basic_ios@_WU?\$char_traits@_W@std@@@std@@IAA@XZ",
            "??1?\$basic_ios@_WU?\$char_traits@_W@std@@@std@@UAA@XZ",
            "?sputn@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@QAA_JPB_W_J@Z",
            "?sputc@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@QAAG_W@Z",
            "?_Pninc@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@IAAPA_WXZ",
            "?setp@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@IAAXPA_W0@Z",
            "?setg@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@IAAXPA_W00@Z",
            "?imbue@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@MAAXABVlocale@2@@Z",
            "?sync@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@MAAHXZ",
            "?setbuf@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@MAAPAV12@PA_W_J@Z",
            "?xsputn@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@MAA_JPB_W_J@Z",
            "?xsgetn@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@MAA_JPA_W_J@Z",
            "?uflow@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@MAAGXZ",
            "?showmanyc@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@MAA_JXZ",
            "?_Unlock@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@UAAXXZ",
            "?_Lock@?\$basic_streambuf@_WU?\$char_traits@_W@std@@@std@@UAAXXZ",
            "?flush@?\$basic_ostream@_WU?\$char_traits@_W@std@@@std@@QAAAAV12@XZ",
            "?_Osfx@?\$basic_ostream@_WU?\$char_traits@_W@std@@@std@@QAAXXZ",
            "??6?\$basic_ostream@_WU?\$char_traits@_W@std@@@std@@QAAAAV01@H@Z",
            "??6?\$basic_ostream@_WU?\$char_traits@_W@std@@@std@@QAAAAV01@G@Z",
            "??6?\$basic_ostream@_WU?\$char_traits@_W@std@@@std@@QAAAAV01@P6AAAVios_base@1@AAV21@@Z@Z",
            "?setstate@?\$basic_ios@_WU?\$char_traits@_W@std@@@std@@QAAXH_N@Z",
            "?getloc@ios_base@std@@QBA?AVlocale@2@XZ",
            "_Thrd_join",
            "_Cnd_wait",
            "??0_Pad@std@@QAA@XZ",
            "??1_Pad@std@@QAA@XZ",
            "?_Launch@_Pad@std@@QAAXPAU_Thrd_imp_t@@@Z",
            "?_Release@_Pad@std@@QAAXXZ",
            "?_Throw_Cpp_error@std@@YAXH@Z",
            "?_Throw_C_error@std@@YAXH@Z",
            "?_Xbad_function_call@std@@YAXXZ",
            "?uncaught_exception@std@@YA_NXZ",
            "?_Swap_all@_Container_base0@std@@QAAXAAU12@@Z",
            "?what@exception@std@@UBAPBDXZ",
            "??1exception@std@@UAA@XZ",
            "??0exception@std@@QAA@ABQBD@Z",
            "??0exception@std@@QAA@ABQBDH@Z",
            "??0exception@std@@QAA@ABV01@@Z",
            "??1bad_cast@std@@UAA@XZ",
            "??0bad_cast@std@@QAA@PBD@Z",
            "??0bad_cast@std@@QAA@ABV01@@Z",
            "?__ExceptionPtrCreate@@YAXPAX@Z",
            "?__ExceptionPtrCopy@@YAXPAXPBX@Z",
            "?__ExceptionPtrDestroy@@YAXPAX@Z",
            "?__ExceptionPtrCurrentException@@YAXPAX@Z",
            "?__ExceptionPtrRethrow@@YAXPBX@Z",
            "?Alloc@Concurrency@@YAPAXI@Z",
            "?Free@Concurrency@@YAXPAX@Z",
            "??0critical_section@Concurrency@@QAA@XZ",
            "??1critical_section@Concurrency@@QAA@XZ",
            "??0scoped_lock@critical_section@Concurrency@@QAA@AAV12@@Z",
            "??1scoped_lock@critical_section@Concurrency@@QAA@XZ",
            "??0event@Concurrency@@QAA@XZ",
            "??1event@Concurrency@@QAA@XZ",
            "?set@event@Concurrency@@QAAXXZ",
            "?wait@event@Concurrency@@QAAII@Z",
            "??0task_canceled@Concurrency@@QAA@XZ",
            "??0invalid_operation@Concurrency@@QAA@PBD@Z",
            "?_RunAndWait@_TaskCollection@details@Concurrency@@QAA?AW4_TaskCollectionStatus@23@PAV_UnrealizedChore@23@@Z",
            "?_Cancel@_TaskCollection@details@Concurrency@@QAAXXZ",
            "?_Schedule@_TaskCollection@details@Concurrency@@QAAXPAV_UnrealizedChore@23@@Z",
            "?_GetCurrentInlineDepth@_StackGuard@details@Concurrency@@CAAAIXZ",
            "?GetCurrentThreadId@platform@details@Concurrency@@YAJXZ",
            "?GetNextAsyncId@platform@details@Concurrency@@YAIXZ",
            "?_ScheduleTask@_CurrentScheduler@details@Concurrency@@SAXP6AXPAX@Z0@Z",
            "?_NewCollection@_AsyncTaskCollection@details@Concurrency@@SAPAV123@PAV_CancellationTokenState@23@@Z",
            "?_ReportUnobservedException@details@Concurrency@@YAXXZ",
            "?_Yield@_Context@details@Concurrency@@SAXXZ",
            "?_Id@_CurrentScheduler@details@Concurrency@@SAIXZ",
            "_vsnprintf",
            "_vsnprintf_s",
            "_stat64i32",
        )

        fun isHostExportImplemented(name: String?, canonicalMod: String? = null, ordinal: Int? = null): Boolean =
            (name != null && name in IMPLEMENTED_HOST_EXPORTS) ||
                (name != null && name in CAMERA_COMPAT_HOST_EXPORTS) ||
                (canonicalMod == "ucrtbase" && name?.startsWith("?") == true) ||
                (canonicalMod != null && canonicalMod in GENERIC_HOST_MODULES) ||
                (canonicalMod == "d2d1" && ordinal == 1)

        private val GENERIC_HOST_MODULES: Set<String> = setOf(
            "vcomp110",
            "securityruntime",
            "cfgmgr32",
            "phoneaudioses",
            "zmedialib_client",
            "avreadwrite",
            "rpcrt4",
            "mfplat",
        )

        private val CAMERA_COMPAT_HOST_EXPORTS: Set<String> = setOf(
            "OutputDebugStringW",
            "RegOpenKeyExW", "RegCreateKeyExW", "RegCloseKey", "RegGetValueW", "RegQueryValueExW", "RegSetValueExW",
            "GetSystemTime", "GetLocalTime", "GetSystemTimePreciseAsFileTime",
            "GetDiskFreeSpaceExW", "GlobalMemoryStatusEx",
            "GetCurrentProcess", "GetCurrentThread", "SetThreadPriority", "TerminateThread",
            "DuplicateHandle", "GetOverlappedResult", "DeviceIoControl", "FlushFileBuffers",
            "CreateMutexExW", "CreateSemaphoreExW", "ReleaseMutex", "RaiseException",
            "CoCreateInstance", "CoMarshalInterThreadInterfaceInStream", "CoGetInterfaceAndReleaseStream",
            "CoInitializeSecurity", "CoGetClassObject",
            "fopen_s", "_wfopen_s", "fgetc", "fputc", "ungetc", "fflush", "setvbuf",
            "fgetpos", "fsetpos", "_fseeki64", "_ftelli64", "rewind", "_close",
            "_fstat64i32", "_wunlink", "_lock_file", "_unlock_file", "_wassert",
            "memcpy_s", "memmove_s", "wcsncpy_s", "wcscpy_s", "wcsncpy", "wcsncat", "wcsnlen",
            "wcsncmp", "_wcsicmp", "wcsstr", "strcspn",
            "sprintf_s", "vsprintf_s", "swprintf_s", "_swprintf_c", "fwprintf_s", "_vswprintf_c_l", "printf",
            "wcstombs_s", "mbstowcs_s", "_itow_s", "_wtoi", "wcstod", "wcstol",
            "sinf", "cosf", "sin", "cos", "powf", "logf", "expf", "acosf", "asinf", "atan2f",
            "floor", "fmod", "pow", "log", "exp", "frexp", "_isnan", "_Mbrtowc", "localeconv",
            "_mktime64", "_gmtime64_s",
            "_Mtx_trylock", "_Thrd_detach", "__RTDynamicCast", "__uncaught_exception",
            "_fileno", "_sopen_s", "_wsplitpath_s",
        )
    }
}
