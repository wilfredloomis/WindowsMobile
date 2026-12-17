package org.lumiax.vfs

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import kotlin.io.path.createTempDirectory

class FileVirtualFileSystemTest {
    private val vfs = FileVirtualFileSystem(createTempDirectory("lumiax-vfs").toFile())

    @Test
    fun `write read copy list and move`() {
        vfs.write("apps/one/icon.png", byteArrayOf(1, 2, 3))
        assertEquals(7L, vfs.copy("staging/import.pkg", ByteArrayInputStream("package".toByteArray())))

        assertArrayEquals(byteArrayOf(1, 2, 3), vfs.read("apps/one/icon.png"))
        assertEquals("package", String(vfs.read("staging/import.pkg")))
        assertTrue(vfs.isDirectory("apps/one"))
        assertEquals(listOf("one"), vfs.list("apps"))

        vfs.move("staging/import.pkg", "apps/one/app.xap")
        assertEquals(listOf("app.xap", "icon.png"), vfs.list("apps/one"))
        assertFalse(vfs.exists("staging/import.pkg"))
    }

    @Test
    fun `move atomically replaces a file`() {
        vfs.write("registry/live", byteArrayOf(1))
        vfs.write("registry/temporary", byteArrayOf(2))

        vfs.move("registry/temporary", "registry/live")

        assertArrayEquals(byteArrayOf(2), vfs.read("registry/live"))
        assertFalse(vfs.exists("registry/temporary"))
    }

    @Test
    fun `failed move never removes the destination`() {
        vfs.write("registry/live", byteArrayOf(7))

        val move = runCatching { vfs.move("registry/missing", "registry/live") }

        assertTrue(move.exceptionOrNull() is VirtualFileSystemException)
        assertArrayEquals(byteArrayOf(7), vfs.read("registry/live"))
    }

    @Test
    fun `copy does not close the source stream`() {
        val source = ByteArrayInputStream("abc".toByteArray())

        vfs.copy("f.bin", source)

        assertEquals(0, source.available())
    }

    @Test
    fun `delete removes a directory tree and ignores missing paths`() {
        vfs.write("apps/two/app.xap", byteArrayOf(9))

        vfs.delete("apps/two")
        vfs.delete("never/existed")

        assertFalse(vfs.exists("apps/two"))
        assertTrue(vfs.exists("apps"))
    }

    @Test(expected = VirtualFileSystemException::class)
    fun `path traversal is rejected`() {
        vfs.read("../outside")
    }

    @Test
    fun `backslashes are separators and empty parts are ignored`() {
        vfs.write("\\apps\\//three\\app.xap", byteArrayOf(1))

        assertArrayEquals(byteArrayOf(1), vfs.read("apps/three/app.xap"))
    }
}
