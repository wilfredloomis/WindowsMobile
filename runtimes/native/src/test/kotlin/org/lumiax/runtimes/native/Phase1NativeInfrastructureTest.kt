package org.lumiax.runtimes.native

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.emulator.memory.PagedGuestMemory
import org.lumiax.runtime.DefaultLumiaVirtualOs
import org.lumiax.runtime.DiagnosticCategory
import org.lumiax.runtimes.native.pe.NativeImportResolver
import org.lumiax.runtimes.native.pe.NativeImportTarget
import org.lumiax.runtimes.native.pe.NativeModuleLoader
import org.lumiax.runtimes.native.pe.NativePeImage
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Independent automated test suite covering every Phase 1 Native Dependency Infrastructure
 * requirement: recursive ARM PE32/ARMNT loading, dependency graph construction, WP8.1 API-set
 * resolution, ARM/Thumb MOV32 relocations, delay-loaded imports, ordinal & forwarded exports,
 * LoadLibrary/FreeLibrary refcounting, DllMain & TLS callbacks, per-thread TLS & thread
 * lifecycle, atomic memory operations, LumiaVirtualOs-backed Win32 File I/O, COM/CRT, and
 * honest unsupported-API diagnostics.
 */
class Phase1NativeInfrastructureTest {

    @Test
    fun `wp81 api-set resolver maps combase ucrtbase advapi32 ws2_32 mfplat and kernelbase accurately`() {
        assertEquals("combase", NativeApiSetResolver.canonicalModuleName("api-ms-win-core-com-l1-1-0.dll"))
        assertEquals("combase", NativeApiSetResolver.canonicalModuleName("api-ms-win-core-winrt-l1-1-0.dll"))
        assertEquals("combase", NativeApiSetResolver.canonicalModuleName("api-ms-win-core-winrt-string-l1-1-0.dll"))
        assertEquals("ucrtbase", NativeApiSetResolver.canonicalModuleName("api-ms-win-crt-runtime-l1-1-0.dll"))
        assertEquals("ucrtbase", NativeApiSetResolver.canonicalModuleName("msvcr110_app.dll"))
        assertEquals("advapi32", NativeApiSetResolver.canonicalModuleName("api-ms-win-security-base-l1-2-0.dll"))
        assertEquals("kernelbase", NativeApiSetResolver.canonicalModuleName("api-ms-win-core-synch-l1-2-0.dll"))
        assertEquals("ws2_32", NativeApiSetResolver.canonicalModuleName("ws2_32.dll"))
        assertEquals("mfplat", NativeApiSetResolver.canonicalModuleName("mfplat.dll"))
        assertTrue(NativeApiSetResolver.isHostProvidedModule("api-ms-win-core-com-l1-1-0.dll"))
        assertFalse(NativeApiSetResolver.isHostProvidedModule("CustomVendorEngine.dll"))
    }

    @Test
    fun `builds transitive dependency graph and loads ARM DLLs recursively in dependency order`() {
        val childDll = buildMinimalArmDll(
            imageBase = 0x00410000,
            dllName = "Child.dll",
            exports = listOf(ExportSpec("ChildAdd", 1, 0x1000)),
            // ChildAdd(r0, r1): ADD r0, r0, r1 ; BX lr
            codeWords = intArrayOf(0xE0800001.toInt(), 0xE12FFF1E.toInt()),
        )
        val parentDll = buildMinimalArmDll(
            imageBase = 0x00420000,
            dllName = "Parent.dll",
            imports = listOf(
                ImportSpec("Child.dll", "ChildAdd"),
                ImportSpec("api-ms-win-core-com-l1-1-0.dll", "CoInitializeEx"),
                ImportSpec("MissingVendor.dll", "DoWork"),
            ),
            exports = listOf(ExportSpec("ParentEntry", 1, 0x1000)),
            // ParentEntry: MOV r0, #1 ; BX lr
            codeWords = intArrayOf(0xE3A00001.toInt(), 0xE12FFF1E.toInt()),
        )

        val process = NativeProcess()
        val service = NativeDependencyService(process) { name ->
            when (name.lowercase().removeSuffix(".dll")) {
                "child" -> childDll
                "parent" -> parentDll
                else -> null
            }
        }

        val graph = service.buildDependencyGraph("Parent.dll")
        assertEquals("parent", graph.rootModule)
        assertEquals(listOf("child", "parent"), graph.initializationOrder)
        assertEquals(listOf("MissingVendor.dll"), graph.missingDependencies)
        assertEquals("combase.dll", graph.apiSetMappings["api-ms-win-core-com-l1-1-0.dll"])

        val loadedParent = service.loadLibrary("Parent.dll")
        assertNotNull(loadedParent)
        assertNotNull("Child.dll should be loaded recursively before Parent.dll", process.findModule("Child.dll"))

        // MissingVendor.dll must NOT be silently faked; diagnostic must be recorded
        assertTrue(
            process.diagnostics.snapshot().any {
                it.category == DiagnosticCategory.MISSING_NATIVE_DEPENDENCY &&
                    it.symbol.contains("MissingVendor", ignoreCase = true)
            },
        )

        // Child export is callable via LumiaVirtualOs.interopBridge
        val interop = process.virtualOs.interopBridge.invokeNative(org.lumiax.runtime.NativeInteropCall("Child", "ChildAdd", listOf(17, 25)))
        assertTrue(interop.handled)
        assertEquals(42, interop.returnValue)
    }

