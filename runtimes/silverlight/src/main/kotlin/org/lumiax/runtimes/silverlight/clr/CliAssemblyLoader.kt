package org.lumiax.runtimes.silverlight.clr

import java.nio.charset.StandardCharsets

enum class CliPrimitiveKind {
    VOID,
    BOOLEAN,
    CHAR,
    INT32,
    INT64,
    FLOAT32,
    FLOAT64,
    STRING,
    OBJECT,
    VALUE_TYPE,
    BY_REF,
}

data class CliTypeTag(
    val kind: CliPrimitiveKind,
    val typeName: String? = null,
    internal val genericDefinitionCoded: Int? = null,
    internal val genericVariable: Int? = null,
    internal val genericArguments: List<CliTypeTag> = emptyList(),
)

data class CilExceptionClause(
    /** 0 = catch, 1 = filter, 2 = finally, 4 = fault */
    val flags: Int,
    val tryOffset: Int,
    val tryLength: Int,
    val handlerOffset: Int,
    val handlerLength: Int,
    /** Metadata type token for catch (flags == 0), or IL filter offset for filter (flags == 1). */
    val catchTypeToken: Int,
) {
    val filterOffset: Int get() = catchTypeToken
}

data class CilMethodBody(
    val maxStack: Int,
    val code: ByteArray,
    val locals: List<CliTypeTag>,
    val exceptionClauses: List<CilExceptionClause> = emptyList(),
)

data class CliFieldDef(
    val rowIndex: Int,
    val ownerFullName: String,
    val name: String,
    val isStatic: Boolean,
    val isLiteral: Boolean,
    val typeTag: CliTypeTag,
    var constantValue: Any? = null,
    /** Raw PE data slice for ECMA-335 `0x1D FieldRVA` static array initializers (`RuntimeHelpers.InitializeArray`). */
    var rvaBytes: ByteArray? = null,
    /** ECMA-335 FieldAttributes bitmask (visibility, InitOnly, SpecialName, etc.). */
    val flags: Int = 0,
) {
    val isPublic: Boolean get() = (flags and 0x0007) == 0x0006
    val isPrivate: Boolean get() = (flags and 0x0007) == 0x0001
    val isFamilyAndAssembly: Boolean get() = (flags and 0x0007) == 0x0002
    val isAssembly: Boolean get() = (flags and 0x0007) == 0x0003
    val isFamily: Boolean get() = (flags and 0x0007) == 0x0004
    val isFamilyOrAssembly: Boolean get() = (flags and 0x0007) == 0x0005
    val isInitOnly: Boolean get() = (flags and 0x0020) != 0
    val isSpecialName: Boolean get() = (flags and 0x0200) != 0
}

data class CliMethodDef(
    val rowIndex: Int,
    val ownerFullName: String,
    val name: String,
    val rva: Int,
    val flags: Int,
    val implFlags: Int,
    val hasThis: Boolean,
    val returnsValue: Boolean,
    val returnType: CliTypeTag,
    val parameterTypes: List<CliTypeTag>,
    var body: CilMethodBody? = null,
    val genericArity: Int = 0,
) {
    val isStatic: Boolean get() = (flags and 0x0010) != 0
    val isVirtual: Boolean get() = (flags and 0x0040) != 0
    val paramCount: Int get() = parameterTypes.size
}

data class CliTypeDef(
    val rowIndex: Int,
    val namespace: String,
    val name: String,
    val baseTypeFullName: String?,
    val flags: Int,
    val fields: List<CliFieldDef>,
    val methods: List<CliMethodDef>,
    val enclosingFullName: String? = null,
) {
    val fullName: String = if (enclosingFullName != null) "$enclosingFullName+$name"
        else if (namespace.isEmpty()) name else "$namespace.$name"
}

data class CliTypeRef(
    val rowIndex: Int,
    val namespace: String,
    val name: String,
    /** Simple name of the referenced assembly when the resolution scope is an AssemblyRef. */
    val scopeAssemblyName: String? = null,
    /** CLR full name of the enclosing type when the resolution scope is another TypeRef (nested type). */
    val enclosingFullName: String? = null,
    val scopeResolved: Boolean = true,
    val nestingDepth: Int = 0,
) {
    /** CLR-style full name: nested types compose with '+' exactly like Type.FullName. */
    val fullName: String = if (enclosingFullName != null) "$enclosingFullName+$name"
        else if (namespace.isEmpty()) name else "$namespace.$name"
}

data class CliAssemblyRef(
    val rowIndex: Int,
    val name: String,
    val version: String,
)

/** Detailed outcome of resolving a type metadata token. */
data class CliResolvedType(
    val fullName: String,
    /** Referenced assembly for AssemblyRef-scoped TypeRef tokens; null when the current assembly declares it. */
    val scopeAssemblyName: String?,
    /** False when the token's row is missing or its table cannot hold a type. */
    val resolved: Boolean,
)

data class CliGenericOwner(val fullName: String, val assemblyName: String?)

data class CliMemberRef(
    val rowIndex: Int,
    val declaringTypeFullName: String,
    val name: String,
    val isField: Boolean,
    val hasThis: Boolean,
    val returnsValue: Boolean,
    val returnType: CliTypeTag,
    val parameterTypes: List<CliTypeTag>,
    val genericOwner: CliGenericOwner? = null,
    val genericArity: Int = 0,
) {
    val paramCount: Int get() = parameterTypes.size
}

data class CliMethodSpec(
    val rowIndex: Int,
    /** Underlying 0x06 MethodDef or 0x0A MemberRef token. */
    val methodToken: Int,
    /** Generic method instantiation (e.g. `Enum.TryParse<T>` -> T), empty when it could not be decoded. */
    val typeArguments: List<CliTypeTag> = emptyList(),
)

