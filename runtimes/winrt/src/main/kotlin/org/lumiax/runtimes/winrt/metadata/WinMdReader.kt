package org.lumiax.runtimes.winrt.metadata

import org.lumiax.runtimes.winrt.abi.WinRtGuid
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/** Classification of a WinRT metadata type definition in a `.winmd` file. */
enum class WinMdTypeKind {
    RUNTIME_CLASS,
    INTERFACE,
    DELEGATE,
    STRUCT,
    ENUM,
}

/** Parsed activation, static, or composable factory attribute on a WinRT runtime class. */
data class WinMdActivationAttribute(
    val kind: Kind,
    val factoryInterfaceName: String? = null,
    val version: Long = 0L,
    val compositionType: Int = 0,
) {
    enum class Kind {
        DIRECT_ACTIVATABLE,
        FACTORY_ACTIVATABLE,
        STATIC_FACTORY,
        COMPOSABLE_FACTORY,
    }
}

data class WinMdMethod(
    val name: String,
    val flags: Int,
    val rva: Int,
    val signatureBlob: ByteArray,
    val parameters: List<String>,
)

data class WinMdField(
    val name: String,
    val flags: Int,
    val constantValue: Any? = null,
)

data class WinMdInterfaceImpl(
    val interfaceName: String,
    val isDefault: Boolean = false,
)

data class WinMdTypeDef(
    val namespace: String,
    val name: String,
    val kind: WinMdTypeKind,
    val flags: Int,
    val baseTypeName: String?,
    val guid: WinRtGuid?,
    val version: Long?,
    val exclusiveTo: String?,
    val threadingModel: Int?,
    val marshalingType: Int?,
    val genericParams: List<String>,
    val interfaces: List<WinMdInterfaceImpl>,
    val methods: List<WinMdMethod>,
    val fields: List<WinMdField>,
    val activationAttributes: List<WinMdActivationAttribute>,
) {
    val fullName: String get() = if (namespace.isEmpty()) name else "$namespace.$name"
    val isWindowsRuntime: Boolean get() = (flags and 0x00004000) != 0
    val isPublic: Boolean get() = (flags and 0x00000007) == 0x00000001
    val isSealed: Boolean get() = (flags and 0x00000100) != 0
    val defaultInterfaceName: String? get() = interfaces.firstOrNull { it.isDefault }?.interfaceName ?: interfaces.firstOrNull()?.interfaceName
}

data class WinMdMetadata(
    val moduleName: String,
    val assemblyName: String,
    val versionString: String,
    val types: List<WinMdTypeDef>,
    val referencedAssemblies: List<String>,
) {
    val typesByName: Map<String, WinMdTypeDef> = types.associateBy { it.fullName }
    val typesByGuid: Map<WinRtGuid, WinMdTypeDef> = types.mapNotNull { t -> t.guid?.let { it to t } }.toMap()

    fun findType(fullName: String): WinMdTypeDef? = typesByName[fullName]
    fun findByGuid(guid: WinRtGuid): WinMdTypeDef? = typesByGuid[guid]
    fun runtimeClasses(): List<WinMdTypeDef> = types.filter { it.kind == WinMdTypeKind.RUNTIME_CLASS }
    fun interfaces(): List<WinMdTypeDef> = types.filter { it.kind == WinMdTypeKind.INTERFACE }
    fun delegates(): List<WinMdTypeDef> = types.filter { it.kind == WinMdTypeKind.DELEGATE }
    fun structs(): List<WinMdTypeDef> = types.filter { it.kind == WinMdTypeKind.STRUCT }
    fun enums(): List<WinMdTypeDef> = types.filter { it.kind == WinMdTypeKind.ENUM }
}

/**
 * Aggregates one or more parsed `.winmd` files into a unified type and IID catalog.
 */
class WinMdCatalog {
    private val loadedModules = ArrayList<WinMdMetadata>()
    private val byName = LinkedHashMap<String, WinMdTypeDef>()
    private val byGuid = LinkedHashMap<WinRtGuid, WinMdTypeDef>()

    fun addWinMd(bytes: ByteArray): WinMdMetadata {
        val md = WinMdReader.read(bytes)
        addMetadata(md)
        return md
    }

    fun addMetadata(metadata: WinMdMetadata) {
        loadedModules += metadata
        for (t in metadata.types) {
            byName[t.fullName] = t
            t.guid?.let { byGuid[it] = t }
        }
    }

    fun findType(fullName: String): WinMdTypeDef? = byName[fullName]
    fun findByGuid(guid: WinRtGuid): WinMdTypeDef? = byGuid[guid]
    fun allTypes(): List<WinMdTypeDef> = byName.values.toList()
    fun modules(): List<WinMdMetadata> = loadedModules.toList()
}