    @Test
    fun `applies ARM_MOV32 and THUMB_MOV32 relocations when loaded at non-preferred base`() {
        val originalBase = 0x00400000
        val newBase = 0x00600000
        val targetOriginal = originalBase + 0x1000 // 0x00401000
        val targetRelocated = newBase + 0x1000     // 0x00601000

        // A32 MOVW r0, #0x1000 ; MOVT r0, #0x0040
        val armMovw = encodeArmMov(isTop = false, rd = 0, imm16 = targetOriginal and 0xFFFF)
        val armMovt = encodeArmMov(isTop = true, rd = 0, imm16 = (targetOriginal ushr 16) and 0xFFFF)

        // Thumb-2 MOVW r1, #0x1000 ; MOVT r1, #0x0040 (stored as two 16-bit halfwords each)
        val (thMovwHi, thMovwLo) = encodeThumbMov(isTop = false, rd = 1, imm16 = targetOriginal and 0xFFFF)
        val (thMovtHi, thMovtLo) = encodeThumbMov(isTop = true, rd = 1, imm16 = (targetOriginal ushr 16) and 0xFFFF)

        val imageBytes = buildMinimalArmDll(
            imageBase = originalBase,
            dllName = "RelocTest.dll",
            codeWords = intArrayOf(
                armMovw,
                armMovt,
                (thMovwLo shl 16) or thMovwHi,
                (thMovtLo shl 16) or thMovtHi,
            ),
            relocations = listOf(
                5 to 0x00, // IMAGE_REL_BASED_ARM_MOV32 at offset 0x00
                7 to 0x08, // IMAGE_REL_BASED_THUMB_MOV32 at offset 0x08
            ),
        )

        val memory = PagedGuestMemory()
        val loader = NativeModuleLoader(memory)
        val mod = loader.load(
            imageBytes,
            NativeImportResolver { _, _, _ -> NativeImportTarget("noop") {} },
            preferredBase = newBase,
        )

        val patchedArmMovw = memory.readU32(mod.baseAddress + 0x1000)
        val patchedArmMovt = memory.readU32(mod.baseAddress + 0x1004)
        val decodedArm = decodeArmMov32(patchedArmMovw, patchedArmMovt)
        assertEquals(targetRelocated, decodedArm)

        val pThMovwHi = memory.readU16(mod.baseAddress + 0x1008)
        val pThMovwLo = memory.readU16(mod.baseAddress + 0x100A)
        val pThMovtHi = memory.readU16(mod.baseAddress + 0x100C)
        val pThMovtLo = memory.readU16(mod.baseAddress + 0x100E)
        val decodedThumb = decodeThumbMov32(pThMovwHi, pThMovwLo, pThMovtHi, pThMovtLo)
        assertEquals(targetRelocated, decodedThumb)
    }