class CliAssembly(
    val assemblyName: String,
    val moduleName: String,
    val version: String,
    val typesByFullName: Map<String, CliTypeDef>,
    val typeList: List<CliTypeDef>,
    val typeRefs: List<CliTypeRef>,
    val typeSpecs: List<CliTypeTag>,
    val fields: List<CliFieldDef>,
    val methods: List<CliMethodDef>,
    val memberRefs: List<CliMemberRef>,
    val methodSpecs: List<CliMethodSpec>,
    /** Raw manifest resources keyed by lowercased manifest resource name. */
    val manifestResources: Map<String, ByteArray>,
    /** Unpacked `.g.resources` entries (e.g. `"mainpage.xaml"`, `"app.xaml"`). */
    val xamlAndComponentResources: Map<String, ByteArray>,
    /** Localized string entries unpacked from embedded `*.resources` tables (e.g. `AppResources`). */
    val stringResources: Map<String, String>,
    private val userStringsBytes: ByteArray?,
    /** Referenced assemblies from the 0x23 AssemblyRef table, in row order. */
    val assemblyRefs: List<CliAssemblyRef> = emptyList(),
) {
    fun findType(fullName: String): CliTypeDef? {
        typesByFullName[fullName]?.let { return it }
        typesByFullName.entries.firstOrNull { it.key.equals(fullName, ignoreCase = true) }?.value?.let { return it }
        val openGeneric = stripTrailingGenericArgs(fullName)
        if (openGeneric != null) {
            typesByFullName[openGeneric]?.let { return it }
            typesByFullName.entries.firstOrNull { it.key.equals(openGeneric, ignoreCase = true) }?.value?.let { return it }
        }
        return null
    }

    companion object {
        fun stripTrailingGenericArgs(fullName: String): String? {
            if (!fullName.endsWith('>')) return null
            var depth = 0
            for (i in fullName.length - 1 downTo 1) {
                when (fullName[i]) {
                    '>' -> depth++
                    '<' -> {
                        depth--
                        if (depth == 0) {
                            val prev = fullName[i - 1]
                            return if (prev != '+' && prev != '.') fullName.substring(0, i) else null
                        }
                    }
                }
            }
            return null
        }
    }

    fun resolveTypeToken(token: Int): String = resolveTypeHandle(token).fullName

    /** Like [resolveTypeToken] but also reports the referenced assembly and whether the token resolved. */
    fun resolveTypeHandle(token: Int): CliResolvedType {
        val table = (token ushr 24) and 0xff
        val row = (token and 0x00ffffff) - 1
        if (row < 0) return CliResolvedType("System.Object", null, resolved = false)
        return when (table) {
            0x01 -> typeRefs.getOrNull(row)
                ?.let { CliResolvedType(it.fullName, it.scopeAssemblyName, resolved = it.scopeResolved) }
                ?: CliResolvedType("System.Object", null, resolved = false)
            0x02 -> typeList.getOrNull(row)
                ?.let { CliResolvedType(it.fullName, null, resolved = true) }
                ?: CliResolvedType("System.Object", null, resolved = false)
            0x1b -> typeSpecs.getOrNull(row)?.typeName
                ?.let { CliResolvedType(it, null, resolved = true) }
                ?: CliResolvedType("System.Object", null, resolved = false)
            else -> CliResolvedType("System.Object", null, resolved = false)
        }
    }

    fun resolveField(token: Int): Pair<String, String>? {
        val table = (token ushr 24) and 0xff
        val row = (token and 0x00ffffff) - 1
        if (row < 0) return null
        return when (table) {
            0x04 -> fields.getOrNull(row)?.let { it.ownerFullName to it.name }
            0x0a -> memberRefs.getOrNull(row)?.takeIf { it.isField }?.let { it.declaringTypeFullName to it.name }
            else -> null
        }
    }

    fun readUserString(token: Int): String {
        require((token ushr 24) == 0x70) { "Invalid user string token: 0x${token.toUInt().toString(16)}" }
        val offset = token and 0x00ffffff
        if (offset == 0 || userStringsBytes == null) return ""
        require(offset in 0 until userStringsBytes.size) { "User string offset out of bounds" }
        val reader = CliAssemblyLoader.BlobCursor(userStringsBytes, offset)
        val byteLen = reader.readCompressedUInt()
        if (byteLen <= 1) return ""
        // ECMA-335 II.24.2.4: UTF-16LE bytes followed by one terminal flag byte.
        val charBytes = byteLen - 1
        require(charBytes >= 0 && charBytes % 2 == 0 && reader.remaining >= byteLen) {
            "Malformed #US entry at offset $offset"
        }
        return String(userStringsBytes, reader.position, charBytes, StandardCharsets.UTF_16LE)
    }
}

/**
 * Bounds-checked ECMA-335 PE/CLI loader for pure-IL Silverlight assemblies.
 * Supports narrow and wide metadata heaps, coded indexes, fat/tiny CIL bodies,
 * local variable signatures, exception clauses, `#US` strings, and `.g.resources`.
 */
object CliAssemblyLoader {
    private const val MAX_ASSEMBLY_BYTES = 32 * 1024 * 1024
    private const val MAX_FIELD_RVA_BYTES = 256 * 1024
    private const val METADATA_SIGNATURE = 0x424a5342
    private const val LAST_SIZED_TABLE = 0x2b

