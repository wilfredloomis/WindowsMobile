package org.lumiax.apps

import org.lumiax.vfs.FileVirtualFileSystem
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory

class PackageExtractorTest {
    private val vfs = FileVirtualFileSystem(createTempDirectory("lumiax-extract").toFile())
    private val target = "apps/one/files"

    private fun zip(vararg files: Pair<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { output ->
            for ((name, content) in files) {
                output.putNextEntry(ZipEntry(name))
                output.write(content)
                output.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun extract(bytes: ByteArray, extractor: PackageExtractor = PackageExtractor(vfs)): PackageExtractor.Result =
        ByteArrayInputStream(bytes).use { extractor.extract(it, target) }

    private fun failure(bytes: ByteArray, extractor: PackageExtractor = PackageExtractor(vfs)): String {
        try {
            extract(bytes, extractor)
        } catch (e: PackageExtractionException) {
            return e.message.orEmpty()
        }
        fail("Extraction was expected to fail")
        throw AssertionError()
    }

    @Test
    fun `entries are extracted into the target directory`() {
        val bytes = zip(
            "WMAppManifest.xml" to "manifest".toByteArray(),
            "Assets/" to ByteArray(0),
            "Assets/Theme/x.bin" to byteArrayOf(1, 2, 3),
            "lib\\win.dll" to "native".toByteArray(),
        )

        val result = extract(bytes)

        assertEquals(3, result.fileCount)
        assertEquals("manifest".length + 3 + "native".length.toLong(), result.totalBytes)
        assertEquals("manifest", String(vfs.read("$target/WMAppManifest.xml")))
        assertArrayEquals(byteArrayOf(1, 2, 3), vfs.read("$target/Assets/Theme/x.bin"))
        assertEquals("native", String(vfs.read("$target/lib/win.dll")))
    }

    @Test
    fun `absolute entry names are placed inside the target directory`() {
        extract(zip("/etc/passwd" to "x".toByteArray()))

        assertEquals("x", String(vfs.read("$target/etc/passwd")))
    }

    @Test
    fun `parent traversal is rejected and rolls back completely`() {
        val message = failure(zip("ok.txt" to "y".toByteArray(), "../escape.txt" to "x".toByteArray()))

        assertTrue(message, message.contains("unsafe path"))
        assertFalse("Failed extraction must not create target directory", vfs.exists(target))
        assertFalse(vfs.exists("escape.txt"))
        assertFalse(vfs.exists("apps/escape.txt"))
    }

    @Test
    fun `drive letters and alternate data streams are rejected`() {
        assertTrue(failure(zip("C:\\Windows\\system.ini" to "x".toByteArray())).contains("unsafe path"))
        assertTrue(failure(zip("file.txt:hidden" to "x".toByteArray())).contains("unsafe path"))
        assertFalse(vfs.exists(target))
    }

    @Test
    fun `per-file limit stops a single oversized entry and leaves no files`() {
        val message = failure(zip("ok.bin" to ByteArray(4), "big.bin" to ByteArray(64)), PackageExtractor(vfs, maxFileBytes = 16))

        assertTrue(message, message.contains("per-file limit of 16 B"))
        assertFalse(vfs.exists(target))
        assertFalse(vfs.exists("$target/ok.bin"))
        assertFalse(vfs.exists("$target/big.bin"))
    }

    @Test
    fun `total limit stops an archive that expands too far and rolls back all extracted files`() {
        val bytes = zip("a.bin" to ByteArray(16), "b.bin" to ByteArray(16))

        val message = failure(bytes, PackageExtractor(vfs, maxTotalBytes = 20))

        assertTrue(message, message.contains("expands to more than 20 B"))
        assertFalse("Target directory must not exist after rollback", vfs.exists(target))
        assertFalse(vfs.exists("$target/a.bin"))
        assertFalse(vfs.exists("$target/b.bin"))
        // Ensure no staging directories are left behind.
        assertTrue(!vfs.exists("apps/one") || vfs.list("apps/one").isEmpty())
    }

    @Test
    fun `failed re-extraction preserves previously committed installation intact`() {
        extract(zip("existing.txt" to "keep-me".toByteArray()))
        assertEquals("keep-me", String(vfs.read("$target/existing.txt")))

        val bytes = zip("new1.bin" to ByteArray(16), "new2.bin" to ByteArray(16))
        val message = failure(bytes, PackageExtractor(vfs, maxTotalBytes = 20))

        assertTrue(message, message.contains("expands to more than 20 B"))
        assertEquals("keep-me", String(vfs.read("$target/existing.txt")))
        assertFalse(vfs.exists("$target/new1.bin"))
        assertFalse(vfs.exists("$target/new2.bin"))
    }

    @Test
    fun `file count limit stops an archive with too many entries and rolls back`() {
        val message = failure(zip("a" to ByteArray(1), "b" to ByteArray(1)), PackageExtractor(vfs, maxFiles = 1))

        assertTrue(message, message.contains("more than 1 files"))
        assertFalse(vfs.exists(target))
    }

    @Test
    fun `truncated archive is reported and rolls back all files`() {
        val payloadA = ByteArray(4096) { ((it * 73 + 19) xor (it ushr 3)).toByte() }
        val payloadB = ByteArray(4096) { ((it * 97 + 41) xor (it ushr 2)).toByte() }
        val complete = zip("a.bin" to payloadA, "b.bin" to payloadB)

        val message = failure(complete.copyOf(complete.size - 1500))

        assertTrue(message, message.contains("truncated"))
        assertFalse(vfs.exists(target))
        assertFalse(vfs.exists("$target/a.bin"))
        assertFalse(vfs.exists("$target/b.bin"))
    }

    @Test
    fun `empty archive extracts nothing`() {
        assertEquals(0, extract(zip()).fileCount)
    }
}
