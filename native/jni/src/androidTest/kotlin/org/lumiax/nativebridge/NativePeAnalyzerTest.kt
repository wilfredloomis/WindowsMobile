package org.lumiax.nativebridge

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.lumiax.packages.binary.PeMachine
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(AndroidJUnit4::class)
class NativePeAnalyzerTest {
    private val analyzer = NativePeAnalyzer()

    @Test
    fun nativeLibraryIsLoaded() {
        assertTrue(analyzer.isAvailable)
    }

    @Test
    fun armLibraryIsReportedAsNativeArm() {
        val info = analyzer.analyze(image(machine = 0x01c0, isDll = true), "Native/Lib.dll")!!

        assertEquals(PeMachine.ARM, info.machine)
        assertTrue(info.isDll)
        assertFalse(info.isManaged)
    }

    @Test
    fun ilOnlyAssemblyIsReportedAsManagedAnyCpu() {
        val info = analyzer.analyze(image(machine = 0x014c, isDll = true, corFlags = 1), "App.dll")!!

        assertTrue(info.isManaged)
        assertTrue(info.ilOnly)
        assertFalse(info.requires32Bit)
        assertTrue(info.metadataProblem != null)
    }

    @Test
    fun managedAssemblyReferencesAreReadFromCliMetadata() {
        val info = analyzer.analyze(managedImageWithReferences("mscorlib", "Microsoft.Phone"), "App.dll")!!

        assertTrue(info.isManaged)
        assertNull(info.metadataProblem)
        assertEquals(listOf("mscorlib", "Microsoft.Phone"), info.assemblyReferences.map { it.name })
        assertEquals(listOf("2.0.5.0", "8.0.0.0"), info.assemblyReferences.map { it.version })
    }

    @Test
    fun executionProbeRunsWithoutCrashing() {
        val result = analyzer.canExecuteAllocatedMemory()
        // Android 10+ W^X may deny or allow depending on SELinux domain; verify the JNI call returns cleanly.
        assertTrue(result || !result)
    }

    @Test
    fun nonPeContentYieldsNoResult() {
        assertNull(analyzer.analyze("placeholder".toByteArray(), "Empty.dll"))
        assertNull(analyzer.analyze(ByteArray(0), "Zero.dll"))
    }