    fun load(image: ByteArray): CliAssembly {
        require(image.size in 64..MAX_ASSEMBLY_BYTES) { "Assembly size ${image.size} is out of supported range" }
        val pe = PeView(image)
        val streams = parseMetadataStreams(pe.metadataSlice)
        val tablesSlice = streams["#~"] ?: streams["#-"]
            ?: throw IllegalArgumentException("Missing #~ metadata tables stream")
        val stringsSlice = streams["#Strings"]
        val blobsSlice = streams["#Blob"]
        val usSlice = streams["#US"]

        val heapSizes = tablesSlice.u8(6)
        val wideStrings = (heapSizes and 0x01) != 0
        val wideGuids = (heapSizes and 0x02) != 0
        val wideBlobs = (heapSizes and 0x04) != 0

        val valid = tablesSlice.u32Long(8) or (tablesSlice.u32Long(12) shl 32)
        val rows = IntArray(64)
        var cursor = 24
        for (t in 0 until 64) {
            if ((valid and (1L shl t)) == 0L) continue
            val count = tablesSlice.u32Long(cursor)
            require(count in 0..200_000) { "Metadata table 0x${t.toString(16)} row count $count exceeds limit" }
            rows[t] = count.toInt()
            cursor += 4
        }
        require(rows[0x03] == 0 && rows[0x05] == 0 && rows[0x07] == 0) {
            "Unoptimized pointer metadata tables are not supported"
        }

        val firstRow = cursor
        val tableOffsets = IntArray(LAST_SIZED_TABLE + 1)
        val rowSizes = IntArray(LAST_SIZED_TABLE + 1)
        var runningOffset = 0
        for (t in 0..LAST_SIZED_TABLE) {
            tableOffsets[t] = runningOffset
            if (rows[t] == 0) continue
            val schema = SCHEMAS[t]
                ?: throw IllegalArgumentException("Unsupported metadata table 0x${t.toString(16)}")
            var rSize = 0
            for (col in schema) {
                rSize += colWidth(col, rows, wideStrings, wideGuids, wideBlobs)
            }
            rowSizes[t] = rSize
            runningOffset += rSize * rows[t]
        }
        require(firstRow + runningOffset <= tablesSlice.size) { "Truncated CLI metadata tables" }

        fun readStr(index: Int): String {
            if (index == 0 || stringsSlice == null) return ""
            require(index in 0 until stringsSlice.size) { "String heap index $index out of range" }
            var end = index
            while (end < stringsSlice.size && stringsSlice.u8(end) != 0) end++
            return stringsSlice.utf8(index, end - index)
        }

        fun readBlob(index: Int): ByteArray {
            if (index == 0 || blobsSlice == null) return ByteArray(0)
            val bc = BlobCursor(blobsSlice.array, blobsSlice.start + index, blobsSlice.start + blobsSlice.size)
            val len = bc.readCompressedUInt()
            return bc.readBytes(len)
        }

        fun strIndex(pos: Int): Pair<Int, Int> =
            if (wideStrings) tablesSlice.u32(pos) to 4 else tablesSlice.u16(pos) to 2

        fun blobIndex(pos: Int): Pair<Int, Int> =
            if (wideBlobs) tablesSlice.u32(pos) to 4 else tablesSlice.u16(pos) to 2

        fun tabIndex(pos: Int, tableId: Int): Pair<Int, Int> =
            if (rows[tableId] > 0xffff) tablesSlice.u32(pos) to 4 else tablesSlice.u16(pos) to 2

        fun codedIndex(pos: Int, coded: Col.Coded): Pair<Int, Int> {
            var largest = 0
            for (t in coded.tables) if (t >= 0) largest = maxOf(largest, rows[t])
            val width = if (largest >= (1 shl (16 - coded.tagBits))) 4 else 2
            val raw = if (width == 4) tablesSlice.u32(pos) else tablesSlice.u16(pos)
            return raw to width
        }

        // 0x00 Module
        var moduleName = ""
        if (rows[0x00] > 0) {
            val pos = firstRow + tableOffsets[0x00] + 2
            moduleName = readStr(strIndex(pos).first)
        }

        // 0x20 Assembly
        var assemblyName = moduleName.substringBeforeLast('.')
        var assemblyVersion = "0.0.0.0"
        if (rows[0x20] > 0) {
            var pos = firstRow + tableOffsets[0x20]
            val major = tablesSlice.u16(pos + 4)
            val minor = tablesSlice.u16(pos + 6)
            val build = tablesSlice.u16(pos + 8)
            val rev = tablesSlice.u16(pos + 10)
            assemblyVersion = "$major.$minor.$build.$rev"
            pos += 16 + (if (wideBlobs) 4 else 2)
            assemblyName = readStr(strIndex(pos).first)
        }

        // 0x23 AssemblyRef (parsed before TypeRefs so resolution scopes can name them)
        val assemblyRefs = ArrayList<CliAssemblyRef>(rows[0x23])
        for (r in 0 until rows[0x23]) {
            var pos = firstRow + tableOffsets[0x23] + r * rowSizes[0x23]
            val major = tablesSlice.u16(pos)
            val minor = tablesSlice.u16(pos + 2)
            val build = tablesSlice.u16(pos + 4)
            val rev = tablesSlice.u16(pos + 6)
            pos += 8
            pos += 4 // Flags
            pos += blobIndex(pos).second // PublicKeyOrToken
            val (nameIdx, _) = strIndex(pos)
            assemblyRefs += CliAssemblyRef(r + 1, readStr(nameIdx), "$major.$minor.$build.$rev")
        }

        // 0x01 TypeRef. The ResolutionScope matters: a nested type is scoped to its
        // enclosing TypeRef (tag 3), and a regular reference names its AssemblyRef (tag 2).
        data class RawTypeRef(val scopeCoded: Int, val namespace: String, val name: String)
        val rawTypeRefs = ArrayList<RawTypeRef>(rows[0x01])
        for (r in 0 until rows[0x01]) {
            var pos = firstRow + tableOffsets[0x01] + r * rowSizes[0x01]
            val (scopeCoded, w0) = codedIndex(pos, RESOLUTION_SCOPE)
            pos += w0
            val (nameIdx, w1) = strIndex(pos)
            pos += w1
            val (nsIdx, _) = strIndex(pos)
            rawTypeRefs += RawTypeRef(scopeCoded, readStr(nsIdx), readStr(nameIdx))
        }
        val resolvedTypeRefs = arrayOfNulls<CliTypeRef>(rawTypeRefs.size)
        fun resolveTypeRefRow(idx: Int, visiting: MutableSet<Int>): CliTypeRef {
            val raw = rawTypeRefs[idx]
            fun unresolved() = CliTypeRef(idx + 1, raw.namespace, raw.name, scopeResolved = false)
            if (visiting.size >= 32 || !visiting.add(idx)) return unresolved()
            resolvedTypeRefs[idx]?.takeIf { it.nestingDepth + visiting.size <= 32 }?.let {
                visiting.remove(idx)
                return it
            }
            val scopeRow = (raw.scopeCoded ushr 2) - 1
            val ref = when (raw.scopeCoded and 0x03) {
                3 -> if (scopeRow in rawTypeRefs.indices) {
                    val enclosing = resolveTypeRefRow(scopeRow, visiting)
                    if (enclosing.scopeResolved && enclosing.fullName.length + raw.name.length < 1024) {
                        CliTypeRef(idx + 1, raw.namespace, raw.name, enclosing.scopeAssemblyName,
                            enclosing.fullName, nestingDepth = enclosing.nestingDepth + 1)
                    } else unresolved()
                } else unresolved()
                2 -> assemblyRefs.getOrNull(scopeRow)?.takeIf { it.name.isNotEmpty() }?.let {
                    CliTypeRef(idx + 1, raw.namespace, raw.name, it.name)
                } ?: unresolved()
                0 -> if (scopeRow == 0 && rows[0x00] == 1) {
                    CliTypeRef(idx + 1, raw.namespace, raw.name, assemblyName)
                } else unresolved() // null scope needs ExportedType support
                else -> unresolved() // multi-module assembly binding is unsupported
            }
            visiting.remove(idx)
            if (ref.scopeResolved || visiting.isEmpty()) resolvedTypeRefs[idx] = ref
            return ref
        }
        val typeRefs = ArrayList<CliTypeRef>(rows[0x01])
        for (r in rawTypeRefs.indices) typeRefs += resolveTypeRefRow(r, mutableSetOf())

        // Pre-read 0x29 NestedClass map so nested TypeDefs compose Enclosing+Nested full names without collisions!
        val enclosingTypeRowByNestedRow = HashMap<Int, Int>(rows[0x29])
        for (r in 0 until rows[0x29]) {
            var pos = firstRow + tableOffsets[0x29] + r * rowSizes[0x29]
            val (nestedIdx, w1) = tabIndex(pos, 0x02)
            pos += w1
            val (enclosingIdx, _) = tabIndex(pos, 0x02)
            if (nestedIdx > 0 && enclosingIdx > 0) {
                enclosingTypeRowByNestedRow[nestedIdx] = enclosingIdx
            }
        }

        // Pre-read TypeDef names so signatures can resolve TypeDefOrRef tokens cleanly!
        data class RawTypeRow(
            val rowIndex: Int,
            val flags: Int,
            val name: String,
            val namespace: String,
            val extendsCoded: Int,
            val fieldStart: Int,
            val methodStart: Int,
            var enclosingFullName: String? = null,
        ) {
            val fullName: String
                get() = if (enclosingFullName != null) "$enclosingFullName+$name"
                    else if (namespace.isEmpty()) name else "$namespace.$name"
        }
        val rawTypes = ArrayList<RawTypeRow>(rows[0x02])
        for (r in 0 until rows[0x02]) {
            var pos = firstRow + tableOffsets[0x02] + r * rowSizes[0x02]
            val flags = tablesSlice.u32(pos)
            pos += 4
            val (nameIdx, w1) = strIndex(pos)
            pos += w1
            val (nsIdx, w2) = strIndex(pos)
            pos += w2
            val (ext, w3) = codedIndex(pos, TYPE_DEF_OR_REF)
            pos += w3
            val (fList, w4) = tabIndex(pos, 0x04)
            pos += w4
            val (mList, _) = tabIndex(pos, 0x06)
            rawTypes += RawTypeRow(r + 1, flags, readStr(nameIdx), readStr(nsIdx), ext, fList, mList)
        }
        fun resolveRawTypeFullName(rowIdx1Based: Int, depth: Int = 0): String? {
            val row = rawTypes.getOrNull(rowIdx1Based - 1) ?: return null
            if (depth < 16 && row.enclosingFullName == null) {
                val encRow = enclosingTypeRowByNestedRow[rowIdx1Based]
                if (encRow != null && encRow != rowIdx1Based) {
                    row.enclosingFullName = resolveRawTypeFullName(encRow, depth + 1)
                }
            }
            return row.fullName
        }
        for (r in 1..rawTypes.size) resolveRawTypeFullName(r)

        val typeSpecs = ArrayList<CliTypeTag>(rows[0x1b])

        fun decodeTypeDefOrRef(codedValue: Int): String? {
            if (codedValue == 0) return null
            val tag = codedValue and 0x03
            val row = (codedValue ushr 2) - 1
            if (row < 0) return null
            return when (tag) {
                0 -> rawTypes.getOrNull(row)?.fullName
                1 -> typeRefs.getOrNull(row)?.fullName
                2 -> typeSpecs.getOrNull(row)?.typeName
                else -> null
            }
        }

        // 0x1B TypeSpec
        for (r in 0 until rows[0x1b]) {
            val pos = firstRow + tableOffsets[0x1b] + r * rowSizes[0x1b]
            val sigBlob = readBlob(blobIndex(pos).first)
            val tag = if (sigBlob.isNotEmpty()) {
                SignatureDecoder(::decodeTypeDefOrRef).parseType(BlobCursor(sigBlob))
            } else {
                CliTypeTag(CliPrimitiveKind.OBJECT, "System.Object")
            }
            typeSpecs += tag
        }

        val sigDecoder = SignatureDecoder(::decodeTypeDefOrRef)

        // 0x11 StandAloneSig (local variable signatures)
        val standAloneSigs = ArrayList<List<CliTypeTag>>(rows[0x11])
        for (r in 0 until rows[0x11]) {
            val pos = firstRow + tableOffsets[0x11] + r * rowSizes[0x11]
            val blob = readBlob(blobIndex(pos).first)
            standAloneSigs += if (blob.isNotEmpty()) sigDecoder.parseLocals(BlobCursor(blob)) else emptyList()
        }

        // Map Field rows and MethodDef rows to owning TypeDef
        val fieldOwners = Array(rows[0x04]) { "" }
        val methodOwners = Array(rows[0x06]) { "" }
        for (i in rawTypes.indices) {
            val t = rawTypes[i]
            val fStart = (t.fieldStart - 1).coerceAtLeast(0)
            val fEnd = if (i + 1 < rawTypes.size) (rawTypes[i + 1].fieldStart - 1).coerceAtMost(rows[0x04]) else rows[0x04]
            for (f in fStart until fEnd) fieldOwners[f] = t.fullName

            val mStart = (t.methodStart - 1).coerceAtLeast(0)
            val mEnd = if (i + 1 < rawTypes.size) (rawTypes[i + 1].methodStart - 1).coerceAtMost(rows[0x06]) else rows[0x06]
            for (m in mStart until mEnd) methodOwners[m] = t.fullName
        }

        // 0x04 Field
        val allFields = ArrayList<CliFieldDef>(rows[0x04])
        for (r in 0 until rows[0x04]) {
            var pos = firstRow + tableOffsets[0x04] + r * rowSizes[0x04]
            val flags = tablesSlice.u16(pos)
            pos += 2
            val (nameIdx, w1) = strIndex(pos)
            pos += w1
            val sigBlob = readBlob(blobIndex(pos).first)
            val typeTag = if (sigBlob.isNotEmpty()) sigDecoder.parseField(BlobCursor(sigBlob)) else CliTypeTag(CliPrimitiveKind.OBJECT)
            allFields += CliFieldDef(
                rowIndex = r + 1,
                ownerFullName = fieldOwners[r],
                name = readStr(nameIdx),
                isStatic = (flags and 0x0010) != 0,
                isLiteral = (flags and 0x0040) != 0,
                typeTag = typeTag,
                flags = flags,
            )
        }

        // 0x0B Constant (attach literal field values)
        for (r in 0 until rows[0x0b]) {
            var pos = firstRow + tableOffsets[0x0b] + r * rowSizes[0x0b]
            val elementType = tablesSlice.u8(pos)
            pos += 2
            val (parentCoded, w1) = codedIndex(pos, HAS_CONSTANT)
            pos += w1
            val valueBlob = readBlob(blobIndex(pos).first)
            if ((parentCoded and 0x03) == 0) {
                val fieldRow = (parentCoded ushr 2) - 1
                val field = allFields.getOrNull(fieldRow)
                if (field != null) {
                    field.constantValue = decodeConstant(elementType, valueBlob)
                }
            }
        }

        // 0x1D FieldRVA (attach static data slice for RuntimeHelpers.InitializeArray)
        for (r in 0 until rows[0x1d]) {
            val pos = firstRow + tableOffsets[0x1d] + r * rowSizes[0x1d]
            val fieldRva = tablesSlice.u32(pos)
            val (fieldIdx, _) = tabIndex(pos + 4, 0x04)
            val field = allFields.getOrNull(fieldIdx - 1)
            if (field != null && fieldRva > 0) {
                field.rvaBytes = pe.readFieldRvaMaxBytes(fieldRva, MAX_FIELD_RVA_BYTES)
            }
        }

        // 0x06 MethodDef
        val allMethods = ArrayList<CliMethodDef>(rows[0x06])
        for (r in 0 until rows[0x06]) {
            var pos = firstRow + tableOffsets[0x06] + r * rowSizes[0x06]
            val rva = tablesSlice.u32(pos)
            val implFlags = tablesSlice.u16(pos + 4)
            val flags = tablesSlice.u16(pos + 6)
            pos += 8
            val (nameIdx, w1) = strIndex(pos)
            pos += w1
            val (sigIdx, _) = blobIndex(pos)
            val parsedSig = sigDecoder.parseMember(BlobCursor(readBlob(sigIdx)))
            val body = if (rva > 0 && (implFlags and 0x03) == 0) {
                pe.readMethodBody(rva, standAloneSigs)
            } else {
                null
            }
            allMethods += CliMethodDef(
                rowIndex = r + 1,
                ownerFullName = methodOwners[r],
                name = readStr(nameIdx),
                rva = rva,
                flags = flags,
                implFlags = implFlags,
                hasThis = parsedSig.hasThis,
                returnsValue = parsedSig.returnsValue,
                returnType = parsedSig.returnType,
                parameterTypes = parsedSig.parameters,
                body = body,
                genericArity = parsedSig.genericArity,
            )
        }

        // Assemble CliTypeDef instances
        val typeList = ArrayList<CliTypeDef>(rawTypes.size)
        val typesByName = LinkedHashMap<String, CliTypeDef>(rawTypes.size)
        for (i in rawTypes.indices) {
            val raw = rawTypes[i]
            val fStart = (raw.fieldStart - 1).coerceAtLeast(0)
            val fEnd = if (i + 1 < rawTypes.size) (rawTypes[i + 1].fieldStart - 1).coerceAtMost(allFields.size) else allFields.size
            val mStart = (raw.methodStart - 1).coerceAtLeast(0)
            val mEnd = if (i + 1 < rawTypes.size) (rawTypes[i + 1].methodStart - 1).coerceAtMost(allMethods.size) else allMethods.size
            val td = CliTypeDef(
                rowIndex = raw.rowIndex,
                namespace = raw.namespace,
                name = raw.name,
                baseTypeFullName = decodeTypeDefOrRef(raw.extendsCoded),
                flags = raw.flags,
                fields = allFields.subList(fStart.coerceAtMost(fEnd), fEnd).toList(),
                methods = allMethods.subList(mStart.coerceAtMost(mEnd), mEnd).toList(),
                enclosingFullName = raw.enclosingFullName,
            )
            typeList += td
            typesByName[td.fullName] = td
            if (raw.enclosingFullName != null) {
                typesByName.putIfAbsent("${raw.enclosingFullName}.${raw.name}", td)
                typesByName.putIfAbsent(raw.name, td)
            }
        }

        // 0x0A MemberRef
        val memberRefs = ArrayList<CliMemberRef>(rows[0x0a])
        for (r in 0 until rows[0x0a]) {
            var pos = firstRow + tableOffsets[0x0a] + r * rowSizes[0x0a]
            val (classCoded, w1) = codedIndex(pos, MEMBER_REF_PARENT)
            pos += w1
            val (nameIdx, w2) = strIndex(pos)
            pos += w2
            val (sigIdx, _) = blobIndex(pos)
            val declaringType = when (classCoded and 0x07) {
                0 -> rawTypes.getOrNull((classCoded ushr 3) - 1)?.fullName ?: "System.Object"
                1 -> typeRefs.getOrNull((classCoded ushr 3) - 1)?.fullName ?: "System.Object"
                2 -> moduleName
                3 -> allMethods.getOrNull((classCoded ushr 3) - 1)?.ownerFullName ?: "System.Object"
                4 -> typeSpecs.getOrNull((classCoded ushr 3) - 1)?.typeName ?: "System.Object"
                else -> "System.Object"
            }
            val parsedSig = sigDecoder.parseMember(BlobCursor(readBlob(sigIdx)))
            val genericOwner = if (classCoded and 7 == 4) {
                typeSpecs.getOrNull((classCoded ushr 3) - 1)?.genericDefinitionCoded?.let { coded ->
                    val typeRow = (coded ushr 2) - 1
                    when (coded and 3) {
                        0 -> rawTypes.getOrNull(typeRow)?.let { CliGenericOwner(it.fullName, null) }
                        1 -> typeRefs.getOrNull(typeRow)?.takeIf { it.scopeResolved && it.scopeAssemblyName != null }
                            ?.let { CliGenericOwner(it.fullName, it.scopeAssemblyName) }
                        else -> null
                    }
                }
            } else null
            memberRefs += CliMemberRef(
                genericOwner = genericOwner,
                rowIndex = r + 1,
                declaringTypeFullName = declaringType,
                name = readStr(nameIdx),
                isField = parsedSig.isField,
                hasThis = parsedSig.hasThis,
                returnsValue = parsedSig.returnsValue,
                returnType = parsedSig.returnType,
                parameterTypes = parsedSig.parameters,
                genericArity = parsedSig.genericArity,
            )
        }

        // 0x28 ManifestResource
        val manifestResources = LinkedHashMap<String, ByteArray>()
        val unpackedResources = LinkedHashMap<String, ByteArray>()
        val stringResources = LinkedHashMap<String, String>()
        for (r in 0 until rows[0x28]) {
            var pos = firstRow + tableOffsets[0x28] + r * rowSizes[0x28]
            val resourceOffset = tablesSlice.u32(pos)
            pos += 8 // Offset(4) + Flags(4)
            val (nameIdx, w1) = strIndex(pos)
            pos += w1
            val (implCoded, _) = codedIndex(pos, IMPLEMENTATION)
            if (implCoded == 0 && pe.resourcesRva > 0 && pe.resourcesSize > 4) {
                val resBytes = pe.readManifestResource(resourceOffset)
                if (resBytes != null) {
                    val resName = readStr(nameIdx)
                    manifestResources[resName.lowercase()] = resBytes
                    if (resName.endsWith(".g.resources", ignoreCase = true)) {
                        unpackedResources.putAll(DotNetResourceReader.read(resBytes))
                    } else if (resName.endsWith(".resources", ignoreCase = true)) {
                        for ((k, v) in DotNetResourceReader.read(resBytes)) {
                            // Preserve original case Lookup via lowercase key in stringResources
                            stringResources.putIfAbsent(k.lowercase(), DotNetResourceReader.decodeText(v))
                        }
                    }
                }
            }
        }

        // 0x29 NestedClass (link enclosing + nested names)
        for (r in 0 until rows[0x29]) {
            var pos = firstRow + tableOffsets[0x29] + r * rowSizes[0x29]
            val (nestedIdx, w1) = tabIndex(pos, 0x02)
            pos += w1
            val (enclosingIdx, _) = tabIndex(pos, 0x02)
            val nested = typeList.getOrNull(nestedIdx - 1)
            val enclosing = typeList.getOrNull(enclosingIdx - 1)
            if (nested != null && enclosing != null) {
                typesByName.putIfAbsent("${enclosing.fullName}+${nested.name}", nested)
                typesByName.putIfAbsent("${enclosing.fullName}.${nested.name}", nested)
            }
        }

        // 0x2B MethodSpec
        val methodSpecs = ArrayList<CliMethodSpec>(rows[0x2b])
        for (r in 0 until rows[0x2b]) {
            val pos = firstRow + tableOffsets[0x2b] + r * rowSizes[0x2b]
            val (methodCoded, methodWidth) = codedIndex(pos, METHOD_DEF_OR_REF)
            val underlyingRow = methodCoded ushr 1
            val underlyingTable = if ((methodCoded and 0x01) == 0) 0x06 else 0x0a
            val typeArgs: List<CliTypeTag> = try {
                val inst = BlobCursor(readBlob(blobIndex(pos + methodWidth).first))
                if (inst.remaining > 0 && inst.readByte() == 0x0a) {
                    val n = inst.readCompressedUInt()
                    val out = ArrayList<CliTypeTag>(n)
                    for (i in 0 until n) out.add(sigDecoder.parseType(inst))
                    out
                } else emptyList()
            } catch (e: Exception) {
                emptyList()
            }
            methodSpecs += CliMethodSpec(
                rowIndex = r + 1,
                methodToken = (underlyingTable shl 24) or underlyingRow,
                typeArguments = typeArgs,
            )
        }

        return CliAssembly(
            assemblyName = assemblyName,
            moduleName = moduleName,
            version = assemblyVersion,
            typesByFullName = typesByName,
            typeList = typeList,
            typeRefs = typeRefs,
            typeSpecs = typeSpecs,
            assemblyRefs = assemblyRefs,
            fields = allFields,
            methods = allMethods,
            memberRefs = memberRefs,
            methodSpecs = methodSpecs,
            manifestResources = manifestResources,
            xamlAndComponentResources = unpackedResources,
            stringResources = stringResources,
            userStringsBytes = usSlice?.copyBytes(),
        )
    }

