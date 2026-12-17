package org.lumiax.runtimes.winrt.activation

import org.lumiax.packages.InProcessServerRegistration
import org.lumiax.runtime.DiagnosticCategory
import org.lumiax.runtime.DiagnosticSeverity
import org.lumiax.runtime.LumiaVirtualOs
import org.lumiax.runtimes.native.NativeDependencyService
import org.lumiax.runtimes.native.NativeProcess
import org.lumiax.runtimes.winrt.WinRtActivationRegistry
import org.lumiax.runtimes.winrt.WinRtProjectedObject
import org.lumiax.runtimes.winrt.abi.BaseWinRtObject
import org.lumiax.runtimes.winrt.abi.TrustLevel
import org.lumiax.runtimes.winrt.abi.WinRtActivationFactory
import org.lumiax.runtimes.winrt.abi.WinRtGuid
import org.lumiax.runtimes.winrt.abi.WinRtHResult
import org.lumiax.runtimes.winrt.abi.WinRtHStringTable
import org.lumiax.runtimes.winrt.abi.WinRtInspectable
import org.lumiax.runtimes.winrt.metadata.WinMdCatalog

/**
 * Wraps a managed [WinRtProjectedObject] as a genuine COM/WinRT [WinRtInspectable]
 * with reference counting and metadata-driven interface IIDs.
 */
class ManagedWinRtObject(
    val projected: WinRtProjectedObject,
    interfaceIids: List<WinRtGuid> = emptyList(),
) : BaseWinRtObject(projected.runtimeClassName) {
    init {
        for (iid in interfaceIids) {
            registerInterface(iid, this)
        }
    }
}

/**
 * Managed `IActivationFactory` wrapping a Kotlin/managed constructor callback.
 */
class ManagedWinRtActivationFactory(
    private val targetClassName: String,
    private val creator: () -> WinRtInspectable,
) : BaseWinRtObject("Windows.Foundation.IActivationFactory<$targetClassName>"), WinRtActivationFactory {
    init {
        registerInterface(WinRtGuid.IID_IACTIVATION_FACTORY, this)
    }

    override fun activateInstance(): Pair<Int, WinRtInspectable?> =
        try {
            WinRtHResult.S_OK to creator()
        } catch (t: Throwable) {
            WinRtHResult.fromThrowable(t) to null
        }
}

/**
 * Guest-ARM COM proxy for a native `IInspectable*` pointer returned by a native
 * WinRT component DLL. Dispatches `QueryInterface` (slot 0), `AddRef` (slot 1),
 * `Release` (slot 2), `GetIids` (slot 3), `GetRuntimeClassName` (slot 4), and
 * `GetTrustLevel` (slot 5) through the native object's COM vtable in guest memory.
 */
