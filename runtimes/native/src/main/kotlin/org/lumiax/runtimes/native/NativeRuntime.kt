package org.lumiax.runtimes.native

import org.lumiax.packages.FrameworkType
import org.lumiax.runtime.Runtime
import org.lumiax.runtime.RuntimeState

/**
 * Host for packages whose entry images are native ARM executables. LumiaX
 * 0.1 registers the runtime so packages are classified correctly; ARM
 * instruction execution and Windows API translation are not implemented (Phase 9).
 */
object NativeRuntime : Runtime {
    override val id = "native"
    override val displayName = "Native ARM"
    override val frameworks = setOf(FrameworkType.NATIVE)
    override val state = RuntimeState.NOT_IMPLEMENTED
    override val statusMessage =
        "Phase 9 in progress: ARM32 (A32), Thumb/Thumb-2, and VFPv3 interpreters, a native PE32 loader, and Win32/CRT " +
            "import stubs exist, but full Windows Phone OS services, threading, and native application launching are not " +
            "yet implemented. Native ARM applications can be inspected, not launched."
}