    @Test
    fun `parses delay-loaded imports and patches delay IAT with callable thunks`() {
        val dllBytes = buildMinimalArmDll(
            imageBase = 0x00430000,
            dllName = "DelayTest.dll",
            delayImports = listOf(ImportSpec("api-ms-win-core-processthreads-l1-1-2.dll", "GetCurrentProcessId")),
            codeWords = intArrayOf(0xE3A00001.toInt(), 0xE12FFF1E.toInt()),
        )

        val parsed = NativePeImage.parse(dllBytes)
        assertEquals(1, parsed.delayImports.size)
        assertTrue(parsed.delayImports.single().isDelayLoad)
        assertEquals("GetCurrentProcessId", parsed.delayImports.single().name)

        val process = NativeProcess()
        val mod = process.loadModule(dllBytes, moduleName = "DelayTest.dll")
        val delayThunkAddr = process.memory.readU32(mod.baseAddress + parsed.delayImports.single().iatRva)
        assertTrue(delayThunkAddr >= PagedGuestMemory.THUNK_REGION_BASE)
        assertEquals(100, process.callExportOnCurrentThread(delayThunkAddr))
    }

    @Test
    fun `resolves ordinal exports and forwarded exports to guest and host targets`() {
        val providerDll = buildMinimalArmDll(
            imageBase = 0x00440000,
            dllName = "Provider.dll",
            ordinalBase = 5,
            exports = listOf(
                // Ordinal 5: returns 111
                ExportSpec("RealFunc", 5, 0x1000),
                // Ordinal 6 (ordinal-only): returns 222
                ExportSpec(null, 6, 0x1008),
            ),
            codeWords = intArrayOf(
                0xE3A0006F.toInt(), 0xE12FFF1E.toInt(), // MOV r0, #111 ; BX lr
                0xE3A000DE.toInt(), 0xE12FFF1E.toInt(), // MOV r0, #222 ; BX lr
            ),
        )
        val forwarderDll = buildMinimalArmDll(
            imageBase = 0x00450000,
            dllName = "Forwarder.dll",
            exports = listOf(
                ExportSpec("FwdByName", 1, 0, forwarder = "Provider.RealFunc"),
                ExportSpec("FwdByOrd", 2, 0, forwarder = "Provider.#6"),
                ExportSpec("FwdToHost", 3, 0, forwarder = "kernelbase.GetCurrentProcessId"),
            ),
            codeWords = intArrayOf(0xE3A00001.toInt(), 0xE12FFF1E.toInt()),
        )

        val process = NativeProcess()
        val service = NativeDependencyService(process) { name ->
            when (name.lowercase().removeSuffix(".dll")) {
                "provider" -> providerDll
                "forwarder" -> forwarderDll
                else -> null
            }
        }

        val fwdMod = service.loadLibrary("Forwarder.dll")!!
        val byNameAddr = service.getProcAddress(fwdMod.baseAddress, "FwdByName")
        val byOrdAddr = service.getProcAddress(fwdMod.baseAddress, "FwdByOrd")
        val hostAddr = service.getProcAddress(fwdMod.baseAddress, "FwdToHost")

        assertTrue(byNameAddr != 0)
        assertTrue(byOrdAddr != 0)
        assertTrue(hostAddr != 0)

        assertEquals(111, process.callExportOnCurrentThread(byNameAddr))
        assertEquals(222, process.callExportOnCurrentThread(byOrdAddr))
        assertEquals(100, process.callExportOnCurrentThread(hostAddr))

        // Direct ordinal lookup on Provider.dll
        val provMod = process.findModule("Provider.dll")!!
        val directOrd = service.getProcAddressByOrdinal(provMod.baseAddress, 6)
        assertEquals(222, process.callExportOnCurrentThread(directOrd))
    }

