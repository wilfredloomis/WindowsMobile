package org.lumiax.runtime

import org.lumiax.packages.FrameworkType
import org.lumiax.packages.WpPackageInfo

/** Implementation state of a runtime. States that can execute are added only when code backs them. */
enum class RuntimeState(val displayName: String, val canExecute: Boolean) {
    NOT_IMPLEMENTED("Not implemented", canExecute = false),
    EXPERIMENTAL("Experimental", canExecute = true),
}

/** One runtime module able to host applications built against its [frameworks]. */
interface Runtime {
    val id: String

    val displayName: String

    val frameworks: Set<FrameworkType>

    val state: RuntimeState

    /** Plain-language statement of what the runtime can and cannot do in this build. */
    val statusMessage: String

    /** True when this runtime can execute [info] in the current build. */
    fun canPackageRun(info: WpPackageInfo): Boolean = state.canExecute
}

/** Registry of the runtime modules. It is the single place that answers whether LumiaX can execute a package. */
class RuntimeManager(runtimes: List<Runtime>) {
    val runtimes: List<Runtime> = runtimes.sortedBy { it.id }

    fun forFramework(type: FrameworkType): Runtime? = runtimes.firstOrNull { type in it.frameworks }

    /** True only when the runtime responsible for [info] reports that it can execute the package. */
    fun canRun(info: WpPackageInfo): Boolean {
        if (!info.isWindowsPhonePackage) return false
        val runtime = forFramework(info.framework.type) ?: return false
        return runtime.state.canExecute && runtime.canPackageRun(info)
    }
}
