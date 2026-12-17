package org.lumiax.runtimes.silverlight.il

/** Internal experiment for first-party fixture DLLs only. Does not load assemblies or resolve references. */
internal object FirstPartyInt32Assembly {
    private const val MAX_IMAGE_BYTES = 2 * 1024 * 1024
    private const val MAX_BODY_BYTES = 256
    private const val MAX_TABLE_ROWS = 1024

    fun execute(image: ByteArray, namespace: String, typeName: String, methodName: String, argument: Int): Int {
        require(image.size in 1..MAX_IMAGE_BYTES) { "Unsupported assembly size" }
        require(namespace.length <= 255 && typeName.length in 1..255 && methodName.length in 1..255) {
            "Unsupported type or method name length"
        }
        val reader = Pe(Bytes(image.copyOf()))
        val streams = metadataStreams(reader.metadata())
        val tables = streams["#~"] ?: invalid("Missing optimized metadata tables")
        val names = streams["#Strings"] ?: invalid("Missing strings heap")
        val blobs = streams["#Blob"] ?: invalid("Missing blob heap")
        val rva = findMethod(tables, names, blobs, namespace, typeName, methodName)
        return Int32Method.execute(reader.methodBody(rva), argument)
    }

    private fun invalid(message: String): Nothing = throw IllegalArgumentException(message)

    /** Every access stays within the image or the current slice. Unsigned offsets are capped before use. */
    private class Bytes(private val array: ByteArray, private val start: Int = 0, val size: Int = array.size) {
        private fun check(offset: Int, length: Int) {
            require(offset >= 0 && length >= 0 && offset <= size && length <= size - offset) { "Truncated assembly data" }
        }

        fun u8(offset: Int): Int {
            check(offset, 1)
            return array[start + offset].toInt() and 0xff
        }

        fun u16(offset: Int): Int = u8(offset) or (u8(offset + 1) shl 8)

        fun i32(offset: Int): Int = u16(offset) or (u16(offset + 2) shl 16)

        fun smallU32(offset: Int): Int = i32(offset).also {
            require(it in 0..MAX_IMAGE_BYTES) { "Assembly offset or size is outside the supported range" }
        }

        fun slice(offset: Int, length: Int): Bytes {
            check(offset, length)
            return Bytes(array, start + offset, length)
        }

        fun copy(): ByteArray = array.copyOfRange(start, start + size)

        fun matchesName(offset: Int, expected: String): Boolean {
            val encoded = expected.encodeToByteArray()
            if (encoded.size > 255) return false
            for (i in encoded.indices) if (u8(offset + i) != (encoded[i].toInt() and 0xff)) return false
            return u8(offset + encoded.size) == 0
        }
    }

    private data class Section(val rva: Int, val fileOffset: Int, val fileSize: Int)

    private class Pe(private val file: Bytes) {
        private val sections: List<Section>
        private val cli: Bytes

        init {
            require(file.u16(0) == 0x5a4d) { "Missing DOS header" }
            val peOffset = file.smallU32(0x3c)
            require(file.i32(peOffset) == 0x4550) { "Missing PE header" }
            val sectionCount = file.u16(peOffset + 6)
            require(sectionCount in 1..16) { "Unsupported PE section count" }
            val optionalSize = file.u16(peOffset + 20)
            val optional = file.slice(peOffset + 24, optionalSize)
            val directories = when (optional.u16(0)) {
                0x10b -> 96
                0x20b -> 112
                else -> invalid("Unsupported PE format")
            }
            require(optional.smallU32(directories - 4) >= 15) { "PE has no CLI directory" }
            val sectionTable = peOffset + 24 + optionalSize
            sections = (0 until sectionCount).map { index ->
                val section = file.slice(sectionTable + index * 40, 40)
                val virtualSize = section.smallU32(8)
                val rva = section.smallU32(12)
                val rawSize = section.smallU32(16)
                val rawOffset = section.smallU32(20)
                if (rawSize > 0) {
                    require(rawOffset >= sectionTable + sectionCount * 40) { "PE section overlaps its headers" }
                    file.slice(rawOffset, rawSize)
                }
                Section(rva, rawOffset, minOf(virtualSize, rawSize))
            }
            val cliDirectory = optional.slice(directories + 14 * 8, 8)
            val cliSize = cliDirectory.smallU32(4)
            require(cliSize >= 72) { "Missing or short CLI header" }
            cli = map(cliDirectory.smallU32(0), cliSize)
            require(cli.smallU32(0) in 72..cliSize) { "Invalid CLI header size" }
            val flags = cli.i32(16)
            require(flags and 0x11 == 1 && cli.i32(64) == 0 && cli.i32(68) == 0) { "Only pure managed IL images are supported" }
        }

        private fun map(rva: Int, size: Int): Bytes {
            require(rva > 0 && size > 0) { "Assembly data is missing" }
            val section = sections.singleOrNull { rva >= it.rva && rva - it.rva < it.fileSize }
                ?: invalid("Assembly RVA is outside a unique file-backed section")
            val relative = rva - section.rva
            require(size <= section.fileSize - relative) { "Assembly data crosses the end of its section" }
            require(sections.none { it !== section && it.fileSize > 0 && rva < it.rva + it.fileSize && it.rva < rva + size }) {
                "Overlapping PE section mappings"
            }
            return file.slice(section.fileOffset + relative, size)
        }