    @Test
    fun `executes TLS callbacks before DllMain and refcounts LoadLibrary and FreeLibrary`() {
        // Shared log buffer in guest memory: [count, event0, event1, event2, ...]
        val process = NativeProcess()
        val logAddr = process.memory.virtualAlloc(PagedGuestMemory.PAGE_SIZE)
        assertTrue(logAddr != 0)

        // Helper ARM routine that appends (tag + reason) to logAddr:
        // Args: r0 = hModule, r1 = reason, r2 = reserved
        // Encodes log entry = (tag shl 8) or reason; returns 1
        val tlsCallbackCode = buildLogReasonArmRoutine(logAddr, tag = 0x10)
        val dllMainCode = buildLogReasonArmRoutine(logAddr, tag = 0x20)
        val combinedCode = tlsCallbackCode + dllMainCode
        val dllMainOffset = tlsCallbackCode.size * 4

        val dllBytes = buildMinimalArmDll(
            imageBase = 0x00460000,
            dllName = "Lifecycle.dll",
            entryPointRva = 0x1000 + dllMainOffset,
            tlsCallbackRvas = listOf(0x1000),
            codeWords = combinedCode,
        )

        val service = NativeDependencyService(process) { name ->
            if (name.lowercase().startsWith("lifecycle")) dllBytes else null
        }

        val mod1 = service.loadLibrary("Lifecycle.dll")!!
        assertEquals(2, process.memory.readU32(logAddr))
        // TLS callback (tag 0x10) ran BEFORE DllMain (tag 0x20) with DLL_PROCESS_ATTACH (1)
        assertEquals(0x1001, process.memory.readU32(logAddr + 4))
        assertEquals(0x2001, process.memory.readU32(logAddr + 8))

        // Second LoadLibrary increments refCount without re-running initializers
        val mod2 = service.loadLibrary("Lifecycle.dll")!!
        assertEquals(mod1.baseAddress, mod2.baseAddress)
        assertEquals(2, process.memory.readU32(logAddr))

        // First FreeLibrary decrements refCount to 1 (does not detach or unmap)
        assertTrue(service.freeLibrary(mod1.baseAddress))
        assertEquals(2, process.memory.readU32(logAddr))
        assertNotNull(process.findModule("Lifecycle.dll"))

        // Second FreeLibrary runs TLS + DllMain with DLL_PROCESS_DETACH (0) and unmaps
        assertTrue(service.freeLibrary(mod1.baseAddress))
        assertEquals(4, process.memory.readU32(logAddr))
        assertEquals(0x1000, process.memory.readU32(logAddr + 12))
        assertEquals(0x2000, process.memory.readU32(logAddr + 16))
        assertNull(process.findModule("Lifecycle.dll"))
    }

    @Test
    fun `isolates per-thread TLS slots across concurrent threads and dispatches thread attach detach`() {
        val process = NativeProcess()
        val logAddr = process.memory.virtualAlloc(PagedGuestMemory.PAGE_SIZE)
        val dllMainCode = buildLogReasonArmRoutine(logAddr, tag = 0x30)
        val dllBytes = buildMinimalArmDll(
            imageBase = 0x00470000,
            dllName = "ThreadNotify.dll",
            entryPointRva = 0x1000,
            codeWords = dllMainCode,
        )
        val service = NativeDependencyService(process) { name ->
            if (name.lowercase().startsWith("threadnotify")) dllBytes else null
        }
        assertNotNull(service.loadLibrary("ThreadNotify.dll"))

        val slot = process.tlsAlloc()
        assertTrue(slot >= 0)
        assertEquals(1, process.tlsSet(slot, 999))

        // Worker code: returns r0 * 2 (executes on its own Win32Thread)
        val codeBase = 0x0018_0000
        process.memory.mapRegion(
            codeBase,
            PagedGuestMemory.PAGE_SIZE,
            PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE or PagedGuestMemory.PERM_EXEC,
        )
        process.memory.writeU32(codeBase, 0xE0800000.toInt())     // ADD r0, r0, r0
        process.memory.writeU32(codeBase + 4, 0xE12FFF1E.toInt()) // BX lr

        val (hThread, _) = process.createThread(codeBase, parameter = 21)
        assertEquals(NativeProcess.WAIT_OBJECT_0, process.waitForSingleObject(hThread, 2000L))
        assertEquals(42, process.getExitCodeThread(hThread))
        assertTrue(process.closeHandle(hThread))

        // Main thread's TLS value remained isolated
        assertEquals(999, process.tlsGet(slot))

        // Separate JVM thread sees 0 in the same TLS slot until it writes its own value
        var otherThreadInitial = -1
        var otherThreadAfter = -1
        val t = Thread {
            otherThreadInitial = process.tlsGet(slot)
            process.tlsSet(slot, 777)
            otherThreadAfter = process.tlsGet(slot)
        }
        t.start()
        t.join(2000L)
        assertEquals(0, otherThreadInitial)
        assertEquals(777, otherThreadAfter)
        assertEquals(999, process.tlsGet(slot))
        assertEquals(1, process.tlsFree(slot))

        // Verify DllMain received PROCESS_ATTACH (1), THREAD_ATTACH (2), THREAD_DETACH (3)
        val eventCount = process.memory.readU32(logAddr)
        val events = (0 until eventCount).map { process.memory.readU32(logAddr + 4 + it * 4) }
        assertTrue("Expected PROCESS_ATTACH in $events", 0x3001 in events)
        assertTrue("Expected THREAD_ATTACH in $events", 0x3002 in events)
        assertTrue("Expected THREAD_DETACH in $events", 0x3003 in events)
    }

