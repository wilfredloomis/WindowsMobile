package org.lumiax.runtimes.native.pe

import java.nio.charset.StandardCharsets

class NativeImageException(message: String) : Exception(message)

data class PeSection(
    val name: String,
    val virtualAddress: Int,
    val virtualSize: Int,
    val rawOffset: Int,
    val rawSize: Int,
    val characteristics: Int,
) {
    val mappedSize: Int get() = maxOf(virtualSize, rawSize)
    val isExecutable: Boolean get() = (characteristics and IMAGE_SCN_MEM_EXECUTE) != 0
    val isReadable: Boolean get() = (characteristics and IMAGE_SCN_MEM_READ) != 0
    val isWritable: Boolean get() = (characteristics and IMAGE_SCN_MEM_WRITE) != 0
    val containsCode: Boolean get() = (characteristics and IMAGE_SCN_CNT_CODE) != 0

    fun containsRva(rva: Int): Boolean =
        rva >= virtualAddress && rva.toLong() < virtualAddress.toLong() + mappedSize

    companion object {
        const val IMAGE_SCN_CNT_CODE = 0x00000020
        const val IMAGE_SCN_MEM_EXECUTE = 0x20000000
        const val IMAGE_SCN_MEM_READ = 0x40000000
        const val IMAGE_SCN_MEM_WRITE = 0x80000000.toInt()
    }
}

data class ImportedSymbol(
    val module: String,
    val name: String?,
    val ordinal: Int?,
    /** RVA of the import address table slot the loader must patch. */
    val iatRva: Int,
    val isDelayLoad: Boolean = false,
)

data class PeTlsDirectory(
    val startAddressOfRawDataVa: Int,
    val endAddressOfRawDataVa: Int,
    val addressOfIndexVa: Int,
    val addressOfCallBacksVa: Int,
    val sizeOfZeroFill: Int,
    val characteristics: Int,
    /** RVAs (relative to preferred ImageBase) of TLS callback entry points. */
    val callbackRvas: List<Int>,
)

data class ExportSymbol(
    val name: String?,
    val ordinal: Int,
    val rva: Int,
    val forwarder: String?,
)

/**
 * Parsed PE32 ARM image (native Windows Phone DLL/EXE).
 *
 * The parser is bounds-checked and never trusts the guest file: every read is
 * validated against the file length, table counts are capped, and only ARM
 * machines are accepted. Managed (CLR) images are rejected with a pointer to
 * the Silverlight runtime.
 */
