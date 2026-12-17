package org.lumiax.runtimes.native

import org.lumiax.runtime.DiagnosticCategory
import org.lumiax.runtime.DiagnosticSeverity
import org.lumiax.runtime.NativeInteropResult
import org.lumiax.runtimes.native.pe.LoadedNativeModule
import org.lumiax.runtimes.native.pe.NativePeImage

/**
 * Provides raw PE32/ARMNT DLL bytes for recursive dependency resolution
 * (e.g. backed by a XAP or APPX archive's file table).
 */
fun interface NativeModuleSource {
    fun findModuleBytes(moduleName: String): ByteArray?
}

/**
 * Transitive dependency graph constructed for a native ARM PE module.
 */
data class NativeDependencyGraph(
    val rootModule: String,
    val nodes: Set<String>,
    val edges: Map<String, List<String>>,
    val initializationOrder: List<String>,
    val missingDependencies: List<String>,
    val apiSetMappings: Map<String, String>,
)

/**
 * Shared native dependency execution service consumed by Silverlight, WinRT,
 * XNA, and the native application runtime.
 *
 * Separates recursive ARM PE32/ARMNT DLL loading, dependency graph construction,
 * reference-counted `LoadLibrary`/`FreeLibrary`, ordinal and forwarded export
 * resolution (`GetProcAddress`), TLS callbacks, and `DllMain` lifecycle from
 * native executable launching.
 */