    @Test
    fun `atomic memory operations perform lock-consistent CAS exchange and bitwise updates`() {
        val memory = PagedGuestMemory()
        val addr = memory.virtualAlloc(PagedGuestMemory.PAGE_SIZE)
        memory.writeU32(addr, 10)

        assertEquals(10, memory.atomicAddU32(addr, 5))
        assertEquals(15, memory.readU32(addr))

        assertEquals(15, memory.atomicCompareExchangeU32(addr, expected = 99, desired = 50))
        assertEquals(15, memory.readU32(addr))
        assertEquals(15, memory.atomicCompareExchangeU32(addr, expected = 15, desired = 50))
        assertEquals(50, memory.readU32(addr))

        assertEquals(50, memory.atomicExchangeU32(addr, 0x0F))
        assertEquals(0x0F, memory.atomicOrU32(addr, 0xF0))
        assertEquals(0xFF, memory.atomicAndU32(addr, 0xAA))
        assertEquals(0xAA, memory.atomicXorU32(addr, 0xFF))
        assertEquals(0x55, memory.readU32(addr))

        memory.writeU64(addr + 8, 0x1122334455667788L)
        assertEquals(
            0x1122334455667788L,
            memory.atomicCompareExchangeU64(addr + 8, 0x1122334455667788L, 0x0102030405060708L),
        )
        assertEquals(0x0102030405060708L, memory.readU64(addr + 8))
    }

    @Test
    fun `win32 file IO persists through LumiaVirtualOs storage and unsupported APIs report honest failure`() {
        val virtualOs = DefaultLumiaVirtualOs()
        val process = NativeProcess(virtualOs = virtualOs)
        val buf = process.memory.virtualAlloc(PagedGuestMemory.PAGE_SIZE)

        val hWrite = process.createVirtualFile("data\\phase1.bin", NativeProcess.GENERIC_WRITE, NativeProcess.CREATE_ALWAYS)
        assertTrue(hWrite != NativeProcess.INVALID_HANDLE_VALUE)

        val payload = "LumiaX-Phase1".toByteArray(Charsets.UTF_8)
        process.memory.writeBytes(buf, payload)
        val (writeOk, written) = process.writeVirtualFile(hWrite, buf, payload.size)
        assertTrue(writeOk)
        assertEquals(payload.size, written)
        assertTrue(process.closeHandle(hWrite))

        // Verify persisted in LumiaVirtualOs.storage
        assertEquals("LumiaX-Phase1", String(virtualOs.storage.readBytes("data/phase1.bin")!!, Charsets.UTF_8))

        val hRead = process.createVirtualFile("data\\phase1.bin", 0x80000000.toInt(), NativeProcess.OPEN_EXISTING)
        assertTrue(hRead != NativeProcess.INVALID_HANDLE_VALUE)
        assertEquals(payload.size, process.virtualFileSize(hRead))
        val readBuf = buf + 128
        val (readOk, readCount) = process.readVirtualFile(hRead, readBuf, 64)
        assertTrue(readOk)
        assertEquals(payload.size, readCount)
        assertEquals("LumiaX-Phase1", String(process.memory.readBytes(readBuf, readCount), Charsets.UTF_8))
        assertTrue(process.closeHandle(hRead))

        // Unsupported Win32 API must NOT pretend to succeed
        val resolver = Win32ImportResolver(process)
        val missingTarget = resolver.resolve("kernelbase.dll", "DefinitelyUnimplementedWin32Api", null)
        process.cpu.registers[0] = 1
        missingTarget.handler(process.cpu)
        assertEquals(NativeProcess.ERROR_CALL_NOT_IMPLEMENTED, process.lastError)
        assertTrue(
            process.diagnostics.snapshot().any {
                it.category == DiagnosticCategory.UNSUPPORTED_OS_SERVICE &&
                    it.symbol.contains("DefinitelyUnimplementedWin32Api")
            },
        )
    }

