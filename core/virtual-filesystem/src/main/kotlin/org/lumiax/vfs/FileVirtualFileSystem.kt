package org.lumiax.vfs

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** A directory on the host filesystem presented as a virtual filesystem. */
class FileVirtualFileSystem(private val root: File) : VirtualFileSystem {

    init {
        if (!root.isDirectory && !root.mkdirs()) {
            throw VirtualFileSystemException("Could not create the virtual filesystem root: $root")
        }
    }

    override fun exists(path: String): Boolean = file(path).exists()

    override fun isDirectory(path: String): Boolean = file(path).isDirectory

    override fun list(path: String): List<String> {
        val directory = file(path)
        val children = directory.listFiles() ?: throw VirtualFileSystemException("Not a directory: $path")
        return children.map { it.name }.sorted()
    }

    override fun mkdirs(path: String) {
        val directory = file(path)
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw VirtualFileSystemException("Could not create directory: $path")
        }
    }

    override fun open(path: String): InputStream = try {
        file(path).inputStream()
    } catch (e: IOException) {
        throw VirtualFileSystemException("Could not open $path", e)
    }

    override fun read(path: String): ByteArray = open(path).use { it.readBytes() }

    override fun write(path: String, data: ByteArray) {
        val target = file(path)
        parentOf(target)
        try {
            target.writeBytes(data)
        } catch (e: IOException) {
            throw VirtualFileSystemException("Could not write $path", e)
        }
    }

    override fun copy(path: String, source: InputStream): Long {
        val target = file(path)
        parentOf(target)
        try {
            target.outputStream().use { output -> source.copyTo(output) }
        } catch (e: IOException) {
            throw VirtualFileSystemException("Could not write $path", e)
        }
        return target.length()
    }

    override fun delete(path: String) {
        val target = file(path)
        if (target.exists() && !target.deleteRecursively()) {
            throw VirtualFileSystemException("Could not delete $path")
        }
    }

    override fun move(from: String, to: String) {
        val source = file(from)
        val target = file(to)
        parentOf(target)
        try {
            // Do not delete the destination first: a failed registry move must leave it readable.
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            throw VirtualFileSystemException("Could not move $from to $to", e)
        }
    }

    private fun parentOf(target: File) {
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            throw VirtualFileSystemException("Could not create directory: ${parent.name}")
        }
    }

    /** Resolves a virtual path and keeps it inside the root. */
    private fun file(path: String): File = File(root, normalize(path))

    private fun normalize(path: String): String {
        val parts = ArrayList<String>()
        for (part in path.replace('\\', '/').split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> throw VirtualFileSystemException("Path escapes the virtual filesystem: $path")
                else -> parts += part
            }
        }
        val relative = parts.joinToString("/")
        val target = File(root, relative)
        val rootPath = root.canonicalPath
        val targetPath = target.canonicalPath
        if (targetPath != rootPath && !targetPath.startsWith(rootPath + File.separator)) {
            throw VirtualFileSystemException("Path escapes the virtual filesystem: $path")
        }
        return relative
    }
}