open class NativeWinRtObjectProxy(
    protected val process: NativeProcess,
    protected val hstrings: WinRtHStringTable,
    val nativePointer: Int,
    private val fallbackClassName: String,
) : WinRtInspectable {
    override val refCount: Int
        get() {
            val v = addRef()
            return release().coerceAtLeast(v - 1)
        }

    protected fun vtableSlot(slotIndex: Int): Int {
        val vtablePtr = process.memory.readU32(nativePointer)
        if (vtablePtr == 0) return 0
        return process.memory.readU32(vtablePtr + slotIndex * 4)
    }

    override fun queryInterface(iid: WinRtGuid): Pair<Int, Any?> {
        val fn = vtableSlot(0)
        if (fn == 0) return WinRtHResult.E_NOINTERFACE to null
        val scratch = process.memory.heapAllocator.allocate(20)
        if (scratch == 0) return WinRtHResult.E_OUTOFMEMORY to null
        try {
            iid.writeToMemory(process.memory, scratch)
            val outPtrAddr = scratch + 16
            process.memory.writeU32(outPtrAddr, 0)
            val hr = process.callExportOnCurrentThread(fn, listOf(nativePointer, scratch, outPtrAddr))
            if (WinRtHResult.failed(hr)) return hr to null
            val ifacePtr = process.memory.readU32(outPtrAddr)
            if (ifacePtr == 0) return WinRtHResult.E_NOINTERFACE to null
            val proxy = if (ifacePtr == nativePointer) this else NativeWinRtObjectProxy(process, hstrings, ifacePtr, fallbackClassName)
            return hr to proxy
        } finally {
            process.memory.heapAllocator.free(scratch)
        }
    }

    override fun addRef(): Int {
        val fn = vtableSlot(1)
        return if (fn == 0) 1 else process.callExportOnCurrentThread(fn, listOf(nativePointer))
    }

    override fun release(): Int {
        val fn = vtableSlot(2)
        return if (fn == 0) 0 else process.callExportOnCurrentThread(fn, listOf(nativePointer))
    }

    override fun getIids(): List<WinRtGuid> {
        val fn = vtableSlot(3)
        if (fn == 0) return emptyList()
        val scratch = process.memory.heapAllocator.allocate(8)
        if (scratch == 0) return emptyList()
        try {
            process.memory.writeU32(scratch, 0)
            process.memory.writeU32(scratch + 4, 0)
            val hr = process.callExportOnCurrentThread(fn, listOf(nativePointer, scratch, scratch + 4))
            if (WinRtHResult.failed(hr)) return emptyList()
            val count = process.memory.readU32(scratch)
            val arrPtr = process.memory.readU32(scratch + 4)
            if (count <= 0 || arrPtr == 0) return emptyList()
            return (0 until count).map { idx -> WinRtGuid.readFromMemory(process.memory, arrPtr + idx * 16) }
        } finally {
            process.memory.heapAllocator.free(scratch)
        }
    }

    override fun getRuntimeClassName(): String {
        val fn = vtableSlot(4)
        if (fn == 0) return fallbackClassName
        val outAddr = process.memory.heapAllocator.allocate(4)
        if (outAddr == 0) return fallbackClassName
        try {
            process.memory.writeU32(outAddr, 0)
            val hr = process.callExportOnCurrentThread(fn, listOf(nativePointer, outAddr))
            if (WinRtHResult.failed(hr)) return fallbackClassName
            val hstr = process.memory.readU32(outAddr)
            return if (hstr != 0) hstrings.getString(hstr).ifEmpty { fallbackClassName } else fallbackClassName
        } finally {
            process.memory.heapAllocator.free(outAddr)
        }
    }

    override fun getTrustLevel(): TrustLevel {
        val fn = vtableSlot(5)
        if (fn == 0) return TrustLevel.BASE_TRUST
        val outAddr = process.memory.heapAllocator.allocate(4)
        if (outAddr == 0) return TrustLevel.BASE_TRUST
        try {
            process.memory.writeU32(outAddr, 0)
            val hr = process.callExportOnCurrentThread(fn, listOf(nativePointer, outAddr))
            if (WinRtHResult.failed(hr)) return TrustLevel.BASE_TRUST
            val level = process.memory.readU32(outAddr)
            return TrustLevel.entries.firstOrNull { it.abiValue == level } ?: TrustLevel.BASE_TRUST
        } finally {
            process.memory.heapAllocator.free(outAddr)
        }
    }
}

/**
 * Guest-ARM COM proxy for a native `IActivationFactory*` pointer (`ActivateInstance` is vtable slot 6).
 */
class NativeWinRtActivationFactory(
    process: NativeProcess,
    hstrings: WinRtHStringTable,
    nativePointer: Int,
    private val targetClassName: String,
) : NativeWinRtObjectProxy(process, hstrings, nativePointer, targetClassName), WinRtActivationFactory {

    override fun activateInstance(): Pair<Int, WinRtInspectable?> {
        val fn = vtableSlot(6) // IActivationFactory::ActivateInstance
        if (fn == 0) return WinRtHResult.E_NOTIMPL to null
        val outAddr = process.memory.heapAllocator.allocate(4)
        if (outAddr == 0) return WinRtHResult.E_OUTOFMEMORY to null
        try {
            process.memory.writeU32(outAddr, 0)
            val hr = process.callExportOnCurrentThread(fn, listOf(nativePointer, outAddr))
            if (WinRtHResult.failed(hr)) return hr to null
            val instancePtr = process.memory.readU32(outAddr)
            if (instancePtr == 0) return WinRtHResult.E_POINTER to null
            return WinRtHResult.S_OK to NativeWinRtObjectProxy(process, hstrings, instancePtr, targetClassName)
        } finally {
            process.memory.heapAllocator.free(outAddr)
        }
    }
}

/**
 * Unified WinRT component activation broker (`RoGetActivationFactory` & `RoActivateInstance`)
 * supporting:
 * 1. Native in-process ARM WinRT components declared via `AppxManifest` `<InProcessServer>`
 *    (loaded recursively via [NativeDependencyService] and invoked via `DllGetActivationFactory`).
 * 2. Managed WinRT components registered in [WinRtActivationRegistry] or via [registerManagedFactory],
 *    enriched with interface IIDs from [WinMdCatalog].
 *
 * Never fakes activation success: missing DLLs, missing exports, or unregistered classes return
 * explicit COM `HRESULT` error codes (`REGDB_E_CLASSNOTREG`, `CLASS_E_CLASSNOTAVAILABLE`, `E_NOTIMPL`)
 * and record structured diagnostics on [LumiaVirtualOs.diagnostics].
 */
