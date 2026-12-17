package org.lumiax.packages

import org.lumiax.packages.binary.NativeBinaryAnalyzer
import org.lumiax.packages.binary.NativeBinaryInfo
import org.lumiax.packages.binary.PeMachine
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.LinkedHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Builds ZIP-based sample packages in memory. */
internal class SamplePackageBuilder {
    private val files = LinkedHashMap<String, ByteArray>()

    fun file(name: String, content: ByteArray): SamplePackageBuilder = apply { files[name] = content }

    fun file(name: String, content: String): SamplePackageBuilder = file(name, content.toByteArray(Charsets.UTF_8))

    fun build(): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for ((name, content) in files) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }
}

/** Minimal valid PE32 image with one section, used as a binary fixture. */
internal object MinimalPe {
    private const val OPTIONAL_HEADER_OFFSET = 0x58
    private const val SECTION_OFFSET = 0x138
    private const val SECTION_RVA = 0x1000
    private const val SECTION_RAW = 0x400
    private const val IMAGE_SIZE = 0x600

    /**
     * @param clrFlags non-null values mark the image as managed and become its CLR CorFlags
     *   (1 = IL only, 2 = 32-bit required).
     * @param references optional AssemblyRef names to write into a valid BSJB metadata stream.
     */
    fun image(
        machine: Int,
        isDll: Boolean = true,
        clrFlags: Int? = null,
        references: List<String> = emptyList(),
        sectionName: String = ".text",
        sectionCharacteristics: Int = 0,
    ): ByteArray {
        val metadataBytes = if (clrFlags != null && references.isNotEmpty()) buildMetadata(references) else null
        val rawSize = maxOf(0x200, 0x48 + (metadataBytes?.size ?: 0))
        val buffer = ByteBuffer.allocate(SECTION_RAW + rawSize + 64).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(0, 'M'.code.toByte())
        buffer.put(1, 'Z'.code.toByte())
        buffer.putInt(0x3c, 0x40)
        buffer.putInt(0x40, 0x00004550) // "PE\0\0"
        buffer.putShort(0x44, machine.toShort())
        buffer.putShort(0x46, 1) // NumberOfSections
        buffer.putShort(0x54, 0xe0) // SizeOfOptionalHeader
        buffer.putShort(0x56, if (isDll) 0x2100 else 0x0102)
        buffer.putShort(OPTIONAL_HEADER_OFFSET, 0x10b) // PE32
        buffer.putInt(OPTIONAL_HEADER_OFFSET + 92, 16) // NumberOfRvaAndSizes
        if (clrFlags != null) {
            buffer.putInt(OPTIONAL_HEADER_OFFSET + 96 + 14 * 8, SECTION_RVA) // CLR runtime header directory
            buffer.putInt(OPTIONAL_HEADER_OFFSET + 96 + 14 * 8 + 4, 72)
        }
        buffer.put(SECTION_OFFSET, sectionName.take(8).toByteArray(Charsets.US_ASCII))
        buffer.putInt(SECTION_OFFSET + 8, maxOf(0x1000, rawSize)) // VirtualSize
        buffer.putInt(SECTION_OFFSET + 12, SECTION_RVA) // VirtualAddress
        buffer.putInt(SECTION_OFFSET + 16, rawSize) // SizeOfRawData
        buffer.putInt(SECTION_OFFSET + 20, SECTION_RAW) // PointerToRawData
        buffer.putInt(SECTION_OFFSET + 36, sectionCharacteristics)
        if (clrFlags != null) {
            buffer.putInt(SECTION_RAW, 72) // cb
            buffer.putShort(SECTION_RAW + 4, 2)
            buffer.putShort(SECTION_RAW + 6, 5)
            if (metadataBytes != null) {
                buffer.putInt(SECTION_RAW + 8, SECTION_RVA + 0x48)
                buffer.putInt(SECTION_RAW + 12, metadataBytes.size)
            }
            buffer.putInt(SECTION_RAW + 16, clrFlags) // CorFlags
            if (metadataBytes != null) {
                buffer.position(SECTION_RAW + 0x48)
                buffer.put(metadataBytes)
            }
        }
        return buffer.array()
    }