/**
 * Genuine ECMA-335 `.winmd` (Windows Metadata) reader.
 *
 * Parses PE32/PE32+ sections, CLR Runtime Header (Data Directory 14), `BSJB` metadata root,
 * `#~`/`#-` compressed tables, `#Strings`, `#Blob`, and `#GUID` heaps, resolving WinRT
 * runtime classes, interfaces, delegates, structs, enums, and WinRT custom attributes
 * (`GuidAttribute`, `ActivatableAttribute`, `StaticAttribute`, `ComposableAttribute`,
 * `DefaultAttribute`, `ExclusiveToAttribute`, `VersionAttribute`, `ThreadingAttribute`,
 * `MarshalingBehaviorAttribute`).
 */
object WinMdReader {
    private const val MAGIC_MZ = 0x5A4D
    private const val MAGIC_PE = 0x00004550
    private const val MAGIC_BSJB = 0x424A5342

    // ECMA-335 table IDs
    private const val TBL_MODULE = 0x00
    private const val TBL_TYPE_REF = 0x01
    private const val TBL_TYPE_DEF = 0x02
    private const val TBL_FIELD = 0x04
    private const val TBL_METHOD_DEF = 0x06
    private const val TBL_PARAM = 0x08
    private const val TBL_INTERFACE_IMPL = 0x09
    private const val TBL_MEMBER_REF = 0x0A
    private const val TBL_CONSTANT = 0x0B
    private const val TBL_CUSTOM_ATTRIBUTE = 0x0C
    private const val TBL_TYPE_SPEC = 0x1B
    private const val TBL_ASSEMBLY = 0x20
    private const val TBL_ASSEMBLY_REF = 0x23
    private const val TBL_GENERIC_PARAM = 0x2A

    private data class Section(val virtualAddress: Int, val virtualSize: Int, val rawOffset: Int, val rawSize: Int)
    private data class StreamSlice(val offset: Int, val size: Int)

    fun read(bytes: ByteArray): WinMdMetadata {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(bytes.size >= 0x40 && (buf.getShort(0).toInt() and 0xFFFF) == MAGIC_MZ) {
            "Not a valid PE/WinMD image (missing MZ header)"
        }
        val peOff = buf.getInt(0x3C)
        require(peOff in 0..(bytes.size - 24) && buf.getInt(peOff) == MAGIC_PE) {
            "Not a valid PE/WinMD image (missing PE signature)"
        }

        val numSections = buf.getShort(peOff + 6).toInt() and 0xFFFF
        val optSize = buf.getShort(peOff + 20).toInt() and 0xFFFF
        val optOff = peOff + 24
        val optMagic = buf.getShort(optOff).toInt() and 0xFFFF
        val isPe32Plus = optMagic == 0x20B
        require(optMagic == 0x10B || isPe32Plus) { "Unsupported PE optional header magic: 0x${optMagic.toString(16)}" }

        val dataDirOff = optOff + if (isPe32Plus) 112 else 96
        val numDirs = buf.getInt(dataDirOff - 4)
        require(numDirs > 14) { "PE image has no CLR Runtime Header directory (index 14)" }
        val cliRva = buf.getInt(dataDirOff + 14 * 8)
        require(cliRva != 0) { "PE image is not a CLR/WinMD metadata file (CLR RVA is 0)" }

        val secStart = optOff + optSize
        val sections = ArrayList<Section>(numSections)
        for (i in 0 until numSections) {
            val s = secStart + i * 40
            sections += Section(
                virtualAddress = buf.getInt(s + 12),
                virtualSize = buf.getInt(s + 8),
                rawOffset = buf.getInt(s + 20),
                rawSize = buf.getInt(s + 16),
            )
        }

        fun rvaToOff(rva: Int): Int {
            for (sec in sections) {
                val span = maxOf(sec.virtualSize, sec.rawSize)
                if (rva >= sec.virtualAddress && rva < sec.virtualAddress + span) {
                    return sec.rawOffset + (rva - sec.virtualAddress)
                }
            }
            if (rva in bytes.indices) return rva
            throw IllegalArgumentException("RVA 0x${rva.toString(16)} outside PE sections")
        }

        // COR20 header: offset +8 is MetaData RVA, +12 is MetaData Size
        val cliOff = rvaToOff(cliRva)
        val mdRva = buf.getInt(cliOff + 8)
        require(mdRva != 0) { "CLR header has no metadata root RVA" }
        val mdOff = rvaToOff(mdRva)
        require(buf.getInt(mdOff) == MAGIC_BSJB) { "Invalid CLR metadata signature (expected BSJB)" }

        val verLen = buf.getInt(mdOff + 12)
        val versionString = readAscii(bytes, mdOff + 16, verLen).trimEnd('\u0000')
        val paddedVerLen = (verLen + 3) and 3.inv()
        val flagsAndStreamsOff = mdOff + 16 + paddedVerLen
        val streamCount = buf.getShort(flagsAndStreamsOff + 2).toInt() and 0xFFFF

        val streams = LinkedHashMap<String, StreamSlice>()
        var cursor = flagsAndStreamsOff + 4
        for (i in 0 until streamCount) {
            val sOff = buf.getInt(cursor)
            val sSize = buf.getInt(cursor + 4)
            cursor += 8
            val nameStart = cursor
            while (cursor < bytes.size && bytes[cursor].toInt() != 0) cursor++
            val sName = String(bytes, nameStart, cursor - nameStart, StandardCharsets.US_ASCII)
            cursor++ // null terminator
            cursor = (cursor + 3) and 3.inv()
            streams[sName] = StreamSlice(mdOff + sOff, sSize)
        }

        val tablesStream = streams["#~"] ?: streams["#-"]
            ?: throw IllegalArgumentException("WinMD metadata missing #~ or #- tables stream")
        val stringsStream = streams["#Strings"] ?: StreamSlice(0, 0)
        val blobStream = streams["#Blob"] ?: StreamSlice(0, 0)

        return parseTables(bytes, buf, tablesStream, stringsStream, blobStream, versionString)
    }

