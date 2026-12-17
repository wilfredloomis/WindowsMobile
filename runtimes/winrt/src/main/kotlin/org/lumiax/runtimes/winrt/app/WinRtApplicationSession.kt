package org.lumiax.runtimes.winrt.app

import org.lumiax.packages.AppxApplicationDeclaration
import org.lumiax.packages.InProcessServerRegistration
import org.lumiax.packages.WpPackageInfo
import org.lumiax.runtime.DefaultLumiaVirtualOs
import org.lumiax.runtime.DiagnosticCategory
import org.lumiax.runtime.DiagnosticSeverity
import org.lumiax.runtime.LumiaVirtualOs
import org.lumiax.runtimes.native.NativeDependencyService
import org.lumiax.runtimes.native.NativeModuleSource
import org.lumiax.runtimes.native.NativeProcess
import org.lumiax.runtimes.winrt.WinRtActivationRegistry
import org.lumiax.runtimes.winrt.abi.BaseWinRtObject
import org.lumiax.runtimes.winrt.abi.WinRtHResult
import org.lumiax.runtimes.winrt.activation.WinRtComponentActivator
import org.lumiax.runtimes.winrt.async.CoreDispatcherPriority
import org.lumiax.runtimes.winrt.async.WinRtCoreDispatcher
import org.lumiax.runtimes.winrt.metadata.WinMdCatalog
import org.lumiax.runtimes.winrt.projection.WinRtEventSource
import org.lumiax.runtimes.winrt.xaml.WinRtControl
import org.lumiax.runtimes.winrt.xaml.WinRtFrame
import org.lumiax.runtimes.winrt.xaml.WinRtXamlParser
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** WinRT application lifecycle states. */
enum class WinRtApplicationLifecycleState {
    CREATED,
    LAUNCHING,
    RUNNING,
    SUSPENDING,
    SUSPENDED,
    RESUMING,
    TERMINATED,
    FAULTED,
}

/** WinRT `Windows.ApplicationModel.SuspendingDeferral`. */
class SuspendingDeferral(
    private val onComplete: () -> Unit,
) : BaseWinRtObject("Windows.ApplicationModel.SuspendingDeferral") {
    private val completed = AtomicBoolean(false)

    fun complete() {
        if (completed.compareAndSet(false, true)) {
            onComplete()
        }
    }
}

/** WinRT `Windows.ApplicationModel.SuspendingOperation` & `SuspendingEventArgs`. */
class SuspendingEventArgs(
    val deadlineMillis: Long,
    private val onAllDeferralsCompleted: () -> Unit,
) : BaseWinRtObject("Windows.ApplicationModel.SuspendingEventArgs") {
    private val pendingDeferrals = AtomicInteger(0)
    private val dispatchFinished = AtomicBoolean(false)

    val activeDeferralCount: Int get() = pendingDeferrals.get()

    fun getDeferral(): SuspendingDeferral {
        pendingDeferrals.incrementAndGet()
        return SuspendingDeferral {
            if (pendingDeferrals.decrementAndGet() == 0 && dispatchFinished.get()) {
                onAllDeferralsCompleted()
            }
        }
    }

    internal fun markHandlersDispatched() {
        dispatchFinished.set(true)
        if (pendingDeferrals.get() == 0) {
            onAllDeferralsCompleted()
        }
    }
}

/** WinRT `Windows.ApplicationModel.Activation.LaunchActivatedEventArgs`. */
data class LaunchActivatedEventArgs(
    val applicationId: String,
    val arguments: String = "",
    val previousExecutionState: WinRtApplicationLifecycleState = WinRtApplicationLifecycleState.CREATED,
    val tileId: String = applicationId,
)

/** WinRT `Windows.ApplicationModel.Core.CoreApplicationView`. */
class CoreApplicationView(
    val isMain: Boolean,
    val dispatcher: WinRtCoreDispatcher,
    val rootFrame: WinRtFrame = WinRtFrame(),
) : BaseWinRtObject("Windows.ApplicationModel.Core.CoreApplicationView")

/**
 * Callback interface for a managed or native `IFrameworkView` / `Application`
 * hosted by [WinRtCoreApplication].
 */
/** Outcome of executing a managed WinRT application's CIL entry point (`App` / `OnLaunched`). */
data class WinRtManagedLaunchOutcome(
    val executed: Boolean,
    val entryTypeName: String? = null,
    val errorDetail: String? = null,
)