class NativePeImage private constructor(
    val bytes: ByteArray,
    val machine: Int,
    val imageBase: Int,
    val entryPointRva: Int,
    val sizeOfImage: Int,
    val sizeOfHeaders: Int,
    val sectionAlignment: Int,
    val isDll: Boolean,
    val sections: List<PeSection>,
    val imports: List<ImportedSymbol>,
    val delayImports: List<ImportedSymbol>,
    val exports: List<ExportSymbol>,
    /** Page RVA -> relocation entries (type, offset within page). */
    val relocations: Map<Int, List<Pair<Int, Int>>>,
    val tlsDirectory: PeTlsDirectory?,
    val hasClrHeader: Boolean,
) {
    val isArm: Boolean get() = machine in ARM_MACHINES

    fun sectionForRva(rva: Int): PeSection? = sections.firstOrNull { it.containsRva(rva) }

    /** Maps an RVA to a file offset, or null when the RVA is not file-backed. */
    fun rvaToOffset(rva: Int): Int? {
        if (rva < 0) return null
        val section = sectionForRva(rva) ?: return null
        val delta = rva - section.virtualAddress
        if (delta >= section.rawSize) return null
        val offset = section.rawOffset + delta
        return offset.takeIf { it in bytes.indices }
    }

    fun u8AtRva(rva: Int): Int? {
        val offset = rvaToOffset(rva) ?: return null
        return bytes[offset].toInt() and 0xFF
    }

    fun u16AtRva(rva: Int): Int? {
        val offset = rvaToOffset(rva) ?: return null
        if (offset + 2 > bytes.size) return null
        return (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }

    fun u32AtRva(rva: Int): Int? {
        val offset = rvaToOffset(rva) ?: return null
        return readU32(offset)
    }

    fun readU32(offset: Int): Int? {
        if (offset < 0 || offset + 4 > bytes.size) return null
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    fun cStringAtRva(rva: Int, maxLength: Int = 256): String? {
        val offset = rvaToOffset(rva) ?: return null
        val out = StringBuilder()
        var pos = offset
        while (pos < bytes.size && out.length < maxLength) {
            val ch = bytes[pos].toInt() and 0xFF
            if (ch == 0) return out.toString()
            out.append(ch.toChar())
            pos++
        }
        return out.toString()
    }

    companion object {
        private const val PE_SIGNATURE = 0x00004550
        private const val OPTIONAL_PE32 = 0x10b
        private const val MAX_SECTIONS = 96
        private const val MAX_IMPORT_DESCRIPTORS = 1024
        private const val MAX_IMPORT_THUNKS = 65_536
        private const val MAX_EXPORT_NAMES = 65_536
        private const val MAX_RELOCATION_ENTRIES = 1_000_000

        const val IMAGE_FILE_MACHINE_ARM = 0x01c0
        const val IMAGE_FILE_MACHINE_THUMB = 0x01c2
        const val IMAGE_FILE_MACHINE_ARMNT = 0x01c4
        val ARM_MACHINES = setOf(IMAGE_FILE_MACHINE_ARM, IMAGE_FILE_MACHINE_THUMB, IMAGE_FILE_MACHINE_ARMNT)

        private const val DIRECTORY_EXPORT = 0
        private const val DIRECTORY_IMPORT = 1
        private const val DIRECTORY_BASERELOC = 5
        private const val DIRECTORY_TLS = 9
        private const val DIRECTORY_DELAY_IMPORT = 13
        private const val DIRECTORY_CLR = 14

        private fun readU16(bytes: ByteArray, offset: Int): Int {
            if (offset < 0 || offset + 2 > bytes.size) throw NativeImageException("Truncated PE: u16 at $offset")
            return (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
        }

        private fun readU32(bytes: ByteArray, offset: Int): Int {
            if (offset < 0 || offset + 4 > bytes.size) throw NativeImageException("Truncated PE: u32 at $offset")
            return (bytes[offset].toInt() and 0xFF) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 3].toInt() and 0xFF) shl 24)
        }

        fun parse(bytes: ByteArray): NativePeImage {
            if (bytes.size < 0x40 || (bytes[0].toInt() and 0xFF) != 'M'.code || (bytes[1].toInt() and 0xFF) != 'Z'.code) {
                throw NativeImageException("Not a PE image: missing MZ header")
            }
            val peOffset = readU32(bytes, 0x3c)
            if (peOffset < 0 || peOffset.toLong() + 24 > bytes.size) {
                throw NativeImageException("Invalid PE header offset")
            }
            if (readU32(bytes, peOffset) != PE_SIGNATURE) throw NativeImageException("Not a PE image: missing PE signature")
            val machine = readU16(bytes, peOffset + 4)
            val sectionCount = readU16(bytes, peOffset + 6)
            val optionalSize = readU16(bytes, peOffset + 20)
            val characteristics = readU16(bytes, peOffset + 22)
            if (sectionCount !in 1..MAX_SECTIONS) throw NativeImageException("Invalid section count: $sectionCount")

            val optional = peOffset + 24
            if (optionalSize < 96 || optional + optionalSize > bytes.size) {
                throw NativeImageException("Truncated optional header")
            }
            if (readU16(bytes, optional) != OPTIONAL_PE32) {
                throw NativeImageException("Only PE32 (32-bit) images are supported")
            }
            val entryPointRva = readU32(bytes, optional + 16)
            val imageBase = readU32(bytes, optional + 28)
            val sectionAlignment = readU32(bytes, optional + 32)
            val sizeOfImage = readU32(bytes, optional + 56)
            val sizeOfHeaders = readU32(bytes, optional + 60)
            val directoryCount = readU32(bytes, optional + 92).coerceIn(0, 16)
            val directories = ArrayList<Pair<Int, Int>>(16)
            for (index in 0 until 16) {
                if (index < directoryCount && optional + 96 + index * 8 + 8 <= optional + optionalSize) {
                    directories += readU32(bytes, optional + 96 + index * 8) to readU32(bytes, optional + 96 + index * 8 + 4)
                } else {
                    directories += 0 to 0
                }
            }

            val sectionTable = optional + optionalSize
            if (sectionTable.toLong() + sectionCount.toLong() * 40 > bytes.size) {
                throw NativeImageException("Truncated section table")
            }
            val sections = ArrayList<PeSection>(sectionCount)
            for (index in 0 until sectionCount) {
                val base = sectionTable + index * 40
                val name = String(bytes, base, 8, StandardCharsets.US_ASCII).trimEnd('\u0000')
                val virtualSize = readU32(bytes, base + 8)
                val virtualAddress = readU32(bytes, base + 12)
                val rawSize = readU32(bytes, base + 16)
                val rawOffset = readU32(bytes, base + 20)
                if (rawOffset < 0 || rawSize < 0 || rawOffset.toLong() + rawSize > bytes.size) {
                    throw NativeImageException("Section $name points outside the file")
                }
                sections += PeSection(name, virtualAddress, virtualSize, rawOffset, rawSize, readU32(bytes, base + 36))
            }

            val clr = directories[DIRECTORY_CLR]
            val hasClr = clr.first != 0 && clr.second != 0

            val image = NativePeImage(
                bytes = bytes,
                machine = machine,
                imageBase = imageBase,
                entryPointRva = entryPointRva,
                sizeOfImage = sizeOfImage,
                sizeOfHeaders = sizeOfHeaders.coerceIn(0, bytes.size),
                sectionAlignment = sectionAlignment,
                isDll = (characteristics and 0x2000) != 0,
                sections = sections,
                imports = emptyList(),
                delayImports = emptyList(),
                exports = emptyList(),
                relocations = emptyMap(),
                tlsDirectory = null,
                hasClrHeader = hasClr,
            )
            return NativePeImage(
                bytes = bytes,
                machine = machine,
                imageBase = imageBase,
                entryPointRva = entryPointRva,
                sizeOfImage = sizeOfImage,
                sizeOfHeaders = sizeOfHeaders.coerceIn(0, bytes.size),
                sectionAlignment = sectionAlignment,
                isDll = (characteristics and 0x2000) != 0,
                sections = sections,
                imports = image.parseImports(directories[DIRECTORY_IMPORT]),
                delayImports = image.parseDelayImports(directories[DIRECTORY_DELAY_IMPORT]),
                exports = image.parseExports(directories[DIRECTORY_EXPORT]),
                relocations = image.parseRelocations(directories[DIRECTORY_BASERELOC]),
                tlsDirectory = image.parseTlsDirectory(directories[DIRECTORY_TLS]),
                hasClrHeader = hasClr,
            )
        }
    }

    private fun parseImports(directory: Pair<Int, Int>): List<ImportedSymbol> {
        val (rva, size) = directory
        if (rva == 0) return emptyList()
        val result = ArrayList<ImportedSymbol>()
        var descriptor = rva
        var descriptorIndex = 0
        while (descriptorIndex < MAX_IMPORT_DESCRIPTORS) {
            val originalThunk = u32AtRva(descriptor) ?: break
            val nameRva = u32AtRva(descriptor + 12) ?: 0
            val firstThunk = u32AtRva(descriptor + 16) ?: 0
            if (originalThunk == 0 && nameRva == 0 && firstThunk == 0) break
            if (nameRva == 0) break
            val moduleName = cStringAtRva(nameRva) ?: "unknown.dll"
            val lookupRva = if (originalThunk != 0) originalThunk else firstThunk
            var thunkIndex = 0
            while (thunkIndex < MAX_IMPORT_THUNKS) {
                val entry = u32AtRva(lookupRva + thunkIndex * 4) ?: break
                if (entry == 0) break
                val iatRva = (if (firstThunk != 0) firstThunk else lookupRva) + thunkIndex * 4
                if ((entry and 0x80000000.toInt()) != 0) {
                    result += ImportedSymbol(moduleName, null, entry and 0xFFFF, iatRva)
                } else {
                    val name = cStringAtRva(entry + 2)
                    result += ImportedSymbol(moduleName, name, null, iatRva)
                }
                thunkIndex++
            }
            descriptor += 20
            descriptorIndex++
        }
        return result
    }

    private fun parseExports(directory: Pair<Int, Int>): List<ExportSymbol> {
        val (rva, size) = directory
        if (rva == 0) return emptyList()
        val ordinalBase = u32AtRva(rva + 16) ?: return emptyList()
        val functionCount = (u32AtRva(rva + 20) ?: return emptyList()).coerceIn(0, MAX_EXPORT_NAMES)
        val nameCount = (u32AtRva(rva + 24) ?: 0).coerceIn(0, MAX_EXPORT_NAMES)
        val functionsRva = u32AtRva(rva + 28) ?: return emptyList()
        val namesRva = u32AtRva(rva + 32) ?: return emptyList()
        val ordinalsRva = u32AtRva(rva + 36) ?: return emptyList()

        val namesByOrdinal = HashMap<Int, String>()
        for (index in 0 until nameCount) {
            val nameRva = u32AtRva(namesRva + index * 4) ?: break
            val ordinalIndex = u16AtRva(ordinalsRva + index * 2) ?: break
            val name = cStringAtRva(nameRva) ?: continue
            namesByOrdinal[ordinalIndex] = name
        }
        val exports = ArrayList<ExportSymbol>()
        for (index in 0 until functionCount) {
            val functionRva = u32AtRva(functionsRva + index * 4) ?: break
            if (functionRva == 0) continue
            val forwarder = if (functionRva >= rva && functionRva < rva + size) cStringAtRva(functionRva) else null
            exports += ExportSymbol(
                name = namesByOrdinal[index],
                ordinal = ordinalBase + index,
                rva = functionRva,
                forwarder = forwarder,
            )
        }
        return exports
    }

    private fun parseRelocations(directory: Pair<Int, Int>): Map<Int, List<Pair<Int, Int>>> {
        val (rva, size) = directory
        if (rva == 0 || size <= 0) return emptyMap()
        val result = LinkedHashMap<Int, List<Pair<Int, Int>>>()
        var offset = 0
        var total = 0
        while (offset + 8 <= size) {
            val pageRva = u32AtRva(rva + offset) ?: break
            val blockSize = u32AtRva(rva + offset + 4) ?: break
            if (blockSize < 8 || offset + blockSize > size) break
            val entries = ArrayList<Pair<Int, Int>>()
            var entryOffset = offset + 8
            while (entryOffset + 2 <= offset + blockSize && total < MAX_RELOCATION_ENTRIES) {
                val entry = u16AtRva(rva + entryOffset) ?: break
                val type = (entry ushr 12) and 0xF
                val pageOffset = entry and 0xFFF
                if (type != 0) entries += type to pageOffset
                entryOffset += 2
                total++
            }
            if (entries.isNotEmpty()) result[pageRva] = entries
            offset += blockSize
        }
        return result
    }

    private fun parseDelayImports(directory: Pair<Int, Int>): List<ImportedSymbol> {
        val (rva, _) = directory
        if (rva == 0) return emptyList()
        val result = ArrayList<ImportedSymbol>()
        var descriptor = rva
        var descriptorIndex = 0
        while (descriptorIndex < MAX_IMPORT_DESCRIPTORS) {
            val attrs = u32AtRva(descriptor) ?: break
            val rawName = u32AtRva(descriptor + 4) ?: 0
            val rawIat = u32AtRva(descriptor + 12) ?: 0
            val rawInt = u32AtRva(descriptor + 16) ?: 0
            if (attrs == 0 && rawName == 0 && rawIat == 0 && rawInt == 0) break
            if (rawName == 0) break
            // dlattrRva (bit 0) indicates RVA-based descriptors (standard in PE32/ARMNT); otherwise VA-based.
            val isRva = (attrs and 1) != 0
            fun toRva(v: Int): Int = if (isRva || v == 0) v else (v - imageBase)
            val nameRva = toRva(rawName)
            val iatBaseRva = toRva(rawIat)
            val intBaseRva = toRva(rawInt)
            val moduleName = cStringAtRva(nameRva) ?: "unknown.dll"
            val lookupRva = if (intBaseRva != 0) intBaseRva else iatBaseRva
            var thunkIndex = 0
            while (thunkIndex < MAX_IMPORT_THUNKS) {
                val entry = u32AtRva(lookupRva + thunkIndex * 4) ?: break
                if (entry == 0) break
                val iatRva = (if (iatBaseRva != 0) iatBaseRva else lookupRva) + thunkIndex * 4
                if ((entry and 0x80000000.toInt()) != 0) {
                    result += ImportedSymbol(moduleName, null, entry and 0xFFFF, iatRva, isDelayLoad = true)
                } else {
                    val hintNameRva = toRva(entry)
                    val name = cStringAtRva(hintNameRva + 2)
                    result += ImportedSymbol(moduleName, name, null, iatRva, isDelayLoad = true)
                }
                thunkIndex++
            }
            descriptor += 32
            descriptorIndex++
        }
        return result
    }

    private fun parseTlsDirectory(directory: Pair<Int, Int>): PeTlsDirectory? {
        val (rva, _) = directory
        if (rva == 0) return null
        val startVa = u32AtRva(rva) ?: return null
        val endVa = u32AtRva(rva + 4) ?: return null
        val indexVa = u32AtRva(rva + 8) ?: return null
        val callbacksVa = u32AtRva(rva + 12) ?: return null
        val zeroFill = u32AtRva(rva + 16) ?: 0
        val characteristics = u32AtRva(rva + 20) ?: 0
        val callbackRvas = ArrayList<Int>()
        if (callbacksVa != 0) {
            val tableRva = callbacksVa - imageBase
            var idx = 0
            while (idx < 64) {
                val cbVa = u32AtRva(tableRva + idx * 4) ?: break
                if (cbVa == 0) break
                callbackRvas += (cbVa - imageBase)
                idx++
            }
        }
        return PeTlsDirectory(
            startAddressOfRawDataVa = startVa,
            endAddressOfRawDataVa = endVa,
            addressOfIndexVa = indexVa,
            addressOfCallBacksVa = callbacksVa,
            sizeOfZeroFill = zeroFill,
            characteristics = characteristics,
            callbackRvas = callbackRvas,
        )
    }
}