    private fun decodeConstant(elementType: Int, blob: ByteArray): Any? {
        val slice = Slice(blob, 0, blob.size)
        return when (elementType) {
            0x02 -> blob.isNotEmpty() && slice.u8(0) != 0
            0x03 -> if (blob.size >= 2) slice.u16(0).toChar() else '\u0000'
            0x04 -> if (blob.isNotEmpty()) blob[0].toInt() else 0
            0x05 -> if (blob.isNotEmpty()) slice.u8(0) else 0
            0x06 -> if (blob.size >= 2) slice.u16(0).toShort().toInt() else 0
            0x07 -> if (blob.size >= 2) slice.u16(0) else 0
            0x08, 0x09 -> if (blob.size >= 4) slice.u32(0) else 0
            0x0a, 0x0b -> if (blob.size >= 8) (slice.u32Long(0) or (slice.u32Long(4) shl 32)) else 0L
            0x0c -> if (blob.size >= 4) Float.fromBits(slice.u32(0)).toDouble() else 0.0
            0x0d -> if (blob.size >= 8) Double.fromBits(slice.u32Long(0) or (slice.u32Long(4) shl 32)) else 0.0
            0x0e -> String(blob, StandardCharsets.UTF_16LE)
            0x12 -> null
            else -> null
        }
    }

