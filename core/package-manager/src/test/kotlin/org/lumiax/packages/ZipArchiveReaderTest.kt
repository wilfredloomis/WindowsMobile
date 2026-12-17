package org.lumiax.packages

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File

class ZipArchiveReaderTest {
    @Test
    fun `keeps small files complete and directories empty`() {
        val bytes = SamplePackageBuilder()
            .file("Assets/", ByteArray(0))
            .file("Assets/a.txt", "alpha")
            .file("b.txt", "beta")
            .build()

        val archive = ZipArchiveReader.read(ByteArrayInputStream(bytes))

        assertEquals(listOf("Assets/a.txt", "b.txt"), archive.fileNames)
        assertTrue(archive.named("assets/A.TXT")!!.complete)
        assertArrayEquals("alpha".toByteArray(), archive.named("Assets/a.txt")!!.data)
        assertTrue(archive.problems.toString(), archive.problems.isEmpty())
        assertEquals(2, archive.fileCount)
    }

    @Test
    fun `oversized entry keeps only its head`() {
        val big = ByteArray(ZipArchiveReader.FULL_ENTRY_LIMIT + 1024) { 7 }
        val bytes = SamplePackageBuilder().file("big.bin", big).file("WMAppManifest.xml", "<a/>").build()

        val archive = ZipArchiveReader.read(ByteArrayInputStream(bytes))

        val entry = archive.named("big.bin")!!
        assertFalse(entry.complete)
        assertEquals(ZipArchiveReader.HEAD_LIMIT, entry.data.size)
        assertEquals(big.size.toLong(), entry.size)
        assertTrue(archive.named("WMAppManifest.xml")!!.complete)
    }

    @Test
    fun `total limit stops reading and records a problem`() {
        val bytes = SamplePackageBuilder()
            .file("a.bin", ByteArray(64 * 1024))
            .file("b.bin", ByteArray(64 * 1024))
            .build()

        val archive = ZipArchiveReader.read(ByteArrayInputStream(bytes), maxTotalBytes = 100_000)

        assertEquals(listOf("a.bin"), archive.fileNames)
        assertTrue(archive.problems.single().contains("inspection limit"))
        assertTrue(archive.missingManifestMessage("WMAppManifest.xml").contains("read completely"))
    }

    @Test
    fun `truncated zip is read without throwing and records a problem`() {
        val payloadA = ByteArray(4096) { ((it * 73 + 19) xor (it ushr 3)).toByte() }
        val payloadB = ByteArray(4096) { ((it * 97 + 41) xor (it ushr 2)).toByte() }
        val complete = SamplePackageBuilder()
            .file("a.bin", payloadA)
            .file("b.bin", payloadB)
            .build()

        val archive = ZipArchiveReader.read(ByteArrayInputStream(complete.copyOf(complete.size - 1500)))

        assertTrue(archive.problems.toString(), archive.problems.any { it.contains("truncated") })
    }

    @Test
    fun `real packages dropped into the sample folder are inspected`() {
        val sampleDir = File(System.getProperty("lumiax.sampleDir") ?: "../../tests/samples/real")
        val packages = sampleDir.listFiles { file -> PackageFormat.fromFileName(file.name) != null }.orEmpty()
        org.junit.Assume.assumeTrue("No real packages found in ${sampleDir.absolutePath}", packages.isNotEmpty())

        for (file in packages) {
            val result = PackageInspector().inspect(file.inputStream(), file.name)
            println("${file.name}: $result")
            assertTrue("${file.name} could not be inspected: $result", result is InspectionResult.Success)
        }
    }
}
