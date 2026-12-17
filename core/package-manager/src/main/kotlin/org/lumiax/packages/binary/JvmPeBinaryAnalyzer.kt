package org.lumiax.packages.binary

/**
 * Pure-Kotlin bounds-checked PE/COFF header and ECMA-335 CLI AssemblyRef reader.
 *
 * Mirrors the C++ engine (`pe_scanner` + `assembly_metadata`) so JVM tools and
 * non-ARM64 Android devices can inspect PE headers and referenced assemblies
 * without loading `liblumiax_native`.
 */
object JvmPeBinaryAnalyzer : NativeBinaryAnalyzer {
    private const val IMAGE_FILE_DLL = 0x2000
    private const val COMIMAGE_FLAGS_ILONLY = 0x00000001
    private const val COMIMAGE_FLAGS_32BITREQUIRED = 0x00000002
    private const val METADATA_SIGNATURE = 0x424a5342 // "BSJB"
    private const val CLR_DIRECTORY_INDEX = 14
    private const val LAST_SIZED_TABLE = 0x23
    private const val TABLE_ASSEMBLY_REF = 0x23

    override fun analyze(bytes: ByteArray, path: String): NativeBinaryInfo? {
        if (bytes.size < 0x40 || u16(bytes, 0) != 0x5a4d) return null
        val peOffset = u32Long(bytes, 0x3c)
        if (peOffset < 0 || peOffset + 24 > bytes.size) return null
        val pe = peOffset.toInt()
        if (u32(bytes, pe) != 0x00004550) return null

        val machine = u16(bytes, pe + 4)
        val sectionCount = u16(bytes, pe + 6)
        val optionalSize = u16(bytes, pe + 20)
        val characteristics = u16(bytes, pe + 22)
        val isDll = (characteristics and IMAGE_FILE_DLL) != 0

        val optional = pe + 24
        if (optionalSize < 2 || optional + optionalSize > bytes.size) return null
        val magic = u16(bytes, optional)
        val directoriesBase = when (magic) {
            0x010b -> if (optionalSize >= 96) optional + 96 else return null
            0x020b -> if (optionalSize >= 112) optional + 112 else return null
            else -> return null
        }
        val directoryCount = u32Long(bytes, directoriesBase - 4).coerceAtMost(16L).toInt()
        val sectionTable = optional + optionalSize
        if (sectionTable.toLong() + sectionCount.toLong() * 40L > bytes.size) return null

        val entryPointRva = if (optionalSize >= 20) u32Long(bytes, optional + 16) else 0L
        val sections = ArrayList<PeSection>(sectionCount)
        var hasRsrcSection = false
        var hasCodeSection = false
        for (i in 0 until sectionCount) {
            val base = sectionTable + i * 40
            var nameEnd = base
            while (nameEnd < base + 8 && bytes[nameEnd].toInt() != 0) nameEnd++
            val secName = String(bytes, base, nameEnd - base, Charsets.US_ASCII)
            val virtualSize = u32Long(bytes, base + 8)
            val virtualAddress = u32Long(bytes, base + 12)
            val rawSize = u32Long(bytes, base + 16)
            val rawOffset = u32Long(bytes, base + 20)
            val secChars = u32Long(bytes, base + 36)
            if (secName.equals(".rsrc", ignoreCase = true)) hasRsrcSection = true
            if (secName.equals(".text", ignoreCase = true) || (secChars and 0x20000020L) != 0L) hasCodeSection = true
            sections += PeSection(virtualAddress, virtualSize, rawOffset, rawSize)
        }

        val clrDirOffset = directoriesBase + CLR_DIRECTORY_INDEX * 8
        val hasClrDir = directoryCount > CLR_DIRECTORY_INDEX && clrDirOffset + 8 <= optional + optionalSize && clrDirOffset + 8 <= bytes.size
        val clrRva = if (hasClrDir) u32Long(bytes, clrDirOffset) else 0L
        val clrSize = if (hasClrDir) u32Long(bytes, clrDirOffset + 4) else 0L
        val isManaged = clrRva > 0L && clrSize > 0L
        if (!isManaged) {
            val resourceOnly = isDll && entryPointRva == 0L && sectionCount > 0 && hasRsrcSection && !hasCodeSection
            return NativeBinaryInfo(
                path = path,
                machine = PeMachine.fromMachineType(machine),
                isManaged = false,
                ilOnly = false,
                requires32Bit = false,
                isDll = isDll,
                isResourceOnly = resourceOnly,
            )
        }

        val clrFileOffset = rvaToOffset(sections, bytes.size, clrRva)
        var ilOnly = false
        var requires32Bit = false
        if (clrFileOffset != null && clrFileOffset + 20 <= bytes.size) {
            val corFlags = u32(bytes, clrFileOffset + 16)
            ilOnly = (corFlags and COMIMAGE_FLAGS_ILONLY) != 0
            requires32Bit = (corFlags and COMIMAGE_FLAGS_32BITREQUIRED) != 0
        }

        val (references, problem) = readAssemblyReferences(bytes, sections, clrFileOffset)
        return NativeBinaryInfo(
            path = path,
            machine = PeMachine.fromMachineType(machine),
            isManaged = true,
            ilOnly = ilOnly,
            requires32Bit = requires32Bit,
            isDll = isDll,
            assemblyReferences = references,
            metadataProblem = problem,
        )
    }