/**
 * Optional managed CIL execution host attached by the application shell so
 * `:runtimes:winrt` can execute guest WinRT `Application` subclasses without
 * creating a circular dependency on `:runtimes:silverlight`.
 */
interface WinRtManagedEntryHost {
    fun launchManagedApplication(
        entryPoint: String?,
        launchArgs: LaunchActivatedEventArgs,
        session: WinRtApplicationSession,
    ): WinRtManagedLaunchOutcome
}

interface WinRtApplicationHostCallbacks {
    fun onLaunched(args: LaunchActivatedEventArgs, session: WinRtApplicationSession) {}
    fun onSuspending(args: SuspendingEventArgs, session: WinRtApplicationSession) {}
    fun onResuming(session: WinRtApplicationSession) {}
}

/**
 * Genuine `Windows.ApplicationModel.Core.CoreApplication` runtime host managing
 * views, dispatcher, suspension deferrals, resumption, and native/managed activation.
 */
class WinRtCoreApplication(
    val dispatcher: WinRtCoreDispatcher = WinRtCoreDispatcher(),
) : BaseWinRtObject("Windows.ApplicationModel.Core.CoreApplication") {
    val mainView: CoreApplicationView = CoreApplicationView(isMain = true, dispatcher = dispatcher)
    val views: MutableList<CoreApplicationView> = mutableListOf(mainView)

    val suspendingEvent = WinRtEventSource<WinRtCoreApplication, SuspendingEventArgs>()
    val resumingEvent = WinRtEventSource<WinRtCoreApplication, Any?>()
    val exitingEvent = WinRtEventSource<WinRtCoreApplication, Any?>()

    var state: WinRtApplicationLifecycleState = WinRtApplicationLifecycleState.CREATED
        internal set

    fun createNewView(): CoreApplicationView {
        val view = CoreApplicationView(isMain = false, dispatcher = dispatcher)
        views += view
        return view
    }
}

/**
 * Result of activating a declared `<Application>` entry point (managed or native).
 */
data class WinRtActivationResult(
    val succeeded: Boolean,
    val hresult: Int,
    val applicationId: String,
    val activationMode: Mode,
    val nativeExitCode: Int? = null,
    val errorDetail: String? = null,
) {
    enum class Mode { MANAGED_WINRT, NATIVE_CORE_APPLICATION }
}

/**
 * Phase 3 WinRT Application Runtime session.
 *
 * Hosts an APPX package with one or more `<Application>` entry points, supports
 * both managed WinRT activation and native `CoreApplication` activation (via
 * [NativeDependencyService] and [NativeProcess]), manages suspension/resumption
 * with `SuspendingDeferral`, drives [WinRtCoreDispatcher], hosts WinRT XAML
 * [WinRtFrame] navigation & data binding, and integrates storage, networking,
 * notifications, media, and hardware services with [LumiaVirtualOs].
 */
