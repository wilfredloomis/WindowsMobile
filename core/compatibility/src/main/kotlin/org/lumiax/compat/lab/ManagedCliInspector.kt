package org.lumiax.compat.lab

import java.nio.charset.StandardCharsets

/** A P/Invoke (`[DllImport]`) declaration extracted from ECMA-335 `ImplMap` + `ModuleRef`. */
data class PInvokeImport(
    val moduleName: String,
    val entryPoint: String,
    val mappingFlags: Int = 0,
)

/** Static metadata summary extracted from a managed PE/CLI assembly (`.dll` / `.exe`). */
data class ManagedAssemblyAnalysis(
    val path: String,
    val assemblyName: String,
    val metadataVersion: String,
    val isWinMd: Boolean,
    val assemblyReferences: List<String>,
    val typeReferences: List<String>,
    val pinvokeImports: List<PInvokeImport>,
)

/**
 * Lightweight, bounds-checked ECMA-335 PE/CLI metadata inspector used by the
 * Compatibility Lab to extract `AssemblyRef`, `TypeRef`, `ModuleRef`, and
 * `ImplMap` (P/Invoke) entries from managed Windows Phone assemblies.
 */
object ManagedCliInspector {

    private const val PE_SIGNATURE = 0x00004550
    private const val BSJB_SIGNATURE = 0x424A5342

    // ECMA-335 metadata table IDs
    private const val TBL_MODULE = 0x00
    private const val TBL_TYPEREF = 0x01
    private const val TBL_TYPEDEF = 0x02
    private const val TBL_FIELD = 0x04
    private const val TBL_METHODDEF = 0x06
    private const val TBL_PARAM = 0x08
    private const val TBL_INTERFACEIMPL = 0x09
    private const val TBL_MEMBERREF = 0x0A
    private const val TBL_CONSTANT = 0x0B
    private const val TBL_CUSTOMATTRIBUTE = 0x0C
    private const val TBL_FIELDMARSHAL = 0x0D
    private const val TBL_DECLSECURITY = 0x0E
    private const val TBL_CLASSLAYOUT = 0x0F
    private const val TBL_FIELDLAYOUT = 0x10
    private const val TBL_STANDALONESIG = 0x11
    private const val TBL_EVENTMAP = 0x12
    private const val TBL_EVENT = 0x14
    private const val TBL_PROPERTYMAP = 0x15
    private const val TBL_PROPERTY = 0x17
    private const val TBL_METHODSEMANTICS = 0x18
    private const val TBL_METHODIMPL = 0x19
    private const val TBL_MODULEREF = 0x1A
    private const val TBL_TYPESPEC = 0x1B
    private const val TBL_IMPLMAP = 0x1C
    private const val TBL_FIELDRVA = 0x1D
    private const val TBL_ASSEMBLY = 0x20
    private const val TBL_ASSEMBLYREF = 0x23

    private data class Section(
        val virtualAddress: Int,
        val virtualSize: Int,
        val rawOffset: Int,
        val rawSize: Int,
    )

