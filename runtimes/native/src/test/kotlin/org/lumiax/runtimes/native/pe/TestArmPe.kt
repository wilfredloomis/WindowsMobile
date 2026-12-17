package org.lumiax.runtimes.native.pe

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Builds a minimal ARM PE32 DLL: one .text section, one import and one export. */
internal object TestArmPe {
    const val IMAGE_BASE = 0x00400000
    const val ENTRY_RVA = 0x1000
    const val EXPORT_RVA = 0x1000
    const val EXPORT_NAME = "ExportedFunc"
    const val IMPORT_MODULE = "TEST.dll"
    const val IMPORT_NAME = "TestFunc"
    const val IAT_RVA = 0x1150
    const val RELOC_RVA = 0x1040
    const val RELOC_PAGE = 0x1000

    fun image(): ByteArray {
        val buffer = ByteBuffer.allocate(0x800).order(ByteOrder.LITTLE_ENDIAN)

        // DOS stub
        buffer.put(0, 'M'.code.toByte())
        buffer.put(1, 'Z'.code.toByte())
        buffer.putInt(0x3c, 0x40)
        buffer.putInt(0x40, 0x00004550) // "PE\0\0"

        // COFF header
        buffer.putShort(0x44, 0x01c4.toShort()) // IMAGE_FILE_MACHINE_ARMNT
        buffer.putShort(0x46, 1) // NumberOfSections
        buffer.putShort(0x54, 0xe0) // SizeOfOptionalHeader
        buffer.putShort(0x56, 0x2102.toShort()) // DLL | 32BIT_MACHINE

        // Optional header (PE32)
        val opt = 0x58
        buffer.putShort(opt, 0x10b.toShort())
        buffer.putInt(opt + 16, ENTRY_RVA)
        buffer.putInt(opt + 28, IMAGE_BASE)
        buffer.putInt(opt + 32, 0x1000) // SectionAlignment
        buffer.putInt(opt + 36, 0x200) // FileAlignment
        buffer.putInt(opt + 56, 0x2000) // SizeOfImage
        buffer.putInt(opt + 60, 0x400) // SizeOfHeaders
        buffer.putInt(opt + 92, 16) // NumberOfRvaAndSizes

        // Data directories: export, import, base relocations
        putDirectory(buffer, opt + 96, 0, 0x1200, 0x100)
        putDirectory(buffer, opt + 96, 1, 0x1100, 0x28)
        putDirectory(buffer, opt + 96, 5, 0x1300, 0x0C)

        // Section header
        val sec = 0x138
        val name = ".text".toByteArray(Charsets.US_ASCII)
        for (i in name.indices) buffer.put(sec + i, name[i])
        buffer.putInt(sec + 8, 0x400) // VirtualSize
        buffer.putInt(sec + 12, 0x1000) // VirtualAddress
        buffer.putInt(sec + 16, 0x400) // SizeOfRawData
        buffer.putInt(sec + 20, 0x400) // PointerToRawData
        buffer.putInt(sec + 36, 0x60000020) // CODE | EXECUTE | READ

        // Section contents at file offset 0x400.
        fun put(base: Int, delta: Int, value: Int) = buffer.putInt(base + delta, value)

        // Code at RVA 0x1000: mov r0, #5 ; bx lr
        put(0x400, 0x00, 0xE3A00005.toInt())
        put(0x400, 0x04, 0xE12FFF1E.toInt())
        // Relocation target: an absolute pointer to the code.
        put(0x400, 0x40, IMAGE_BASE + EXPORT_RVA)

        // Import descriptor at RVA 0x1100
        put(0x400, 0x100, 0x1140) // OriginalFirstThunk
        put(0x400, 0x104, 0) // TimeDateStamp
        put(0x400, 0x108, 0) // ForwarderChain
        put(0x400, 0x10c, 0x1130) // Name
        put(0x400, 0x110, 0x1150) // FirstThunk (IAT)

        // Module name, import lookup table, IAT, hint/name
        "TEST.dll\u0000".toByteArray(Charsets.US_ASCII).forEachIndexed { i, b -> buffer.put(0x400 + 0x130 + i, b) }
        put(0x400, 0x140, 0x1180)
        put(0x400, 0x144, 0)
        put(0x400, 0x150, 0x1180)
        put(0x400, 0x154, 0)
        buffer.putShort(0x400 + 0x180, 0)
        "TestFunc\u0000".toByteArray(Charsets.US_ASCII).forEachIndexed { i, b -> buffer.put(0x400 + 0x182 + i, b) }

        // Export directory at RVA 0x1200
        val exp = 0x400 + 0x200
        buffer.putInt(exp + 12, 0x1230) // Name RVA
        buffer.putInt(exp + 16, 1) // Ordinal base
        buffer.putInt(exp + 20, 1) // NumberOfFunctions
        buffer.putInt(exp + 24, 1) // NumberOfNames
        buffer.putInt(exp + 28, 0x1240) // AddressOfFunctions
        buffer.putInt(exp + 32, 0x1250) // AddressOfNames
        buffer.putInt(exp + 36, 0x1260) // AddressOfNameOrdinals
        "TEST.dll\u0000".toByteArray(Charsets.US_ASCII).forEachIndexed { i, b -> buffer.put(0x400 + 0x230 + i, b) }
        put(0x400, 0x240, EXPORT_RVA)
        put(0x400, 0x250, 0x1270)
        buffer.putShort(0x400 + 0x260, 0)
        (EXPORT_NAME + "\u0000").toByteArray(Charsets.US_ASCII).forEachIndexed { i, b -> buffer.put(0x400 + 0x270 + i, b) }

        // Base relocation block at RVA 0x1300: HIGHLOW at page 0x1000 offset 0x40
        put(0x400, 0x300, RELOC_PAGE)
        put(0x400, 0x304, 12)
        buffer.putShort(0x400 + 0x308, 0x3040)

        return buffer.array()
    }

    private fun putDirectory(buffer: ByteBuffer, directoriesBase: Int, index: Int, rva: Int, size: Int) {
        buffer.putInt(directoriesBase + index * 8, rva)
        buffer.putInt(directoriesBase + index * 8 + 4, size)
    }
}