    private data class ParsedMemberSig(
        val isField: Boolean,
        val hasThis: Boolean,
        val returnsValue: Boolean,
        val returnType: CliTypeTag,
        val parameters: List<CliTypeTag>,
        val genericArity: Int = 0,
    )

    private class SignatureDecoder(private val resolveCodedType: (Int) -> String?) {
        fun parseField(cursor: BlobCursor): CliTypeTag {
            if (cursor.remaining == 0) return CliTypeTag(CliPrimitiveKind.OBJECT)
            val header = cursor.readByte()
            require((header and 0x0f) == 0x06) { "Expected field signature (0x06), got 0x${header.toString(16)}" }
            return parseType(cursor)
        }

        fun parseLocals(cursor: BlobCursor): List<CliTypeTag> {
            if (cursor.remaining == 0) return emptyList()
            val header = cursor.readByte()
            if ((header and 0x0f) != 0x07) return emptyList()
            val count = cursor.readCompressedUInt()
            return List(count) { parseType(cursor) }
        }

        fun parseMember(cursor: BlobCursor): ParsedMemberSig {
            if (cursor.remaining == 0) {
                return ParsedMemberSig(false, false, false, CliTypeTag(CliPrimitiveKind.VOID), emptyList())
            }
            val flags = cursor.readByte()
            if ((flags and 0x0f) == 0x06) {
                val fieldType = parseType(cursor)
                return ParsedMemberSig(
                    isField = true,
                    hasThis = false,
                    returnsValue = true,
                    returnType = fieldType,
                    parameters = emptyList(),
                )
            }
            val hasThis = (flags and 0x20) != 0 && (flags and 0x40) == 0
            val arity = if ((flags and 0x10) != 0) cursor.readCompressedUInt() else 0
            val paramCount = cursor.readCompressedUInt()
            val returnType = parseType(cursor)
            val params = ArrayList<CliTypeTag>(paramCount)
            repeat(paramCount) {
                params += parseType(cursor)
            }
            return ParsedMemberSig(
                isField = false,
                hasThis = hasThis,
                returnsValue = returnType.kind != CliPrimitiveKind.VOID,
                returnType = returnType,
                parameters = params,
                genericArity = arity,
            )
        }

