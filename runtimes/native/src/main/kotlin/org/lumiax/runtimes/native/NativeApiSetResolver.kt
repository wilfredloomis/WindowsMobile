package org.lumiax.runtimes.native

/**
 * Resolves Windows Phone 8.1 API-Set forwarder DLL names (e.g.
 * `api-ms-win-core-synch-l1-2-0.dll`, `api-ms-win-core-com-l1-1-1.dll`,
 * `api-ms-win-crt-heap-l1-1-0.dll`) to canonical Win32/CRT/COM host module
 * names and audits transitive dependency coverage for native ARM PE modules.
 */
object NativeApiSetResolver {

    data class DependencyAudit(
        val canonicalModules: Set<String>,
        val apiSetMappings: Map<String, String>,
        val unresolvedModules: Set<String>,
    )

    // Ordered from most-specific to least-specific so COM/WinRT API sets are
    // not swallowed by the broader `api-ms-win-core-` prefix.
    private val prefixMappings: List<Pair<String, String>> = listOf(
        // COM & WinRT activation / HSTRING / Ro*
        "api-ms-win-core-com-" to "combase",
        "api-ms-win-core-winrt-" to "combase",
        "api-ms-win-ro-" to "combase",
        "ext-ms-win-com-" to "combase",
        // C/C++ Runtime (UCRT / VC110 / VC120 / VC140 ARM)
        "api-ms-win-crt-" to "ucrtbase",
        "msvcr" to "ucrtbase",
        "msvcp" to "ucrtbase",
        "vccorlib" to "ucrtbase",
        "vcruntime" to "ucrtbase",
        "ucrtbase" to "ucrtbase",
        // Security, Eventing & Services
        "api-ms-win-security-" to "advapi32",
        "api-ms-win-eventing-" to "advapi32",
        "api-ms-win-service-" to "sechost",
        // Shell, Networking, UI, Graphics, Media
        "api-ms-win-shcore-" to "shcore",
        "api-ms-win-devices-config-" to "cfgmgr32",
        "api-ms-win-networking-" to "ws2_32",
        "ext-ms-win-ntuser-" to "user32",
        "ext-ms-win-gdi-" to "gdi32",
        "ext-ms-win-media-" to "mfplat",
        // Core Win32 kernelbase contracts
        "api-ms-win-core-" to "kernelbase",
        "ext-ms-win-core-" to "kernelbase",
    )

    private val knownHostModules = setOf(
        "aghostsvcs", // Silverlight host services; host supplies AgHost.BackgroundTask when the DLL isn't packaged
        "kernelbase",
        "kernel32",
        "ntdll",
        "ucrtbase",
        "msvcrt",
        "combase",
        "ole32",
        "oleaut32",
        "rpcrt4",
        "advapi32",
        "sechost",
        "shcore",
        "user32",
        "gdi32",
        "ws2_32",
        "crypt32",
        "bcrypt",
        "mfplat",
        "d3d11",
        "d2d1",
        "dwrite",
        "dxgi",
        "phoneappmodelhost",
        "platform",
        // Camera/imaging stack companions distributed with Windows Phone firmware rather
        // than the application package. LumiaX supplies neutral host implementations.
        "vcomp110",
        "securityruntime",
        "zmedialib_client",
        "avreadwrite",
        "cfgmgr32",
        "phoneaudioses",
    )

    fun canonicalModuleName(rawDllName: String): String {
        val clean = rawDllName
            .substringAfterLast('\\')
            .substringAfterLast('/')
            .removeSuffix(".dll")
            .removeSuffix(".DLL")
            .lowercase()

        for ((prefix, target) in prefixMappings) {
            if (clean.startsWith(prefix)) return target
        }
        return clean
    }

    fun isHostProvidedModule(rawDllName: String): Boolean =
        canonicalModuleName(rawDllName) in knownHostModules

    fun auditDependencies(
        importedDlls: Collection<String>,
        loadedModuleNames: Set<String> = emptySet(),
    ): DependencyAudit {
        val normalizedLoaded = loadedModuleNames.map { canonicalModuleName(it) }.toSet()
        val canonicals = LinkedHashSet<String>()
        val mappings = LinkedHashMap<String, String>()
        val unresolved = LinkedHashSet<String>()

        for (dll in importedDlls) {
            val canonical = canonicalModuleName(dll)
            canonicals += canonical
            val cleanOrig = dll.substringAfterLast('\\').substringAfterLast('/').lowercase()
            if (cleanOrig.removeSuffix(".dll") != canonical) {
                mappings[cleanOrig] = "$canonical.dll"
            }
            if (canonical !in knownHostModules && canonical !in normalizedLoaded) {
                unresolved += dll
            }
        }
        return DependencyAudit(canonicals, mappings, unresolved)
    }
}