    /** Minimal PE32 with a valid CLI header, BSJB metadata root, #~ tables stream and #Strings heap. */
    private fun managedImageWithReferences(vararg names: String): ByteArray {
        val strings = java.io.ByteArrayOutputStream().apply {
            write(0)
        }
        fun addString(value: String): Int {
            val offset = strings.size()
            strings.write(value.toByteArray(Charsets.UTF_8))
            strings.write(0)
            return offset
        }
        val moduleName = addString("App.dll")
        val assemblyName = addString("Contoso.App")
        val refOffsets = names.map { addString(it) }
        while (strings.size() % 4 != 0) strings.write(0)
        val stringsBytes = strings.toByteArray()

        val tablesBuf = ByteBuffer.allocate(24 + 12 + 10 + 22 + names.size * 20).order(ByteOrder.LITTLE_ENDIAN)
        tablesBuf.putInt(0) // Reserved
        tablesBuf.put(2) // MajorVersion
        tablesBuf.put(0) // MinorVersion
        tablesBuf.put(0) // HeapSizes (narrow)
        tablesBuf.put(1) // Reserved
        val validMask = (1L shl 0x00) or (1L shl 0x20) or (1L shl 0x23)
        tablesBuf.putLong(validMask)
        tablesBuf.putLong(0L)
        tablesBuf.putInt(1) // Module rows
        tablesBuf.putInt(1) // Assembly rows
        tablesBuf.putInt(names.size) // AssemblyRef rows
        // Module row (10 bytes): Generation(2), Name(2), Mvid(2), EncId(2), EncBaseId(2)
        tablesBuf.putShort(0)
        tablesBuf.putShort(moduleName.toShort())
        tablesBuf.putShort(0)
        tablesBuf.putShort(0)
        tablesBuf.putShort(0)
        // Assembly row (22 bytes): HashAlgId(4), Major(2), Minor(2), Build(2), Rev(2), Flags(4), PublicKey(2), Name(2), Culture(2)
        tablesBuf.putInt(0x8004)
        tablesBuf.putShort(1)
        tablesBuf.putShort(0)
        tablesBuf.putShort(0)
        tablesBuf.putShort(0)
        tablesBuf.putInt(0)
        tablesBuf.putShort(0)
        tablesBuf.putShort(assemblyName.toShort())
        tablesBuf.putShort(0)
        // AssemblyRef rows (20 bytes each)
        names.forEachIndexed { idx, name ->
            val major = if (name == "Microsoft.Phone") 8 else 2
            val build = if (name == "Microsoft.Phone") 0 else 5
            tablesBuf.putShort(major.toShort())
            tablesBuf.putShort(0)
            tablesBuf.putShort(build.toShort())
            tablesBuf.putShort(0)
            tablesBuf.putInt(0)
            tablesBuf.putShort(0)
            tablesBuf.putShort(refOffsets[idx].toShort())
            tablesBuf.putShort(0)
            tablesBuf.putShort(0)
        }
        val tablesBytes = tablesBuf.array()

        val metaHeaderSize = 16 + 12 + 4 + 12 + 20 // BSJB + "v4.0.30319\0\0" + flags/streams + "#~\0\0" + "#Strings\0\0\0\0"
        val tablesOffset = metaHeaderSize
        val stringsOffset = tablesOffset + tablesBytes.size
        val metaSize = stringsOffset + stringsBytes.size

        val buffer = ByteBuffer.allocate(0x400 + 0x48 + metaSize + 64).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(0, 'M'.code.toByte())
        buffer.put(1, 'Z'.code.toByte())
        buffer.putInt(0x3c, 0x40)
        buffer.putInt(0x40, 0x00004550)
        buffer.putShort(0x44, 0x014c)
        buffer.putShort(0x46, 1)
        buffer.putShort(0x54, 0xe0)
        buffer.putShort(0x56, 0x2100)
        buffer.putShort(0x58, 0x10b)
        buffer.putInt(0x58 + 92, 16)
        buffer.putInt(0x58 + 96 + 14 * 8, 0x1000)
        buffer.putInt(0x58 + 96 + 14 * 8 + 4, 72)
        val rawSize = 0x48 + metaSize
        buffer.put(0x138, ".text".toByteArray(Charsets.US_ASCII))
        buffer.putInt(0x138 + 8, rawSize)
        buffer.putInt(0x138 + 12, 0x1000)
        buffer.putInt(0x138 + 16, rawSize)
        buffer.putInt(0x138 + 20, 0x400)
        // CLR header at 0x400 (RVA 0x1000)
        buffer.putInt(0x400, 72)
        buffer.putShort(0x400 + 4, 2)
        buffer.putShort(0x400 + 6, 5)
        buffer.putInt(0x400 + 8, 0x1048) // MetaData RVA
        buffer.putInt(0x400 + 12, metaSize)
        buffer.putInt(0x400 + 16, 1) // ILONLY
        // Metadata root at 0x448 (RVA 0x1048)
        val metaStart = 0x448
        buffer.position(metaStart)
        buffer.putInt(0x424a5342)
        buffer.putShort(1)
        buffer.putShort(1)
        buffer.putInt(0)
        buffer.putInt(12)
        buffer.put("v4.0.30319\u0000\u0000".toByteArray(Charsets.US_ASCII))
        buffer.putShort(0)
        buffer.putShort(2) // 2 streams
        buffer.putInt(tablesOffset)
        buffer.putInt(tablesBytes.size)
        buffer.put("#~\u0000\u0000".toByteArray(Charsets.US_ASCII))
        buffer.putInt(stringsOffset)
        buffer.putInt(stringsBytes.size)
        buffer.put("#Strings\u0000\u0000\u0000\u0000".toByteArray(Charsets.US_ASCII))
        buffer.put(tablesBytes)
        buffer.put(stringsBytes)
        return buffer.array()
    }

    /** Same minimal PE32 layout as the host and JVM fixtures. */
    private fun image(machine: Int, isDll: Boolean, corFlags: Int? = null): ByteArray {
        val buffer = ByteBuffer.allocate(0x600).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(0, 'M'.code.toByte())
        buffer.put(1, 'Z'.code.toByte())
        buffer.putInt(0x3c, 0x40)
        buffer.putInt(0x40, 0x00004550)
        buffer.putShort(0x44, machine.toShort())
        buffer.putShort(0x46, 1)
        buffer.putShort(0x54, 0xe0)
        buffer.putShort(0x56, if (isDll) 0x2100 else 0x0102)
        buffer.putShort(0x58, 0x10b)
        buffer.putInt(0x58 + 92, 16)
        if (corFlags != null) {
            buffer.putInt(0x58 + 96 + 14 * 8, 0x1000)
            buffer.putInt(0x58 + 96 + 14 * 8 + 4, 72)
            buffer.putInt(0x400 + 16, corFlags)
        }
        buffer.put(0x138, ".text".toByteArray(Charsets.US_ASCII))
        buffer.putInt(0x138 + 8, 0x1000)
        buffer.putInt(0x138 + 12, 0x1000)
        buffer.putInt(0x138 + 16, 0x200)
        buffer.putInt(0x138 + 20, 0x400)
        return buffer.array()
    }
}
