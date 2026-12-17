package org.lumiax.runtimes.silverlight

import org.lumiax.emulator.cpu.CpuArchitecture
import org.lumiax.packages.FrameworkType
import org.lumiax.packages.WpPackageInfo
import org.lumiax.packages.XnaReferences
import org.lumiax.runtime.LumiaVirtualOs
import org.lumiax.runtime.RuntimeTrace
import org.lumiax.runtime.Runtime
import org.lumiax.runtime.RuntimeState
import org.lumiax.vfs.VirtualFileSystem

/**
 * Silverlight for Windows Phone 8.0 / 8.1 managed CIL and XAML compatibility host
 * (Phases 5-6 experimental subset).
 */
object SilverlightRuntime : Runtime {
    override val id = "silverlight"
    override val displayName = "Silverlight for Windows Phone 8.1"
    override val frameworks = setOf(FrameworkType.SILVERLIGHT)
    override val state = RuntimeState.EXPERIMENTAL
    override val statusMessage =
        "Experimental Silverlight host (Phases 5-7): pure-IL CIL, XAML pages/controls with DataTemplate bindings, navigation, dispatcher, IsolatedStorage, networking (WebClient/HttpClient), launchers/choosers and MediaElement."

    override fun canPackageRun(info: WpPackageInfo): Boolean {
        if (!info.isWindowsPhonePackage || info.framework.type != FrameworkType.SILVERLIGHT) return false
        if (info.entryPoint.isNullOrBlank()) return false
        if (info.architecture == CpuArchitecture.X86 || info.architecture == CpuArchitecture.X64) return false
        // Native DLLs shipped beside a Silverlight app (resource libraries,
        // codecs, helpers) are never executed; calls into them are stubbed and
        // reported in the runtime diagnostics drawer instead of blocking launch.
        // A Silverlight app may reference XNA helper assemblies (Media/Audio)
        // without being an XNA title. Only reject genuine XNA game references.
        if (XnaReferences.hasGameAssemblies(info.dependencies)) return false
        return true
    }

    fun launch(
        packageInfo: WpPackageInfo,
        vfs: VirtualFileSystem,
        extractedRoot: String,
        virtualOs: LumiaVirtualOs? = null,
        trace: RuntimeTrace? = null,
    ): SilverlightAppSession = SilverlightAppSession.launch(
        packageInfo = packageInfo,
        vfs = vfs,
        extractedRoot = extractedRoot,
        virtualOs = virtualOs,
        trace = trace,
    )
}