    fun inspect(path: String, bytes: ByteArray): ManagedAssemblyAnalysis? {
        if (bytes.size < 0x80) return null
        if (bytes[0] != 'M'.code.toByte() || bytes[1] != 'Z'.code.toByte()) return null
        val peOff = u32(bytes, 0x3C)
        if (peOff < 0 || peOff + 24 > bytes.size || u32(bytes, peOff) != PE_SIGNATURE) return null

        val sectionCount = u16(bytes, peOff + 6)
        val optSize = u16(bytes, peOff + 20)
        val optOff = peOff + 24
        if (optOff + optSize > bytes.size || optSize < 96) return null
        val optMagic = u16(bytes, optOff)
        val isPe32Plus = optMagic == 0x20B
        val ddOff = optOff + if (isPe32Plus) 112 else 96
        // CLR header is data directory index 14
        val clrDirOff = ddOff + 14 * 8
        if (clrDirOff + 8 > optOff + optSize) return null
        val clrRva = u32(bytes, clrDirOff)
        val clrSize = u32(bytes, clrDirOff + 4)
        if (clrRva == 0 || clrSize < 16) return null

        val sections = ArrayList<Section>(sectionCount)
        var secOff = optOff + optSize
        for (i in 0 until sectionCount) {
            if (secOff + 40 > bytes.size) break
            sections += Section(
                virtualAddress = u32(bytes, secOff + 12),
                virtualSize = u32(bytes, secOff + 8),
                rawOffset = u32(bytes, secOff + 20),
                rawSize = u32(bytes, secOff + 16),
            )
            secOff += 40
        }

        fun rvaToOff(rva: Int): Int? {
            for (s in sections) {
                val span = maxOf(s.virtualSize, s.rawSize)
                if (rva >= s.virtualAddress && rva.toLong() < s.virtualAddress.toLong() + span) {
                    val off = s.rawOffset + (rva - s.virtualAddress)
                    return off.takeIf { it in bytes.indices }
                }
            }
            return null
        }

        val clrOff = rvaToOff(clrRva) ?: return null
        if (clrOff + 16 > bytes.size) return null
        val mdRva = u32(bytes, clrOff + 8)
        val mdSize = u32(bytes, clrOff + 12)
        val mdOff = rvaToOff(mdRva) ?: return null
        if (mdOff + 16 > bytes.size || u32(bytes, mdOff) != BSJB_SIGNATURE) return null

        val verLen = u32(bytes, mdOff + 12)
        if (verLen < 0 || mdOff + 16 + verLen + 4 > bytes.size) return null
        val versionStr = String(bytes, mdOff + 16, verLen, StandardCharsets.UTF_8).trimEnd('\u0000')
        val paddedVer = (verLen + 3) and 3.inv()
        val flagsOff = mdOff + 16 + paddedVer
        val streamCount = u16(bytes, flagsOff + 2)

        var stringsOff = -1
        var stringsSize = 0
        var tablesOff = -1
        var cur = flagsOff + 4
        for (i in 0 until streamCount) {
            if (cur + 8 > bytes.size) break
            val relOff = u32(bytes, cur)
            val size = u32(bytes, cur + 4)
            cur += 8
            val nameStart = cur
            while (cur < bytes.size && bytes[cur].toInt() != 0) cur++
            val streamName = String(bytes, nameStart, cur - nameStart, StandardCharsets.US_ASCII)
            cur++
            cur = (cur + 3) and 3.inv()
            when (streamName) {
                "#Strings" -> {
                    stringsOff = mdOff + relOff
                    stringsSize = size
                }
                "#~", "#-" -> {
                    tablesOff = mdOff + relOff
                }
            }
        }
        if (tablesOff < 0 || stringsOff < 0 || tablesOff + 24 > bytes.size) return null

        val heapSizes = bytes[tablesOff + 6].toInt() and 0xFF
        val strIdxSize = if ((heapSizes and 0x01) != 0) 4 else 2
        val guidIdxSize = if ((heapSizes and 0x02) != 0) 4 else 2
        val blobIdxSize = if ((heapSizes and 0x04) != 0) 4 else 2
        val validMask = u64(bytes, tablesOff + 8)

        val rowCounts = IntArray(64)
        var pos = tablesOff + 24
        for (t in 0 until 64) {
            if (((validMask ushr t) and 1L) != 0L) {
                if (pos + 4 > bytes.size) return null
                rowCounts[t] = u32(bytes, pos)
                pos += 4
            }
        }

        fun tblIdx(tbl: Int): Int = if (rowCounts[tbl] < 65536) 2 else 4
        fun codedIdx(bits: Int, vararg tables: Int): Int {
            val maxRows = tables.maxOfOrNull { rowCounts[it] } ?: 0
            return if (maxRows < (1 shl (16 - bits))) 2 else 4
        }

        fun readIdx(offset: Int, size: Int): Int = if (size == 4) u32(bytes, offset) else u16(bytes, offset)
        fun readStr(idx: Int): String {
            if (idx <= 0 || stringsOff + idx >= bytes.size) return ""
            val start = stringsOff + idx
            val limit = minOf(stringsOff + stringsSize, bytes.size)
            var end = start
            while (end < limit && bytes[end].toInt() != 0) end++
            return String(bytes, start, end - start, StandardCharsets.UTF_8)
        }

        // Coded index sizes needed up to AssemblyRef (0x23)
        val resScopeSize = codedIdx(2, TBL_MODULE, TBL_MODULEREF, TBL_ASSEMBLYREF, TBL_TYPEREF)
        val typeDefOrRefSize = codedIdx(2, TBL_TYPEDEF, TBL_TYPEREF, TBL_TYPESPEC)
        val memberRefParentSize = codedIdx(3, TBL_TYPEDEF, TBL_TYPEREF, TBL_MODULEREF, TBL_METHODDEF, TBL_TYPESPEC)
        val hasConstantSize = codedIdx(2, TBL_FIELD, TBL_PARAM, TBL_PROPERTY)
        val hasCustomAttrSize = codedIdx(
            5, TBL_METHODDEF, TBL_FIELD, TBL_TYPEREF, TBL_TYPEDEF, TBL_PARAM, TBL_INTERFACEIMPL,
            TBL_MEMBERREF, TBL_MODULE, TBL_DECLSECURITY, TBL_PROPERTY, TBL_EVENT, TBL_STANDALONESIG,
            TBL_MODULEREF, TBL_TYPESPEC, TBL_ASSEMBLY, TBL_ASSEMBLYREF,
        )
        val customAttrTypeSize = codedIdx(3, TBL_METHODDEF, TBL_MEMBERREF)
        val hasFieldMarshalSize = codedIdx(1, TBL_FIELD, TBL_PARAM)
        val hasDeclSecSize = codedIdx(2, TBL_TYPEDEF, TBL_METHODDEF, TBL_ASSEMBLY)
        val hasSemanticsSize = codedIdx(1, TBL_EVENT, TBL_PROPERTY)
        val methodDefOrRefSize = codedIdx(1, TBL_METHODDEF, TBL_MEMBERREF)
        val memberForwardedSize = codedIdx(1, TBL_FIELD, TBL_METHODDEF)

        fun rowSize(tbl: Int): Int = when (tbl) {
            TBL_MODULE -> 2 + strIdxSize + guidIdxSize * 3
            TBL_TYPEREF -> resScopeSize + strIdxSize * 2
            TBL_TYPEDEF -> 4 + strIdxSize * 2 + typeDefOrRefSize + tblIdx(TBL_FIELD) + tblIdx(TBL_METHODDEF)
            TBL_FIELD -> 2 + strIdxSize + blobIdxSize
            TBL_METHODDEF -> 4 + 2 + 2 + strIdxSize + blobIdxSize + tblIdx(TBL_PARAM)
            TBL_PARAM -> 2 + 2 + strIdxSize
            TBL_INTERFACEIMPL -> tblIdx(TBL_TYPEDEF) + typeDefOrRefSize
            TBL_MEMBERREF -> memberRefParentSize + strIdxSize + blobIdxSize
            TBL_CONSTANT -> 2 + hasConstantSize + blobIdxSize
            TBL_CUSTOMATTRIBUTE -> hasCustomAttrSize + customAttrTypeSize + blobIdxSize
            TBL_FIELDMARSHAL -> hasFieldMarshalSize + blobIdxSize
            TBL_DECLSECURITY -> 2 + hasDeclSecSize + blobIdxSize
            TBL_CLASSLAYOUT -> 2 + 4 + tblIdx(TBL_TYPEDEF)
            TBL_FIELDLAYOUT -> 4 + tblIdx(TBL_FIELD)
            TBL_STANDALONESIG -> blobIdxSize
            TBL_EVENTMAP -> tblIdx(TBL_TYPEDEF) + tblIdx(TBL_EVENT)
            TBL_EVENT -> 2 + strIdxSize + typeDefOrRefSize
            TBL_PROPERTYMAP -> tblIdx(TBL_TYPEDEF) + tblIdx(TBL_PROPERTY)
            TBL_PROPERTY -> 2 + strIdxSize + blobIdxSize
            TBL_METHODSEMANTICS -> 2 + tblIdx(TBL_METHODDEF) + hasSemanticsSize
            TBL_METHODIMPL -> tblIdx(TBL_TYPEDEF) + methodDefOrRefSize * 2
            TBL_MODULEREF -> strIdxSize
            TBL_TYPESPEC -> blobIdxSize
            TBL_IMPLMAP -> 2 + memberForwardedSize + strIdxSize + tblIdx(TBL_MODULEREF)
            TBL_FIELDRVA -> 4 + tblIdx(TBL_FIELD)
            TBL_ASSEMBLY -> 4 + 2 * 4 + 4 + blobIdxSize + strIdxSize * 2
            TBL_ASSEMBLYREF -> 2 * 4 + 4 + blobIdxSize + strIdxSize * 2 + blobIdxSize
            else -> -1
        }

        val tableOffsets = IntArray(64) { -1 }
        var curPos = pos
        for (t in 0..TBL_ASSEMBLYREF) {
            val count = rowCounts[t]
            if (count <= 0) continue
            val rs = rowSize(t)
            if (rs < 0) break // unknown intermediate table present before AssemblyRef
            tableOffsets[t] = curPos
            curPos += count * rs
            if (curPos > bytes.size) return null
        }

        // Read ModuleRef names (1-based)
        val moduleRefs = ArrayList<String>()
        if (tableOffsets[TBL_MODULEREF] >= 0) {
            var p = tableOffsets[TBL_MODULEREF]
            val rs = rowSize(TBL_MODULEREF)
            for (i in 0 until rowCounts[TBL_MODULEREF]) {
                moduleRefs += readStr(readIdx(p, strIdxSize))
                p += rs
            }
        }

        // Read ImplMap (P/Invoke) entries
        val pinvokes = ArrayList<PInvokeImport>()
        if (tableOffsets[TBL_IMPLMAP] >= 0) {
            var p = tableOffsets[TBL_IMPLMAP]
            val rs = rowSize(TBL_IMPLMAP)
            val modRefSize = tblIdx(TBL_MODULEREF)
            for (i in 0 until rowCounts[TBL_IMPLMAP]) {
                val flags = u16(bytes, p)
                val entryName = readStr(readIdx(p + 2 + memberForwardedSize, strIdxSize))
                val modIdx = readIdx(p + 2 + memberForwardedSize + strIdxSize, modRefSize)
                val modName = moduleRefs.getOrNull(modIdx - 1).orEmpty()
                if (modName.isNotEmpty() && entryName.isNotEmpty()) {
                    pinvokes += PInvokeImport(modName, entryName, flags)
                }
                p += rs
            }
        }

        // Read TypeRef entries
        val typeRefs = LinkedHashSet<String>()
        if (tableOffsets[TBL_TYPEREF] >= 0) {
            var p = tableOffsets[TBL_TYPEREF]
            val rs = rowSize(TBL_TYPEREF)
            for (i in 0 until rowCounts[TBL_TYPEREF]) {
                val name = readStr(readIdx(p + resScopeSize, strIdxSize))
                val ns = readStr(readIdx(p + resScopeSize + strIdxSize, strIdxSize))
                if (name.isNotEmpty()) {
                    typeRefs += if (ns.isEmpty()) name else "$ns.$name"
                }
                p += rs
            }
        }

        // Read Assembly name (or fallback to Module name)
        var assemblyName = ""
        if (tableOffsets[TBL_ASSEMBLY] >= 0 && rowCounts[TBL_ASSEMBLY] > 0) {
            val p = tableOffsets[TBL_ASSEMBLY]
            assemblyName = readStr(readIdx(p + 4 + 8 + 4 + blobIdxSize, strIdxSize))
        }
        if (assemblyName.isEmpty() && tableOffsets[TBL_MODULE] >= 0 && rowCounts[TBL_MODULE] > 0) {
            assemblyName = readStr(readIdx(tableOffsets[TBL_MODULE] + 2, strIdxSize))
        }
        if (assemblyName.isEmpty()) {
            assemblyName = path.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')
        }

        // Read AssemblyRef names
        val asmRefs = LinkedHashSet<String>()
        if (tableOffsets[TBL_ASSEMBLYREF] >= 0) {
            var p = tableOffsets[TBL_ASSEMBLYREF]
            val rs = rowSize(TBL_ASSEMBLYREF)
            for (i in 0 until rowCounts[TBL_ASSEMBLYREF]) {
                val refName = readStr(readIdx(p + 8 + 4 + blobIdxSize, strIdxSize))
                if (refName.isNotEmpty()) asmRefs += refName
                p += rs
            }
        }

        val isWinMd = path.endsWith(".winmd", ignoreCase = true) ||
            versionStr.contains("WindowsRuntime", ignoreCase = true)

        return ManagedAssemblyAnalysis(
            path = path,
            assemblyName = assemblyName,
            metadataVersion = versionStr,
            isWinMd = isWinMd,
            assemblyReferences = asmRefs.toList(),
            typeReferences = typeRefs.toList(),
            pinvokeImports = pinvokes,
        )
    }

    private fun u16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun u32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun u64(b: ByteArray, off: Int): Long =
        (u32(b, off).toLong() and 0xFFFFFFFFL) or ((u32(b, off + 4).toLong() and 0xFFFFFFFFL) shl 32)
}