        fun metadata(): Bytes = map(cli.smallU32(8), cli.smallU32(12))

        fun methodBody(rva: Int): ByteArray {
            val first = map(rva, 1).u8(0)
            val headerSize: Int
            val bodySize: Int
            when (first and 3) {
                2 -> {
                    headerSize = 1
                    bodySize = first ushr 2
                }
                3 -> {
                    val head = map(rva, 12)
                    // Exactly three header words, no extra sections, no local signature.
                    require(head.u16(0) in listOf(0x3003, 0x3013) && head.i32(8) == 0 && head.u16(2) <= 16) {
                        "Unsupported fat method header"
                    }
                    headerSize = 12
                    bodySize = head.smallU32(4)
                }
                else -> invalid("Unsupported managed method header")
            }
            require(bodySize in 1..MAX_BODY_BYTES) { "Invalid managed method body length" }
            return map(rva, headerSize + bodySize).slice(headerSize, bodySize).copy()
        }
    }

    private fun metadataStreams(root: Bytes): Map<String, Bytes> {
        require(root.i32(0) == 0x424a5342) { "Missing CLI metadata root" }
        val versionSize = root.smallU32(12)
        require(versionSize in 4..128 && versionSize % 4 == 0) { "Unsupported metadata version string" }
        var offset = 16 + versionSize
        val streamCount = root.u16(offset + 2)
        require(streamCount in 1..12) { "Unsupported metadata stream count" }
        offset += 4
        val headers = linkedMapOf<String, Pair<Int, Int>>()
        repeat(streamCount) {
            val streamStart = root.smallU32(offset)
            val size = root.smallU32(offset + 4)
            offset += 8
            val name = StringBuilder()
            while (true) {
                val value = root.u8(offset++)
                if (value == 0) break
                require(name.length < 31 && value in 0x21..0x7e) { "Invalid metadata stream name" }
                name.append(value.toChar())
            }
            offset = (offset + 3) and -4
            require(headers.put(name.toString(), streamStart to size) == null) { "Duplicate metadata stream" }
        }
        var end = offset
        for ((start, size) in headers.values.sortedBy { it.first }) {
            require(start >= end && start % 4 == 0) { "Overlapping or unaligned metadata streams" }
            end = start + size
        }
        return headers.mapValues { (_, range) -> root.slice(range.first, range.second) }
    }

    private fun findMethod(tables: Bytes, names: Bytes, blobs: Bytes, namespace: String, type: String, method: String): Int {
        require(tables.u8(4) == 2 && tables.u8(6) == 0) { "Only version 2 narrow metadata tables are supported" }
        val rowCounts = IntArray(64)
        var offset = 24
        for (id in rowCounts.indices) {
            val mask = tables.u8(8 + id / 8)
            if (mask and (1 shl (id % 8)) == 0) continue
            rowCounts[id] = tables.smallU32(offset)
            require(rowCounts[id] <= MAX_TABLE_ROWS) { "Metadata table exceeds the fixture row limit" }
            offset += 4
        }
        require(rowCounts[3] == 0 && rowCounts[5] == 0 && rowCounts[7] == 0) { "Metadata pointer tables are unsupported" }
        // ECMA-335 II.22. Narrow heap indexes and the row limit make all coded/table indexes 2 bytes here.
        val typeOffset = offset + rowCounts[0] * 10 + rowCounts[1] * 6
        val methodOffset = typeOffset + rowCounts[2] * 14 + rowCounts[4] * 6
        val types = tables.slice(typeOffset, rowCounts[2] * 14)
        val methods = tables.slice(methodOffset, rowCounts[6] * 14)
        val methodCount = rowCounts[6]
        var candidate: Int? = null
        var typeFound = false
        var previousStart = 1
        for (row in 0 until rowCounts[2]) {
            val at = row * 14
            val first = types.u16(at + 12)
            val lastExclusive = if (row + 1 < rowCounts[2]) types.u16(at + 26) else methodCount + 1
            require(first in previousStart..(methodCount + 1) && lastExclusive in first..(methodCount + 1)) {
                "Invalid TypeDef method-list indexes"
            }
            if (row == 0) require(first == 1) { "Orphaned MethodDef rows" }
            previousStart = first
            if (!names.matchesName(types.u16(at + 4), type) || !names.matchesName(types.u16(at + 6), namespace)) continue
            require(!typeFound && types.i32(at) and 7 == 1) { "Ambiguous or non-public top-level type" }
            typeFound = true
            for (index in first until lastExclusive) {
                val definition = (index - 1) * 14
                if (!names.matchesName(methods.u16(definition + 8), method)) continue
                require(candidate == null) { "Ambiguous fixture method" }
                val implFlags = methods.u16(definition + 4)
                val flags = methods.u16(definition + 6)
                require(implFlags == 0 && flags in listOf(0x16, 0x96)) { "Only plain public static IL methods are supported" }
                val signature = methods.u16(definition + 10)
                require(signature > 0 && blobs.u8(signature) == 4 && blobs.u8(signature + 1) == 0 &&
                    blobs.u8(signature + 2) == 1 && blobs.u8(signature + 3) == 8 && blobs.u8(signature + 4) == 8
                ) { "Fixture method signature must be static int32 (int32)" }
                candidate = methods.smallU32(definition)
            }
        }
        return candidate ?: invalid("Named fixture method not found")
    }
}
