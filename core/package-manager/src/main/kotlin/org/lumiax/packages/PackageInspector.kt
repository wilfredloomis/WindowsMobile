package org.lumiax.packages

import org.lumiax.packages.binary.NativeBinaryAnalyzer
import java.io.IOException
import java.io.InputStream

/** A successfully inspected package. [icon] holds the raw image bytes when the package carries a readable icon. */
data class InspectedPackage(val info: WpPackageInfo, val icon: ByteArray?)

sealed class InspectionResult {
    data class Success(val inspected: InspectedPackage) : InspectionResult()

    /** [problems] lists archive-level issues that preceded the failure. */
    data class Failure(val reason: String, val problems: List<String>) : InspectionResult()
}

/**
 * Entry point of the package inspector. It works on any stream, so callers may
 * pass a Storage Access Framework stream, a file or an in-memory buffer.
 *
 * Inspection is independent of application execution: a [InspectionResult.Success]
 * means the package was parsed, never that it can run.
 */
class PackageInspector(binaries: NativeBinaryAnalyzer = NativeBinaryAnalyzer.Unavailable) {
    private val xap = XapPackageInspector(binaries)
    private val appx = AppxPackageInspector(binaries)
    private val bundle = AppxBundleInspector(binaries)

    fun inspect(input: InputStream, fileName: String): InspectionResult {
        val archive = try {
            ZipArchiveReader.read(input)
        } catch (e: IOException) {
            return InspectionResult.Failure("The package could not be read: ${e.message}", emptyList())
        }
        if (archive.fileCount == 0) {
            return InspectionResult.Failure(
                "The file is not a ZIP archive. XAP, APPX and APPXBUNDLE packages are ZIP containers.",
                archive.problems,
            )
        }
        val format = PackageFormat.fromFileName(fileName) ?: sniff(archive)
            ?: return InspectionResult.Failure(
                "Not a recognized Windows Phone package: no WMAppManifest.xml, AppxManifest.xml or BundleManifest.xml was found.",
                archive.problems,
            )
        val inspection = try {
            when (format) {
                PackageFormat.XAP -> xap.inspect(archive, fileName)
                PackageFormat.APPX -> appx.inspect(archive, fileName)
                PackageFormat.APPXBUNDLE -> bundle.inspect(archive, fileName)
            }
        } catch (e: PackageInspectionException) {
            return InspectionResult.Failure(e.message ?: "The package could not be inspected.", archive.problems)
        }
        return InspectionResult.Success(InspectedPackage(inspection.info, inspection.icon))
    }

    private fun sniff(archive: PackageArchive): PackageFormat? = when {
        archive.named("AppxMetadata/BundleManifest.xml") != null -> PackageFormat.APPXBUNDLE
        archive.named("WMAppManifest.xml") != null -> PackageFormat.XAP
        archive.named("AppxManifest.xml") != null -> PackageFormat.APPX
        else -> null
    }
}