    private fun buildMetadata(references: List<String>): ByteArray {
        val strings = ByteArrayOutputStream().apply { write(0) }
        fun addString(value: String): Int {
            val offset = strings.size()
            strings.write(value.toByteArray(Charsets.UTF_8))
            strings.write(0)
            return offset
        }
        val moduleName = addString("App.dll")
        val assemblyName = addString("Contoso.App")
        val refOffsets = references.map { addString(it) }
        while (strings.size() % 4 != 0) strings.write(0)
        val stringsBytes = strings.toByteArray()

        val tablesBuf = ByteBuffer.allocate(24 + 12 + 10 + 22 + references.size * 20).order(ByteOrder.LITTLE_ENDIAN)
        tablesBuf.putInt(0)
        tablesBuf.put(2)
        tablesBuf.put(0)
        tablesBuf.put(0)
        tablesBuf.put(1)
        tablesBuf.putLong((1L shl 0x00) or (1L shl 0x20) or (1L shl 0x23))
        tablesBuf.putLong(0L)
        tablesBuf.putInt(1)
        tablesBuf.putInt(1)
        tablesBuf.putInt(references.size)
        tablesBuf.putShort(0)
        tablesBuf.putShort(moduleName.toShort())
        tablesBuf.putShort(0)
        tablesBuf.putShort(0)
        tablesBuf.putShort(0)
        tablesBuf.putInt(0x8004)
        tablesBuf.putShort(1)
        tablesBuf.putShort(0)
        tablesBuf.putShort(0)
        tablesBuf.putShort(0)
        tablesBuf.putInt(0)
        tablesBuf.putShort(0)
        tablesBuf.putShort(assemblyName.toShort())
        tablesBuf.putShort(0)
        refOffsets.forEach { offset ->
            tablesBuf.putShort(2)
            tablesBuf.putShort(0)
            tablesBuf.putShort(5)
            tablesBuf.putShort(0)
            tablesBuf.putInt(0)
            tablesBuf.putShort(0)
            tablesBuf.putShort(offset.toShort())
            tablesBuf.putShort(0)
            tablesBuf.putShort(0)
        }
        val tablesBytes = tablesBuf.array()

        val headerSize = 16 + 12 + 4 + 12 + 20
        val tablesOffset = headerSize
        val stringsOffset = tablesOffset + tablesBytes.size
        val out = ByteBuffer.allocate(stringsOffset + stringsBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(0x424a5342)
        out.putShort(1)
        out.putShort(1)
        out.putInt(0)
        out.putInt(12)
        out.put("v4.0.30319\u0000\u0000".toByteArray(Charsets.US_ASCII))
        out.putShort(0)
        out.putShort(2)
        out.putInt(tablesOffset)
        out.putInt(tablesBytes.size)
        out.put("#~\u0000\u0000".toByteArray(Charsets.US_ASCII))
        out.putInt(stringsOffset)
        out.putInt(stringsBytes.size)
        out.put("#Strings\u0000\u0000\u0000\u0000".toByteArray(Charsets.US_ASCII))
        out.put(tablesBytes)
        out.put(stringsBytes)
        return out.array()
    }
}

/** Scripted analyzer: reports fixed facts per archive path. */
internal class FakeBinaryAnalyzer(private val facts: Map<String, NativeBinaryInfo>) : NativeBinaryAnalyzer {
    val analyzed = ArrayList<String>()

    override fun analyze(bytes: ByteArray, path: String): NativeBinaryInfo {
        analyzed += path
        return facts[path] ?: error("No scripted facts for $path")
    }

    companion object {
        fun managed(vararg paths: String) = FakeBinaryAnalyzer(
            paths.associateWith {
                NativeBinaryInfo(it, PeMachine.X86, isManaged = true, ilOnly = true, requires32Bit = false, isDll = true)
            },
        )

        fun nativeArm(vararg paths: String) = FakeBinaryAnalyzer(
            paths.associateWith {
                NativeBinaryInfo(it, PeMachine.ARM, isManaged = false, ilOnly = false, requires32Bit = false, isDll = true)
            },
        )
    }
}