    // -------------------------------------------------------------------------
    // Minimal ARM PE32/ARMNT test image builders
    // -------------------------------------------------------------------------

    private data class ImportSpec(val dll: String, val name: String)
    private data class ExportSpec(
        val name: String?,
        val ordinal: Int,
        val rva: Int,
        val forwarder: String? = null,
    )

    private fun buildLogReasonArmRoutine(logAddr: Int, tag: Int): IntArray {
        val lo = logAddr and 0xFFFF
        val hi = (logAddr ushr 16) and 0xFFFF
        return intArrayOf(
            encodeArmMov(false, 2, lo),       // MOVW r2, #lo(logAddr)
            encodeArmMov(true, 2, hi),        // MOVT r2, #hi(logAddr)
            0xE5923000.toInt(),               // LDR r3, [r2]        ; count
            0xE2833001.toInt(),               // ADD r3, r3, #1      ; count + 1
            0xE5823000.toInt(),               // STR r3, [r2]        ; store count
            0xE3810C00.toInt() or (tag and 0xFF), // ORR r0, r1, #(tag shl 8)
            0xE7820103.toInt(),               // STR r0, [r2, r3, LSL #2]
            0xE3A00001.toInt(),               // MOV r0, #1          ; return TRUE
            0xE12FFF1E.toInt(),               // BX lr
        )
    }

    private fun encodeArmMov(isTop: Boolean, rd: Int, imm16: Int): Int {
        val base = if (isTop) 0xE3400000.toInt() else 0xE3000000.toInt()
        val imm4 = (imm16 ushr 12) and 0xF
        val imm12 = imm16 and 0xFFF
        return base or (imm4 shl 16) or ((rd and 0xF) shl 12) or imm12
    }

    private fun decodeArmMov32(movw: Int, movt: Int): Int {
        val lo = (((movw ushr 16) and 0xF) shl 12) or (movw and 0xFFF)
        val hi = (((movt ushr 16) and 0xF) shl 12) or (movt and 0xFFF)
        return (hi shl 16) or lo
    }

    private fun encodeThumbMov(isTop: Boolean, rd: Int, imm16: Int): Pair<Int, Int> {
        val i = (imm16 ushr 11) and 1
        val imm4 = (imm16 ushr 12) and 0xF
        val imm3 = (imm16 ushr 8) and 0x7
        val imm8 = imm16 and 0xFF
        val hw1Base = if (isTop) 0xF2C0 else 0xF240
        val hw1 = hw1Base or (i shl 10) or imm4
        val hw2 = (imm3 shl 12) or ((rd and 0xF) shl 8) or imm8
        return hw1 to hw2
    }

    private fun decodeThumbMov32(w1: Int, w2: Int, t1: Int, t2: Int): Int {
        fun dec(h1: Int, h2: Int): Int {
            val imm4 = h1 and 0xF
            val i = (h1 ushr 10) and 1
            val imm3 = (h2 ushr 12) and 0x7
            val imm8 = h2 and 0xFF
            return (imm4 shl 12) or (i shl 11) or (imm3 shl 8) or imm8
        }
        return (dec(t1, t2) shl 16) or dec(w1, w2)
    }

