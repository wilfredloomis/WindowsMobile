package org.lumiax.vfs

import java.io.InputStream

class VirtualFileSystemException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Storage seen by LumiaX components. Paths are relative to the root of the
 * virtual filesystem and use '/' as separator; callers never see host paths.
 */
interface VirtualFileSystem {
    fun exists(path: String): Boolean

    fun isDirectory(path: String): Boolean

    /** Lists the names of the direct children of a directory. */
    fun list(path: String): List<String>

    fun mkdirs(path: String)

    fun open(path: String): InputStream

    fun read(path: String): ByteArray

    fun write(path: String, data: ByteArray)

    /** Copies [source] into [path] and returns the number of bytes written. The stream is not closed. */
    fun copy(path: String, source: InputStream): Long

    /** Deletes a file or an entire directory tree. Missing paths are ignored. */
    fun delete(path: String)

    /** Atomically moves [from] to [to]. Failure must leave any existing destination intact. */
    fun move(from: String, to: String)
}