    private fun parseTables(
        bytes: ByteArray,
        buf: ByteBuffer,
        tables: StreamSlice,
        strings: StreamSlice,
        blobs: StreamSlice,
        versionString: String,
    ): WinMdMetadata {
        val tOff = tables.offset
        val heapSizes = bytes[tOff + 6].toInt() and 0xFF
        val stringIdxSize = if ((heapSizes and 0x01) != 0) 4 else 2
        val guidIdxSize = if ((heapSizes and 0x02) != 0) 4 else 2
        val blobIdxSize = if ((heapSizes and 0x04) != 0) 4 else 2

        val validMask = buf.getLong(tOff + 8)
        val rowCounts = IntArray(64)
        var pos = tOff + 24
        for (tbl in 0 until 64) {
            if (((validMask ushr tbl) and 1L) != 0L) {
                rowCounts[tbl] = buf.getInt(pos)
                pos += 4
            }
        }

        fun idxSize(tableId: Int): Int = if (rowCounts[tableId] >= 0x10000) 4 else 2
        fun codedSize(tagBits: Int, vararg tableIds: Int): Int {
            val maxRows = tableIds.maxOfOrNull { if (it < rowCounts.size) rowCounts[it] else 0 } ?: 0
            val threshold = 1 shl (16 - tagBits)
            return if (maxRows >= threshold) 4 else 2
        }

        val typeDefOrRefSize = codedSize(2, TBL_TYPE_DEF, TBL_TYPE_REF, TBL_TYPE_SPEC)
        val resolutionScopeSize = codedSize(2, TBL_MODULE, 0x1A, TBL_ASSEMBLY_REF, TBL_TYPE_REF)
        val hasConstantSize = codedSize(2, TBL_FIELD, TBL_PARAM, 0x17)
        val hasCustomAttrSize = codedSize(
            5,
            TBL_METHOD_DEF, TBL_FIELD, TBL_TYPE_REF, TBL_TYPE_DEF, TBL_PARAM,
            TBL_INTERFACE_IMPL, TBL_MEMBER_REF, TBL_MODULE, 0x0E, 0x17, 0x14, 0x11,
            0x1A, TBL_TYPE_SPEC, TBL_ASSEMBLY, TBL_ASSEMBLY_REF, 0x26, 0x27, 0x28, TBL_GENERIC_PARAM,
        )
        val customAttrTypeSize = codedSize(3, TBL_METHOD_DEF, TBL_MEMBER_REF)
        val memberRefParentSize = codedSize(3, TBL_TYPE_DEF, TBL_TYPE_REF, 0x1A, TBL_METHOD_DEF, TBL_TYPE_SPEC)
        val typeOrMethodDefSize = codedSize(1, TBL_TYPE_DEF, TBL_METHOD_DEF)

        fun rowSize(tbl: Int): Int = when (tbl) {
            TBL_MODULE -> 2 + stringIdxSize + guidIdxSize * 3
            TBL_TYPE_REF -> resolutionScopeSize + stringIdxSize * 2
            TBL_TYPE_DEF -> 4 + stringIdxSize * 2 + typeDefOrRefSize + idxSize(TBL_FIELD) + idxSize(TBL_METHOD_DEF)
            0x03 -> idxSize(TBL_FIELD)
            TBL_FIELD -> 2 + stringIdxSize + blobIdxSize
            0x05 -> idxSize(TBL_METHOD_DEF)
            TBL_METHOD_DEF -> 4 + 2 + 2 + stringIdxSize + blobIdxSize + idxSize(TBL_PARAM)
            0x07 -> idxSize(TBL_PARAM)
            TBL_PARAM -> 2 + 2 + stringIdxSize
            TBL_INTERFACE_IMPL -> idxSize(TBL_TYPE_DEF) + typeDefOrRefSize
            TBL_MEMBER_REF -> memberRefParentSize + stringIdxSize + blobIdxSize
            TBL_CONSTANT -> 2 + hasConstantSize + blobIdxSize
            TBL_CUSTOM_ATTRIBUTE -> hasCustomAttrSize + customAttrTypeSize + blobIdxSize
            0x0D -> 4 + idxSize(TBL_FIELD)
            0x0E -> 2 + codedSize(2, TBL_TYPE_DEF, TBL_METHOD_DEF, TBL_ASSEMBLY) + blobIdxSize
            0x0F -> 2 + 4 + idxSize(TBL_TYPE_DEF)
            0x10 -> 4 + idxSize(TBL_FIELD)
            0x11 -> blobIdxSize
            0x12 -> idxSize(TBL_TYPE_DEF) + idxSize(0x14)
            0x13 -> idxSize(0x14)
            0x14 -> 2 + stringIdxSize + typeDefOrRefSize
            0x15 -> idxSize(TBL_TYPE_DEF) + idxSize(0x17)
            0x16 -> idxSize(0x17)
            0x17 -> 2 + stringIdxSize + blobIdxSize
            0x18 -> 2 + idxSize(TBL_METHOD_DEF) + codedSize(1, 0x14, 0x17)
            0x19 -> idxSize(TBL_TYPE_DEF) + codedSize(1, TBL_METHOD_DEF, TBL_MEMBER_REF) * 2
            0x1A -> stringIdxSize
            TBL_TYPE_SPEC -> blobIdxSize
            0x1C -> 2 + codedSize(1, TBL_FIELD, TBL_METHOD_DEF) + stringIdxSize + idxSize(0x1A)
            0x1D -> 4 + idxSize(TBL_FIELD)
            TBL_ASSEMBLY -> 4 + 2 * 4 + 4 + blobIdxSize + stringIdxSize * 2
            0x21 -> 4
            0x22 -> 4 * 3
            TBL_ASSEMBLY_REF -> 2 * 4 + 4 + blobIdxSize + stringIdxSize * 2 + blobIdxSize
            0x24 -> 4 + idxSize(TBL_ASSEMBLY_REF)
            0x25 -> 4 * 3 + idxSize(TBL_ASSEMBLY_REF)
            0x26 -> 4 + stringIdxSize + blobIdxSize
            0x27 -> 4 + 4 + stringIdxSize * 2 + codedSize(2, 0x26, TBL_ASSEMBLY_REF, 0x27)
            0x28 -> 4 + 4 + stringIdxSize + codedSize(2, 0x26, TBL_ASSEMBLY_REF, 0x27)
            0x29 -> idxSize(TBL_TYPE_DEF) * 2
            TBL_GENERIC_PARAM -> 2 + 2 + typeOrMethodDefSize + stringIdxSize
            0x2B -> codedSize(1, TBL_METHOD_DEF, TBL_MEMBER_REF) + blobIdxSize
            0x2C -> idxSize(TBL_GENERIC_PARAM) + typeDefOrRefSize
            else -> 0
        }

        val tableOffsets = IntArray(64)
        for (tbl in 0 until 64) {
            if (rowCounts[tbl] > 0) {
                tableOffsets[tbl] = pos
                pos += rowCounts[tbl] * rowSize(tbl)
            }
        }

        fun readUInt(off: Int, size: Int): Int =
            if (size == 4) buf.getInt(off) else (buf.getShort(off).toInt() and 0xFFFF)

        fun readString(idx: Int): String {
            if (idx <= 0 || strings.size <= 0) return ""
            val start = strings.offset + idx
            if (start !in bytes.indices) return ""
            var end = start
            while (end < bytes.size && bytes[end].toInt() != 0) end++
            return String(bytes, start, end - start, StandardCharsets.UTF_8)
        }

        fun readBlob(idx: Int): ByteArray {
            if (idx <= 0 || blobs.size <= 0) return ByteArray(0)
            var p = blobs.offset + idx
            if (p !in bytes.indices) return ByteArray(0)
            val b0 = bytes[p].toInt() and 0xFF
            val len = when {
                (b0 and 0x80) == 0 -> { p += 1; b0 }
                (b0 and 0xC0) == 0x80 -> { val l = ((b0 and 0x3F) shl 8) or (bytes[p + 1].toInt() and 0xFF); p += 2; l }
                else -> {
                    val l = ((b0 and 0x1F) shl 24) or
                        ((bytes[p + 1].toInt() and 0xFF) shl 16) or
                        ((bytes[p + 2].toInt() and 0xFF) shl 8) or
                        (bytes[p + 3].toInt() and 0xFF)
                    p += 4
                    l
                }
            }
            if (len <= 0 || p + len > bytes.size) return ByteArray(0)
            return bytes.copyOfRange(p, p + len)
        }

        // Read Module & Assembly names
        val moduleName = if (rowCounts[TBL_MODULE] > 0) {
            readString(readUInt(tableOffsets[TBL_MODULE] + 2, stringIdxSize))
        } else ""
        val assemblyName = if (rowCounts[TBL_ASSEMBLY] > 0) {
            readString(readUInt(tableOffsets[TBL_ASSEMBLY] + 16 + blobIdxSize, stringIdxSize))
        } else moduleName.removeSuffix(".winmd")

        val referencedAssemblies = ArrayList<String>()
        val asmRefRowSize = rowSize(TBL_ASSEMBLY_REF)
        for (i in 0 until rowCounts[TBL_ASSEMBLY_REF]) {
            val r = tableOffsets[TBL_ASSEMBLY_REF] + i * asmRefRowSize
            referencedAssemblies += readString(readUInt(r + 12 + blobIdxSize, stringIdxSize))
        }

        // Read TypeRef names (1-based)
        val typeRefNames = Array(rowCounts[TBL_TYPE_REF] + 1) { "" }
        val trRowSize = rowSize(TBL_TYPE_REF)
        for (i in 1..rowCounts[TBL_TYPE_REF]) {
            val r = tableOffsets[TBL_TYPE_REF] + (i - 1) * trRowSize
            val name = readString(readUInt(r + resolutionScopeSize, stringIdxSize))
            val ns = readString(readUInt(r + resolutionScopeSize + stringIdxSize, stringIdxSize))
            typeRefNames[i] = if (ns.isEmpty()) name else "$ns.$name"
        }

        // Read TypeDef raw headers (1-based)
        data class RawTypeDef(
            val flags: Int,
            val name: String,
            val namespace: String,
            val extendsCoded: Int,
            val fieldStart: Int,
            val methodStart: Int,
        )
        val rawTypes = ArrayList<RawTypeDef>(rowCounts[TBL_TYPE_DEF])
        val tdRowSize = rowSize(TBL_TYPE_DEF)
        for (i in 0 until rowCounts[TBL_TYPE_DEF]) {
            val r = tableOffsets[TBL_TYPE_DEF] + i * tdRowSize
            var c = r
            val flags = buf.getInt(c); c += 4
            val name = readString(readUInt(c, stringIdxSize)); c += stringIdxSize
            val ns = readString(readUInt(c, stringIdxSize)); c += stringIdxSize
            val ext = readUInt(c, typeDefOrRefSize); c += typeDefOrRefSize
            val fStart = readUInt(c, idxSize(TBL_FIELD)); c += idxSize(TBL_FIELD)
            val mStart = readUInt(c, idxSize(TBL_METHOD_DEF))
            rawTypes += RawTypeDef(flags, name, ns, ext, fStart, mStart)
        }

        fun resolveTypeDefOrRef(coded: Int): String? {
            if (coded == 0) return null
            val tag = coded and 0x3
            val idx = coded ushr 2
            return when (tag) {
                0 -> rawTypes.getOrNull(idx - 1)?.let { if (it.namespace.isEmpty()) it.name else "${it.namespace}.${it.name}" }
                1 -> typeRefNames.getOrNull(idx)?.takeIf { it.isNotEmpty() }
                2 -> "TypeSpec#$idx"
                else -> null
            }
        }

        // Read Params (1-based)
        val paramNames = Array(rowCounts[TBL_PARAM] + 1) { "" }
        val paramRowSize = rowSize(TBL_PARAM)
        for (i in 1..rowCounts[TBL_PARAM]) {
            val r = tableOffsets[TBL_PARAM] + (i - 1) * paramRowSize
            paramNames[i] = readString(readUInt(r + 4, stringIdxSize))
        }

        // Read Constants keyed by (tableId, rowIndex)
        val constantsByField = HashMap<Int, Any?>()
        val constRowSize = rowSize(TBL_CONSTANT)
        for (i in 0 until rowCounts[TBL_CONSTANT]) {
            val r = tableOffsets[TBL_CONSTANT] + i * constRowSize
            val elemType = bytes[r].toInt() and 0xFF
            val parentCoded = readUInt(r + 2, hasConstantSize)
            val blob = readBlob(readUInt(r + 2 + hasConstantSize, blobIdxSize))
            if ((parentCoded and 0x3) == 0) { // Field
                val fieldIdx = parentCoded ushr 2
                constantsByField[fieldIdx] = decodeConstant(elemType, blob)
            }
        }

        // Read Fields (1-based)
        val rawFields = ArrayList<WinMdField>(rowCounts[TBL_FIELD])
        val fieldRowSize = rowSize(TBL_FIELD)
        for (i in 1..rowCounts[TBL_FIELD]) {
            val r = tableOffsets[TBL_FIELD] + (i - 1) * fieldRowSize
            val flags = buf.getShort(r).toInt() and 0xFFFF
            val name = readString(readUInt(r + 2, stringIdxSize))
            rawFields += WinMdField(name = name, flags = flags, constantValue = constantsByField[i])
        }

        // Read Methods (1-based)
        data class RawMethod(val rva: Int, val flags: Int, val name: String, val sig: ByteArray, val paramStart: Int)
        val rawMethods = ArrayList<RawMethod>(rowCounts[TBL_METHOD_DEF])
        val mRowSize = rowSize(TBL_METHOD_DEF)
        for (i in 0 until rowCounts[TBL_METHOD_DEF]) {
            val r = tableOffsets[TBL_METHOD_DEF] + i * mRowSize
            var c = r
            val rva = buf.getInt(c); c += 4
            c += 2 // implFlags
            val flags = buf.getShort(c).toInt() and 0xFFFF; c += 2
            val name = readString(readUInt(c, stringIdxSize)); c += stringIdxSize
            val sig = readBlob(readUInt(c, blobIdxSize)); c += blobIdxSize
            val pStart = readUInt(c, idxSize(TBL_PARAM))
            rawMethods += RawMethod(rva, flags, name, sig, pStart)
        }

        // Read MemberRef (1-based) to resolve CustomAttribute constructor parent types
        val memberRefParentType = Array(rowCounts[TBL_MEMBER_REF] + 1) { "" }
        val mrRowSize = rowSize(TBL_MEMBER_REF)
        for (i in 1..rowCounts[TBL_MEMBER_REF]) {
            val r = tableOffsets[TBL_MEMBER_REF] + (i - 1) * mrRowSize
            val parentCoded = readUInt(r, memberRefParentSize)
            val tag = parentCoded and 0x7
            val idx = parentCoded ushr 3
            memberRefParentType[i] = when (tag) {
                0 -> rawTypes.getOrNull(idx - 1)?.let { if (it.namespace.isEmpty()) it.name else "${it.namespace}.${it.name}" } ?: ""
                1 -> typeRefNames.getOrNull(idx) ?: ""
                else -> ""
            }
        }

        // Map MethodDef -> owning TypeDef name (for CustomAttribute Type = MethodDef)
        val methodOwnerType = Array(rowCounts[TBL_METHOD_DEF] + 1) { "" }
        for (tdIdx in rawTypes.indices) {
            val start = rawTypes[tdIdx].methodStart
            val end = if (tdIdx + 1 < rawTypes.size) rawTypes[tdIdx + 1].methodStart else rowCounts[TBL_METHOD_DEF] + 1
            val ownerName = rawTypes[tdIdx].let { if (it.namespace.isEmpty()) it.name else "${it.namespace}.${it.name}" }
            for (m in start until end) {
                if (m in methodOwnerType.indices) methodOwnerType[m] = ownerName
            }
        }

        // Read InterfaceImpl (1-based)
        data class RawIfaceImpl(val classIdx: Int, val interfaceName: String)
        val ifaceImpls = ArrayList<RawIfaceImpl>(rowCounts[TBL_INTERFACE_IMPL])
        val iiRowSize = rowSize(TBL_INTERFACE_IMPL)
        for (i in 0 until rowCounts[TBL_INTERFACE_IMPL]) {
            val r = tableOffsets[TBL_INTERFACE_IMPL] + i * iiRowSize
            val clsIdx = readUInt(r, idxSize(TBL_TYPE_DEF))
            val ifCoded = readUInt(r + idxSize(TBL_TYPE_DEF), typeDefOrRefSize)
            val ifName = resolveTypeDefOrRef(ifCoded) ?: ""
            ifaceImpls += RawIfaceImpl(clsIdx, ifName)
        }

        // Read GenericParam
        val genericParamsByTypeDef = HashMap<Int, MutableList<String>>()
        val gpRowSize = rowSize(TBL_GENERIC_PARAM)
        for (i in 0 until rowCounts[TBL_GENERIC_PARAM]) {
            val r = tableOffsets[TBL_GENERIC_PARAM] + i * gpRowSize
            val ownerCoded = readUInt(r + 4, typeOrMethodDefSize)
            val name = readString(readUInt(r + 4 + typeOrMethodDefSize, stringIdxSize))
            if ((ownerCoded and 1) == 0) { // TypeDef
                val tdIdx = ownerCoded ushr 1
                genericParamsByTypeDef.getOrPut(tdIdx) { ArrayList() }.add(name)
            }
        }

        // Read CustomAttributes for TypeDef (tag 3) and InterfaceImpl (tag 5)
        data class RawAttr(val attrTypeName: String, val blob: ByteArray)
        val typeDefAttrs = HashMap<Int, MutableList<RawAttr>>()
        val defaultInterfaceImpls = HashSet<Int>()
        val caRowSize = rowSize(TBL_CUSTOM_ATTRIBUTE)
        for (i in 0 until rowCounts[TBL_CUSTOM_ATTRIBUTE]) {
            val r = tableOffsets[TBL_CUSTOM_ATTRIBUTE] + i * caRowSize
            val parentCoded = readUInt(r, hasCustomAttrSize)
            val typeCoded = readUInt(r + hasCustomAttrSize, customAttrTypeSize)
            val blob = readBlob(readUInt(r + hasCustomAttrSize + customAttrTypeSize, blobIdxSize))

            val attrTypeName = when (typeCoded and 0x7) {
                2 -> methodOwnerType.getOrNull(typeCoded ushr 3) ?: ""
                3 -> memberRefParentType.getOrNull(typeCoded ushr 3) ?: ""
                else -> ""
            }
            val parentTag = parentCoded and 0x1F
            val parentIdx = parentCoded ushr 5
            when (parentTag) {
                3 -> typeDefAttrs.getOrPut(parentIdx) { ArrayList() }.add(RawAttr(attrTypeName, blob))
                5 -> if (attrTypeName == "Windows.Foundation.Metadata.DefaultAttribute") {
                    defaultInterfaceImpls += parentIdx
                }
            }
        }

        // Build final WinMdTypeDef list
        val resultTypes = ArrayList<WinMdTypeDef>()
        for (i in rawTypes.indices) {
            val tdIdx = i + 1
            val raw = rawTypes[i]
            if (raw.name == "<Module>") continue

            val baseName = resolveTypeDefOrRef(raw.extendsCoded)
            val kind = classifyType(raw.flags, baseName)

            val fStart = raw.fieldStart
            val fEnd = if (i + 1 < rawTypes.size) rawTypes[i + 1].fieldStart else rowCounts[TBL_FIELD] + 1
            val fields = (fStart until fEnd).mapNotNull { idx -> rawFields.getOrNull(idx - 1) }

            val mStart = raw.methodStart
            val mEnd = if (i + 1 < rawTypes.size) rawTypes[i + 1].methodStart else rowCounts[TBL_METHOD_DEF] + 1
            val methods = (mStart until mEnd).mapNotNull { mIdx ->
                val rm = rawMethods.getOrNull(mIdx - 1) ?: return@mapNotNull null
                val pEnd = if (mIdx < rawMethods.size) rawMethods[mIdx].paramStart else rowCounts[TBL_PARAM] + 1
                val pNames = (rm.paramStart until pEnd).mapNotNull { pi -> paramNames.getOrNull(pi)?.takeIf { it.isNotEmpty() } }
                WinMdMethod(rm.name, rm.flags, rm.rva, rm.sig, pNames)
            }

            val interfaces = ArrayList<WinMdInterfaceImpl>()
            for (ii in ifaceImpls.indices) {
                if (ifaceImpls[ii].classIdx == tdIdx) {
                    interfaces += WinMdInterfaceImpl(
                        interfaceName = ifaceImpls[ii].interfaceName,
                        isDefault = (ii + 1) in defaultInterfaceImpls,
                    )
                }
            }

            var guid: WinRtGuid? = null
            var version: Long? = null
            var exclusiveTo: String? = null
            var threadingModel: Int? = null
            var marshalingType: Int? = null
            val activationAttrs = ArrayList<WinMdActivationAttribute>()

            for (attr in typeDefAttrs[tdIdx].orEmpty()) {
                when (attr.attrTypeName) {
                    "Windows.Foundation.Metadata.GuidAttribute" -> {
                        parseGuidAttr(attr.blob)?.let { guid = it }
                    }
                    "Windows.Foundation.Metadata.VersionAttribute" -> {
                        parseUInt32Attr(attr.blob)?.let { version = it }
                    }
                    "Windows.Foundation.Metadata.ExclusiveToAttribute" -> {
                        parseSerStringAttr(attr.blob)?.let { exclusiveTo = it }
                    }
                    "Windows.Foundation.Metadata.ThreadingAttribute" -> {
                        parseInt32Attr(attr.blob)?.let { threadingModel = it }
                    }
                    "Windows.Foundation.Metadata.MarshalingBehaviorAttribute" -> {
                        parseInt32Attr(attr.blob)?.let { marshalingType = it }
                    }
                    "Windows.Foundation.Metadata.ActivatableAttribute" -> {
                        parseActivatableAttr(attr.blob)?.let { activationAttrs += it }
                    }
                    "Windows.Foundation.Metadata.StaticAttribute" -> {
                        parseFactoryAttr(attr.blob, WinMdActivationAttribute.Kind.STATIC_FACTORY)?.let { activationAttrs += it }
                    }
                    "Windows.Foundation.Metadata.ComposableAttribute" -> {
                        parseComposableAttr(attr.blob)?.let { activationAttrs += it }
                    }
                }
            }

            resultTypes += WinMdTypeDef(
                namespace = raw.namespace,
                name = raw.name,
                kind = kind,
                flags = raw.flags,
                baseTypeName = baseName,
                guid = guid,
                version = version,
                exclusiveTo = exclusiveTo,
                threadingModel = threadingModel,
                marshalingType = marshalingType,
                genericParams = genericParamsByTypeDef[tdIdx].orEmpty(),
                interfaces = interfaces,
                methods = methods,
                fields = fields,
                activationAttributes = activationAttrs,
            )
        }

        return WinMdMetadata(
            moduleName = moduleName,
            assemblyName = assemblyName,
            versionString = versionString,
            types = resultTypes,
            referencedAssemblies = referencedAssemblies,
        )
    }

