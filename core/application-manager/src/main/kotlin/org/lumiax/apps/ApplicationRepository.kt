package org.lumiax.apps

import org.lumiax.compat.CompatibilityAnalyzer
import org.lumiax.packages.InspectionResult
import org.lumiax.packages.PackageInspector
import org.lumiax.vfs.VirtualFileSystem
import org.lumiax.vfs.VirtualFileSystemException
import java.io.InputStream
import java.util.UUID

/**
 * Installs Windows Phone packages into the virtual filesystem and keeps the
 * application database in sync with the stored files.
 *
 * Layout inside the virtual filesystem:
 * `packages/<installation id>/<file name>` the unmodified package
 * `packages/<installation id>/files/`      extracted package contents
 * `packages/<installation id>/icon.<ext>`   the icon extracted from it
 * `staging/`                                packages being imported
 */
class ApplicationRepository(
    val vfs: VirtualFileSystem,
    private val database: ApplicationDatabase,
    private val inspector: PackageInspector,
    private val analyzer: CompatibilityAnalyzer,
    private val clock: () -> Long = System::currentTimeMillis,
    private val extractor: PackageExtractor = PackageExtractor(vfs),
) {
    fun getAll(): List<InstalledApplication> = database.load().sortedBy { it.title.lowercase() }

    /** Opens the stored package of an installed application for re-inspection. */
    fun openPackage(application: InstalledApplication): InputStream = vfs.open(application.packagePath)

    /**
     * Returns the virtual filesystem directory holding the extracted files of
     * [application], extracting on demand for packages installed by LumiaX 0.1.
     */
    @Synchronized
    fun ensureExtractedFiles(application: InstalledApplication): String {
        val baseDir = application.packagePath.substringBeforeLast('/', "")
        require(baseDir.isNotEmpty()) { "Invalid package path: ${application.packagePath}" }
        val filesPath = "$baseDir/$FILES_DIR"
        if (!vfs.exists(filesPath) || !vfs.isDirectory(filesPath) || vfs.list(filesPath).isEmpty()) {
            vfs.open(application.packagePath).use { stream ->
                extractor.extract(stream, filesPath)
            }
        }
        return filesPath
    }

    /** Inspects, then stores, a Windows Phone package. [source] is not closed. */
    @Synchronized
    fun install(source: InputStream, fileName: String): InstallResult {
        val installationId = UUID.randomUUID().toString()
        val staging = "$STAGING_DIR/$installationId"
        val incoming = "$staging/incoming.pkg"
        val stagedPackageDirectory = "$staging/package"
        val directory = "$PACKAGES_DIR/$installationId"
        var promoted = false
        var committed = false
        try {
            try {
                vfs.copy(incoming, source)
            } catch (e: VirtualFileSystemException) {
                return InstallResult.Failure("The package could not be read: ${e.message}", emptyList())
            }
            val inspection = vfs.open(incoming).use { inspector.inspect(it, fileName) }
            val success = when (inspection) {
                is InspectionResult.Success -> inspection
                is InspectionResult.Failure -> return InstallResult.Failure(inspection.reason, inspection.problems)
            }
            val info = success.inspected.info
            if (!info.isWindowsPhonePackage) {
                return InstallResult.Failure("This package does not target Windows Phone, so it was not installed.", emptyList())
            }
            val productId = info.identity.productId.ifEmpty { fileName.substringBeforeLast('.') }
            val installed = database.load()
            val previous = installed.firstOrNull { it.productId == productId }
            // Keep the real package suffix so that re-inspection can identify its format.
            val suffix = ".${info.format.fileExtension}"
            val name = safeName(fileName.substringBeforeLast('.')) + suffix
            val stagedPackage = "$stagedPackageDirectory/$name"
            vfs.move(incoming, stagedPackage)
            try {
                vfs.open(stagedPackage).use { extractor.extract(it, "$stagedPackageDirectory/$FILES_DIR") }
            } catch (e: PackageExtractionException) {
                return InstallResult.Failure("The package could not be extracted: ${e.message}", emptyList())
            }
            val iconName = success.inspected.icon?.let { icon ->
                val extension = info.iconPath?.substringAfterLast('.', "")?.takeIf { it.length in 1..4 && it.all(Char::isLetter) }
                // Reserve a different name if the original package happens to be named like the icon.
                val proposed = "icon.${extension ?: "png"}"
                val iconFile = if (name.equals(proposed, ignoreCase = true)) "preview.$extension" else proposed
                vfs.write("$stagedPackageDirectory/$iconFile", icon)
                iconFile
            }
            val application = InstalledApplication(
                productId = productId,
                title = info.identity.title.ifBlank { fileName },
                publisher = info.identity.publisher,
                version = info.identity.version,
                format = info.format.displayName,
                framework = info.framework.displayName,
                architecture = info.architecture.displayName,
                installedAtEpochMillis = clock(),
                packagePath = "$directory/$name",
                iconPath = iconName?.let { "$directory/$it" },
            )
            val result = InstallResult.Success(application, analyzer.evaluate(info))
            // Publish the new files at a separate path. The existing registry and files are
            // untouched until the atomic registry write switches the active installation.
            vfs.move(stagedPackageDirectory, directory)
            promoted = true
            database.save(application)
            committed = true
            previous?.let { old ->
                val oldDirectory = old.packagePath.substringBeforeLast('/', "")
                // A legacy installation can share a directory with another registered package.
                // Never clean it up if another record still points there.
                val stillUsed = installed.any {
                    it.productId != productId && it.packagePath.substringBeforeLast('/', "") == oldDirectory
                }
                if (oldDirectory.startsWith("$PACKAGES_DIR/") && !stillUsed) deleteIfPossible(oldDirectory)
            }
            return result
        } catch (e: VirtualFileSystemException) {
            return InstallResult.Failure("The package could not be stored: ${e.message}", emptyList())
        } finally {
            if (promoted && !committed) deleteIfPossible(directory)
            deleteIfPossible(staging)
        }
    }

    @Synchronized
    fun uninstall(productId: String) {
        database.load().firstOrNull { it.productId == productId }?.let { application ->
            vfs.delete(application.packagePath.substringBeforeLast('/', ""))
        }
        database.delete(productId)
    }

    private fun deleteIfPossible(path: String) {
        try {
            vfs.delete(path)
        } catch (e: VirtualFileSystemException) {
            // Cleanup cannot undo a registry commit or replace the original failure.
        }
    }

    /** Keeps a name usable as a single path element of the virtual filesystem. */
    private fun safeName(name: String): String {
        val cleaned = name.replace('\\', '/').substringAfterLast('/').replace(Regex("[^A-Za-z0-9._ -]"), "_").trim()
        return cleaned.take(MAX_NAME_LENGTH).ifEmpty { "package" }
    }

    private companion object {
        const val PACKAGES_DIR = "packages"
        const val FILES_DIR = "files"
        const val STAGING_DIR = "staging"
        const val MAX_NAME_LENGTH = 80
    }
}
