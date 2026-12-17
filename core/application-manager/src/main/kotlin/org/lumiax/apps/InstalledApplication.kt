package org.lumiax.apps

import org.lumiax.compat.CompatibilityReport

/** An application stored by LumiaX. Storing an application does not imply LumiaX can run it. */
data class InstalledApplication(
    val productId: String,
    val title: String,
    val publisher: String,
    val version: String,
    val format: String,
    val framework: String,
    val architecture: String,
    val installedAtEpochMillis: Long,
    /** Virtual filesystem path of the stored package file. */
    val packagePath: String,
    /** Virtual filesystem path of the extracted icon, when the package carries a readable one. */
    val iconPath: String?,
)

sealed class InstallResult {
    data class Success(val application: InstalledApplication, val report: CompatibilityReport) : InstallResult()

    data class Failure(val reason: String, val problems: List<String>) : InstallResult()
}

/** Persistence of the installed-application database. */
interface ApplicationDatabase {
    fun load(): List<InstalledApplication>

    fun save(application: InstalledApplication)

    fun delete(productId: String)
}
