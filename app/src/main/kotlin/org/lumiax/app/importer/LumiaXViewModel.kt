package org.lumiax.app.importer

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.lumiax.app.audio.AndroidAudioSink
import org.lumiax.app.media.GuestMediaBackend
import org.lumiax.app.media.NoOpGuestMediaBackend
import org.lumiax.app.ui.WinRtHostSnapshot
import org.lumiax.app.ui.XnaHostSnapshot
import org.lumiax.apps.ApplicationRepository
import org.lumiax.apps.InstallResult
import org.lumiax.apps.InstalledApplication
import org.lumiax.compat.CompatibilityAnalyzer
import org.lumiax.compat.CompatibilityLab
import org.lumiax.compat.lab.DeepCompatibilityLab
import org.lumiax.packages.FrameworkType
import org.lumiax.packages.InspectedPackage
import org.lumiax.packages.InspectionResult
import org.lumiax.packages.PackageInspector
import org.lumiax.packages.WpPackageInfo
import org.lumiax.runtime.DefaultLumiaVirtualOs
import org.lumiax.runtime.LumiaVirtualOs
import org.lumiax.runtime.RuntimeManager
import org.lumiax.runtime.RuntimeTrace
import org.lumiax.runtime.TraceReason
import org.lumiax.runtimes.native.NativeModuleSource
import org.lumiax.runtimes.silverlight.SilverlightAppSession
import org.lumiax.runtimes.silverlight.SilverlightCompatibilityProbe
import org.lumiax.runtimes.silverlight.SilverlightRuntime
import org.lumiax.runtimes.silverlight.SilverlightSessionSnapshot
import org.lumiax.runtimes.silverlight.host.SilverlightHostRequest
import org.lumiax.runtimes.silverlight.host.SilverlightMediaRequest
import org.lumiax.runtimes.silverlight.clr.CliAssembly
import org.lumiax.runtimes.silverlight.clr.CliAssemblyLoader
import org.lumiax.runtimes.silverlight.host.DefaultSilverlightNavigationService
import org.lumiax.runtimes.silverlight.host.QueueSilverlightDispatcher
import org.lumiax.runtimes.silverlight.host.SilverlightMediaStatus
import org.lumiax.runtimes.silverlight.host.VfsIsolatedStorage
import org.lumiax.runtimes.silverlight.vm.CilVirtualMachine
import org.lumiax.runtimes.silverlight.vm.CliAssemblySet
import org.lumiax.runtimes.silverlight.vm.HostCallResult
import org.lumiax.runtimes.silverlight.vm.ManagedObject
import org.lumiax.runtimes.silverlight.vm.SilverlightBclHost
import org.lumiax.runtimes.silverlight.xaml.XamlResourceDictionary
import org.lumiax.runtimes.winrt.abi.WinRtHResult
import org.lumiax.runtimes.winrt.app.LaunchActivatedEventArgs
import org.lumiax.runtimes.winrt.app.WinRtActivationResult
import org.lumiax.runtimes.winrt.app.WinRtApplicationSession
import org.lumiax.runtimes.winrt.app.WinRtManagedEntryHost
import org.lumiax.runtimes.winrt.app.WinRtManagedLaunchOutcome
import org.lumiax.runtimes.winrt.metadata.WinMdCatalog
import org.lumiax.runtimes.winrt.xaml.WinRtControl
import org.lumiax.runtimes.xna.game.XnaColor
import org.lumiax.runtimes.xna.game.XnaVector2
import org.lumiax.runtimes.xna.input.TouchLocationState
import org.lumiax.runtimes.xna.session.XnaAppSession
import org.lumiax.shell.lumia.WindowsPhoneSystemEnvironment
import org.lumiax.vfs.VirtualFileSystem
import java.io.InputStream

/** A package shown in the inspector: freshly imported, or selected from the installed list. */
data class Inspection(
    val info: WpPackageInfo,
    val compatibility: String,
    val requirements: List<String>,
    val icon: ByteArray?,
    /** The database record when the package is installed, null while it is only staged. */
    val application: InstalledApplication?,
    val canRun: Boolean,
) {
    val installed: Boolean get() = application != null
}

data class LumiaXUiState(
    val applications: List<InstalledApplication> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
    val inspection: Inspection? = null,
    val runningSession: SilverlightSessionSnapshot? = null,
    val runningWinRt: WinRtHostSnapshot? = null,
    val runningXna: XnaHostSnapshot? = null,
    /** Phase 7: live guest media player status. */
    val mediaStatus: SilverlightMediaStatus? = null,
    /** Formatted LumiaX Compatibility Lab report for the currently inspected app. */
    val labReport: String? = null,
)

private data class PendingImport(val handle: String, val fileName: String, val inspected: InspectedPackage)

