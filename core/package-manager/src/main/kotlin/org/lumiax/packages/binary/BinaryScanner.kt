package org.lumiax.packages.binary

import org.lumiax.packages.ArchiveEntry
import org.lumiax.packages.PackageArchive

/** Scans the managed and native binaries carried by an archive. */
internal object BinaryScanner {
    private const val MANIFEST_DIR = "appxmetadata/"

    fun scan(archive: PackageArchive, analyzer: NativeBinaryAnalyzer, problems: MutableList<String>): List<NativeBinaryInfo> {
        val result = ArrayList<NativeBinaryInfo>()
        for (entry in archive.entries) {
            if (entry.directory || !isImage(entry.name)) continue
            try {
                val binary = analyzer.analyze(entry.data, entry.name) ?: continue
                result += binary
                binary.metadataProblem?.let { problems += "${entry.name}: $it" }
            } catch (e: RuntimeException) {
                problems += "Could not read PE headers of ${entry.name}: ${e.message}"
            }
        }
        return result
    }

    fun isManagedAssemblyName(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".dll") || lower.endsWith(".exe")
    }

    private fun isImage(name: String): Boolean {
        val lower = name.lowercase()
        if (lower.startsWith(MANIFEST_DIR) || lower.endsWith(".winmd")) return false
        return isManagedAssemblyName(lower)
    }

    /** Distinct names of the assemblies referenced by the given images, in alphabetical order. */
    fun referencedAssemblies(binaries: List<NativeBinaryInfo>): List<String> =
        binaries.flatMap { it.assemblyReferences }.map { it.name }.distinct().sorted()
}