    private fun buildMinimalArmDll(
        imageBase: Int,
        dllName: String,
        entryPointRva: Int = 0x1000,
        ordinalBase: Int = 1,
        imports: List<ImportSpec> = emptyList(),
        delayImports: List<ImportSpec> = emptyList(),
        exports: List<ExportSpec> = emptyList(),
        tlsCallbackRvas: List<Int> = emptyList(),
        relocations: List<Pair<Int, Int>> = emptyList(),
        codeWords: IntArray = intArrayOf(0xE3A00001.toInt(), 0xE12FFF1E.toInt()),
    ): ByteArray {
        val sectionFileOff = 0x400
        val sectionRva = 0x1000
        val sectionSize = 0x1000
        val buf = ByteBuffer.allocate(sectionFileOff + sectionSize).order(ByteOrder.LITTLE_ENDIAN)

        // DOS + PE signature
        buf.put(0, 'M'.code.toByte())
        buf.put(1, 'Z'.code.toByte())
        buf.putInt(0x3C, 0x40)
        buf.putInt(0x40, 0x00004550)

        // COFF
        buf.putShort(0x44, 0x01C4.toShort()) // ARMNT
        buf.putShort(0x46, 1)
        buf.putShort(0x54, 0xE0)
        buf.putShort(0x56, 0x2102.toShort()) // DLL | 32BIT

        // Optional header
        val opt = 0x58
        buf.putShort(opt, 0x10B.toShort())
        buf.putInt(opt + 16, entryPointRva)
        buf.putInt(opt + 28, imageBase)
        buf.putInt(opt + 32, 0x1000)
        buf.putInt(opt + 36, 0x200)
        buf.putInt(opt + 56, 0x2000)
        buf.putInt(opt + 60, sectionFileOff)
        buf.putInt(opt + 92, 16)

        // Section header (.text)
        val sec = 0x138
        ".text".toByteArray(Charsets.US_ASCII).forEachIndexed { i, b -> buf.put(sec + i, b) }
        buf.putInt(sec + 8, sectionSize)
        buf.putInt(sec + 12, sectionRva)
        buf.putInt(sec + 16, sectionSize)
        buf.putInt(sec + 20, sectionFileOff)
        buf.putInt(sec + 36, 0xE0000020.toInt()) // CODE | R | W | X

        var cursor = 0
        fun alloc(size: Int, align: Int = 4): Int {
            cursor = (cursor + align - 1) and (align - 1).inv()
            val off = cursor
            cursor += size
            return off
        }
        fun putCString(text: String): Int {
            val bytes = (text + "\u0000").toByteArray(Charsets.US_ASCII)
            val off = alloc(bytes.size, 1)
            for (i in bytes.indices) buf.put(sectionFileOff + off + i, bytes[i])
            return sectionRva + off
        }
        fun putDir(index: Int, rva: Int, size: Int) {
            buf.putInt(opt + 96 + index * 8, rva)
            buf.putInt(opt + 96 + index * 8 + 4, size)
        }

        // 1. Code at RVA 0x1000
        val codeOff = alloc(codeWords.size * 4, 4)
        for (i in codeWords.indices) {
            buf.putInt(sectionFileOff + codeOff + i * 4, codeWords[i])
        }

        // 2. Normal imports
        if (imports.isNotEmpty()) {
            val grouped = imports.groupBy { it.dll }
            val descOff = alloc((grouped.size + 1) * 20, 4)
            var idx = 0
            for ((dll, syms) in grouped) {
                val dllNameRva = putCString(dll)
                val iltOff = alloc((syms.size + 1) * 4, 4)
                val iatOff = alloc((syms.size + 1) * 4, 4)
                for (sIdx in syms.indices) {
                    val hnOff = alloc(2 + syms[sIdx].name.length + 1, 2)
                    buf.putShort(sectionFileOff + hnOff, 0)
                    val nb = (syms[sIdx].name + "\u0000").toByteArray(Charsets.US_ASCII)
                    for (k in nb.indices) buf.put(sectionFileOff + hnOff + 2 + k, nb[k])
                    val hnRva = sectionRva + hnOff
                    buf.putInt(sectionFileOff + iltOff + sIdx * 4, hnRva)
                    buf.putInt(sectionFileOff + iatOff + sIdx * 4, hnRva)
                }
                val d = sectionFileOff + descOff + idx * 20
                buf.putInt(d + 0, sectionRva + iltOff)
                buf.putInt(d + 12, dllNameRva)
                buf.putInt(d + 16, sectionRva + iatOff)
                idx++
            }
            putDir(1, sectionRva + descOff, (grouped.size + 1) * 20)
        }

        // 3. Delay imports (directory 13, RVA-based attributes=1)
        if (delayImports.isNotEmpty()) {
            val grouped = delayImports.groupBy { it.dll }
            val descOff = alloc((grouped.size + 1) * 32, 4)
            var idx = 0
            for ((dll, syms) in grouped) {
                val dllNameRva = putCString(dll)
                val intOff = alloc((syms.size + 1) * 4, 4)
                val iatOff = alloc((syms.size + 1) * 4, 4)
                for (sIdx in syms.indices) {
                    val hnOff = alloc(2 + syms[sIdx].name.length + 1, 2)
                    buf.putShort(sectionFileOff + hnOff, 0)
                    val nb = (syms[sIdx].name + "\u0000").toByteArray(Charsets.US_ASCII)
                    for (k in nb.indices) buf.put(sectionFileOff + hnOff + 2 + k, nb[k])
                    val hnRva = sectionRva + hnOff
                    buf.putInt(sectionFileOff + intOff + sIdx * 4, hnRva)
                    buf.putInt(sectionFileOff + iatOff + sIdx * 4, hnRva)
                }
                val d = sectionFileOff + descOff + idx * 32
                buf.putInt(d + 0, 1) // grAttrs = dlattrRva
                buf.putInt(d + 4, dllNameRva)
                buf.putInt(d + 12, sectionRva + iatOff)
                buf.putInt(d + 16, sectionRva + intOff)
                idx++
            }
            putDir(13, sectionRva + descOff, (grouped.size + 1) * 32)
        }

        // 4. Exports (directory 0) — forwarder strings placed INSIDE export directory bounds
        if (exports.isNotEmpty()) {
            val maxOrd = exports.maxOf { it.ordinal }
            val numFuncs = maxOrd - ordinalBase + 1
            val named = exports.filter { it.name != null }

            val expDirOff = alloc(40, 4)
            val funcsOff = alloc(numFuncs * 4, 4)
            val namesOff = alloc(named.size * 4, 4)
            val ordsOff = alloc(named.size * 2, 2)
            val dllNameRva = putCString(dllName)

            for (exp in exports) {
                val funcIdx = exp.ordinal - ordinalBase
                val rvaValue = if (exp.forwarder != null) putCString(exp.forwarder) else exp.rva
                buf.putInt(sectionFileOff + funcsOff + funcIdx * 4, rvaValue)
            }
            named.forEachIndexed { nIdx, exp ->
                val nRva = putCString(exp.name!!)
                buf.putInt(sectionFileOff + namesOff + nIdx * 4, nRva)
                buf.putShort(sectionFileOff + ordsOff + nIdx * 2, (exp.ordinal - ordinalBase).toShort())
            }
            val expEndOff = cursor
            val d = sectionFileOff + expDirOff
            buf.putInt(d + 12, dllNameRva)
            buf.putInt(d + 16, ordinalBase)
            buf.putInt(d + 20, numFuncs)
            buf.putInt(d + 24, named.size)
            buf.putInt(d + 28, sectionRva + funcsOff)
            buf.putInt(d + 32, sectionRva + namesOff)
            buf.putInt(d + 36, sectionRva + ordsOff)
            putDir(0, sectionRva + expDirOff, expEndOff - expDirOff)
        }

        // 5. TLS directory (directory 9)
        if (tlsCallbackRvas.isNotEmpty()) {
            val tlsDirOff = alloc(24, 4)
            val cbArrayOff = alloc((tlsCallbackRvas.size + 1) * 4, 4)
            val indexOff = alloc(4, 4)
            for (i in tlsCallbackRvas.indices) {
                buf.putInt(sectionFileOff + cbArrayOff + i * 4, imageBase + tlsCallbackRvas[i])
            }
            buf.putInt(sectionFileOff + cbArrayOff + tlsCallbackRvas.size * 4, 0)
            val d = sectionFileOff + tlsDirOff
            buf.putInt(d + 8, imageBase + sectionRva + indexOff)    // AddressOfIndex (VA)
            buf.putInt(d + 12, imageBase + sectionRva + cbArrayOff) // AddressOfCallBacks (VA)
            putDir(9, sectionRva + tlsDirOff, 24)
        }

        // 6. Base relocations (directory 5)
        if (relocations.isNotEmpty()) {
            val blockSize = 8 + relocations.size * 2
            val relocOff = alloc(blockSize, 4)
            val d = sectionFileOff + relocOff
            buf.putInt(d + 0, sectionRva)
            buf.putInt(d + 4, blockSize)
            relocations.forEachIndexed { idx, (type, offset) ->
                buf.putShort(d + 8 + idx * 2, ((type shl 12) or (offset and 0xFFF)).toShort())
            }
            putDir(5, sectionRva + relocOff, blockSize)
        }

        return buf.array()
    }
}