class LumiaXViewModel(
    private val applications: ApplicationRepository,
    private val inspector: PackageInspector,
    private val compatibility: CompatibilityAnalyzer,
    private val runtimeManager: RuntimeManager = RuntimeManager(listOf(SilverlightRuntime)),
    /** Resolves an import handle to the stream of the selected document. */
    private val openStream: (String) -> InputStream?,
    /** Phase 7: handles a guest launcher/chooser request (Android intents). */
    private val onHostRequest: (SilverlightHostRequest) -> Unit = {},
    /** Phase 7: platform media player; the app supplies an Android MediaPlayer backend. */
    private val mediaBackend: GuestMediaBackend = NoOpGuestMediaBackend(),
    private val virtualOs: WindowsPhoneSystemEnvironment? = null,
) : ViewModel() {
    private val _uiState = MutableStateFlow(LumiaXUiState())
    val uiState: StateFlow<LumiaXUiState> = _uiState.asStateFlow()

    private var pendingImport: PendingImport? = null
    private var activeSession: SilverlightAppSession? = null
    private var activeWinRtSession: WinRtApplicationSession? = null
    private var lastWinRtActivation: WinRtActivationResult? = null
    private var winRtRevision: Long = 0L
    private var activeXnaSession: XnaAppSession? = null
    private var xnaAudioSink: AndroidAudioSink? = null
    private var xnaLoopJob: Job? = null
    private var xnaLastTouchCount: Int = 0

    init {
        mediaBackend.onStatus = { status ->
            _uiState.update { it.copy(mediaStatus = status) }
        }
        virtualOs?.onToastPosted = { toast ->
            val text = listOf(toast.title, toast.body).filter { it.isNotBlank() }.joinToString(": ")
            if (text.isNotBlank()) publish(text)
        }
        viewModelScope.launch {
            val installed = withContext(Dispatchers.IO) { applications.getAll() }
            _uiState.update { it.copy(applications = installed) }
        }
    }

    fun import(handle: String, fileName: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true, message = null) }
            var error: String? = null
            val result = try {
                withContext(Dispatchers.IO) {
                    openStream(handle)?.use { inspector.inspect(it, fileName) }
                }
            } catch (e: Exception) {
                error = e.message
                null
            }
            when (result) {
                is InspectionResult.Success -> {
                    val inspected = result.inspected
                    pendingImport = PendingImport(handle, fileName, inspected)
                    _uiState.update { it.copy(busy = false, inspection = inspected.toInspection(null)) }
                }
                is InspectionResult.Failure -> {
                    pendingImport = null
                    publish(result.reason)
                }
                else -> publish(error?.let { "Import failed: $it" } ?: "The selected file could not be opened.")
            }
        }
    }

    fun installPending() {
        val pending = pendingImport ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true, message = null) }
            val result = withContext(Dispatchers.IO) {
                try {
                    val stream = openStream(pending.handle)
                        ?: return@withContext InstallResult.Failure("The selected file could not be opened.", emptyList())
                    stream.use { applications.install(it, pending.fileName) }
                } catch (e: Exception) {
                    InstallResult.Failure("Installation failed: ${e.message}", emptyList())
                }
            }
            when (result) {
                is InstallResult.Success -> {
                    pendingImport = null
                    val installed = withContext(Dispatchers.IO) { applications.getAll() }
                    val updatedInspection = pending.inspected.toInspection(result.application)
                    val msg = if (updatedInspection.canRun) {
                        "Installed. Ready to launch in the experimental ${hostLabelFor(updatedInspection.info.framework.type)}."
                    } else {
                        "Installed. This package requires an unimplemented runtime layer."
                    }
                    _uiState.update {
                        it.copy(
                            applications = installed,
                            busy = false,
                            inspection = updatedInspection,
                            message = msg,
                        )
                    }
                }
                is InstallResult.Failure -> publish("Not installed: ${result.reason}")
            }
        }
    }

    fun openInstalled(application: InstalledApplication) {
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true, message = null) }
            val result = withContext(Dispatchers.IO) {
                try {
                    val name = application.packagePath.substringAfterLast('/')
                    applications.openPackage(application).use { inspector.inspect(it, name) }
                } catch (e: Exception) {
                    null
                }
            }
            val success = result as? InspectionResult.Success
            if (success == null) {
                publish("The installed package could not be read.")
            } else {
                _uiState.update { it.copy(busy = false, inspection = success.inspected.toInspection(application), labReport = null) }
            }
        }
    }

    fun launchCurrent() {
        val current = _uiState.value.inspection ?: return
        val app = current.application ?: return
        launchInstalled(app, preInspected = current.info)
    }

    fun runCompatibilityLab() {
        val current = _uiState.value.inspection ?: return
        val app = current.application ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true, message = null) }
            val reportText = withContext(Dispatchers.IO) {
                try {
                    val extractedDir = applications.ensureExtractedFiles(app)
                    val trace = RuntimeTrace(capacity = 80)
                    val probe = SilverlightCompatibilityProbe(applications.vfs, extractedDir, trace = trace)
                    val deepLab = DeepCompatibilityLab(
                        baseLab = CompatibilityLab(analyzer = compatibility),
                    )
                    val report = deepLab.analyzeFromVfs(current.info, applications.vfs, extractedDir, probe).format()
                    val snapshot = trace.snapshot()
                    if (snapshot.events.isEmpty()) report else buildString {
                        appendLine(report)
                        if (snapshot.firstFailures.isNotEmpty()) {
                            appendLine()
                            appendLine("First observed gaps (not necessarily fatal):")
                            for (failure in snapshot.firstFailures) {
                                appendLine("- ${failure.stage.name}: ${failure.reason.takeUnless { it == TraceReason.NONE }?.name ?: failure.outcome.name}")
                            }
                        }
                        appendLine()
                        appendLine("Runtime trace (local, ${snapshot.dropped} dropped):")
                        append(snapshot.export())
                    }
                } catch (e: Exception) {
                    "LumiaX Compatibility Lab failed: ${e.message}"
                }
            }
            _uiState.update { it.copy(busy = false, labReport = reportText) }
        }
    }

    fun launchInstalled(application: InstalledApplication, preInspected: WpPackageInfo? = null) {
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true, message = null) }
            var failureMessage: String? = null
            val resolved = withContext(Dispatchers.IO) {
                try {
                    val info = preInspected ?: run {
                        val name = application.packagePath.substringAfterLast('/')
                        val res = applications.openPackage(application).use { inspector.inspect(it, name) }
                        (res as? InspectionResult.Success)?.inspected?.info
                    }
                    if (info == null) {
                        failureMessage = "The installed package could not be inspected."
                        null
                    } else if (!runtimeManager.canRun(info) || !canPackageLaunchOnAndroid(info)) {
                        failureMessage = "No supported runtime entry point for this package (${info.framework.displayName})."
                        null
                    } else {
                        val extractedDir = applications.ensureExtractedFiles(application)
                        info to extractedDir
                    }
                } catch (e: Exception) {
                    failureMessage = "Launch failed: ${e.message}"
                    null
                }
            }
            if (resolved == null) {
                publish(failureMessage ?: "Launch failed.")
                return@launch
            }
            val (info, extractedDir) = resolved
            when (info.framework.type) {
                FrameworkType.SILVERLIGHT -> launchSilverlightSession(info, extractedDir)
                FrameworkType.WINRT -> launchWinRtSession(info, extractedDir)
                FrameworkType.XNA, FrameworkType.SILVERLIGHT_XNA -> launchXnaSession(info, extractedDir)
                else -> publish("Unsupported framework for Android launch: ${info.framework.displayName}")
            }
        }
    }

    private suspend fun launchSilverlightSession(info: WpPackageInfo, extractedDir: String) {
        var failureMessage: String? = null
        val session = withContext(Dispatchers.IO) {
            try {
                SilverlightRuntime.launch(info, applications.vfs, extractedDir, virtualOs = virtualOs)
            } catch (e: Exception) {
                failureMessage = "Launch failed: ${e.message}"
                null
            }
        }
        if (session == null) {
            publish(failureMessage ?: "Launch failed.")
            return
        }
        teardownActiveSessions()
        activeSession = session
        session.claimDispatcherOnCurrentThread()
        session.onAsyncDispatcherWork = {
            viewModelScope.launch(Dispatchers.Main) {
                if (activeSession === session) {
                    session.processAsyncDispatcherWork()
                    _uiState.update { it.copy(runningSession = session.snapshot()) }
                }
            }
        }
        session.onHostRequest = { request -> onHostRequest(request) }
        session.onMediaRequest = { request -> handleGuestMediaRequest(request) }
        session.processAsyncDispatcherWork()
        _uiState.update {
            it.copy(
                busy = false,
                runningSession = session.snapshot(),
                runningWinRt = null,
                runningXna = null,
            )
        }
    }

    private suspend fun launchWinRtSession(info: WpPackageInfo, extractedDir: String) {
        var failureMessage: String? = null
        val launchPair = withContext(Dispatchers.IO) {
            try {
                val vfs = applications.vfs
                val allFiles = collectVfsFiles(vfs, extractedDir)
                val catalog = WinMdCatalog()
                for (path in allFiles) {
                    if (path.endsWith(".winmd", ignoreCase = true)) {
                        runCatching { catalog.addWinMd(vfs.read(path)) }
                    }
                }
                val initialXaml = findInitialWinRtXaml(vfs, allFiles)
                val moduleSource = buildVfsNativeModuleSource(vfs, allFiles)
                val vos: LumiaVirtualOs = virtualOs ?: DefaultLumiaVirtualOs()
                val managedAssemblies = ArrayList<CliAssembly>()
                for (path in allFiles) {
                    val lower = path.lowercase()
                    if ((lower.endsWith(".dll") || lower.endsWith(".exe")) && !lower.contains(".resources.")) {
                        runCatching { managedAssemblies += CliAssemblyLoader.load(vfs.read(path)) }
                    }
                }
                val session = WinRtApplicationSession(
                    packageInfo = info,
                    virtualOs = vos,
                    moduleSource = moduleSource,
                    catalog = catalog,
                )
                if (managedAssemblies.isNotEmpty()) {
                    session.managedEntryHost = buildWinRtManagedEntryHost(vfs, info, managedAssemblies)
                }
                val activation = session.activateApplication(initialXaml = initialXaml)
                session to activation
            } catch (e: Exception) {
                failureMessage = "WinRT launch failed: ${e.message}"
                null
            }
        }
        if (launchPair == null) {
            publish(failureMessage ?: "WinRT launch failed.")
            return
        }
        val (session, activation) = launchPair
        teardownActiveSessions()
        activeWinRtSession = session
        lastWinRtActivation = activation
        winRtRevision = 1L
        _uiState.update {
            it.copy(
                busy = false,
                runningSession = null,
                runningWinRt = buildWinRtSnapshot(session, activation, winRtRevision),
                runningXna = null,
            )
        }
    }

    private suspend fun launchXnaSession(info: WpPackageInfo, extractedDir: String) {
        var failureMessage: String? = null
        val launchResult = withContext(Dispatchers.IO) {
            try {
                val vfs = applications.vfs
                val allFiles = collectVfsFiles(vfs, extractedDir)
                val moduleSource = buildVfsNativeModuleSource(vfs, allFiles)
                val assetLoader = buildVfsXnaAssetLoader(vfs, extractedDir, allFiles)
                val vos: LumiaVirtualOs = virtualOs ?: DefaultLumiaVirtualOs()
                val sink = AndroidAudioSink()
                val session = XnaAppSession(
                    packageInfo = info,
                    virtualOs = vos,
                    moduleSource = moduleSource,
                    audioSink = sink,
                    assetLoader = assetLoader,
                    vfs = vfs,
                )
                // Load managed assemblies in the package via shared CIL loader
                for (path in allFiles) {
                    val lower = path.lowercase()
                    if ((lower.endsWith(".dll") || lower.endsWith(".exe")) && !lower.contains(".resources.")) {
                        runCatching { session.loadManagedAssembly(vfs.read(path)) }
                    }
                }
                if (info.framework.type == FrameworkType.SILVERLIGHT_XNA) {
                    session.mixedHost.setSharingMode(true)
                }
                val managedStart = session.startManagedGame()
                session.game.start()
                if (managedStart.started) {
                    session.game.tick(16L)
                }
                if (session.game.graphicsDevice.presentCount == 0L) {
                    session.game.graphicsDevice.clear(XnaColor.CORNFLOWER_BLUE)
                    session.game.graphicsDevice.present()
                }
                session to sink
            } catch (e: Exception) {
                failureMessage = "XNA launch failed: ${e.message}"
                null
            }
        }
        if (launchResult == null) {
            publish(failureMessage ?: "XNA launch failed.")
            return
        }
        val (session, sink) = launchResult
        teardownActiveSessions()
        activeXnaSession = session
        xnaAudioSink = sink
        xnaLastTouchCount = 0
        _uiState.update {
            it.copy(
                busy = false,
                runningSession = null,
                runningWinRt = null,
                runningXna = buildXnaSnapshot(session),
            )
        }
        xnaLoopJob = viewModelScope.launch {
            while (isActive && activeXnaSession === session && session.game.isRunning) {
                delay(33L)
                if (activeXnaSession !== session || !session.game.isRunning) break
                if (session.game.isActive) {
                    session.game.tick(33L)
                    if (session.mixedHost.isSharingModeEnabled && session.mixedHost.gameTimer.isRunning) {
                        session.mixedHost.gameTimer.tick(33L)
                    }
                    _uiState.update { it.copy(runningXna = buildXnaSnapshot(session)) }
                }
            }
        }
    }

    fun onWinRtControlClick(control: WinRtControl) {
        val session = activeWinRtSession ?: return
        val activation = lastWinRtActivation ?: return
        control.raiseClick(session.dispatcher)
        session.dispatcher.processEvents()
        winRtRevision++
        _uiState.update { it.copy(runningWinRt = buildWinRtSnapshot(session, activation, winRtRevision)) }
    }

    fun onWinRtControlTextChange(control: WinRtControl, text: String) {
        val session = activeWinRtSession ?: return
        val activation = lastWinRtActivation ?: return
        control.setText(text, session.dispatcher)
        session.dispatcher.processEvents()
        winRtRevision++
        _uiState.update { it.copy(runningWinRt = buildWinRtSnapshot(session, activation, winRtRevision)) }
    }

    fun onWinRtControlToggle(control: WinRtControl, isOn: Boolean) {
        val session = activeWinRtSession ?: return
        val activation = lastWinRtActivation ?: return
        control.setIsOn(isOn, session.dispatcher)
        session.dispatcher.processEvents()
        winRtRevision++
        _uiState.update { it.copy(runningWinRt = buildWinRtSnapshot(session, activation, winRtRevision)) }
    }

    fun onXnaTouch(id: Int, state: TouchLocationState, x: Float, y: Float) {
        val session = activeXnaSession ?: return
        session.touchPanel.injectTouch(id, state, XnaVector2(x, y))
        xnaLastTouchCount = if (state == TouchLocationState.RELEASED) 0 else 1
    }

    fun onGuestTap(nodeId: Int) {
        val session = activeSession ?: return
        session.tap(nodeId)
        _uiState.update { it.copy(runningSession = session.snapshot()) }
    }

    fun onGuestTextChange(nodeId: Int, text: String) {
        val session = activeSession ?: return
        session.changeText(nodeId, text)
        _uiState.update { it.copy(runningSession = session.snapshot()) }
    }

    fun onGuestValueChange(nodeId: Int, value: Double) {
        val session = activeSession ?: return
        session.changeNumericValue(nodeId, value)
        _uiState.update { it.copy(runningSession = session.snapshot()) }
    }

    fun onGuestSelectIndex(nodeId: Int, index: Int) {
        val session = activeSession ?: return
        session.selectIndex(nodeId, index)
        _uiState.update { it.copy(runningSession = session.snapshot()) }
    }

    fun onGuestHold(nodeId: Int) {
        val session = activeSession ?: return
        session.hold(nodeId)
        _uiState.update { it.copy(runningSession = session.snapshot()) }
    }

    fun onGuestKeySubmit(nodeId: Int) {
        val session = activeSession ?: return
        session.submitKey(nodeId)
        _uiState.update { it.copy(runningSession = session.snapshot()) }
    }

    fun onGuestWebNavigating(nodeId: Int, uri: String): Boolean {
        val session = activeSession ?: return false
        val cancelled = session.onWebBrowserNavigating(nodeId, uri)
        _uiState.update { it.copy(runningSession = session.snapshot()) }
        return cancelled
    }

    fun onGuestWebNavigated(nodeId: Int, uri: String, canGoBack: Boolean, canGoForward: Boolean) {
        val session = activeSession ?: return
        session.onWebBrowserNavigated(nodeId, uri, canGoBack, canGoForward)
        _uiState.update { it.copy(runningSession = session.snapshot()) }
    }

    fun onGuestWebLoadCompleted(nodeId: Int, uri: String, htmlSnapshot: String?) {
        val session = activeSession ?: return
        session.onWebBrowserLoadCompleted(nodeId, uri, htmlSnapshot)
        _uiState.update { it.copy(runningSession = session.snapshot()) }
    }

    fun onGuestWebNavigationFailed(nodeId: Int, uri: String, errorDescription: String) {
        val session = activeSession ?: return
        session.onWebBrowserNavigationFailed(nodeId, uri, errorDescription)
        _uiState.update { it.copy(runningSession = session.snapshot()) }
    }

    fun onGuestWebScriptNotify(nodeId: Int, value: String) {
        val session = activeSession ?: return
        session.onWebBrowserScriptNotify(nodeId, value)
        _uiState.update { it.copy(runningSession = session.snapshot()) }
    }

    fun onGuestAppBarAction(actionId: Int) {
        val session = activeSession ?: return
        session.invokeAppBarAction(actionId)
        _uiState.update { it.copy(runningSession = session.snapshot()) }
    }

    fun onHostPaused() {
        activeSession?.let { session ->
            runCatching { session.suspendToBackground() }
            _uiState.update { it.copy(runningSession = session.snapshot()) }
        }
        activeWinRtSession?.let { session ->
            runCatching { session.suspend() }
            val activation = lastWinRtActivation
            if (activation != null) {
                winRtRevision++
                _uiState.update { it.copy(runningWinRt = buildWinRtSnapshot(session, activation, winRtRevision)) }
            }
        }
        activeXnaSession?.let { session ->
            runCatching { session.game.onDeactivated() }
            runCatching { xnaAudioSink?.onPause() }
            _uiState.update { it.copy(runningXna = buildXnaSnapshot(session)) }
        }
    }

    fun onHostResumed() {
        activeSession?.let { session ->
            runCatching { session.resumeFromBackground(isApplicationInstancePreserved = true) }
            _uiState.update { it.copy(runningSession = session.snapshot()) }
        }
        activeWinRtSession?.let { session ->
            runCatching { session.resume() }
            val activation = lastWinRtActivation
            if (activation != null) {
                winRtRevision++
                _uiState.update { it.copy(runningWinRt = buildWinRtSnapshot(session, activation, winRtRevision)) }
            }
        }
        activeXnaSession?.let { session ->
            runCatching { session.game.onActivated() }
            runCatching { xnaAudioSink?.onResume() }
            _uiState.update { it.copy(runningXna = buildXnaSnapshot(session)) }
        }
    }

    fun onGuestDismissDialog() {
        val session = activeSession ?: return
        session.dismissDialog()
        _uiState.update { it.copy(runningSession = session.snapshot()) }
    }

    /** Phase 7: delivers a chooser result from the app layer back into the guest. */
    fun deliverChooserResult(taskName: String, values: Map<String, String>, cancelled: Boolean = false) {
        val session = activeSession ?: return
        session.deliverChooserResult(taskName, values, cancelled)
        _uiState.update { it.copy(runningSession = session.snapshot()) }
    }

    /** Phase 7: routes a guest `MediaElement` request to the platform player. */
    private fun handleGuestMediaRequest(request: SilverlightMediaRequest) {
        when (request.action) {
            "source" -> {
                val bytes = if (request.source?.startsWith("http://", ignoreCase = true) == true ||
                    request.source?.startsWith("https://", ignoreCase = true) == true
                ) {
                    null
                } else {
                    request.source?.let { activeSession?.readGuestResource(it) }
                }
                mediaBackend.prepare(request, bytes)
            }
            "play" -> mediaBackend.play()
            "pause" -> mediaBackend.pause()
            "stop", "ended" -> mediaBackend.stop()
        }
    }

    /** Transport control invoked by the Compose media surface. */
    fun onMediaControl(action: String) {
        activeSession?.controlMedia(action)
    }

    fun onMediaSeek(positionMs: Int) {
        mediaBackend.seekTo(positionMs)
    }

    fun onGuestBack() {
        activeSession?.let { session ->
            if (session.pressBack()) {
                _uiState.update { it.copy(runningSession = session.snapshot()) }
            } else {
                closeSession()
            }
            return
        }
        activeWinRtSession?.let { session ->
            if (session.rootFrame.goBack()) {
                val activation = lastWinRtActivation
                if (activation != null) {
                    winRtRevision++
                    _uiState.update { it.copy(runningWinRt = buildWinRtSnapshot(session, activation, winRtRevision)) }
                }
            } else {
                closeSession()
            }
            return
        }
        if (activeXnaSession != null) {
            closeSession()
        }
    }

    fun closeSession() {
        teardownActiveSessions()
        _uiState.update {
            it.copy(
                runningSession = null,
                runningWinRt = null,
                runningXna = null,
                mediaStatus = null,
            )
        }
    }

    fun loadGuestImage(sourcePath: String): ByteArray? =
        activeSession?.readImageResource(sourcePath)

    fun uninstallCurrent() {
        val application = _uiState.value.inspection?.application ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true, message = null) }
            val failure = withContext(Dispatchers.IO) {
                try {
                    applications.uninstall(application.productId)
                    null
                } catch (e: Exception) {
                    "Uninstall failed: ${e.message}"
                }
            }
            if (failure != null) {
                publish(failure)
                return@launch
            }
            val installed = withContext(Dispatchers.IO) { applications.getAll() }
            _uiState.update { it.copy(applications = installed, busy = false, inspection = null) }
        }
    }

    fun closeInspector() {
        pendingImport = null
        _uiState.update { it.copy(inspection = null, labReport = null) }
    }

    fun messageShown() {
        _uiState.update { it.copy(message = null) }
    }

    override fun onCleared() {
        mediaBackend.onStatus = null
        teardownActiveSessions()
        super.onCleared()
    }

    private fun teardownActiveSessions() {
        mediaBackend.release()
        activeSession?.close()
        activeSession = null

        activeWinRtSession?.let { runCatching { it.terminate() } }
        activeWinRtSession = null
        lastWinRtActivation = null

        xnaLoopJob?.cancel()
        xnaLoopJob = null
        activeXnaSession?.let { runCatching { it.game.exit() } }
        activeXnaSession = null
        xnaAudioSink?.release()
        xnaAudioSink = null
        xnaLastTouchCount = 0
    }

    private fun publish(message: String) {
        _uiState.update { it.copy(busy = false, message = message) }
    }

    private fun InspectedPackage.toInspection(application: InstalledApplication?): Inspection {
        val report = compatibility.evaluate(info)
        return Inspection(
            info = info,
            compatibility = "${report.level.displayName}. ${report.summary}",
            requirements = report.requirements,
            icon = icon,
            application = application,
            canRun = runtimeManager.canRun(info) && canPackageLaunchOnAndroid(info),
        )
    }

    private fun canPackageLaunchOnAndroid(info: WpPackageInfo): Boolean = when (info.framework.type) {
        FrameworkType.SILVERLIGHT -> SilverlightRuntime.canPackageRun(info)
        FrameworkType.WINRT -> true
        FrameworkType.XNA, FrameworkType.SILVERLIGHT_XNA -> true
        else -> false
    }

    private fun hostLabelFor(framework: FrameworkType): String = when (framework) {
        FrameworkType.SILVERLIGHT -> "Silverlight host"
        FrameworkType.WINRT -> "WinRT 8.1 host"
        FrameworkType.XNA -> "XNA 4.0 host"
        FrameworkType.SILVERLIGHT_XNA -> "Silverlight + XNA host"
        else -> framework.displayName
    }

    private fun buildWinRtSnapshot(
        session: WinRtApplicationSession,
        activation: WinRtActivationResult,
        revision: Long,
    ): WinRtHostSnapshot = WinRtHostSnapshot(
        title = session.packageInfo.identity.title.ifBlank { activation.applicationId },
        applicationId = activation.applicationId,
        activationMode = activation.activationMode.name,
        lifecycleState = session.lifecycleState.name,
        activationSucceeded = activation.succeeded,
        hresultHex = WinRtHResult.format(activation.hresult),
        errorDetail = activation.errorDetail,
        winMdCount = session.catalog.modules().size,
        inProcessServerCount = session.componentActivator.registeredInProcessClasses().size,
        currentPageType = session.rootFrame.currentPageType,
        canGoBack = session.rootFrame.canGoBack,
        rootControl = session.rootFrame.currentContent,
        diagnostics = session.virtualOs.diagnostics.toFormattedLines(),
        revision = revision,
    )

    private fun buildXnaSnapshot(session: XnaAppSession): XnaHostSnapshot {
        val gd = session.game.graphicsDevice
        val surface = gd.surface
        return XnaHostSnapshot(
            title = session.packageInfo.identity.title.ifBlank { "XNA Game" },
            frameworkName = session.packageInfo.framework.displayName,
            isRunning = session.game.isRunning,
            isMixedMode = session.mixedHost.isSharingModeEnabled,
            backBufferWidth = surface.width,
            backBufferHeight = surface.height,
            pixels = surface.copyPixels(),
            presentCount = gd.presentCount,
            drawCallCount = gd.drawCallCount,
            loadedManagedAssemblies = session.managedAssemblySet().assemblies.map { it.assemblyName },
            loadedNativeDependencies = session.loadedNativeDependencies().map { it.moduleName },
            activeTouchCount = xnaLastTouchCount,
            diagnostics = session.virtualOs.diagnostics.toFormattedLines(),
        )
    }

    private fun collectVfsFiles(vfs: VirtualFileSystem, root: String): List<String> {
        val result = ArrayList<String>()
        val queue = ArrayDeque<String>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val dir = queue.removeFirst()
            for (child in runCatching { vfs.list(dir) }.getOrDefault(emptyList())) {
                if (vfs.isDirectory(child)) {
                    queue.add(child)
                } else {
                    result += child
                }
            }
        }
        return result
    }

    private fun findInitialWinRtXaml(vfs: VirtualFileSystem, files: List<String>): String? {
        val xamlFiles = files.filter { it.endsWith(".xaml", ignoreCase = true) }
        if (xamlFiles.isEmpty()) return null
        val preferred = xamlFiles.firstOrNull { it.endsWith("/MainPage.xaml", ignoreCase = true) }
            ?: xamlFiles.firstOrNull { !it.endsWith("/App.xaml", ignoreCase = true) }
            ?: xamlFiles.first()
        return runCatching { vfs.read(preferred).toString(Charsets.UTF_8) }.getOrNull()
    }

    private fun buildVfsNativeModuleSource(vfs: VirtualFileSystem, files: List<String>): NativeModuleSource {
        val byBaseName = HashMap<String, String>()
        for (path in files) {
            val base = path.substringAfterLast('/').lowercase()
            byBaseName.putIfAbsent(base, path)
        }
        return NativeModuleSource { dllName ->
            val key = dllName.replace('\\', '/').substringAfterLast('/').lowercase()
            val hit = byBaseName[key]
                ?: byBaseName["$key.dll"]
                ?: return@NativeModuleSource null
            runCatching { vfs.read(hit) }.getOrNull()
        }
    }

    private fun buildVfsXnaAssetLoader(
        vfs: VirtualFileSystem,
        extractedDir: String,
        files: List<String>,
    ): (String) -> ByteArray? {
        val prefix = extractedDir.trimEnd('/') + "/"
        val byRelative = HashMap<String, String>()
        for (path in files) {
            val rel = path.removePrefix(prefix).replace('\\', '/').lowercase()
            byRelative.putIfAbsent(rel, path)
        }
        return { assetName ->
            val norm = assetName.replace('\\', '/').trimStart('/').lowercase()
            val candidates = listOf(
                norm,
                "$norm.xnb",
                "content/$norm",
                "content/$norm.xnb",
            )
            val matched = candidates.firstNotNullOfOrNull { byRelative[it] }
            if (matched != null) runCatching { vfs.read(matched) }.getOrNull() else null
        }
    }

    private fun buildWinRtManagedEntryHost(
        vfs: VirtualFileSystem,
        info: WpPackageInfo,
        managedAssemblies: List<CliAssembly>,
    ): WinRtManagedEntryHost = object : WinRtManagedEntryHost {
        override fun launchManagedApplication(
            entryPoint: String?,
            launchArgs: LaunchActivatedEventArgs,
            session: WinRtApplicationSession,
        ): WinRtManagedLaunchOutcome {
            val asmSet = CliAssemblySet(primary = managedAssemblies.firstOrNull(), assemblies = managedAssemblies)
            val allTypes = managedAssemblies.flatMap { it.typeList }
            val targetType = when {
                !entryPoint.isNullOrBlank() && asmSet.findType(entryPoint) != null -> entryPoint
                else -> allTypes.firstOrNull { td ->
                    val base = td.baseTypeFullName.orEmpty()
                    base == "Windows.UI.Xaml.Application" || base.endsWith(".Application")
                }?.fullName ?: allTypes.firstOrNull { td ->
                    td.methods.any { it.name == "OnLaunched" }
                }?.fullName
            } ?: return WinRtManagedLaunchOutcome(
                executed = false,
                errorDetail = "No managed Windows.UI.Xaml.Application entry type found in loaded assemblies.",
            )

            val vm = CilVirtualMachine(assemblySet = asmSet, diagnostics = session.virtualOs.diagnostics)
            val appKey = info.identity.productId.ifBlank { info.identity.title.ifBlank { "winrt-app" } }
            val bclHost = SilverlightBclHost(
                assemblySet = asmSet,
                isolatedStorage = VfsIsolatedStorage(vfs, appKey),
                dispatcher = QueueSilverlightDispatcher(),
                navigationService = DefaultSilverlightNavigationService(),
                appResources = XamlResourceDictionary(),
                loadComponentHandler = { _, _ -> },
                showMessageBoxHandler = { _, _ -> },
                invokeDelegateCallback = { del, callArgs -> vm.invokeDelegate(del, callArgs) },
            )
            bclHost.externalCallHandler = { declaringType, methodName, _, args ->
                val baseType = declaringType.substringBefore('<').substringBefore('`')
                when (baseType) {
                    "Windows.UI.Xaml.Window" -> when (methodName) {
                        "get_Current" -> HostCallResult(true, ManagedObject("Windows.UI.Xaml.Window"))
                        "get_Content" -> HostCallResult(true, ManagedObject("Windows.UI.Xaml.Controls.Frame"))
                        "put_Content", "set_Content", "Activate" -> {
                            HostCallResult(true, null)
                        }
                        else -> null
                    }
                    "Windows.UI.Xaml.Controls.Frame" -> when (methodName) {
                        "Navigate" -> {
                            val pageType = (args.firstOrNull() as? ManagedObject)?.hostState?.get("stringValue")?.toString()
                                ?: args.firstOrNull()?.toString()
                                ?: "MainPage"
                            session.rootFrame.navigate(pageType, WinRtControl("Page", name = pageType))
                            HostCallResult(true, 1)
                        }
                        "GoBack" -> {
                            session.rootFrame.goBack()
                            HostCallResult(true, null)
                        }
                        "get_CanGoBack" -> HostCallResult(true, if (session.rootFrame.canGoBack) 1 else 0)
                        else -> null
                    }
                    "Windows.UI.Xaml.Application" -> when (methodName) {
                        "Start", "LoadComponent", "Exit", "OnLaunched" -> HostCallResult(true, null)
                        else -> null
                    }
                    "Windows.ApplicationModel.Activation.LaunchActivatedEventArgs" -> when (methodName) {
                        "get_Arguments" -> HostCallResult(true, launchArgs.arguments)
                        "get_Kind" -> HostCallResult(true, 0)
                        "get_PreviousExecutionState" -> HostCallResult(true, launchArgs.previousExecutionState.ordinal)
                        else -> null
                    }
                    else -> null
                }
            }
            vm.bclHost = bclHost

            return try {
                val appObj = vm.createInstance(targetType)
                val argsObj = ManagedObject("Windows.ApplicationModel.Activation.LaunchActivatedEventArgs").apply {
                    hostState["arguments"] = launchArgs.arguments
                }
                if (asmSet.findMethod(targetType, "OnLaunched", 1) != null ||
                    asmSet.findMethod(targetType, "OnLaunched", null) != null
                ) {
                    vm.invokeInstanceMethod(appObj, "OnLaunched", listOf(argsObj))
                }
                WinRtManagedLaunchOutcome(executed = true, entryTypeName = targetType)
            } catch (t: Throwable) {
                WinRtManagedLaunchOutcome(
                    executed = false,
                    entryTypeName = targetType,
                    errorDetail = "${t::class.simpleName}: ${t.message}",
                )
            }
        }
    }

}