    private fun classifyType(flags: Int, baseTypeName: String?): WinMdTypeKind {
        if ((flags and 0x00000020) != 0) return WinMdTypeKind.INTERFACE
        return when (baseTypeName) {
            "System.Enum" -> WinMdTypeKind.ENUM
            "System.ValueType" -> WinMdTypeKind.STRUCT
            "System.MulticastDelegate", "System.Delegate" -> WinMdTypeKind.DELEGATE
            else -> WinMdTypeKind.RUNTIME_CLASS
        }
    }

    private fun decodeConstant(elemType: Int, blob: ByteArray): Any? {
        if (blob.isEmpty()) return null
        val bb = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
        return when (elemType) {
            0x02 -> blob[0].toInt() != 0 // BOOLEAN
            0x04 -> blob[0].toInt() // I1
            0x05 -> blob[0].toInt() and 0xFF // U1
            0x06 -> if (blob.size >= 2) bb.getShort(0).toInt() else null // I2
            0x07 -> if (blob.size >= 2) bb.getShort(0).toInt() and 0xFFFF else null // U2
            0x08 -> if (blob.size >= 4) bb.getInt(0) else null // I4
            0x09 -> if (blob.size >= 4) bb.getInt(0).toLong() and 0xFFFFFFFFL else null // U4
            0x0A -> if (blob.size >= 8) bb.getLong(0) else null // I8
            0x0E -> String(blob, StandardCharsets.UTF_16LE) // STRING
            else -> null
        }
    }