    private fun readAssemblyReferences(
        bytes: ByteArray,
        sections: List<PeSection>,
        clrOffset: Int?,
    ): Pair<List<AssemblyReference>, String?> {
        if (clrOffset == null || clrOffset + 24 > bytes.size) {
            return emptyList<AssemblyReference>() to "CLR header is truncated"
        }
        val metadataRva = u32Long(bytes, clrOffset + 8)
        val metadataSize = u32Long(bytes, clrOffset + 12)
        val root = rvaToOffset(sections, bytes.size, metadataRva)
            ?: return emptyList<AssemblyReference>() to "Metadata root RVA is outside the file"
        val maxAvailable = (bytes.size - root).toLong()
        val metadataEnd = root + minOf(metadataSize, maxAvailable).toInt()
        if (metadataEnd - root < 24) {
            return emptyList<AssemblyReference>() to "Metadata root is truncated"
        }
        if (u32(bytes, root) != METADATA_SIGNATURE) {
            return emptyList<AssemblyReference>() to "Metadata root signature is missing"
        }
        val versionLength = u32Long(bytes, root + 12)
        var cursor = root + 16
        if (versionLength < 0 || versionLength > metadataEnd - cursor || metadataEnd - cursor - versionLength.toInt() < 4) {
            return emptyList<AssemblyReference>() to "Metadata root is truncated"
        }
        cursor += versionLength.toInt()
        val streamCount = u16(bytes, cursor + 2)
        cursor += 4

        var tablesOffset = -1L
        var stringsOffset = -1L
        for (i in 0 until streamCount) {
            if (metadataEnd - cursor < 8) return emptyList<AssemblyReference>() to "Stream headers are truncated"
            val offset = u32Long(bytes, cursor)
            cursor += 8
            val nameStart = cursor
            while (cursor < metadataEnd && bytes[cursor].toInt() != 0) cursor++
            if (cursor >= metadataEnd) return emptyList<AssemblyReference>() to "Stream headers are truncated"
            val name = String(bytes, nameStart, cursor - nameStart, Charsets.US_ASCII)
            cursor = (cursor + 4) and -4
            if (name == "#~" || name == "#-") tablesOffset = offset
            else if (name == "#Strings") stringsOffset = offset
        }
        if (tablesOffset < 0) return emptyList<AssemblyReference>() to "The tables stream is missing"
        if (tablesOffset > metadataEnd - root) return emptyList<AssemblyReference>() to "The tables stream lies outside the metadata"

        val tablesStream = root + tablesOffset.toInt()
        if (metadataEnd - tablesStream < 24) return emptyList<AssemblyReference>() to "The tables stream is truncated"
        val heapSizes = bytes[tablesStream + 6].toInt() and 0xff
        val wideStrings = (heapSizes and 0x01) != 0
        val wideGuids = (heapSizes and 0x02) != 0
        val wideBlobs = (heapSizes and 0x04) != 0
        val validLow = u32Long(bytes, tablesStream + 8)
        val validHigh = u32Long(bytes, tablesStream + 12)
        val valid = validLow or (validHigh shl 32)

        val rows = LongArray(64)
        var rowsCursor = tablesStream + 24
        for (t in 0 until 64) {
            if ((valid and (1L shl t)) == 0L) continue
            if (metadataEnd - rowsCursor < 4) return emptyList<AssemblyReference>() to "The tables stream is truncated"
            rows[t] = u32Long(bytes, rowsCursor)
            rowsCursor += 4
        }

        val firstRow = rowsCursor
        val tableOffset = LongArray(LAST_SIZED_TABLE + 1)
        val tableRowSize = IntArray(LAST_SIZED_TABLE + 1)
        var totalRowBytes = 0L
        for (t in 0..LAST_SIZED_TABLE) {
            tableOffset[t] = totalRowBytes
            if (rows[t] == 0L) continue
            val schema = SCHEMAS[t] ?: return emptyList<AssemblyReference>() to "The image contains obsolete metadata tables"
            var rowSize = 0
            for (col in schema) {
                rowSize += columnSize(col, rows, wideStrings, wideGuids, wideBlobs)
            }
            tableRowSize[t] = rowSize
            totalRowBytes += rowSize.toLong() * rows[t]
        }
        if (totalRowBytes > metadataEnd - firstRow) {
            return emptyList<AssemblyReference>() to "The tables stream is shorter than its row counts claim"
        }

        val hasStrings = stringsOffset >= 0
        if (hasStrings && stringsOffset > metadataEnd - root) {
            return emptyList<AssemblyReference>() to "The string heap lies outside the metadata"
        }
        val stringsBase = if (hasStrings) root + stringsOffset.toInt() else 0

        fun readString(index: Long): String? {
            if (index == 0L) return ""
            if (!hasStrings || index >= metadataEnd - stringsBase) return null
            val start = stringsBase + index.toInt()
            var end = start
            while (end < metadataEnd && bytes[end].toInt() != 0) end++
            if (end >= metadataEnd) return null
            return String(bytes, start, end - start, Charsets.UTF_8)
        }

        val refCount = rows[TABLE_ASSEMBLY_REF].toInt()
        val refRowSize = tableRowSize[TABLE_ASSEMBLY_REF]
        val refStart = firstRow + tableOffset[TABLE_ASSEMBLY_REF].toInt()
        val blobSize = if (wideBlobs) 4 else 2
        val strSize = if (wideStrings) 4 else 2
        val references = ArrayList<AssemblyReference>(refCount)
        for (r in 0 until refCount) {
            val pos = refStart + r * refRowSize
            val major = u16(bytes, pos)
            val minor = u16(bytes, pos + 2)
            val build = u16(bytes, pos + 4)
            val rev = u16(bytes, pos + 6)
            val nameOffset = pos + 12 + blobSize
            val nameIndex = if (strSize == 4) u32Long(bytes, nameOffset) else u16(bytes, nameOffset).toLong()
            val name = readString(nameIndex)
                ?: return emptyList<AssemblyReference>() to "An assembly reference points outside the string heap"
            references += AssemblyReference(name = name, version = "$major.$minor.$build.$rev")
        }
        return references to null
    }