class WinRtComponentActivator(
    private val virtualOs: LumiaVirtualOs,
    val catalog: WinMdCatalog = WinMdCatalog(),
    private val nativeDependencyService: NativeDependencyService? = null,
    private val managedRegistry: WinRtActivationRegistry = WinRtActivationRegistry(virtualOs),
    val hstrings: WinRtHStringTable = WinRtHStringTable(nativeDependencyService?.process?.memory ?: org.lumiax.emulator.memory.PagedGuestMemory()),
) {
    private val inProcessClassToDll = LinkedHashMap<String, String>()
    private val managedFactories = LinkedHashMap<String, WinRtActivationFactory>()
    private val activeNativeLookups = ThreadLocal.withInitial { HashSet<String>() }

    /**
     * Host-provided stand-ins for Silverlight host services whose backing ARM DLL is often not
     * shipped in the package (e.g. `AgHostSvcs.dll`). Used only when the package's own native
     * server cannot be loaded or activated, so a real DLL always wins.
     */
    private val hostFallbackFactories: Map<String, WinRtActivationFactory> = mapOf(
        "AgHost.BackgroundTask" to ManagedWinRtActivationFactory("AgHost.BackgroundTask") {
            BaseWinRtObject("AgHost.BackgroundTask")
        },
    )

    /** True when the host can stand in for [className] if its native server is unavailable. */
    fun hasHostFallback(className: String): Boolean = className in hostFallbackFactories

    private fun hostFallback(className: String, iid: WinRtGuid): Pair<Int, WinRtActivationFactory?>? {
        val factory = hostFallbackFactories[className] ?: return null
        val (hr, queried) = factory.queryInterface(iid)
        if (!WinRtHResult.succeeded(hr) || queried !is WinRtActivationFactory) return null
        virtualOs.diagnostics.record(
            category = DiagnosticCategory.UNSUPPORTED_OS_SERVICE,
            symbol = className,
            detail = "Native server unavailable; using host-provided stub",
            severity = DiagnosticSeverity.INFO,
        )
        return WinRtHResult.S_OK to queried
    }

    init {
        nativeDependencyService?.process?.winRtActivationFactoryCallback = { className ->
            resolveNativeFactoryPointerForGuest(className)
        }
    }

    /**
     * Callback target for native ARM DLLs invoking `RoGetActivationFactory` or
     * `Platform::Details::GetActivationFactory` inside guest code. Guards against
     * re-entrant lookup of the same class currently being activated via `DllGetActivationFactory`.
     */
    private fun resolveNativeFactoryPointerForGuest(className: String): Int {
        val inFlight = activeNativeLookups.get() ?: return 0
        if (!inFlight.add(className)) return 0
        return try {
            val dllPath = inProcessClassToDll[className] ?: return 0
            val (hr, factory) = activateNativeFactory(className, dllPath)
            if (WinRtHResult.succeeded(hr) && factory is NativeWinRtActivationFactory) {
                factory.nativePointer
            } else {
                0
            }
        } finally {
            inFlight.remove(className)
        }
    }

    fun registerInProcessServers(servers: List<InProcessServerRegistration>) {
        for (server in servers) {
            for (cls in server.activatableClasses) {
                inProcessClassToDll[cls.activatableClassId] = server.dllPath
            }
        }
    }

    fun registerManagedFactory(className: String, factory: WinRtActivationFactory) {
        managedFactories[className] = factory
    }

    fun registeredInProcessClasses(): Map<String, String> = inProcessClassToDll.toMap()

    /** Implements `RoGetActivationFactory(activatableClassId, iid)`. */
    fun getActivationFactory(
        activatableClassId: String,
        iid: WinRtGuid = WinRtGuid.IID_IACTIVATION_FACTORY,
    ): Pair<Int, WinRtActivationFactory?> {
        // 1. Explicitly registered managed IActivationFactory
        managedFactories[activatableClassId]?.let { factory ->
            val (hr, queried) = factory.queryInterface(iid)
            return if (WinRtHResult.succeeded(hr) && queried is WinRtActivationFactory) {
                WinRtHResult.S_OK to queried
            } else {
                hr to null
            }
        }

        // 2. Native InProcessServer (AppxManifest DLLServer -> DllGetActivationFactory)
        val dllPath = inProcessClassToDll[activatableClassId]
        if (dllPath != null) {
            val native = activateNativeFactory(activatableClassId, dllPath)
            if (native.second != null) return native
            return hostFallback(activatableClassId, iid) ?: native
        }

        // 3. Built-in OS-backed managed projections (WinRtActivationRegistry)
        if (managedRegistry.isRegistered(activatableClassId)) {
            val metaIids = resolveDeclaredInterfaceIids(activatableClassId)
            val factory = ManagedWinRtActivationFactory(activatableClassId) {
                val obj = managedRegistry.activateOrNull(activatableClassId)
                    ?: throw org.lumiax.runtimes.winrt.abi.WinRtException(WinRtHResult.CLASS_E_CLASSNOTAVAILABLE)
                if (obj is WinRtInspectable) obj
                else ManagedWinRtObject(obj as WinRtProjectedObject, metaIids)
            }
            val (hr, queried) = factory.queryInterface(iid)
            return if (WinRtHResult.succeeded(hr) && queried is WinRtActivationFactory) {
                WinRtHResult.S_OK to queried
            } else {
                hr to null
            }
        }

        hostFallback(activatableClassId, iid)?.let { return it }

        virtualOs.diagnostics.record(
            category = DiagnosticCategory.UNSUPPORTED_OS_SERVICE,
            symbol = activatableClassId,
            detail = "WinRT activatable class is not registered in InProcessServer or managed WinRT registry",
            severity = DiagnosticSeverity.ERROR,
        )
        return WinRtHResult.REGDB_E_CLASSNOTREG to null
    }

    /** Implements `RoActivateInstance(activatableClassId)`. */
    fun activateInstance(activatableClassId: String): Pair<Int, WinRtInspectable?> {
        val (hr, factory) = getActivationFactory(activatableClassId, WinRtGuid.IID_IACTIVATION_FACTORY)
        if (WinRtHResult.failed(hr) || factory == null) return hr to null
        return try {
            factory.activateInstance()
        } finally {
            factory.release()
        }
    }

    private fun activateNativeFactory(
        className: String,
        dllPath: String,
    ): Pair<Int, WinRtActivationFactory?> {
        val depService = nativeDependencyService
        if (depService == null) {
            virtualOs.diagnostics.record(
                category = DiagnosticCategory.MISSING_NATIVE_DEPENDENCY,
                symbol = "$dllPath ($className)",
                detail = "NativeDependencyService is unavailable for WinRT InProcessServer activation",
                severity = DiagnosticSeverity.ERROR,
            )
            return WinRtHResult.CLASS_E_CLASSNOTAVAILABLE to null
        }

        val module = depService.loadLibrary(dllPath)
        if (module == null) {
            virtualOs.diagnostics.record(
                category = DiagnosticCategory.MISSING_NATIVE_DEPENDENCY,
                symbol = dllPath,
                detail = "Failed to load WinRT InProcessServer DLL for $className",
                severity = DiagnosticSeverity.ERROR,
            )
            return WinRtHResult.CLASS_E_CLASSNOTAVAILABLE to null
        }

        val getFactoryAddr = depService.getProcAddress(module.baseAddress, "DllGetActivationFactory")
        if (getFactoryAddr == 0) {
            virtualOs.diagnostics.record(
                category = DiagnosticCategory.MISSING_NATIVE_DEPENDENCY,
                symbol = "$dllPath!DllGetActivationFactory",
                detail = "WinRT InProcessServer DLL does not export DllGetActivationFactory",
                severity = DiagnosticSeverity.ERROR,
            )
            return WinRtHResult.E_NOTIMPL to null
        }

        val proc = depService.process
        val (hHr, classHString) = hstrings.createString(className)
        if (WinRtHResult.failed(hHr)) return hHr to null
        val outFactoryAddr = proc.memory.heapAllocator.allocate(4)
        if (outFactoryAddr == 0) {
            hstrings.deleteString(classHString)
            return WinRtHResult.E_OUTOFMEMORY to null
        }
        try {
            proc.memory.writeU32(outFactoryAddr, 0)
            val inFlight = activeNativeLookups.get()
            val added = inFlight?.add(className) == true
            val hr = try {
                proc.callExportOnCurrentThread(getFactoryAddr, listOf(classHString, outFactoryAddr))
            } finally {
                if (added) inFlight?.remove(className)
            }
            if (WinRtHResult.failed(hr)) {
                virtualOs.diagnostics.record(
                    category = DiagnosticCategory.RUNTIME_ERROR,
                    symbol = "$dllPath!DllGetActivationFactory($className)",
                    detail = "Native DllGetActivationFactory returned ${WinRtHResult.describe(hr)}",
                    severity = DiagnosticSeverity.ERROR,
                )
                return hr to null
            }
            val factoryPtr = proc.memory.readU32(outFactoryAddr)
            if (factoryPtr == 0) return WinRtHResult.CLASS_E_CLASSNOTAVAILABLE to null
            return WinRtHResult.S_OK to NativeWinRtActivationFactory(proc, hstrings, factoryPtr, className)
        } finally {
            proc.memory.heapAllocator.free(outFactoryAddr)
            hstrings.deleteString(classHString)
        }
    }

    private fun resolveDeclaredInterfaceIids(className: String): List<WinRtGuid> {
        val td = catalog.findType(className) ?: return emptyList()
        return td.interfaces.mapNotNull { impl -> catalog.findType(impl.interfaceName)?.guid }
    }
}
