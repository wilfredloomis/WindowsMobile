package org.lumiax.runtimes.native.pe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.emulator.memory.PagedGuestMemory
import org.lumiax.runtimes.native.NativeProcess

class NativeLoaderTest {
    @Test
    fun `parses ARM PE imports exports and relocations`() {
        val image = NativePeImage.parse(TestArmPe.image())
        assertEquals(0x01c4, image.machine)
        assertTrue(image.isArm)
        assertEquals(TestArmPe.IMAGE_BASE, image.imageBase)
        assertEquals(TestArmPe.ENTRY_RVA, image.entryPointRva)
        assertTrue(image.isDll)
        assertEquals(1, image.imports.size)
        val imported = image.imports.single()
        assertEquals(TestArmPe.IMPORT_MODULE, imported.module)
        assertEquals(TestArmPe.IMPORT_NAME, imported.name)
        assertEquals(TestArmPe.IAT_RVA, imported.iatRva)
        val exported = image.exports.single()
        assertEquals(TestArmPe.EXPORT_NAME, exported.name)
        assertEquals(1, exported.ordinal)
        assertEquals(TestArmPe.EXPORT_RVA, exported.rva)
        assertEquals(listOf(3 to 0x40), image.relocations[TestArmPe.RELOC_PAGE])
    }

    @Test
    fun `loads image maps sections patches IAT and resolves exports`() {
        val memory = PagedGuestMemory()
        val loader = NativeModuleLoader(memory)
        val resolved = ArrayList<String>()
        val module = loader.load(
            TestArmPe.image(),
            NativeImportResolver { module, name, _ ->
                resolved += "$module!$name"
                NativeImportTarget("$module!$name") { cpu -> cpu.registers[0] = 42 }
            },
        )

        assertEquals(TestArmPe.IMAGE_BASE, module.baseAddress)
        assertEquals(0x401000, module.entryPoint)
        assertEquals(0x401000, module.exportAddress(TestArmPe.EXPORT_NAME))
        val thunk = memory.readU32(module.baseAddress + TestArmPe.IAT_RVA)
        assertEquals(PagedGuestMemory.THUNK_REGION_BASE, thunk)
        assertEquals(0xEF000000.toInt(), memory.readU32(thunk))
        assertEquals(listOf("TEST.dll!TestFunc"), resolved)
        assertEquals(0xE3A00005.toInt(), memory.readU32(0x401000, requireExec = true))
    }

    @Test
    fun `relocates image when loaded at a different base`() {
        val memory = PagedGuestMemory()
        val loader = NativeModuleLoader(memory)
        val module = loader.load(
            TestArmPe.image(),
            NativeImportResolver { _, _, _ -> NativeImportTarget("x") { } },
            preferredBase = 0x500000,
        )

        assertEquals(0x500000, module.baseAddress)
        assertEquals(0x501000, memory.readU32(0x500000 + TestArmPe.RELOC_RVA))
    }

    @Test
    fun `process dispatches import thunk and exits`() {
        val process = NativeProcess()
        val module = process.loadModule(
            TestArmPe.image(),
            NativeImportResolver { _, _, _ ->
                NativeImportTarget("TestFunc") { cpu ->
                    cpu.registers[0] = cpu.registers[0] + 100
                }
            },
            moduleName = "TEST.dll",
        )
        val thunk = process.memory.readU32(module.baseAddress + TestArmPe.IAT_RVA)

        val snippet = 0x30000000
        process.memory.mapRegion(
            snippet,
            0x1000,
            PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE or PagedGuestMemory.PERM_EXEC,
        )
        // movw/movt r12, thunk ; mov r0, #7 ; blx r12 ; pop {lr} ; bx lr
        // (movw/movt because the thunk region is far outside BL's ±32 MB range)
        val low = thunk and 0xFFFF
        val high = (thunk ushr 16) and 0xFFFF
        val movw = 0xE300C000.toInt() or (((low ushr 12) and 0xF) shl 16) or (low and 0xFFF)
        val movt = 0xE340C000.toInt() or (((high ushr 12) and 0xF) shl 16) or (high and 0xFFF)
        process.memory.writeU32(snippet + 0, 0xE92D4000.toInt()) // push {lr}
        process.memory.writeU32(snippet + 4, movw)
        process.memory.writeU32(snippet + 8, movt)
        process.memory.writeU32(snippet + 12, 0xE3A00007.toInt()) // mov r0, #7
        process.memory.writeU32(snippet + 16, 0xE12FFF3C.toInt()) // blx r12
        process.memory.writeU32(snippet + 20, 0xE8BD4000.toInt()) // pop {lr}
        process.memory.writeU32(snippet + 24, 0xE12FFF1E.toInt()) // bx lr

        process.cpu.reset(snippet, PagedGuestMemory.DEFAULT_STACK_TOP)
        process.cpu.registers[14] = NativeProcess.EXIT_THUNK_ADDRESS
        process.run(100)

        assertTrue(process.isFinished)
        assertEquals(107, process.cpu.registers[0])
    }
}