        fun parseType(cursor: BlobCursor): CliTypeTag {
            if (cursor.remaining == 0) return CliTypeTag(CliPrimitiveKind.OBJECT, "System.Object")
            return when (val elem = cursor.readByte()) {
                0x01 -> CliTypeTag(CliPrimitiveKind.VOID, "System.Void")
                0x02 -> CliTypeTag(CliPrimitiveKind.BOOLEAN, "System.Boolean")
                0x03 -> CliTypeTag(CliPrimitiveKind.CHAR, "System.Char")
                0x04 -> CliTypeTag(CliPrimitiveKind.INT32, "System.SByte")
                0x05 -> CliTypeTag(CliPrimitiveKind.INT32, "System.Byte")
                0x06 -> CliTypeTag(CliPrimitiveKind.INT32, "System.Int16")
                0x07 -> CliTypeTag(CliPrimitiveKind.INT32, "System.UInt16")
                0x08 -> CliTypeTag(CliPrimitiveKind.INT32, "System.Int32")
                0x09 -> CliTypeTag(CliPrimitiveKind.INT32, "System.UInt32")
                0x18 -> CliTypeTag(CliPrimitiveKind.INT32, "System.IntPtr")
                0x19 -> CliTypeTag(CliPrimitiveKind.INT32, "System.UIntPtr")
                0x0a -> CliTypeTag(CliPrimitiveKind.INT64, "System.Int64")
                0x0b -> CliTypeTag(CliPrimitiveKind.INT64, "System.UInt64")
                0x0c -> CliTypeTag(CliPrimitiveKind.FLOAT32, "System.Single")
                0x0d -> CliTypeTag(CliPrimitiveKind.FLOAT64, "System.Double")
                0x0e -> CliTypeTag(CliPrimitiveKind.STRING, "System.String")
                0x0f -> {
                    parseType(cursor)
                    CliTypeTag(CliPrimitiveKind.INT32, "System.IntPtr")
                }
                0x10 -> {
                    val inner = parseType(cursor)
                    inner.copy(kind = CliPrimitiveKind.BY_REF, genericDefinitionCoded = null)
                }
                0x11 -> {
                    val coded = cursor.readCompressedUInt()
                    val name = resolveCodedType(coded) ?: "System.ValueType"
                    CliTypeTag(CliPrimitiveKind.VALUE_TYPE, name)
                }
                0x12 -> {
                    val coded = cursor.readCompressedUInt()
                    val name = resolveCodedType(coded) ?: "System.Object"
                    CliTypeTag(CliPrimitiveKind.OBJECT, name)
                }
                0x13, 0x1e -> {
                    val index = cursor.readCompressedUInt()
                    CliTypeTag(CliPrimitiveKind.OBJECT, "System.Object", genericVariable = if (elem == 0x13) index else -1 - index)
                }
                0x14 -> {
                    val elemTag = parseType(cursor)
                    cursor.readCompressedUInt() // rank
                    val numSizes = cursor.readCompressedUInt()
                    repeat(numSizes) { cursor.readCompressedUInt() }
                    val numLoBounds = cursor.readCompressedUInt()
                    repeat(numLoBounds) { cursor.readCompressedUInt() }
                    CliTypeTag(CliPrimitiveKind.OBJECT, "${elemTag.typeName ?: "System.Object"}[]")
                }
                0x15 -> {
                    val baseElement = cursor.readByte()
                    require(baseElement == 0x11 || baseElement == 0x12) { "Invalid generic type definition signature" }
                    val definition = cursor.readCompressedUInt()
                    val name = resolveCodedType(definition) ?: if (baseElement == 0x11) "System.ValueType" else "System.Object"
                    val argCount = cursor.readCompressedUInt()
                    require(argCount in 1..cursor.remaining) { "Invalid generic argument count" }
                    val args = List(argCount) { parseType(cursor) }
                    val kind = if (baseElement == 0x11 && !name.startsWith("System.Nullable")) CliPrimitiveKind.VALUE_TYPE else CliPrimitiveKind.OBJECT
                    CliTypeTag(kind, "$name<${args.joinToString(",") { it.typeName ?: "System.Object" }}>",
                        genericDefinitionCoded = definition, genericArguments = args)
                }
                0x1b -> {
                    parseMember(cursor)
                    CliTypeTag(CliPrimitiveKind.INT32, "System.IntPtr")
                }
                0x1c -> CliTypeTag(CliPrimitiveKind.OBJECT, "System.Object")
                0x1d -> {
                    val elemTag = parseType(cursor)
                    CliTypeTag(CliPrimitiveKind.OBJECT, "${elemTag.typeName ?: "System.Object"}[]")
                }
                0x1f, 0x20 -> {
                    cursor.readCompressedUInt()
                    parseType(cursor)
                }
                0x41, 0x45 -> parseType(cursor)
                else -> CliTypeTag(CliPrimitiveKind.OBJECT, "System.Object")
            }
        }
    }

