package org.lumiax.apps

import org.lumiax.packages.EofTrackingInputStream
import org.lumiax.vfs.VirtualFileSystem
import org.lumiax.vfs.VirtualFileSystemException
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream

class PackageExtractionException(message: String) : Exception(message)

/**
 * Transactionally extracts a stored package into the virtual filesystem.
 *
 * Extraction pipeline:
 * 1. Extract every entry into an isolated temporary staging directory.
 * 2. Validate every entry (path traversal, drive letters, alternate data streams,
 *    file count, per-file size, and cumulative total size limits).
 * 3. Validate the complete package (truncation check and optional [packageValidator]).
 * 4. Atomically commit the staging directory to the target path (preserving any
 *    existing target directory until commit succeeds).
 * 5. Roll back and delete the entire staging directory if any step fails, leaving
 *    virtual storage free of partial or oversized files.
 */
class PackageExtractor(
    private val vfs: VirtualFileSystem,
    private val maxFiles: Int = DEFAULT_MAX_FILES,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
    private val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
    private val packageValidator: ((stagingDirectory: String, result: Result) -> Unit)? = null,
) {
    data class Result(val fileCount: Int, val totalBytes: Long)

    fun extract(input: InputStream, targetDirectory: String): Result {
        val normalizedTarget = targetDirectory.trimEnd('/')
        require(normalizedTarget.isNotEmpty()) { "Target directory must not be empty." }

        val txId = UUID.randomUUID().toString()
        val stagingDirectory = "$normalizedTarget.staging-$txId"
        val backupDirectory = "$normalizedTarget.backup-$txId"

        var fileCount = 0
        var totalBytes = 0L
        var committed = false
        var movedExistingToBackup = false

        val source = EofTrackingInputStream(input.buffered())
        val zip = ZipInputStream(source)
        try {
            // Step 1: Prepare isolated staging directory.
            vfs.mkdirs(stagingDirectory)

            // Step 2: Stream and validate every archive entry into staging.
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name ?: continue
                val stagedPath = safePath(stagingDirectory, name)
                if (entry.isDirectory) {
                    vfs.mkdirs(stagedPath)
                    continue
                }
                if (fileCount >= maxFiles) {
                    throw PackageExtractionException("The package contains more than $maxFiles files.")
                }
                val parent = stagedPath.substringBeforeLast('/', "")
                if (parent.isNotEmpty()) vfs.mkdirs(parent)

                val remainingTotalBudget = maxTotalBytes - totalBytes
                val entryStream = BoundedInputStream(
                    source = zip,
                    perFileLimit = maxFileBytes,
                    remainingTotalLimit = remainingTotalBudget,
                    maxTotalBytes = maxTotalBytes,
                    entryName = name,
                )
                val written = vfs.copy(stagedPath, entryStream)
                // A fully read entry reports its final size; a cut-short one does not match it.
                if (entry.size >= 0 && entry.size != written) throw PackageExtractionException(TRUNCATED)
                totalBytes += written
                if (totalBytes > maxTotalBytes) {
                    throw PackageExtractionException("The package expands to more than ${formatSize(maxTotalBytes)}.")
                }
                fileCount++
            }

            // Step 3: Validate the complete package before commit.
            if (fileCount > 0 && source.isTruncatedZip()) throw PackageExtractionException(TRUNCATED)
            val result = Result(fileCount, totalBytes)
            packageValidator?.invoke(stagingDirectory, result)

            // Step 4: Atomically commit staging -> targetDirectory.
            val targetParent = normalizedTarget.substringBeforeLast('/', "")
            if (targetParent.isNotEmpty()) vfs.mkdirs(targetParent)
            if (vfs.exists(normalizedTarget)) {
                vfs.move(normalizedTarget, backupDirectory)
                movedExistingToBackup = true
            }
            vfs.move(stagingDirectory, normalizedTarget)
            committed = true
            if (movedExistingToBackup) {
                runCatching { vfs.delete(backupDirectory) }
            }
            return result
        } catch (e: PackageExtractionException) {
            rollback(stagingDirectory, backupDirectory, normalizedTarget, committed, movedExistingToBackup)
            throw e
        } catch (e: EntryTooLargeException) {
            rollback(stagingDirectory, backupDirectory, normalizedTarget, committed, movedExistingToBackup)
            throw PackageExtractionException(e.message ?: "A file in the package is too large.")
        } catch (e: TotalSizeExceededException) {
            rollback(stagingDirectory, backupDirectory, normalizedTarget, committed, movedExistingToBackup)
            throw PackageExtractionException(e.message ?: "The package expands to more than ${formatSize(maxTotalBytes)}.")
        } catch (e: java.io.EOFException) {
            rollback(stagingDirectory, backupDirectory, normalizedTarget, committed, movedExistingToBackup)
            throw PackageExtractionException(TRUNCATED)
        } catch (e: VirtualFileSystemException) {
            rollback(stagingDirectory, backupDirectory, normalizedTarget, committed, movedExistingToBackup)
            when (val cause = e.cause) {
                is EntryTooLargeException -> throw PackageExtractionException(cause.message ?: "A file in the package is too large.")
                is TotalSizeExceededException -> throw PackageExtractionException(
                    cause.message ?: "The package expands to more than ${formatSize(maxTotalBytes)}.",
                )
                is java.io.EOFException -> throw PackageExtractionException(TRUNCATED)
                is java.util.zip.ZipException -> throw PackageExtractionException("The package archive could not be read: ${cause.message}")
                else -> throw PackageExtractionException("Package contents could not be stored: ${e.message}")
            }
        } catch (e: IOException) {
            rollback(stagingDirectory, backupDirectory, normalizedTarget, committed, movedExistingToBackup)
            throw PackageExtractionException("The package archive could not be read: ${e.message}")
        } catch (e: RuntimeException) {
            rollback(stagingDirectory, backupDirectory, normalizedTarget, committed, movedExistingToBackup)
            throw e
        } finally {
            runCatching { zip.close() }
        }
    }

    private fun rollback(
        stagingDirectory: String,
        backupDirectory: String,
        targetDirectory: String,
        committed: Boolean,
        movedExistingToBackup: Boolean,
    ) {
        if (!committed) {
            runCatching { vfs.delete(stagingDirectory) }
            if (movedExistingToBackup && vfs.exists(backupDirectory) && !vfs.exists(targetDirectory)) {
                runCatching { vfs.move(backupDirectory, targetDirectory) }
            }
        }
    }

    /** Joins an archive entry name to [targetDirectory], rejecting anything that could escape it. */
    internal fun safePath(targetDirectory: String, entryName: String): String {
        if (entryName.indexOf('\u0000') >= 0) throw unsafe(entryName)
        val parts = ArrayList<String>()
        for (part in entryName.replace('\\', '/').split('/')) {
            when {
                part.isEmpty() || part == "." -> Unit
                part == ".." || part.contains(':') -> throw unsafe(entryName)
                else -> parts += part
            }
        }
        if (parts.isEmpty()) throw PackageExtractionException("The package contains an entry without a name.")
        return targetDirectory.trimEnd('/') + "/" + parts.joinToString("/")
    }

    private fun unsafe(entryName: String) =
        PackageExtractionException("The package contains an unsafe path: $entryName")

    private class EntryTooLargeException(message: String) : IOException(message)
    private class TotalSizeExceededException(message: String) : IOException(message)

    /** Fails the copy as soon as an entry exceeds either its per-file limit or the archive's remaining total budget. */
    private class BoundedInputStream(
        private val source: InputStream,
        private val perFileLimit: Long,
        private val remainingTotalLimit: Long,
        private val maxTotalBytes: Long,
        private val entryName: String,
    ) : InputStream() {
        private var consumed = 0L

        override fun read(): Int {
            val value = source.read()
            if (value >= 0) count(1)
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val read = source.read(buffer, offset, length)
            if (read > 0) count(read)
            return read
        }

        private fun count(bytes: Int) {
            consumed += bytes
            if (consumed > perFileLimit) {
                throw EntryTooLargeException("$entryName exceeds the per-file limit of ${formatSize(perFileLimit)}.")
            }
            if (consumed > remainingTotalLimit) {
                throw TotalSizeExceededException("The package expands to more than ${formatSize(maxTotalBytes)}.")
            }
        }
    }

    companion object {
        private const val MIB = 1024L * 1024
        private const val KIB = 1024L
        private const val TRUNCATED = "The package archive is truncated: it ends before its central directory."

        fun formatSize(bytes: Long): String = when {
            bytes >= MIB -> "${bytes / MIB} MB"
            bytes >= KIB -> "${bytes / KIB} KB"
            else -> "$bytes B"
        }

        const val DEFAULT_MAX_FILES = 20_000
        const val DEFAULT_MAX_FILE_BYTES = 256L * MIB
        const val DEFAULT_MAX_TOTAL_BYTES = 1024L * MIB
    }
}
