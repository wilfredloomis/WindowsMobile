package org.lumiax.packages

import org.lumiax.emulator.cpu.CpuArchitecture
import org.lumiax.packages.binary.NativeBinaryInfo

/** Application model a Windows Phone package is built against. */
enum class FrameworkType(val displayName: String) {
    SILVERLIGHT("Silverlight"),
    SILVERLIGHT_XNA("Silverlight + XNA"),
    XNA("XNA"),
    WINRT("Windows Runtime (WinRT)"),
    NATIVE("Native"),
    UNKNOWN("Unknown"),
}

data class FrameworkRequirement(val type: FrameworkType, val platformVersion: String?) {
    val displayName: String
        get() = if (platformVersion.isNullOrBlank()) type.displayName else "${type.displayName} $platformVersion"
}

enum class ScreenResolution(val manifestName: String, val label: String) {
    WVGA("ID_RESOLUTION_WVGA", "WVGA (480x800)"),
    WXGA("ID_RESOLUTION_WXGA", "WXGA (768x1280)"),
    HD720P("ID_RESOLUTION_HD720P", "720p (720x1280)"),
    HD1080P("ID_RESOLUTION_1080P", "1080p (1080p)"),
    UNKNOWN("", "Unknown");

    companion object {
        fun fromManifestName(name: String?): ScreenResolution? =
            entries.firstOrNull { it.manifestName.equals(name?.trim(), ignoreCase = true) }
    }
}

data class AppIdentity(
    val productId: String,
    val title: String,
    val publisher: String,
    val publisherId: String?,
    val version: String,
    val author: String? = null,
    val description: String? = null,
    val genre: String? = null,
)

/** Declared dependencies: framework packages (APPX), bundled managed assemblies and referenced assemblies. */
data class PackageDependencies(
    val frameworkPackages: List<String> = emptyList(),
    val assemblies: List<String> = emptyList(),
    /** Assembly names from the AssemblyRef tables of the package's managed images. */
    val referencedAssemblies: List<String> = emptyList(),
) {
    val all: List<String> get() = frameworkPackages + assemblies
}

/** Everything the inspector could determine about one Windows Phone package. */
data class WpPackageInfo(
    val format: PackageFormat,
    val fileName: String,
    val identity: AppIdentity,
    val framework: FrameworkRequirement,
    val architecture: CpuArchitecture,
    val dependencies: PackageDependencies,
    val capabilities: List<String>,
    val screenResolutions: List<ScreenResolution>,
    val entryPoint: String?,
    val iconPath: String?,
    val nativeBinaries: List<NativeBinaryInfo>,
    val childPackages: List<ChildPackageInfo>,
    val fileCount: Int,
    /** Non-fatal issues found while inspecting. */
    val problems: List<String>,
    /** False for a valid APPX that does not target Windows Phone (desktop/UWP). */
    val isWindowsPhonePackage: Boolean,
    /** In-process WinRT DLLServer registrations declared in AppxManifest.xml. */
    val inProcessServers: List<InProcessServerRegistration> = emptyList(),
    /** Complete <Applications><Application> declarations from AppxManifest.xml (supports multi-entry packages). */
    val applications: List<AppxApplicationDeclaration> = emptyList(),
)

/** One <Extension> declared inside an AppxManifest <Application>. */
data class AppxApplicationExtension(
    val category: String,
    val entryPoint: String? = null,
    val executable: String? = null,
    val attributes: Map<String, String> = emptyMap(),
)

/** Complete <Application> declaration from AppxManifest.xml. */
data class AppxApplicationDeclaration(
    val id: String,
    val executable: String? = null,
    val entryPoint: String? = null,
    val startPage: String? = null,
    val runtimeType: String? = null,
    val displayName: String? = null,
    val description: String? = null,
    val square150x150Logo: String? = null,
    val square71x71Logo: String? = null,
    val splashScreenImage: String? = null,
    val backgroundColor: String? = null,
    val extensions: List<AppxApplicationExtension> = emptyList(),
)

/** A single WinRT ActivatableClass entry declared inside an AppxManifest InProcessServer. */
data class ActivatableClassRegistration(
    val activatableClassId: String,
    val threadingModel: String = "both",
)

/** A native/managed DLLServer registration from AppxManifest.xml Extensions. */
data class InProcessServerRegistration(
    val dllPath: String,
    val activatableClasses: List<ActivatableClassRegistration>,
)

data class ChildPackageInfo(
    val fileName: String,
    val type: String?,
    val version: String?,
    val architecture: CpuArchitecture,
)
