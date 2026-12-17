package org.lumiax.compat

import org.lumiax.emulator.cpu.CpuArchitecture
import org.lumiax.packages.FrameworkType
import org.lumiax.packages.WpPackageInfo
import org.lumiax.packages.XnaReferences

enum class CompatibilityLevel(val displayName: String) {
    /** Runnable in an experimental subset compatibility host (Phases 5-6 Silverlight MVP). */
    EXPERIMENTAL("Experimental"),

    /** The package is a valid Windows Phone application for which a runtime milestone exists. */
    PLANNED("Planned"),

    /** No LumiaX milestone covers this package. */
    UNSUPPORTED("Not supported"),

    UNKNOWN("Unknown"),
}

data class CompatibilityReport(
    val level: CompatibilityLevel,
    val summary: String,
    /** True only when LumiaX ships a runtime host capable of launching this package. */
    val canRun: Boolean,
    /** Remaining unimplemented API areas, capability notes, and inspection findings. */
    val requirements: List<String>,
    val unimplementedAreas: List<String>,
)

/** Turns an inspected package into an honest statement of what LumiaX can do with it. */
class CompatibilityAnalyzer(private val database: ApiCompatibilityDatabase = DefaultApiCompatibilityDatabase()) {

    fun evaluate(info: WpPackageInfo): CompatibilityReport {
        val unimplemented = database.areas(info.framework.type).filter { !it.status.canExecute }
        if (!info.isWindowsPhonePackage) {
            return CompatibilityReport(
                CompatibilityLevel.UNSUPPORTED,
                "This package does not target Windows Phone. LumiaX targets Windows Phone 8.1 applications.",
                canRun = false,
                requirements = emptyList(),
                unimplementedAreas = unimplemented.map { it.name },
            )
        }

        val nativeImages = info.nativeBinaries.count { !it.isManaged && !it.isResourceOnly }
        val referencesXnaGame = XnaReferences.hasGameAssemblies(info.dependencies)
        val referencesXnaHelper = XnaReferences.hasAnyAssemblies(info.dependencies) && !referencesXnaGame
        val canRunSilverlight = info.framework.type == FrameworkType.SILVERLIGHT &&
            !info.entryPoint.isNullOrBlank() &&
            info.architecture != CpuArchitecture.X86 &&
            info.architecture != CpuArchitecture.X64 &&
            !referencesXnaGame

        val (level, summary) = when {
            info.architecture == CpuArchitecture.X86 || info.architecture == CpuArchitecture.X64 ->
                CompatibilityLevel.UNSUPPORTED to
                    "The package contains x86 or x64 native code. LumiaX emulates the ARM architecture only."

            info.framework.type == FrameworkType.SILVERLIGHT && referencesXnaGame ->
                CompatibilityLevel.UNSUPPORTED to
                    "Silverlight package requires the XNA game runtime (Microsoft.Xna.Framework.Game/Graphics). " +
                    "No XNA runtime is implemented or scheduled."

            canRunSilverlight ->
                CompatibilityLevel.EXPERIMENTAL to
                    "Silverlight application (${info.framework.displayName}). Runnable in the experimental " +
                    "Silverlight host (Phases 5-7: CIL + XAML with DataTemplate bindings; selected WebClient event APIs, " +
                    "launchers/choosers and MediaElement are bridged where capabilities allow)."

            info.framework.type == FrameworkType.SILVERLIGHT ->
                CompatibilityLevel.PLANNED to
                    "Silverlight application (${info.framework.displayName}). No startup XAML entry page is declared in the manifest."

            info.framework.type == FrameworkType.WINRT ->
                CompatibilityLevel.PLANNED to
                    "Windows Runtime application (${info.framework.displayName}). The WinRT compatibility " +
                    "layer is planned for Phase 8 and is not part of this build."

            info.framework.type == FrameworkType.NATIVE ->
                CompatibilityLevel.PLANNED to
                    "Native ARM application. ARM instruction emulation is planned for Phase 9 and is not part of this build."

            info.framework.type == FrameworkType.XNA || info.framework.type == FrameworkType.SILVERLIGHT_XNA ->
                CompatibilityLevel.UNSUPPORTED to
                    "XNA application. No XNA runtime is implemented or scheduled."

            else ->
                CompatibilityLevel.UNKNOWN to
                    "The application framework could not be determined from the package."
        }

        val requirements = ArrayList<String>()
        if (unimplemented.isNotEmpty()) {
            val phases = unimplemented.mapNotNull { it.plannedPhase }.distinct().joinToString(", ")
            requirements += "Not implemented: ${unimplemented.joinToString { it.name }}" +
                if (phases.isNotEmpty()) " ($phases)." else "."
        }
        if (referencesXnaHelper) {
            requirements += "XNA helper assembly references are stubbed; Media/Audio APIs may not work."
        }
        if (nativeImages > 0) {
            requirements += "$nativeImages bundled native image(s) are not executed (Phase 9); calls into them are stubbed."
        }
        val devices = info.capabilities.mapNotNull { database.deviceForCapability(it) }.distinct()
        if (devices.isNotEmpty()) {
            requirements += "Declared capabilities need virtual devices (Phase 10): ${devices.joinToString()}."
        }
        if (info.dependencies.frameworkPackages.isNotEmpty()) {
            requirements += "Framework packages must be provided: ${info.dependencies.frameworkPackages.joinToString()}."
        }
        if (info.dependencies.referencedAssemblies.isNotEmpty()) {
            requirements += "Referenced assemblies: ${info.dependencies.referencedAssemblies.joinToString()}."
        }
        if (info.problems.isNotEmpty()) {
            requirements += "Inspection notes: ${info.problems.joinToString(" ")}"
        }
        return CompatibilityReport(level, summary, canRun = canRunSilverlight, requirements, unimplemented.map { it.name })
    }
}