    private class Slice(val array: ByteArray, val start: Int, val size: Int) {
        fun check(offset: Int, length: Int) {
            require(offset >= 0 && length >= 0 && offset <= size && length <= size - offset) {
                "Truncated assembly slice (offset=$offset, len=$length, size=$size)"
            }
        }

        fun u8(offset: Int): Int {
            check(offset, 1)
            return array[start + offset].toInt() and 0xff
        }

        fun u16(offset: Int): Int = u8(offset) or (u8(offset + 1) shl 8)
        fun u24(offset: Int): Int = u8(offset) or (u8(offset + 1) shl 8) or (u8(offset + 2) shl 16)
        fun u32(offset: Int): Int = u16(offset) or (u16(offset + 2) shl 16)
        fun u32Long(offset: Int): Long = u32(offset).toLong() and 0xffffffffL

        fun sub(offset: Int, length: Int): Slice {
            check(offset, length)
            return Slice(array, start + offset, length)
        }

        fun utf8(offset: Int, length: Int): String {
            check(offset, length)
            return String(array, start + offset, length, StandardCharsets.UTF_8)
        }

        fun copyBytes(): ByteArray = array.copyOfRange(start, start + size)
    }

    internal class BlobCursor(
        private val data: ByteArray,
        var position: Int = 0,
        private val limit: Int = data.size,
    ) {
        val remaining: Int get() = limit - position

        fun readByte(): Int {
            require(position < limit) { "Truncated metadata blob" }
            return data[position++].toInt() and 0xff
        }

        fun readCompressedUInt(): Int {
            val b0 = readByte()
            return when {
                (b0 and 0x80) == 0 -> b0
                (b0 and 0xc0) == 0x80 -> ((b0 and 0x3f) shl 8) or readByte()
                (b0 and 0xe0) == 0xc0 -> {
                    val b1 = readByte()
                    val b2 = readByte()
                    val b3 = readByte()
                    ((b0 and 0x1f) shl 24) or (b1 shl 16) or (b2 shl 8) or b3
                }
                else -> 0
            }
        }

        fun readBytes(length: Int): ByteArray {
            require(length in 0..remaining) { "Truncated metadata blob payload" }
            val out = data.copyOfRange(position, position + length)
            position += length
            return out
        }
    }

    private data class PeSection(val rva: Int, val virtualSize: Int, val rawOffset: Int, val rawSize: Int)

    private class PeView(bytes: ByteArray) {
        private val file = Slice(bytes, 0, bytes.size)
        private val sections: List<PeSection>
        val metadataSlice: Slice
        val resourcesRva: Int
        val resourcesSize: Int

        init {
            require(file.u16(0) == 0x5a4d) { "Missing MZ DOS header" }
            val peOffset = file.u32(0x3c)
            require(file.u32(peOffset) == 0x00004550) { "Missing PE\\0\\0 signature" }
            val sectionCount = file.u16(peOffset + 6)
            require(sectionCount in 1..32) { "Unsupported PE section count: $sectionCount" }
            val optionalSize = file.u16(peOffset + 20)
            val optional = file.sub(peOffset + 24, optionalSize)
            val dirOffset = when (optional.u16(0)) {
                0x010b -> 96
                0x020b -> 112
                else -> throw IllegalArgumentException("Unsupported PE optional header magic")
            }
            val dirCount = optional.u32(dirOffset - 4)
            require(dirCount > 14) { "PE image has no CLI data directory" }

            val sectionTable = peOffset + 24 + optionalSize
            sections = (0 until sectionCount).map { idx ->
                val sec = file.sub(sectionTable + idx * 40, 40)
                PeSection(
                    rva = sec.u32(12),
                    virtualSize = sec.u32(8),
                    rawOffset = sec.u32(20),
                    rawSize = sec.u32(16),
                )
            }

            val cliDir = optional.sub(dirOffset + 14 * 8, 8)
            val cliRva = cliDir.u32(0)
            val cliSize = cliDir.u32(4)
            require(cliRva > 0 && cliSize >= 72) { "Missing CLI runtime header" }
            val cli = mapSlice(cliRva, cliSize)
            val corFlags = cli.u32(16)
            require((corFlags and 0x01) != 0) { "Only IL-only managed assemblies can be loaded" }

            val metaRva = cli.u32(8)
            val metaSize = cli.u32(12)
            metadataSlice = mapSlice(metaRva, metaSize)
            resourcesRva = cli.u32(24)
            resourcesSize = cli.u32(28)
        }

        fun mapRva(rva: Int): Pair<PeSection, Int> {
            val sec = sections.firstOrNull {
                val span = maxOf(it.virtualSize, it.rawSize)
                rva >= it.rva && (rva - it.rva) < span && (rva - it.rva) < it.rawSize
            } ?: throw IllegalArgumentException("RVA 0x${rva.toString(16)} is outside file-backed sections")
            return sec to (rva - sec.rva)
        }

        fun mapSlice(rva: Int, size: Int): Slice {
            val (sec, rel) = mapRva(rva)
            require(size <= sec.rawSize - rel) { "Slice at RVA 0x${rva.toString(16)} crosses section boundary" }
            return file.sub(sec.rawOffset + rel, size)
        }