    // CustomAttribute blobs start with 2-byte prolog 0x0001
    private fun hasProlog(blob: ByteArray): Boolean =
        blob.size >= 2 && blob[0].toInt() == 1 && blob[1].toInt() == 0

    private fun parseGuidAttr(blob: ByteArray): WinRtGuid? {
        // Prolog (2) + uint32 (4) + uint16 (2) + uint16 (2) + 8 bytes = 18 bytes
        if (!hasProlog(blob) || blob.size < 18) return null
        val bb = ByteBuffer.wrap(blob, 2, 16).order(ByteOrder.LITTLE_ENDIAN)
        val d1 = bb.int
        val d2 = bb.short
        val d3 = bb.short
        val d4 = ByteArray(8)
        bb.get(d4)
        return WinRtGuid(d1, d2, d3, d4)
    }

    private fun parseUInt32Attr(blob: ByteArray): Long? {
        if (!hasProlog(blob) || blob.size < 6) return null
        return ByteBuffer.wrap(blob, 2, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
    }

    private fun parseInt32Attr(blob: ByteArray): Int? {
        if (!hasProlog(blob) || blob.size < 6) return null
        return ByteBuffer.wrap(blob, 2, 4).order(ByteOrder.LITTLE_ENDIAN).int
    }

    private fun readSerString(blob: ByteArray, offset: Int): Pair<String?, Int> {
        if (offset >= blob.size) return null to offset
        val b0 = blob[offset].toInt() and 0xFF
        if (b0 == 0xFF) return null to (offset + 1)
        var p = offset
        val len = when {
            (b0 and 0x80) == 0 -> { p += 1; b0 }
            (b0 and 0xC0) == 0x80 && p + 1 < blob.size -> {
                val l = ((b0 and 0x3F) shl 8) or (blob[p + 1].toInt() and 0xFF)
                p += 2
                l
            }
            else -> return null to offset
        }
        if (p + len > blob.size) return null to blob.size
        return String(blob, p, len, StandardCharsets.UTF_8) to (p + len)
    }

    private fun parseSerStringAttr(blob: ByteArray): String? {
        if (!hasProlog(blob)) return null
        return readSerString(blob, 2).first
    }

    private fun parseActivatableAttr(blob: ByteArray): WinMdActivationAttribute? {
        if (!hasProlog(blob)) return null
        // Form 1: Activatable(uint32 version) -> 6 bytes (+2 numNamed = 8 bytes)
        if (blob.size <= 8 && blob.size >= 6) {
            val ver = ByteBuffer.wrap(blob, 2, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            return WinMdActivationAttribute(WinMdActivationAttribute.Kind.DIRECT_ACTIVATABLE, version = ver)
        }
        // Form 2: Activatable(Type factoryInterface, uint32 version)
        val (ifaceName, nextOff) = readSerString(blob, 2)
        if (ifaceName != null && nextOff + 4 <= blob.size) {
            val ver = ByteBuffer.wrap(blob, nextOff, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            return WinMdActivationAttribute(
                kind = WinMdActivationAttribute.Kind.FACTORY_ACTIVATABLE,
                factoryInterfaceName = ifaceName,
                version = ver,
            )
        }
        return null
    }

    private fun parseFactoryAttr(blob: ByteArray, kind: WinMdActivationAttribute.Kind): WinMdActivationAttribute? {
        if (!hasProlog(blob)) return null
        val (ifaceName, nextOff) = readSerString(blob, 2)
        if (ifaceName != null && nextOff + 4 <= blob.size) {
            val ver = ByteBuffer.wrap(blob, nextOff, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            return WinMdActivationAttribute(kind = kind, factoryInterfaceName = ifaceName, version = ver)
        }
        return null
    }

    private fun parseComposableAttr(blob: ByteArray): WinMdActivationAttribute? {
        if (!hasProlog(blob)) return null
        val (ifaceName, nextOff) = readSerString(blob, 2)
        if (ifaceName != null && nextOff + 8 <= blob.size) {
            val compType = ByteBuffer.wrap(blob, nextOff, 4).order(ByteOrder.LITTLE_ENDIAN).int
            val ver = ByteBuffer.wrap(blob, nextOff + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            return WinMdActivationAttribute(
                kind = WinMdActivationAttribute.Kind.COMPOSABLE_FACTORY,
                factoryInterfaceName = ifaceName,
                version = ver,
                compositionType = compType,
            )
        }
        return null
    }

    private fun readAscii(bytes: ByteArray, offset: Int, len: Int): String {
        val safeLen = len.coerceIn(0, (bytes.size - offset).coerceAtLeast(0))
        return String(bytes, offset, safeLen, StandardCharsets.US_ASCII)
    }
}