    private data class PeSection(val virtualAddress: Long, val virtualSize: Long, val rawOffset: Long, val rawSize: Long)

    private fun rvaToOffset(sections: List<PeSection>, fileSize: Int, rva: Long): Int? {
        if (rva <= 0L) return null
        for (s in sections) {
            val span = if (s.virtualSize > 0L) maxOf(s.virtualSize, s.rawSize) else s.rawSize
            if (rva >= s.virtualAddress && rva - s.virtualAddress < span) {
                val delta = rva - s.virtualAddress
                if (delta >= s.rawSize) return null
                val filePos = s.rawOffset + delta
                return if (filePos in 0 until fileSize.toLong()) filePos.toInt() else null
            }
        }
        return null
    }

    private fun u8(b: ByteArray, o: Int): Int = b[o].toInt() and 0xff
    private fun u16(b: ByteArray, o: Int): Int = u8(b, o) or (u8(b, o + 1) shl 8)
    private fun u32(b: ByteArray, o: Int): Int = u16(b, o) or (u16(b, o + 2) shl 16)
    private fun u32Long(b: ByteArray, o: Int): Long = u32(b, o).toLong() and 0xffffffffL

    private sealed interface Col {
        data class Fixed(val width: Int) : Col
        data object Str : Col
        data object Guid : Col
        data object Blob : Col
        data class Table(val id: Int) : Col
        data class Coded(val tagBits: Int, val tables: IntArray) : Col
    }

    private fun columnSize(col: Col, rows: LongArray, wideStr: Boolean, wideGuid: Boolean, wideBlob: Boolean): Int =
        when (col) {
            is Col.Fixed -> col.width
            Col.Str -> if (wideStr) 4 else 2
            Col.Guid -> if (wideGuid) 4 else 2
            Col.Blob -> if (wideBlob) 4 else 2
            is Col.Table -> if (rows[col.id] > 0xffffL) 4 else 2
            is Col.Coded -> {
                var largest = 0L
                for (t in col.tables) if (t >= 0) largest = maxOf(largest, rows[t])
                if (largest >= (1L shl (16 - col.tagBits))) 4 else 2
            }
        }

    private val F1 = Col.Fixed(1)
    private val F2 = Col.Fixed(2)
    private val F4 = Col.Fixed(4)
    private val STR = Col.Str
    private val GUID = Col.Guid
    private val BLOB = Col.Blob
    private fun tab(id: Int) = Col.Table(id)