class NativeDependencyService(
    val process: NativeProcess,
    private val moduleSource: NativeModuleSource = NativeModuleSource { null },
) {
    private data class ModuleRecord(
        val module: LoadedNativeModule,
        var refCount: Int,
        var initialized: Boolean,
    )

    private val lock = Any()
    private val recordsByKey = LinkedHashMap<String, ModuleRecord>()
    private val recordsByBase = LinkedHashMap<Int, ModuleRecord>()
    private val initOrder = ArrayList<ModuleRecord>()
    private val forwardedThunkCache = LinkedHashMap<String, Int>()

    init {
        process.dependencyService = this
    }

    /**
     * Builds the transitive dependency graph starting from [rootModuleName]
     * without mutating guest memory. Used by both recursive loading and the
     * Compatibility Lab analyzer.
     */
    fun buildDependencyGraph(rootModuleName: String, rootBytes: ByteArray? = null): NativeDependencyGraph {
        val rootKey = normalizeKey(rootModuleName)
        val nodes = LinkedHashSet<String>()
        val edges = LinkedHashMap<String, List<String>>()
        val missing = LinkedHashSet<String>()
        val apiMappings = LinkedHashMap<String, String>()
        val postOrder = ArrayList<String>()
        val visiting = HashSet<String>()
        val visited = HashSet<String>()

        fun visit(name: String, explicitBytes: ByteArray?) {
            val key = normalizeKey(name)
            if (key in visited || key in visiting) return
            visiting += key
            nodes += key

            val bytes = explicitBytes ?: findBytes(name)
            if (bytes == null) {
                if (!NativeApiSetResolver.isHostProvidedModule(name) && process.findModule(name) == null) {
                    missing += name
                }
                visiting -= key
                visited += key
                return
            }

            val image = runCatching { NativePeImage.parse(bytes) }.getOrNull()
            if (image == null || image.hasClrHeader || !image.isArm) {
                visiting -= key
                visited += key
                return
            }

            val importedDlls = (image.imports + image.delayImports)
                .map { it.module }
                .distinct()
            val depKeys = ArrayList<String>()
            for (dep in importedDlls) {
                val canonical = NativeApiSetResolver.canonicalModuleName(dep)
                val cleanOrig = dep.substringAfterLast('\\').substringAfterLast('/').lowercase()
                if (cleanOrig.removeSuffix(".dll") != canonical) {
                    apiMappings[cleanOrig] = "$canonical.dll"
                }
                depKeys += canonical
                if (!NativeApiSetResolver.isHostProvidedModule(dep)) {
                    visit(dep, null)
                }
            }
            edges[key] = depKeys
            visiting -= key
            visited += key
            postOrder += key
        }

        visit(rootModuleName, rootBytes)
        return NativeDependencyGraph(
            rootModule = rootKey,
            nodes = nodes,
            edges = edges,
            initializationOrder = postOrder,
            missingDependencies = missing.toList(),
            apiSetMappings = apiMappings,
        )
    }

    /**
     * Recursively loads [moduleName] and its non-host ARM DLL dependencies,
     * runs TLS callbacks and `DllMain(DLL_PROCESS_ATTACH)` in dependency order,
     * and registers exports on [LumiaVirtualOs.interopBridge].
     *
     * Never silently fakes a missing native dependency: missing DLLs are recorded
     * in diagnostics and `lastError` is set to [NativeProcess.ERROR_MOD_NOT_FOUND].
     */
    fun loadLibrary(
        moduleName: String,
        explicitBytes: ByteArray? = null,
        runInitializers: Boolean = true,
    ): LoadedNativeModule? {
        val key = normalizeKey(moduleName)
        synchronized(lock) {
            recordsByKey[key]?.let { existing ->
                existing.refCount++
                process.lastError = NativeProcess.ERROR_SUCCESS
                return existing.module
            }
        }

        val bytes = explicitBytes ?: findBytes(moduleName)
        if (bytes == null) {
            process.lastError = NativeProcess.ERROR_MOD_NOT_FOUND
            process.diagnostics.record(
                category = DiagnosticCategory.MISSING_NATIVE_DEPENDENCY,
                symbol = moduleName,
                detail = "Native ARM dependency could not be located in package or host libraries",
                severity = DiagnosticSeverity.ERROR,
            )
            return null
        }

        val image = try {
            NativePeImage.parse(bytes)
        } catch (e: Exception) {
            process.lastError = NativeProcess.ERROR_BAD_EXE_FORMAT
            process.diagnostics.record(
                category = DiagnosticCategory.MISSING_NATIVE_DEPENDENCY,
                symbol = moduleName,
                detail = "Invalid PE image: ${e.message}",
                severity = DiagnosticSeverity.ERROR,
            )
            return null
        }

        // Recursively load non-host guest DLL dependencies first (normal imports).
        val normalDeps = image.imports.map { it.module }.distinct()
        for (dep in normalDeps) {
            if (NativeApiSetResolver.isHostProvidedModule(dep)) continue
            val depKey = normalizeKey(dep)
            val alreadyLoaded = synchronized(lock) { recordsByKey.containsKey(depKey) }
            if (!alreadyLoaded) {
                val loadedDep = loadLibrary(dep, explicitBytes = null, runInitializers = runInitializers)
                if (loadedDep == null) {
                    process.diagnostics.record(
                        category = DiagnosticCategory.MISSING_NATIVE_DEPENDENCY,
                        symbol = "$moduleName -> $dep",
                        detail = "Transitive native DLL dependency '$dep' failed to load",
                        severity = DiagnosticSeverity.ERROR,
                    )
                }
            }
        }

        // Load delay-loaded guest DLLs if available in the package (do not fail if absent until called).
        val delayDeps = image.delayImports.map { it.module }.distinct()
        for (dep in delayDeps) {
            if (NativeApiSetResolver.isHostProvidedModule(dep)) continue
            val depKey = normalizeKey(dep)
            val alreadyLoaded = synchronized(lock) { recordsByKey.containsKey(depKey) }
            if (!alreadyLoaded && findBytes(dep) != null) {
                loadLibrary(dep, explicitBytes = null, runInitializers = runInitializers)
            }
        }

        val loaded = process.loadModule(bytes, moduleName = key)
        val record = ModuleRecord(loaded, refCount = 1, initialized = false)
        synchronized(lock) {
            recordsByKey[key] = record
            recordsByBase[loaded.baseAddress] = record
            initOrder += record
        }

        registerModuleExportsOnInteropBridge(loaded)

        if (runInitializers) {
            initializeModule(record)
        }

        process.lastError = NativeProcess.ERROR_SUCCESS
        return loaded
    }

    /**
     * Decrements the reference count for the module at [baseAddress]. When the
     * count reaches 0, runs TLS callbacks and `DllMain(DLL_PROCESS_DETACH)` and
     * unmaps the module from guest memory.
     */
    fun freeLibrary(baseAddress: Int): Boolean {
        val toUnload: ModuleRecord = synchronized(lock) {
            val rec = recordsByBase[baseAddress] ?: run {
                process.lastError = NativeProcess.ERROR_INVALID_HANDLE
                return false
            }
            rec.refCount--
            if (rec.refCount > 0) {
                process.lastError = NativeProcess.ERROR_SUCCESS
                return true
            }
            recordsByBase.remove(baseAddress)
            recordsByKey.remove(normalizeKey(rec.module.moduleName))
            initOrder.remove(rec)
            rec
        }

        if (toUnload.initialized) {
            runModuleCallbacks(toUnload.module, NativeProcess.DLL_PROCESS_DETACH)
            toUnload.initialized = false
        }
        process.unloadModule(toUnload.module)
        process.lastError = NativeProcess.ERROR_SUCCESS
        return true
    }

    /** Resolves a named export, following forwarder chains (e.g. `OTHER.Func` or `OTHER.#3`). */
    fun getProcAddress(baseAddress: Int, symbolName: String, depth: Int = 0): Int {
        if (depth > MAX_FORWARDER_DEPTH) {
            process.lastError = NativeProcess.ERROR_PROC_NOT_FOUND
            return 0
        }
        val module = synchronized(lock) { recordsByBase[baseAddress]?.module }
            ?: process.findModuleByBase(baseAddress)
            ?: run {
                process.lastError = NativeProcess.ERROR_INVALID_HANDLE
                return 0
            }

        module.exportAddress(symbolName)?.let { addr ->
            process.lastError = NativeProcess.ERROR_SUCCESS
            return addr
        }
        val forwarder = module.forwardedExport(symbolName)
        if (forwarder != null) {
            return resolveForwarder(forwarder, depth + 1)
        }
        process.lastError = NativeProcess.ERROR_PROC_NOT_FOUND
        return 0
    }

    /** Resolves an ordinal export, following forwarder chains. */
    fun getProcAddressByOrdinal(baseAddress: Int, ordinal: Int, depth: Int = 0): Int {
        if (depth > MAX_FORWARDER_DEPTH) {
            process.lastError = NativeProcess.ERROR_PROC_NOT_FOUND
            return 0
        }
        val module = synchronized(lock) { recordsByBase[baseAddress]?.module }
            ?: process.findModuleByBase(baseAddress)
            ?: run {
                process.lastError = NativeProcess.ERROR_INVALID_HANDLE
                return 0
            }

        module.exportAddressByOrdinal(ordinal)?.let { addr ->
            process.lastError = NativeProcess.ERROR_SUCCESS
            return addr
        }
        val forwarder = module.forwardedExportByOrdinal(ordinal)
        if (forwarder != null) {
            return resolveForwarder(forwarder, depth + 1)
        }
        process.lastError = NativeProcess.ERROR_PROC_NOT_FOUND
        return 0
    }

    fun referenceCount(baseAddress: Int): Int = synchronized(lock) { recordsByBase[baseAddress]?.refCount ?: 0 }

    fun isInitialized(baseAddress: Int): Boolean = synchronized(lock) { recordsByBase[baseAddress]?.initialized == true }

    /** Notifies all initialized DLLs that a native guest thread attached. */
    fun notifyThreadAttach() {
        val snapshot = synchronized(lock) { initOrder.filter { it.initialized }.map { it.module } }
        for (mod in snapshot) {
            runModuleCallbacks(mod, NativeProcess.DLL_THREAD_ATTACH)
        }
    }

    /** Notifies all initialized DLLs (in reverse order) that a native guest thread detached. */
    fun notifyThreadDetach() {
        val snapshot = synchronized(lock) { initOrder.filter { it.initialized }.map { it.module }.asReversed() }
        for (mod in snapshot) {
            runModuleCallbacks(mod, NativeProcess.DLL_THREAD_DETACH)
        }
    }

    private fun resolveForwarder(forwarder: String, depth: Int): Int {
        val dot = forwarder.indexOf('.')
        if (dot <= 0 || dot >= forwarder.lastIndex) {
            process.lastError = NativeProcess.ERROR_PROC_NOT_FOUND
            return 0
        }
        val targetDll = forwarder.substring(0, dot)
        val targetSym = forwarder.substring(dot + 1)
        val ordinal = if (targetSym.startsWith('#')) targetSym.substring(1).toIntOrNull() else null

        if (NativeApiSetResolver.isHostProvidedModule(targetDll)) {
            val cacheKey = "${NativeApiSetResolver.canonicalModuleName(targetDll)}!$targetSym".lowercase()
            synchronized(lock) {
                forwardedThunkCache[cacheKey]?.let {
                    process.lastError = NativeProcess.ERROR_SUCCESS
                    return it
                }
            }
            val resolver = Win32ImportResolver(process)
            val target = resolver.resolve("$targetDll.dll", if (ordinal == null) targetSym else null, ordinal)
            val thunkAddr = process.installStandaloneThunk(target)
            synchronized(lock) { forwardedThunkCache[cacheKey] = thunkAddr }
            process.lastError = NativeProcess.ERROR_SUCCESS
            return thunkAddr
        }

        val targetModule = process.findModule(targetDll) ?: loadLibrary("$targetDll.dll") ?: return 0
        return if (ordinal != null) {
            getProcAddressByOrdinal(targetModule.baseAddress, ordinal, depth)
        } else {
            getProcAddress(targetModule.baseAddress, targetSym, depth)
        }
    }

    private fun initializeModule(record: ModuleRecord) {
        if (record.initialized) return
        val ok = runModuleCallbacks(record.module, NativeProcess.DLL_PROCESS_ATTACH)
        record.initialized = ok
    }

    private fun runModuleCallbacks(module: LoadedNativeModule, reason: Int): Boolean {
        // 1. Run PE TLS callbacks first (per Windows loader contract)
        for (cbAddr in module.tlsCallbackAddresses) {
            if (cbAddr != 0) {
                runCatching {
                    process.callExportOnCurrentThread(cbAddr, listOf(module.baseAddress, reason, 0))
                }.onFailure { err ->
                    process.onLog("TLS callback at 0x${cbAddr.toUInt().toString(16)} failed: ${err.message}")
                }
            }
        }
        // 2. Run DllMain for DLL images with a non-zero entry point
        if (module.image.isDll && module.entryPoint != 0) {
            val result = runCatching {
                process.callExportOnCurrentThread(module.entryPoint, listOf(module.baseAddress, reason, 0), maxInstructions = 5_000_000)
            }.onFailure { err ->
                process.onLog("DllMain(${module.moduleName}, reason=$reason) faulted: ${err.message}")
                process.diagnostics.record(
                    category = org.lumiax.runtime.DiagnosticCategory.UNSUPPORTED_OS_SERVICE,
                    symbol = "DllMain:${module.moduleName}",
                    detail = "DllMain(reason=$reason) faulted: ${err.message}",
                    severity = org.lumiax.runtime.DiagnosticSeverity.WARNING,
                )
            }.getOrDefault(0)
            if (reason == NativeProcess.DLL_PROCESS_ATTACH && result == 0) {
                return false
            }
        }
        return true
    }

    private fun registerModuleExportsOnInteropBridge(module: LoadedNativeModule) {
        val bridge = process.virtualOs.interopBridge
        for ((exportName, exportAddr) in module.exportsByName) {
            bridge.registerNativeExport(module.moduleName, exportName) { call ->
                val intArgs = call.arguments.map { arg ->
                    when (arg) {
                        is Number -> arg.toInt()
                        is Boolean -> if (arg) 1 else 0
                        else -> 0
                    }
                }
                runCatching {
                    NativeInteropResult(handled = true, returnValue = process.callExport(exportAddr, intArgs))
                }.getOrElse { err ->
                    NativeInteropResult(handled = false, error = "ARM execution error in ${module.moduleName}!$exportName: ${err.message}")
                }
            }
        }
    }

    private fun findBytes(moduleName: String): ByteArray? {
        moduleSource.findModuleBytes(moduleName)?.let { return it }
        val clean = moduleName.substringAfterLast('\\').substringAfterLast('/')
        if (!clean.endsWith(".dll", ignoreCase = true)) {
            moduleSource.findModuleBytes("$clean.dll")?.let { return it }
        }
        return null
    }

    private fun normalizeKey(raw: String): String =
        raw.substringAfterLast('\\').substringAfterLast('/')
            .removeSuffix(".dll").removeSuffix(".DLL").lowercase()

    companion object {
        private const val MAX_FORWARDER_DEPTH = 8
    }
}
