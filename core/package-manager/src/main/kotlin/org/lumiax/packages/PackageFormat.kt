package org.lumiax.packages

/** Thrown when a package cannot be inspected (missing or malformed manifest). */
class PackageInspectionException(message: String) : Exception(message)

/** Package container formats understood by the inspector. */
enum class PackageFormat(val displayName: String, val fileExtension: String) {
    XAP("XAP", "xap"),
    APPX("APPX", "appx"),
    APPXBUNDLE("APPXBUNDLE", "appxbundle");

    companion object {
        fun fromFileName(fileName: String): PackageFormat? {
            val lower = fileName.lowercase()
            return entries.firstOrNull { lower.endsWith(".${it.fileExtension}") }
        }
    }
}