    private val TYPE_DEF_OR_REF = Col.Coded(2, intArrayOf(0x02, 0x01, 0x1b))
    private val HAS_CUSTOM_ATTR = Col.Coded(
        5,
        intArrayOf(
            0x06, 0x04, 0x01, 0x02, 0x08, 0x09, 0x0a, 0x00, 0x0e, 0x17, 0x14,
            0x11, 0x1a, 0x1b, 0x20, 0x23, 0x26, 0x27, 0x28, 0x2a, 0x2c, 0x2b,
        ),
    )
    private val MEMBER_REF_PARENT = Col.Coded(3, intArrayOf(0x02, 0x01, 0x1a, 0x06, 0x1b))
    private val CUSTOM_ATTR_TYPE = Col.Coded(3, intArrayOf(-1, -1, 0x06, 0x0a))
    private val RESOLUTION_SCOPE = Col.Coded(2, intArrayOf(0x00, 0x1a, 0x23, 0x01))
    private val HAS_CONSTANT = Col.Coded(2, intArrayOf(0x04, 0x08, 0x17))
    private val HAS_FIELD_MARSHAL = Col.Coded(1, intArrayOf(0x04, 0x08))
    private val HAS_DECL_SECURITY = Col.Coded(2, intArrayOf(0x02, 0x06, 0x20))
    private val HAS_SEMANTICS = Col.Coded(1, intArrayOf(0x14, 0x17))
    private val METHOD_DEF_OR_REF = Col.Coded(1, intArrayOf(0x06, 0x0a))
    private val MEMBER_FORWARDED = Col.Coded(1, intArrayOf(0x04, 0x06))

    private val SCHEMAS: Array<Array<Col>?> = arrayOf(
        arrayOf(F2, STR, GUID, GUID, GUID), // 00 Module
        arrayOf(RESOLUTION_SCOPE, STR, STR), // 01 TypeRef
        arrayOf(F4, STR, STR, TYPE_DEF_OR_REF, tab(0x04), tab(0x06)), // 02 TypeDef
        null, // 03 FieldPtr
        arrayOf(F2, STR, BLOB), // 04 Field
        null, // 05 MethodPtr
        arrayOf(F4, F2, F2, STR, BLOB, tab(0x08)), // 06 MethodDef
        null, // 07 ParamPtr
        arrayOf(F2, F2, STR), // 08 Param
        arrayOf(tab(0x02), TYPE_DEF_OR_REF), // 09 InterfaceImpl
        arrayOf(MEMBER_REF_PARENT, STR, BLOB), // 0A MemberRef
        arrayOf(F1, F1, HAS_CONSTANT, BLOB), // 0B Constant
        arrayOf(HAS_CUSTOM_ATTR, CUSTOM_ATTR_TYPE, BLOB), // 0C CustomAttribute
        arrayOf(HAS_FIELD_MARSHAL, BLOB), // 0D FieldMarshal
        arrayOf(F2, HAS_DECL_SECURITY, BLOB), // 0E DeclSecurity
        arrayOf(F2, F4, tab(0x02)), // 0F ClassLayout
        arrayOf(F4, tab(0x04)), // 10 FieldLayout
        arrayOf(BLOB), // 11 StandAloneSig
        arrayOf(tab(0x02), tab(0x14)), // 12 EventMap
        null, // 13 EventPtr
        arrayOf(F2, STR, TYPE_DEF_OR_REF), // 14 Event
        arrayOf(tab(0x02), tab(0x17)), // 15 PropertyMap
        null, // 16 PropertyPtr
        arrayOf(F2, STR, BLOB), // 17 Property
        arrayOf(F2, tab(0x06), HAS_SEMANTICS), // 18 MethodSemantics
        arrayOf(tab(0x02), METHOD_DEF_OR_REF, METHOD_DEF_OR_REF), // 19 MethodImpl
        arrayOf(STR), // 1A ModuleRef
        arrayOf(BLOB), // 1B TypeSpec
        arrayOf(F2, MEMBER_FORWARDED, STR, tab(0x1a)), // 1C ImplMap
        arrayOf(F4, tab(0x04)), // 1D FieldRVA
        null, // 1E ENCLog
        null, // 1F ENCMap
        arrayOf(F4, F2, F2, F2, F2, F4, BLOB, STR, STR), // 20 Assembly
        arrayOf(F4), // 21 AssemblyProcessor
        arrayOf(F4, F4, F4), // 22 AssemblyOS
        arrayOf(F2, F2, F2, F2, F4, BLOB, STR, STR, BLOB), // 23 AssemblyRef
    )
}