class WinRtApplicationSession(
    val packageInfo: WpPackageInfo,
    val virtualOs: LumiaVirtualOs = DefaultLumiaVirtualOs(),
    moduleSource: NativeModuleSource = NativeModuleSource { null },
    val catalog: WinMdCatalog = WinMdCatalog(),
    val coreApplication: WinRtCoreApplication = WinRtCoreApplication(),
) {
    val nativeProcess: NativeProcess = NativeProcess(
        diagnostics = virtualOs.diagnostics,
        virtualOs = virtualOs,
        appStorageRoot = virtualOs.storage.appDataRoot(
            packageInfo.identity.productId.ifBlank { packageInfo.identity.title },
        ),
    )
    val nativeDependencyService: NativeDependencyService = NativeDependencyService(
        process = nativeProcess,
        moduleSource = moduleSource,
    )
    val activationRegistry: WinRtActivationRegistry = WinRtActivationRegistry(virtualOs)
    val componentActivator: WinRtComponentActivator = WinRtComponentActivator(
        virtualOs = virtualOs,
        catalog = catalog,
        nativeDependencyService = nativeDependencyService,
        managedRegistry = activationRegistry,
    )

    val dispatcher: WinRtCoreDispatcher get() = coreApplication.dispatcher
    val rootFrame: WinRtFrame get() = coreApplication.mainView.rootFrame
    val lifecycleState: WinRtApplicationLifecycleState get() = coreApplication.state

    private val entryPointCallbacks = LinkedHashMap<String, WinRtApplicationHostCallbacks>()
    var managedEntryHost: WinRtManagedEntryHost? = null
    var activeDeclaration: AppxApplicationDeclaration? = null
        private set
    var executedManagedEntryType: String? = null
        private set
    private var activeCallbacks: WinRtApplicationHostCallbacks? = null
    private var nativeMainThread: Thread? = null
    private val nativeRunning = AtomicBoolean(false)
    private val nativeExitCodeRef = AtomicReference<Int?>(null)
    private val nativeFaultRef = AtomicReference<Throwable?>(null)

    init {
        if (packageInfo.inProcessServers.isNotEmpty()) {
            componentActivator.registerInProcessServers(packageInfo.inProcessServers)
        }
    }

    /** Registers additional `InProcessServer` DLL registrations from an `AppxManifest`. */
    fun registerInProcessServers(servers: List<InProcessServerRegistration>) {
        componentActivator.registerInProcessServers(servers)
    }

    /** Registers managed lifecycle callbacks for a declared application ID or entry point. */
    fun registerApplicationCallbacks(appIdOrEntryPoint: String, callbacks: WinRtApplicationHostCallbacks) {
        entryPointCallbacks[appIdOrEntryPoint] = callbacks
    }

    /** Resolves all declared `<Application>` entries (synthesizing one from top-level entryPoint if needed). */
    fun declaredApplications(): List<AppxApplicationDeclaration> {
        if (packageInfo.applications.isNotEmpty()) return packageInfo.applications
        return listOf(
            AppxApplicationDeclaration(
                id = "App",
                executable = null,
                entryPoint = packageInfo.entryPoint,
                displayName = packageInfo.identity.title,
            ),
        )
    }

    /**
     * Activates a specific `<Application>` entry point by [applicationId] (or the
     * primary first entry point if null). Automatically routes between managed WinRT
     * activation and native `CoreApplication` activation based on the declaration
     * and binary metadata—never using hardcoded package names.
     */
    fun activateApplication(
        applicationId: String? = null,
        launchArguments: String = "",
        initialXaml: String? = null,
    ): WinRtActivationResult {
        val apps = declaredApplications()
        val decl = if (applicationId == null) {
            apps.firstOrNull()
        } else {
            apps.firstOrNull { it.id.equals(applicationId, ignoreCase = true) }
        }
        if (decl == null) {
            virtualOs.diagnostics.record(
                category = DiagnosticCategory.RUNTIME_ERROR,
                symbol = "Application::$applicationId",
                detail = "Declared AppxManifest application entry point not found",
                severity = DiagnosticSeverity.ERROR,
            )
            coreApplication.state = WinRtApplicationLifecycleState.FAULTED
            return WinRtActivationResult(
                succeeded = false,
                hresult = WinRtHResult.E_INVALIDARG,
                applicationId = applicationId ?: "",
                activationMode = WinRtActivationResult.Mode.MANAGED_WINRT,
                errorDetail = "Application ID '$applicationId' not declared in AppxManifest",
            )
        }

        val previousState = coreApplication.state
        activeDeclaration = decl
        coreApplication.state = WinRtApplicationLifecycleState.LAUNCHING

        val isNativeEntry = isNativeCoreApplication(decl)
        val launchArgs = LaunchActivatedEventArgs(
            applicationId = decl.id,
            arguments = launchArguments,
            previousExecutionState = previousState,
            tileId = decl.id,
        )

        return if (isNativeEntry) {
            activateNativeCoreApplication(decl, launchArgs)
        } else {
            activateManagedWinRtApplication(decl, launchArgs, initialXaml)
        }
    }

    /**
     * Transitions the running application into `SUSPENDING`, fires `Suspending`
     * handlers with real `SuspendingDeferral` tracking, and transitions to
     * `SUSPENDED` once all deferrals complete.
     */
    fun suspend(deadlineMillis: Long = 5_000L): SuspendingEventArgs {
        if (coreApplication.state != WinRtApplicationLifecycleState.RUNNING) {
            val noop = SuspendingEventArgs(deadlineMillis) {}
            noop.markHandlersDispatched()
            return noop
        }
        coreApplication.state = WinRtApplicationLifecycleState.SUSPENDING
        val args = SuspendingEventArgs(deadlineMillis) {
            coreApplication.state = WinRtApplicationLifecycleState.SUSPENDED
        }
        activeCallbacks?.onSuspending(args, this)
        coreApplication.suspendingEvent.raise(coreApplication, args)
        args.markHandlersDispatched()
        return args
    }

    /** Transitions a `SUSPENDED` application back to `RUNNING` via `RESUMING`. */
    fun resume(): Boolean {
        if (coreApplication.state != WinRtApplicationLifecycleState.SUSPENDED) return false
        coreApplication.state = WinRtApplicationLifecycleState.RESUMING
        activeCallbacks?.onResuming(this)
        coreApplication.resumingEvent.raise(coreApplication, null)
        coreApplication.state = WinRtApplicationLifecycleState.RUNNING
        return true
    }

    /** Terminates the session, stops any persistent native main thread, and fires `CoreApplication.Exiting`. */
    fun terminate() {
        nativeRunning.set(false)
        nativeMainThread?.interrupt()
        nativeMainThread = null
        coreApplication.exitingEvent.raise(coreApplication, null)
        coreApplication.state = WinRtApplicationLifecycleState.TERMINATED
    }

    /** True while a native CoreApplication process thread is still executing. */
    fun isNativeProcessAlive(): Boolean = nativeRunning.get()

    /** Loads and navigates to a WinRT XAML page on [rootFrame]. */
    fun navigateXaml(pageType: String, xamlMarkup: String): WinRtControl {
        val tree = WinRtXamlParser.parse(xamlMarkup)
        rootFrame.navigate(pageType, tree)
        return tree
    }

    /** Checks declared package capabilities against [LumiaVirtualOs.network]. */
    fun canAccessNetwork(): Boolean =
        virtualOs.network.isConnected && virtualOs.network.canAccessNetwork(packageInfo.capabilities.toSet())

    private fun isNativeCoreApplication(decl: AppxApplicationDeclaration): Boolean {
        val exe = decl.executable ?: return false
        if (exe.equals("AGHost.exe", ignoreCase = true)) return false
        // If explicit managed callbacks exist for this app, treat as managed
        if (entryPointCallbacks.containsKey(decl.id) || (decl.entryPoint != null && entryPointCallbacks.containsKey(decl.entryPoint))) {
            return false
        }
        // Native CoreApplication when the declared executable is a non-managed native binary
        val binary = packageInfo.nativeBinaries.firstOrNull {
            it.path.substringAfterLast('/').equals(exe.substringAfterLast('/').substringAfterLast('\\'), ignoreCase = true)
        }
        if (binary != null) return !binary.isManaged
        return decl.entryPoint.isNullOrBlank() && exe.endsWith(".exe", ignoreCase = true)
    }

    private fun activateManagedWinRtApplication(
        decl: AppxApplicationDeclaration,
        launchArgs: LaunchActivatedEventArgs,
        initialXaml: String?,
    ): WinRtActivationResult {
        val callbacks = entryPointCallbacks[decl.id]
            ?: decl.entryPoint?.let { entryPointCallbacks[it] }
        activeCallbacks = callbacks

        if (initialXaml != null) {
            navigateXaml(decl.entryPoint ?: decl.id, initialXaml)
        }

        // If the entryPoint is a registered WinRT activatable class, instantiate it via WinRtComponentActivator
        val entryPointClass = decl.entryPoint
        if (callbacks == null && !entryPointClass.isNullOrBlank() && componentActivator.registeredInProcessClasses().containsKey(entryPointClass)) {
            val (hr, _) = componentActivator.activateInstance(entryPointClass)
            if (WinRtHResult.failed(hr)) {
                coreApplication.state = WinRtApplicationLifecycleState.FAULTED
                return WinRtActivationResult(
                    succeeded = false,
                    hresult = hr,
                    applicationId = decl.id,
                    activationMode = WinRtActivationResult.Mode.MANAGED_WINRT,
                    errorDetail = "EntryPoint activation failed: ${WinRtHResult.describe(hr)}",
                )
            }
        }

        var managedError: String? = null
        dispatcher.runAsync(CoreDispatcherPriority.HIGH) {
            if (callbacks != null) {
                callbacks.onLaunched(launchArgs, this)
            } else {
                val outcome = managedEntryHost?.launchManagedApplication(decl.entryPoint, launchArgs, this)
                if (outcome != null) {
                    executedManagedEntryType = outcome.entryTypeName
                    if (!outcome.executed && !outcome.errorDetail.isNullOrBlank()) {
                        managedError = outcome.errorDetail
                    }
                }
            }
        }
        dispatcher.processEvents()
        coreApplication.state = WinRtApplicationLifecycleState.RUNNING

        return WinRtActivationResult(
            succeeded = true,
            hresult = WinRtHResult.S_OK,
            applicationId = decl.id,
            activationMode = WinRtActivationResult.Mode.MANAGED_WINRT,
            errorDetail = managedError,
        )
    }

    private fun activateNativeCoreApplication(
        decl: AppxApplicationDeclaration,
        launchArgs: LaunchActivatedEventArgs,
    ): WinRtActivationResult {
        val exeName = decl.executable
        if (exeName.isNullOrBlank()) {
            coreApplication.state = WinRtApplicationLifecycleState.FAULTED
            return WinRtActivationResult(
                succeeded = false,
                hresult = WinRtHResult.E_INVALIDARG,
                applicationId = decl.id,
                activationMode = WinRtActivationResult.Mode.NATIVE_CORE_APPLICATION,
                errorDetail = "Native CoreApplication has no declared Executable",
            )
        }

        val module = nativeDependencyService.loadLibrary(exeName, runInitializers = false)
        if (module == null) {
            coreApplication.state = WinRtApplicationLifecycleState.FAULTED
            return WinRtActivationResult(
                succeeded = false,
                hresult = WinRtHResult.CLASS_E_CLASSNOTAVAILABLE,
                applicationId = decl.id,
                activationMode = WinRtActivationResult.Mode.NATIVE_CORE_APPLICATION,
                errorDetail = "Failed to load native CoreApplication image '$exeName'",
            )
        }

        // Prefer an exported CoreApplicationMain / WinMain entry point, falling back to PE entryPoint
        val entryAddr = nativeDependencyService.getProcAddress(module.baseAddress, "CoreApplicationMain")
            .takeIf { it != 0 }
            ?: module.entryPoint
        if (entryAddr == 0) {
            virtualOs.diagnostics.record(
                category = DiagnosticCategory.RUNTIME_ERROR,
                symbol = exeName,
                detail = "Native CoreApplication image has no executable entry point",
                severity = DiagnosticSeverity.ERROR,
            )
            coreApplication.state = WinRtApplicationLifecycleState.FAULTED
            return WinRtActivationResult(
                succeeded = false,
                hresult = WinRtHResult.E_NOTIMPL,
                applicationId = decl.id,
                activationMode = WinRtActivationResult.Mode.NATIVE_CORE_APPLICATION,
                errorDetail = "Native image '$exeName' has no entry point",
            )
        }

        // Separate persistent native process execution from activation: run entry point on a
        // dedicated daemon thread so the CoreApplication dispatcher and lifecycle stay alive.
        nativeRunning.set(true)
        nativeExitCodeRef.set(null)
        nativeFaultRef.set(null)
        val worker = Thread({
            try {
                val exitCode = nativeProcess.callExportOnCurrentThread(entryAddr, listOf(module.baseAddress, 0, 0, 1))
                nativeExitCodeRef.set(exitCode)
            } catch (t: Throwable) {
                nativeFaultRef.set(t)
                virtualOs.diagnostics.record(
                    category = DiagnosticCategory.RUNTIME_ERROR,
                    symbol = exeName,
                    detail = "Native CoreApplication execution faulted: ${t.message}",
                    severity = DiagnosticSeverity.ERROR,
                )
            } finally {
                nativeRunning.set(false)
            }
        }, "LumiaX-WinRT-Native-${decl.id}").apply {
            isDaemon = true
            start()
        }
        nativeMainThread = worker
        runCatching { worker.join(120L) }

        val fault = nativeFaultRef.get()
        if (fault != null) {
            coreApplication.state = WinRtApplicationLifecycleState.FAULTED
            return WinRtActivationResult(
                succeeded = false,
                hresult = WinRtHResult.fromThrowable(fault),
                applicationId = decl.id,
                activationMode = WinRtActivationResult.Mode.NATIVE_CORE_APPLICATION,
                errorDetail = fault.message,
            )
        }

        coreApplication.state = WinRtApplicationLifecycleState.RUNNING
        return WinRtActivationResult(
            succeeded = true,
            hresult = WinRtHResult.S_OK,
            applicationId = decl.id,
            activationMode = WinRtActivationResult.Mode.NATIVE_CORE_APPLICATION,
            nativeExitCode = nativeExitCodeRef.get(),
        )
    }
}