        fun readManifestResource(relativeOffset: Int): ByteArray? {
            if (relativeOffset < 0 || relativeOffset + 4 > resourcesSize) return null
            val (sec, rel) = mapRva(resourcesRva + relativeOffset)
            if (sec.rawSize - rel < 4) return null
            val resLength = file.u32(sec.rawOffset + rel)
            if (resLength < 0 || relativeOffset + 4 + resLength > resourcesSize || sec.rawSize - rel - 4 < resLength) {
                return null
            }
            return file.sub(sec.rawOffset + rel + 4, resLength).copyBytes()
        }

        fun readFieldRvaMaxBytes(rva: Int, maxBytes: Int): ByteArray? = try {
            val (sec, rel) = mapRva(rva)
            val available = (sec.rawSize - rel).coerceIn(0, maxBytes)
            if (available > 0) file.sub(sec.rawOffset + rel, available).copyBytes() else null
        } catch (_: Exception) {
            null
        }

        fun readMethodBody(rva: Int, standAloneSigs: List<List<CliTypeTag>>): CilMethodBody {
            val (sec, rel) = mapRva(rva)
            val available = sec.rawSize - rel
            val view = file.sub(sec.rawOffset + rel, available)
            val first = view.u8(0)
            return when (first and 0x03) {
                0x02 -> {
                    val codeSize = first ushr 2
                    CilMethodBody(
                        maxStack = 8,
                        code = view.sub(1, codeSize).copyBytes(),
                        locals = emptyList(),
                    )
                }
                0x03 -> {
                    val flagsAndSize = view.u16(0)
                    val flags = flagsAndSize and 0x0fff
                    val headerBytes = (flagsAndSize ushr 12) * 4
                    require(headerBytes == 12) { "Unsupported CIL fat method header size: $headerBytes" }
                    val maxStack = view.u16(2)
                    val codeSize = view.u32(4)
                    val localSigTok = view.u32(8)
                    val locals = if (localSigTok != 0 && (localSigTok ushr 24) == 0x11) {
                        standAloneSigs.getOrElse((localSigTok and 0x00ffffff) - 1) { emptyList() }
                    } else {
                        emptyList()
                    }
                    val code = view.sub(headerBytes, codeSize).copyBytes()
                    val clauses = ArrayList<CilExceptionClause>()
                    if ((flags and 0x08) != 0) {
                        var secPos = (headerBytes + codeSize + 3) and -4
                        var more = true
                        while (more && secPos + 4 <= view.size) {
                            val kind = view.u8(secPos)
                            val isEh = (kind and 0x3f) == 0x01
                            val isFat = (kind and 0x40) != 0
                            more = (kind and 0x80) != 0
                            val dataSize = if (isFat) view.u24(secPos + 1) else view.u8(secPos + 1)
                            if (isEh && dataSize >= 4) {
                                if (isFat) {
                                    val count = (dataSize - 4) / 24
                                    for (i in 0 until count) {
                                        val c = secPos + 4 + i * 24
                                        clauses += CilExceptionClause(
                                            flags = view.u32(c),
                                            tryOffset = view.u32(c + 4),
                                            tryLength = view.u32(c + 8),
                                            handlerOffset = view.u32(c + 12),
                                            handlerLength = view.u32(c + 16),
                                            catchTypeToken = view.u32(c + 20),
                                        )
                                    }
                                } else {
                                    val count = (dataSize - 4) / 12
                                    for (i in 0 until count) {
                                        val c = secPos + 4 + i * 12
                                        clauses += CilExceptionClause(
                                            flags = view.u16(c),
                                            tryOffset = view.u16(c + 2),
                                            tryLength = view.u8(c + 4),
                                            handlerOffset = view.u16(c + 5),
                                            handlerLength = view.u8(c + 7),
                                            catchTypeToken = view.u32(c + 8),
                                        )
                                    }
                                }
                            }
                            secPos += (dataSize + 3) and -4
                        }
                    }
                    CilMethodBody(maxStack = maxStack.coerceAtLeast(8), code = code, locals = locals, exceptionClauses = clauses)
                }
                else -> throw IllegalArgumentException("Unsupported CIL method header format: ${first and 0x03}")
            }
        }
    }

    private fun parseMetadataStreams(root: Slice): Map<String, Slice> {
        require(root.u32(0) == METADATA_SIGNATURE) { "Missing BSJB metadata signature" }
        val versionLen = root.u32(12)
        require(versionLen in 4..256) { "Invalid metadata version length: $versionLen" }
        var pos = 16 + versionLen
        val streamCount = root.u16(pos + 2)
        require(streamCount in 1..16) { "Unsupported metadata stream count: $streamCount" }
        pos += 4
        val result = LinkedHashMap<String, Slice>(streamCount)
        repeat(streamCount) {
            val streamOffset = root.u32(pos)
            val streamSize = root.u32(pos + 4)
            pos += 8
            val name = StringBuilder()
            while (true) {
                val ch = root.u8(pos++)
                if (ch == 0) break
                name.append(ch.toChar())
            }
            pos = (pos + 3) and -4
            result[name.toString()] = root.sub(streamOffset, streamSize)
        }
        return result
    }

    private sealed interface Col {
        data class Fixed(val width: Int) : Col
        data object Str : Col
        data object Guid : Col
        data object Blob : Col
        data class Table(val id: Int) : Col
        data class Coded(val tagBits: Int, val tables: IntArray) : Col
    }

    private fun colWidth(col: Col, rows: IntArray, wideStr: Boolean, wideGuid: Boolean, wideBlob: Boolean): Int =
        when (col) {
            is Col.Fixed -> col.width
            Col.Str -> if (wideStr) 4 else 2
            Col.Guid -> if (wideGuid) 4 else 2
            Col.Blob -> if (wideBlob) 4 else 2
            is Col.Table -> if (rows[col.id] > 0xffff) 4 else 2
            is Col.Coded -> {
                var largest = 0
                for (t in col.tables) if (t >= 0) largest = maxOf(largest, rows[t])
                if (largest >= (1 shl (16 - col.tagBits))) 4 else 2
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
    private val IMPLEMENTATION = Col.Coded(2, intArrayOf(0x26, 0x23, 0x27))
    private val TYPE_OR_METHOD_DEF = Col.Coded(1, intArrayOf(0x02, 0x06))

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
        arrayOf(F4, tab(0x23)), // 24 AssemblyRefProcessor
        arrayOf(F4, F4, F4, tab(0x23)), // 25 AssemblyRefOS
        arrayOf(F4, STR, BLOB), // 26 File
        arrayOf(F4, F4, STR, STR, IMPLEMENTATION), // 27 ExportedType
        arrayOf(F4, F4, STR, IMPLEMENTATION), // 28 ManifestResource
        arrayOf(tab(0x02), tab(0x02)), // 29 NestedClass
        arrayOf(F2, F2, TYPE_OR_METHOD_DEF, STR), // 2A GenericParam
        arrayOf(METHOD_DEF_OR_REF, BLOB), // 2B MethodSpec
    )
}
