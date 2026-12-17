package org.lumiax.packages

import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

/** One ZIP entry. [data] holds the whole entry when [complete] is true, otherwise only its leading bytes. */
class ArchiveEntry(
    val name: String,
    val size: Long,
    val data: ByteArray,
    val complete: Boolean,
    val directory: Boolean,
)

/** The entries of an opened package, with small files held in memory. */
class PackageArchive(val entries: List<ArchiveEntry>, val problems: List<String>) {
    private val files = entries.filter { !it.directory }

    val fileCount: Int get() = files.size

    val fileNames: List<String> get() = files.map { it.name }

    fun named(name: String): ArchiveEntry? = files.firstOrNull { it.name.equals(name, ignoreCase = true) }

    fun endingWith(suffix: String): ArchiveEntry? = files.firstOrNull { it.name.endsWith(suffix, ignoreCase = true) }

    fun missingManifestMessage(manifest: String): String {
        val hint = if (problems.isNotEmpty()) {
            " The archive could not be read completely: ${problems.joinToString(" ")} " +
                "Packages downloaded from the Windows Phone Store are encrypted and must be decrypted before inspection."
        } else {
            ""
        }
        return "$manifest was not found in the archive.$hint"
    }
}

/**
 * Streams a ZIP container once and keeps every entry up to [FULL_ENTRY_LIMIT]
 * bytes in memory; larger entries keep only their leading [HEAD_LIMIT] bytes,
 * which is enough for PE header analysis.
 */
object ZipArchiveReader {
    const val DEFAULT_MAX_TOTAL_BYTES: Long = 256L * 1024 * 1024
    const val FULL_ENTRY_LIMIT: Int = 16 * 1024 * 1024
    const val HEAD_LIMIT: Int = 256 * 1024

    fun read(input: InputStream, maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES): PackageArchive {
        val entries = ArrayList<ArchiveEntry>()
        val problems = ArrayList<String>()
        val source = EofTrackingInputStream(input.buffered())
        var total = 0L
        var stoppedForLimit = false
        var ioError = false
        val zip = ZipInputStream(source)
        try {
            while (true) {
                val entry = try {
                    zip.nextEntry
                } catch (e: IOException) {
                    ioError = true
                    problems += "Stopped reading the archive (${e.message})."
                    break
                } ?: break
                val name = entry.name ?: continue
                if (entry.isDirectory) {
                    entries += ArchiveEntry(name, 0, ByteArray(0), complete = true, directory = true)
                    continue
                }
                val raw = try {
                    readUpTo(zip, FULL_ENTRY_LIMIT + 1)
                } catch (e: IOException) {
                    ioError = true
                    problems += "Stopped reading entry $name (${e.message})."
                    break
                }
                val complete = raw.size <= FULL_ENTRY_LIMIT
                try {
                    zip.closeEntry()
                } catch (e: IOException) {
                    ioError = true
                    problems += "Stopped reading entry $name (${e.message})."
                    break
                }
                val resolvedSize = if (entry.size >= 0) entry.size else raw.size.toLong()
                total += resolvedSize
                if (total > maxTotalBytes) {
                    stoppedForLimit = true
                    problems += "Package exceeds the inspection limit of ${maxTotalBytes / (1024 * 1024)} MB; remaining entries were skipped."
                    break
                }
                entries += ArchiveEntry(
                    name,
                    resolvedSize,
                    if (complete) raw else raw.copyOf(HEAD_LIMIT),
                    complete,
                    directory = false,
                )
            }
            if (!stoppedForLimit && (entries.isNotEmpty() || ioError) && source.isTruncatedZip()) {
                problems += "The archive is truncated: it ends before its central directory."
            }
        } finally {
            runCatching { zip.close() }
        }
        return PackageArchive(entries, problems)
    }

    private fun readUpTo(input: InputStream, limit: Int): ByteArray {
        val buffer = ByteArray(minOf(limit, 64 * 1024))
        val out = ByteArrayOutputStream(minOf(limit, 256 * 1024))
        while (out.size() < limit) {
            val wanted = minOf(buffer.size, limit - out.size())
            val read = input.read(buffer, 0, wanted)
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }
}

/**
 * Tracks the trailing bytes of a ZIP stream and checks whether a complete
 * End of Central Directory (`PK\005\006`) record is present at the end of input.
 */
class EofTrackingInputStream(input: InputStream) : FilterInputStream(input) {
    private val ring = ByteArray(TAIL_CAPACITY)
    private var totalRead = 0L
    private var sawEof = false

    fun isTruncatedZip(): Boolean {
        if (!sawEof) {
            val drainBuf = ByteArray(4096)
            var drained = 0L
            while (drained < MAX_DRAIN_BYTES) {
                val n = try {
                    read(drainBuf, 0, drainBuf.size)
                } catch (_: IOException) {
                    return true
                }
                if (n < 0) break
                drained += n
            }
            if (!sawEof) return false
        }
        val len = minOf(totalRead, TAIL_CAPACITY.toLong()).toInt()
        if (len < 22) return true
        val tail = ByteArray(len)
        val start = ((totalRead - len) % TAIL_CAPACITY).toInt()
        for (i in 0 until len) {
            tail[i] = ring[(start + i) % TAIL_CAPACITY]
        }
        for (pos in len - 22 downTo 0) {
            if (tail[pos] == 0x50.toByte() &&
                tail[pos + 1] == 0x4b.toByte() &&
                tail[pos + 2] == 0x05.toByte() &&
                tail[pos + 3] == 0x06.toByte()
            ) {
                val commentLen = (tail[pos + 20].toInt() and 0xff) or ((tail[pos + 21].toInt() and 0xff) shl 8)
                if (pos + 22 + commentLen == len) return false
            }
        }
        return true
    }

    override fun read(): Int {
        val b = super.read()
        if (b < 0) {
            sawEof = true
        } else {
            ring[(totalRead % TAIL_CAPACITY).toInt()] = b.toByte()
            totalRead++
        }
        return b
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val n = super.read(buffer, offset, length)
        if (n < 0) {
            sawEof = true
        } else {
            for (i in 0 until n) {
                ring[((totalRead + i) % TAIL_CAPACITY).toInt()] = buffer[offset + i]
            }
            totalRead += n
        }
        return n
    }

    private companion object {
        const val TAIL_CAPACITY = 4096
        const val MAX_DRAIN_BYTES = 16L * 1024 * 1024
    }
}
