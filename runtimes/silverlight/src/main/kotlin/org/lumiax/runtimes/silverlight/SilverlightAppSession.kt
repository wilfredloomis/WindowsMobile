package org.lumiax.runtimes.silverlight

import org.lumiax.runtime.RuntimeTrace
import org.lumiax.runtime.TraceOutcome
import org.lumiax.runtime.TraceStage
import org.lumiax.runtime.TraceReason
import org.lumiax.packages.binary.JvmPeBinaryAnalyzer
import org.lumiax.emulator.hardware.VirtualHardwareBus
import org.lumiax.packages.WpPackageInfo
import org.lumiax.runtime.CompatibilityDiagnostic
import org.lumiax.runtime.CompatibilityDiagnosticsCollector
import org.lumiax.runtime.DiagnosticCategory
import org.lumiax.runtime.DiagnosticSeverity
import org.lumiax.runtime.DefaultLumiaVirtualOs
import org.lumiax.runtime.LumiaVirtualOs
import org.lumiax.runtime.NativeInteropBridge
import org.lumiax.runtime.NativeInteropResult
import org.lumiax.runtimes.native.NativeDependencyService
import org.lumiax.runtimes.native.NativeModuleSource
import org.lumiax.runtimes.native.NativeProcess
import org.lumiax.runtimes.native.pe.LoadedNativeModule
import org.lumiax.runtimes.silverlight.clr.CliAssembly
import org.lumiax.runtimes.silverlight.host.BindingEngine
import org.lumiax.runtimes.silverlight.host.LauncherBridge
import org.lumiax.runtimes.silverlight.host.MediaPlayerBridge
import org.lumiax.runtimes.silverlight.host.NetworkBridge
import org.lumiax.runtimes.silverlight.host.SilverlightHostRequest
import org.lumiax.runtimes.silverlight.host.SilverlightMediaRequest
import org.lumiax.runtimes.silverlight.host.StreamSocketBridge
import org.lumiax.runtimes.silverlight.host.WebBrowserBridge
import org.lumiax.runtimes.silverlight.clr.CliAssemblyLoader
import org.lumiax.runtimes.silverlight.host.ApplicationLifecycleState
import org.lumiax.runtimes.silverlight.host.DefaultSilverlightLifecycle
import org.lumiax.runtimes.silverlight.host.DefaultSilverlightNavigationService
import org.lumiax.runtimes.silverlight.host.NavigationEntry
import org.lumiax.runtimes.silverlight.host.QueueSilverlightDispatcher
import org.lumiax.runtimes.silverlight.host.VfsIsolatedStorage
import org.lumiax.runtimes.silverlight.vm.CilVirtualMachine
import org.lumiax.runtimes.silverlight.vm.CliAssemblySet
import org.lumiax.runtimes.silverlight.vm.ManagedDelegate
import org.lumiax.runtimes.silverlight.vm.ManagedObject
import org.lumiax.runtimes.silverlight.vm.SilverlightBclHost
import org.lumiax.runtimes.silverlight.xaml.XamlNode
import org.lumiax.runtimes.silverlight.xaml.XamlNodeSnapshot
import org.lumiax.runtimes.silverlight.xaml.XamlParser
import org.lumiax.runtimes.silverlight.xaml.XamlClrResource
import org.lumiax.runtimes.silverlight.xaml.XamlResourceDictionary
import org.lumiax.runtimes.silverlight.xaml.XamlXml
import org.lumiax.vfs.VirtualFileSystem
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

internal data class AssemblyLoading(var loaded: Int = 0, var failed: Int = 0,
    var nativeLoaded: Int = 0, var nativeSkipped: Int = 0, var resourcesSkipped: Int = 0, var unclassifiedSkipped: Int = 0)

data class SilverlightDialog(
    val title: String,
    val message: String,
)

data class SilverlightSessionSnapshot(
    val productId: String,
    val appTitle: String,
    val currentPageUri: String,
    val canGoBack: Boolean,
    val lifecycleState: ApplicationLifecycleState,
    val rootNode: XamlNodeSnapshot?,
    val activeDialog: SilverlightDialog?,
    val loadedAssemblies: List<String>,
    val diagnostics: List<String>,
    /** Phase 7: last media playback request from the guest, for the app layer. */
    val mediaRequest: SilverlightMediaRequest? = null,
    /** Structured compatibility diagnostics categorized by root cause. */
    val structuredDiagnostics: List<CompatibilityDiagnostic> = emptyList(),
    val pageConstructionFailed: Boolean = false,
)

/**
 * Live execution session of one installed Windows Phone 8.0 / 8.1 Silverlight
 * application, coordinating its extracted VFS files, CLI assemblies, CIL VM,
 * XAML visual tree, navigation stack, dispatcher, and IsolatedStorage.
 */
class SilverlightAppSession private constructor(
    val packageInfo: WpPackageInfo,
    private val vfs: VirtualFileSystem,
    private val extractedRoot: String,
    val lifecycle: DefaultSilverlightLifecycle,
    val dispatcher: QueueSilverlightDispatcher,
    val isolatedStorage: VfsIsolatedStorage,
    private val assemblySet: CliAssemblySet,
    private val packageFilesIndex: Map<String, String>,
    private val diagnosticsList: MutableList<String>,
    val diagnosticsCollector: CompatibilityDiagnosticsCollector = CompatibilityDiagnosticsCollector(),
    val hardwareBus: VirtualHardwareBus = VirtualHardwareBus(),
    val nativeInteropBridge: NativeInteropBridge = NativeInteropBridge(diagnosticsCollector),
    val trace: RuntimeTrace? = null,
    internal val assemblyLoading: AssemblyLoading,
    val virtualOs: LumiaVirtualOs = DefaultLumiaVirtualOs(diagnosticsCollector, nativeInteropBridge),
    private val customSocketTransport: StreamSocketBridge.SocketTransport? = null,
) {
    lateinit var navigationService: DefaultSilverlightNavigationService
        private set

    lateinit var networkBridge: NetworkBridge
        private set
    lateinit var streamSocketBridge: StreamSocketBridge
        private set
    lateinit var launcherBridge: LauncherBridge
        private set
    lateinit var mediaBridge: MediaPlayerBridge
        private set
    lateinit var webBrowserBridge: WebBrowserBridge
        private set

    private lateinit var vm: CilVirtualMachine
    private lateinit var bclHost: SilverlightBclHost
    private lateinit var appResources: XamlResourceDictionary

    private var currentVisualRoot: XamlNode? = null
    private var pageConstructionFailed = false
    private var currentPageInstance: ManagedObject? = null
    private var activeDialog: SilverlightDialog? = null
    private var lastMediaRequest: SilverlightMediaRequest? = null
    private var appInstance: ManagedObject? = null
    private var appLifetimeHandlers: Map<String, String> = emptyMap()

    /** Set by the app layer to act on guest launcher/chooser requests. */
    var onHostRequest: ((SilverlightHostRequest) -> Unit)? = null

    /** Set by the app layer to act on guest media playback requests. */
    var onMediaRequest: ((SilverlightMediaRequest) -> Unit)? = null

    @Volatile var onAsyncDispatcherWork: (() -> Unit)? = null

    fun claimDispatcherOnCurrentThread() = dispatcher.claimCurrentThread()

    fun ranGuestInstructions(): Boolean = ::vm.isInitialized && vm.ranInstructions

    fun processAsyncDispatcherWork() = drainDispatcherSafely()

    private fun start(entryPointAssemblyType: String?) {
        appResources = XamlResourceDictionary.createWp81ThemeDefaults(assemblySet.localizedStrings)

        navigationService = DefaultSilverlightNavigationService { entry ->
            openPage(entry)
        }

        networkBridge = NetworkBridge(
            dispatcher = dispatcher,
            networkingAllowed = {
                NetworkBridge.capabilityGranted(packageInfo.capabilities) &&
                    virtualOs.network.canAccessNetwork(packageInfo.capabilities.toSet())
            },
            onDiagnosticNote = ::recordDiagnostic,
            trace = trace,
            onCompletionQueued = { onAsyncDispatcherWork?.invoke() },
        )
        streamSocketBridge = StreamSocketBridge(
            dispatcher = dispatcher,
            networkingAllowed = {
                NetworkBridge.capabilityGranted(packageInfo.capabilities) &&
                    virtualOs.network.canAccessNetwork(packageInfo.capabilities.toSet())
            },
            onDiagnosticNote = ::recordDiagnostic,
            transport = customSocketTransport ?: org.lumiax.runtimes.silverlight.host.JvmSocketTransport(),
            trace = trace,
            onAsyncWorkQueued = { onAsyncDispatcherWork?.invoke() },
        )
        launcherBridge = LauncherBridge(dispatcher, ::recordDiagnostic).apply {
            onHostRequest = { req ->
                val request = SilverlightHostRequest(req.kind, req.values)
                this@SilverlightAppSession.onHostRequest?.invoke(request)
                recordDiagnostic("Task requested: ${req.kind}")
            }
        }
        webBrowserBridge = WebBrowserBridge(dispatcher, ::recordDiagnostic).apply {
            onDispatchEvent = { wbNode, eventName, handlerName, uri, detail, cancelable ->
                val argsObj = when (eventName) {
                    "Navigating" -> ManagedObject("Microsoft.Phone.Controls.NavigatingEventArgs").apply {
                        hostState["uri"] = uri.orEmpty()
                        hostState["cancel"] = false
                    }
                    "ScriptNotify" -> ManagedObject("Microsoft.Phone.Controls.NotifyEventArgs").apply {
                        hostState["value"] = detail.orEmpty()
                    }
                    "NavigationFailed" -> ManagedObject("System.Windows.Navigation.NavigationFailedEventArgs").apply {
                        hostState["uri"] = uri.orEmpty()
                        hostState["error"] = detail.orEmpty()
                        hostState["handled"] = false
                    }
                    else -> buildNavigationEventArgs(uri.orEmpty())
                }
                dispatchEvent(wbNode, eventName, handlerName, argsObj)
                cancelable && argsObj.hostState["cancel"] == true
            }
        }
        mediaBridge = MediaPlayerBridge(dispatcher, ::recordDiagnostic).apply {
            onPlaybackRequest = { req ->
                val request = SilverlightMediaRequest(
                    action = req.action,
                    source = req.source,
                    state = req.state,
                    volume = req.volume,
                    isMuted = req.isMuted,
                    loop = req.loop,
                )
                lastMediaRequest = request
                onMediaRequest?.invoke(request)
            }
        }

        vm = CilVirtualMachine(assemblySet, diagnostics = diagnosticsCollector, trace = trace)
        bclHost = SilverlightBclHost(
            assemblySet = assemblySet,
            isolatedStorage = isolatedStorage,
            dispatcher = dispatcher,
            navigationService = navigationService,
            appResources = appResources,
            loadComponentHandler = { component, uri -> loadComponentIntoObject(component, uri) },
            showMessageBoxHandler = { title, body ->
                activeDialog = SilverlightDialog(title = title ?: packageInfo.identity.title, message = body)
            },
            invokeDelegateCallback = { delegate, args -> vm.invokeDelegate(delegate, args) },
            onDiagnosticNote = { note -> recordDiagnostic(note) },
            networkBridge = networkBridge,
            launcherBridge = launcherBridge,
            mediaBridge = mediaBridge,
            diagnostics = diagnosticsCollector,
            hardwareBus = hardwareBus,
            capabilitiesProvider = { packageInfo.capabilities.toSet() },
            invokeGuestMethodCallback = { target, name, callArgs -> vm.invokeInstanceMethod(target, name, callArgs) },
            virtualOs = virtualOs,
            trace = trace,
            appId = packageInfo.identity.productId.ifBlank { packageInfo.identity.title },
            streamSocketBridge = streamSocketBridge,
            onAsyncWorkQueued = { onAsyncDispatcherWork?.invoke() },
            webBrowserBridge = webBrowserBridge,
        )
        bclHost.createInstanceCallback = { typeName, ctorArgs -> vm.createInstance(typeName, ctorArgs) }
        vm.bclHost = bclHost
        networkBridge.onDispatchCompletion = { delegate, args ->
            try {
                vm.invokeDelegate(delegate, args)
            } catch (e: Exception) {
                recordDiagnostic("Network callback error: ${e.message}")
            }
        }
        mediaBridge.onMediaEvent = { delegate ->
            try {
                vm.invokeDelegate(delegate, listOf(bclHost.applicationObject, ManagedObject("System.EventArgs")))
            } catch (e: Exception) {
                recordDiagnostic("Media event error: ${e.message}")
            }
        }

        // Load App.xaml resources if present
        val appXaml = readXamlByPath("App.xaml")
        var parsedAppClass: String? = entryPointAssemblyType
        var lifetimeHandlers: Map<String, String> = emptyMap()
        if (appXaml != null) {
            runCatching {
                val (xClass, parsedDict) = XamlParser.parseApplicationResources(
                    xaml = appXaml,
                    baseDictionary = appResources,
                    resolveExternalXaml = ::readXamlByPath,
                )
                appResources.mergeFrom(parsedDict)
                materializeClrResources(appResources)
                if (parsedAppClass.isNullOrBlank()) parsedAppClass = xClass
            }.onFailure { e ->
                recordDiagnostic("App.xaml resources note: ${e.message}")
            }
            runCatching {
                lifetimeHandlers = XamlParser.parseLifetimeHandlers(appXaml)
            }.onFailure { e ->
                recordDiagnostic("App.xaml lifetime note: ${e.message}")
            }
        }

        lifecycle.onLaunching()

        var appObject: ManagedObject? = null
        if (!parsedAppClass.isNullOrBlank() && assemblySet.findType(parsedAppClass!!) != null) {
            runCatching {
                // Application.Current must already be the App instance while its constructor runs
                // (Opera Mini's App ctor reads Current.Model).
                val created = vm.createInstance(parsedAppClass!!, onAllocated = { early ->
                    appObject = early
                    bclHost.adoptApplicationInstance(early)
                })
                appObject = created
                bclHost.adoptApplicationInstance(created)
            }.onFailure { e ->
                recordDiagnostic("App constructor note ($parsedAppClass): ${e.message}")
            }
        }

        // The phone runtime raises Launching on the application object once it exists. App.xaml names the handler.
        val launchingHandler = lifetimeHandlers["Launching"]
        appInstance = appObject
        appLifetimeHandlers = lifetimeHandlers
        val app = appObject
        if (launchingHandler != null && app != null) {
            runCatching {
                vm.invokeInstanceMethod(
                    app,
                    launchingHandler,
                    listOf(ManagedObject("System.Object"), ManagedObject("Microsoft.Phone.Shell.LaunchingEventArgs")),
                )
            }.onFailure { e ->
                recordDiagnostic("Launching handler note ($launchingHandler): ${e.message}")
            }
        }

        val initialPage = resolveInitialPagePath()
        val navigated = navigationService.navigate(initialPage)
        if (!navigated) {
            lifecycle.onUnhandledException("Startup XAML page '$initialPage' could not be loaded.")
        }
        drainDispatcherSafely()
    }

    private fun resolveInitialPagePath(): String {
        val declared = packageInfo.entryPoint?.trim()?.takeIf { it.isNotEmpty() }
        if (declared != null && readXamlByPath(declared) != null) {
            return declared
        }
        if (readXamlByPath("MainPage.xaml") != null) return "MainPage.xaml"
        // Fallback: prefer an embedded PhoneApplicationPage / *Page XAML before falling back to arbitrary XAMLs
        val allEmbedded = (listOfNotNull(assemblySet.primary) + assemblySet.assemblies)
            .flatMap { it.xamlAndComponentResources.entries }
            .filter { (k, _) -> k.endsWith(".xaml", ignoreCase = true) && !k.endsWith("app.xaml", ignoreCase = true) }
        val pageCandidate = allEmbedded.firstOrNull { (k, bytes) ->
            val text = org.lumiax.runtimes.silverlight.clr.DotNetResourceReader.decodeText(bytes)
            val head = text.take(512)
            head.contains("PhoneApplicationPage", ignoreCase = true) ||
                head.contains("ApplicationPage", ignoreCase = true) ||
                (k.substringAfterLast('/').contains("page", ignoreCase = true) &&
                    !head.contains("<ResourceDictionary", ignoreCase = true) &&
                    !head.contains("<UserControl", ignoreCase = true))
        }?.key
        if (pageCandidate != null) return pageCandidate
        val embeddedCandidate = allEmbedded.firstOrNull()?.key
        if (embeddedCandidate != null) return embeddedCandidate
        val looseCandidate = packageFilesIndex.keys
            .firstOrNull { it.endsWith(".xaml") && it != "app.xaml" && it != "appmanifest.xaml" }
        return declared ?: looseCandidate ?: "MainPage.xaml"
    }

    private fun openPage(entry: NavigationEntry): Boolean {
        val xamlText = readXamlByPath(entry.pagePath) ?: readXamlByPath(entry.sourceUri)
        if (xamlText == null) {
            trace?.record(TraceStage.XAML_PARSE, TraceOutcome.FAILED, TraceReason.PAGE_XAML_MISSING)
            recordDiagnostic("Page XAML not found: ${entry.pagePath}")
            return false
        }

        // Notify previous page OnNavigatedFrom
        currentPageInstance?.let { prev ->
            if (assemblySet.findMethod(prev.typeFullName, "OnNavigatedFrom", 1) != null) {
                runCatching {
                    val navArgs = buildNavigationEventArgs(entry.sourceUri)
                    vm.invokeInstanceMethod(prev, "OnNavigatedTo".replace("To", "From"), listOf(navArgs))
                }.onFailure { recordDiagnostic("OnNavigatedFrom note: ${it.message}") }
            }
        }

        val parsedTree = try {
            parseXamlTree(xamlText)
        } catch (e: Exception) {
            recordDiagnostic("XAML parse error in ${entry.pagePath}: ${e.message}")
            return false
        }
        materializeClrResources(parsedTree.resources)

        var pageObj: ManagedObject? = null
        val xClass = parsedTree.xClass
        if (!xClass.isNullOrBlank() && assemblySet.findType(xClass) != null) {
            try {
                pageObj = vm.createInstance(xClass)
            } catch (e: Exception) {
                pageConstructionFailed = true
                val detail = e.message?.takeIf { it.isNotBlank() }?.let { "Guest page initialization failed: $it" }
                    ?: "Guest page initialization failed (${e::class.java.simpleName})"
                diagnosticsCollector.record(DiagnosticCategory.RUNTIME_ERROR, "Page constructor",
                    detail, DiagnosticSeverity.ERROR)
                trace?.record(TraceStage.XAML_TREE, TraceOutcome.FAILED)
                return false
            }
        }

        val activeRoot = pageObj?.visualNode ?: parsedTree
        if (pageObj != null) {
            if (pageObj!!.visualNode == null) {
                pageObj!!.visualNode = activeRoot
                autoBindNamedFields(pageObj!!, activeRoot)
            }
            bclHost.registerNodeWrapper(activeRoot, pageObj!!)
        }
        applyBindingsRecursive(activeRoot)

        pageConstructionFailed = false
        currentVisualRoot = activeRoot
        trace?.record(TraceStage.XAML_TREE, TraceOutcome.OK)
        currentPageInstance = pageObj

        // Fire OnNavigatedTo(NavigationEventArgs) if defined
        if (pageObj != null && assemblySet.findMethod(pageObj!!.typeFullName, "OnNavigatedTo", 1) != null) {
            runCatching {
                vm.invokeInstanceMethod(pageObj!!, "OnNavigatedTo", listOf(buildNavigationEventArgs(entry.sourceUri)))
            }.onFailure { e ->
                recordDiagnostic("OnNavigatedTo note: ${e.message}")
            }
        }

        // Fire Loaded handlers on the visual tree (including controls attached dynamically during Loaded/Dispatcher)
        val loadedNodeIds = HashSet<Int>()
        for (pass in 0 until 4) {
            val fired = fireLoadedRecursive(activeRoot, loadedNodeIds)
            drainDispatcherSafely()
            if (fired == 0 && pass > 0) break
        }
        return true
    }

    private fun loadComponentIntoObject(component: ManagedObject, uriString: String) {
        if (component.typeFullName.endsWith(".App") || uriString.endsWith("/App.xaml", ignoreCase = true) || uriString.equals("App.xaml", ignoreCase = true)) {
            return
        }
        val xamlText = readXamlByPath(uriString) ?: return
        val parsed = parseXamlTree(xamlText)
        materializeClrResources(parsed.resources)
        val previousNode = component.visualNode
        if (previousNode != null) {
            for ((eventName, handlers) in previousNode.programmaticDelegates) {
                parsed.programmaticDelegates.getOrPut(eventName) { ArrayList() }.addAll(handlers)
            }
            if (parsed.dataContext == null && previousNode.dataContext != null) {
                parsed.dataContext = previousNode.dataContext
            }
            if (parsed.background == null && previousNode.background != null) {
                parsed.background = previousNode.background
            }
            if (parsed.foreground == null && previousNode.foreground != null) {
                parsed.foreground = previousNode.foreground
            }
            if (parsed.visible && !previousNode.visible) {
                parsed.visible = false
            }
            if (parsed.width == null && previousNode.width != null) {
                parsed.width = previousNode.width
            }
            if (parsed.height == null && previousNode.height != null) {
                parsed.height = previousNode.height
            }
            if (parsed.tagValue == null && previousNode.tagValue != null) {
                parsed.tagValue = previousNode.tagValue
            }
            if (previousNode.children.isNotEmpty() && parsed.children.isEmpty()) {
                parsed.children.addAll(previousNode.children)
            }
        }
        component.visualNode = parsed
        bclHost.registerNodeWrapper(parsed, component)
        autoBindNamedFields(component, parsed)
        applyBindingsRecursive(parsed)
    }

    private fun applyBindingsRecursive(node: XamlNode) {
        bclHost.applyBindingsRecursive(node)
    }

    /** Exposes the host bridge for embedding/tests (Phase 7 launchers, media, bindings). */
    val bclHostForTest: SilverlightBclHost get() = bclHost

    /** Drives guest `MediaElement` transport controls from the app UI. */
    fun controlMedia(action: String) {
        when (action) {
            "play" -> mediaBridge.play(null)
            "pause" -> mediaBridge.pause(null)
            "stop" -> mediaBridge.stop(null)
        }
        drainDispatcherSafely()
    }

    /** Resolves a guest media URI to package/embedded resource bytes. */
    fun readGuestResource(sourcePath: String): ByteArray? = readImageResource(sourcePath)

    /** Feeds a chooser result (e.g. a picked photo) back into the guest page. */
    fun deliverChooserResult(taskName: String, values: Map<String, String>, cancelled: Boolean = false) {
        launcherBridge.deliverResult(
            LauncherBridge.ChooserResult(taskName, values, cancelled),
        )
        drainDispatcherSafely()
    }

    private fun autoBindNamedFields(component: ManagedObject, root: XamlNode) {
        autoBindNamedFieldsForType(component, component.typeFullName, root, HashSet())
    }

    private fun autoBindNamedFieldsForType(
        component: ManagedObject,
        typeFullName: String,
        root: XamlNode,
        visitedNodeIds: MutableSet<String>,
    ) {
        if (!visitedNodeIds.add("${component.typeFullName}:${root.id}:$typeFullName")) return
        for (field in assemblySet.collectInstanceFields(typeFullName)) {
            if (component.fields[field.name] == null) {
                val matchingNode = root.findByName(field.name)
                if (matchingNode != null) {
                    val wrapped = (if (matchingNode.ownerRoot === matchingNode) controlInstanceFor(matchingNode, matchingNode.ownerNs, matchingNode.ownerTag) else null)
                        ?: bclHost.wrapVisualNode(matchingNode)
                    component.fields[field.name] = wrapped
                    val guestControlType = resolveGuestControlType(matchingNode.tag)
                    if (guestControlType != null) {
                        autoBindNamedFieldsForType(wrapped, guestControlType, matchingNode, visitedNodeIds)
                    }
                }
            }
        }
    }

    private fun resolveGuestControlType(tagName: String): String? {
        if (tagName.isBlank()) return null
        return assemblySet.assemblies.firstNotNullOfOrNull { asm ->
            asm.typeList.firstOrNull { td ->
                td.name == tagName && !td.fullName.startsWith("System.") && !td.fullName.startsWith("Microsoft.")
            }?.fullName
        }
    }

    private fun parseXamlTree(xamlText: String): XamlNode = try {
        XamlParser.parsePage(
            xaml = xamlText,
            appResources = appResources,
            resolveExternalXaml = ::readXamlByPath,
            resolveUserControlXaml = { nsUri, tagName ->
                resolveCustomUserControlXaml(nsUri, tagName)
            },
            onUnsupportedElement = { tagName, nsUri ->
                diagnosticsCollector.record(
                    category = DiagnosticCategory.UNSUPPORTED_XAML_ELEMENT,
                    symbol = tagName,
                    detail = "Unrecognized XAML element (${nsUri ?: "default namespace"}) rendered as structural fallback; ${describeCustomElementLookup(tagName)}; " +
                        "UserControl XAML resolvable=${runCatching { resolveCustomUserControlXaml(nsUri, tagName) != null }.getOrDefault(false)}",
                    severity = DiagnosticSeverity.WARNING,
                )
            },
            onUnsupportedProperty = { tagName, propName ->
                diagnosticsCollector.record(
                    category = DiagnosticCategory.UNSUPPORTED_XAML_ELEMENT,
                    symbol = "$tagName.$propName",
                    detail = "Unsupported XAML property '$propName' on <$tagName> ignored during parsing",
                    severity = DiagnosticSeverity.INFO,
                )
            },
        ).also { trace?.record(TraceStage.XAML_PARSE, TraceOutcome.OK) }
    } catch (e: Exception) {
        trace?.record(TraceStage.XAML_PARSE, TraceOutcome.FAILED)
        throw e
    }

    /** One-line explanation of why a custom element could not be expanded (for the diagnostics list). */
    private fun describeCustomElementLookup(tagName: String): String {
        val hit = assemblySet.assemblies.firstNotNullOfOrNull { asm ->
            asm.typeList.firstOrNull { it.name == tagName }?.let { asm to it }
        } ?: return "no type named '$tagName' in any loaded assembly"
        val (asm, td) = hit
        val themeKeys = asm.xamlAndComponentResources.keys.filter { it.lowercase().contains("generic") || it.lowercase().contains("/$tagName".lowercase()) }
        return "type ${td.fullName} found; matching XAML resources=${themeKeys.take(4)}; Themes/Generic.xaml template ${if (extractGenericTemplateXaml(asm, td.name) != null) "found" else "missing"}"
    }

    private fun resolveCustomUserControlXaml(nsUri: String?, tagName: String): String? {
        val clrNs = nsUri?.takeIf { it.startsWith("clr-namespace:") }
            ?.removePrefix("clr-namespace:")
            ?.substringBefore(';')
        val fullName = if (!clrNs.isNullOrBlank()) "$clrNs.$tagName" else tagName
        val match = assemblySet.findType(fullName)
            ?: assemblySet.assemblies.firstNotNullOfOrNull { asm ->
                asm.typeList.firstOrNull { it.name == tagName }?.let { asm to it }
            }
        if (match != null) {
            val (asm, td) = match
            val candidates = listOf(
                "${td.name}.xaml",
                "${td.fullName.replace('.', '/')}.xaml",
                "Controls/${td.name}.xaml",
                "Views/${td.name}.xaml",
            )
            for (c in candidates) {
                val found = asm.xamlAndComponentResources[c.lowercase()]
                    ?: asm.xamlAndComponentResources.entries.firstOrNull { it.key.endsWith("/${td.name.lowercase()}.xaml") }?.value
                if (found != null) return org.lumiax.runtimes.silverlight.clr.DotNetResourceReader.decodeText(found)
                readXamlByPath(c)?.let { return it }
            }
            // Templated custom controls (Control subclasses with DefaultStyleKey) keep their visual tree
            // in Themes/Generic.xaml rather than in a UserControl XAML file.
            extractGenericTemplateXaml(asm, td.name)?.let { return it }
        }
        return null
    }

    /**
     * Returns the visual tree of the default `ControlTemplate` that `Themes/Generic.xaml` declares for a
     * custom control named [typeName] (a `<Style TargetType="local:Name">` with a `Template` setter),
     * re-serialised as standalone XAML that keeps the dictionary's namespace declarations.
     */
    private fun extractGenericTemplateXaml(asm: CliAssembly, typeName: String): String? {
        val sources = ArrayList<String>()
        asm.xamlAndComponentResources.entries
            .filter { it.key.lowercase().endsWith("themes/generic.xaml") }
            .forEach { sources += org.lumiax.runtimes.silverlight.clr.DotNetResourceReader.decodeText(it.value) }
        readXamlByPath("Themes/Generic.xaml")?.let { sources += it }
        // Generic.xaml often only merges other dictionaries (`ResourceDictionary.MergedDictionaries`), so the
        // control's Style may live in a sibling file. Fall back to every other XAML resource that mentions it.
        asm.xamlAndComponentResources.entries
            .filter { it.key.lowercase().endsWith(".xaml") && !it.key.lowercase().endsWith("themes/generic.xaml") }
            .mapNotNull { runCatching { org.lumiax.runtimes.silverlight.clr.DotNetResourceReader.decodeText(it.value) }.getOrNull() }
            .filter { it.contains("TargetType") && it.contains(typeName) }
            .forEach { sources += it }
        for (source in sources) {
            val extracted = runCatching {
                val root = org.lumiax.runtimes.silverlight.xaml.XamlXml.newSecureBuilder()
                    .parse(java.io.ByteArrayInputStream(source.trimStart('\uFEFF', ' ', '\t', '\r', '\n').toByteArray(Charsets.UTF_8)))
                    .documentElement
                val styles = root.getElementsByTagNameNS("*", "Style")
                for (i in 0 until styles.length) {
                    val style = styles.item(i) as? org.w3c.dom.Element ?: continue
                    // Accepts `local:Name`, `{x:Type local:Name}`, `{local:Name}` and a bare `Name`.
                    val target = style.getAttribute("TargetType").trim()
                        .removePrefix("{").removeSuffix("}").trim()
                        .substringAfterLast(' ').substringAfterLast(':').trim()
                    if (target != typeName) continue
                    val setters = style.getElementsByTagNameNS("*", "Setter")
                    for (j in 0 until setters.length) {
                        val setter = setters.item(j) as? org.w3c.dom.Element ?: continue
                        if (setter.getAttribute("Property") != "Template") continue
                        val template = setter.getElementsByTagNameNS("*", "ControlTemplate").item(0) as? org.w3c.dom.Element
                            ?: continue
                        var child = template.firstChild
                        while (child != null && child.nodeType != org.w3c.dom.Node.ELEMENT_NODE) child = child.nextSibling
                        val content = (child as? org.w3c.dom.Element)?.cloneNode(true) as? org.w3c.dom.Element ?: continue
                        val attrs = root.attributes
                        for (k in 0 until attrs.length) {
                            val a = attrs.item(k)
                            if ((a.nodeName == "xmlns" || a.nodeName.startsWith("xmlns:")) && !content.hasAttribute(a.nodeName)) {
                                content.setAttributeNS("http://www.w3.org/2000/xmlns/", a.nodeName, a.nodeValue)
                            }
                        }
                        val writer = java.io.StringWriter()
                        val transformer = javax.xml.transform.TransformerFactory.newInstance().newTransformer()
                        transformer.setOutputProperty(javax.xml.transform.OutputKeys.OMIT_XML_DECLARATION, "yes")
                        transformer.transform(javax.xml.transform.dom.DOMSource(content), javax.xml.transform.stream.StreamResult(writer))
                        return@runCatching writer.toString()
                    }
                }
                null
            }.getOrNull()
            if (extracted != null) return extracted
        }
        return null
    }

    fun tap(nodeId: Int) {
        val root = currentVisualRoot ?: return
        val node = root.findById(nodeId) ?: return
        if (!node.isEnabled) return

        if (node.tag == "CheckBox" || node.tag == "ToggleButton" || node.tag == "ToggleSwitch" || node.tag == "RadioButton") {
            node.isChecked = !node.isChecked
            val stateEvent = if (node.isChecked) "Checked" else "Unchecked"
            val stateHandler = if (node.isChecked) node.checkedHandlerName else node.uncheckedHandlerName
            dispatchEvent(node, stateEvent, stateHandler, ManagedObject("System.Windows.RoutedEventArgs"))
        }

        dispatchEvent(
            node, "MouseLeftButtonDown", node.mouseLeftButtonDownHandlerName,
            ManagedObject("System.Windows.Input.MouseButtonEventArgs"),
        )
        dispatchEvent(
            node, "ManipulationStarted", node.manipulationStartedHandlerName,
            ManagedObject("System.Windows.Input.ManipulationStartedEventArgs"),
        )
        dispatchEvent(
            node, "ManipulationDelta", node.manipulationDeltaHandlerName,
            ManagedObject("System.Windows.Input.ManipulationDeltaEventArgs"),
        )

        dispatchEvent(node, "Click", node.clickHandlerName, ManagedObject("System.Windows.RoutedEventArgs"))

        dispatchEvent(
            node, "MouseLeftButtonUp", node.mouseLeftButtonUpHandlerName,
            ManagedObject("System.Windows.Input.MouseButtonEventArgs"),
        )
        dispatchEvent(
            node, "ManipulationCompleted", node.manipulationCompletedHandlerName,
            ManagedObject("System.Windows.Input.ManipulationCompletedEventArgs"),
        )

        val navTarget = node.navigateUri?.takeIf { it.isNotBlank() }
        if (navTarget != null) {
            navigationService.navigate(navTarget)
        }
        drainDispatcherSafely()
    }

    fun changeText(nodeId: Int, newText: String) {
        val root = currentVisualRoot ?: return
        val node = root.findById(nodeId) ?: return
        if (!node.isEnabled || node.isReadOnly) return
        node.text = newText
        dispatchEvent(node, "TextChanged", node.textChangedHandlerName, ManagedObject("System.Windows.Controls.TextChangedEventArgs"))
        drainDispatcherSafely()
    }

    fun changeNumericValue(nodeId: Int, newValue: Double) {
        val root = currentVisualRoot ?: return
        val node = root.findById(nodeId) ?: return
        if (!node.isEnabled) return
        node.numericValue = newValue.coerceIn(node.minimum, node.maximum)
        val args = ManagedObject("System.Windows.RoutedPropertyChangedEventArgs<System.Double>")
        dispatchEvent(node, "ValueChanged", node.valueChangedHandlerName, args)
        drainDispatcherSafely()
    }

    fun selectIndex(nodeId: Int, index: Int) {
        val root = currentVisualRoot ?: return
        val node = root.findById(nodeId) ?: return
        node.selectedIndex = index
        dispatchEvent(node, "SelectionChanged", node.selectionChangedHandlerName, ManagedObject("System.Windows.Controls.SelectionChangedEventArgs"))
        drainDispatcherSafely()
    }

    fun hold(nodeId: Int) {
        val root = currentVisualRoot ?: return
        val node = root.findById(nodeId) ?: return
        if (!node.isEnabled) return
        dispatchEvent(node, "Hold", node.holdHandlerName, ManagedObject("System.Windows.Input.GestureEventArgs"))
        drainDispatcherSafely()
    }

    fun submitKey(nodeId: Int, keyCode: Int = 3 /* System.Windows.Input.Key.Enter */) {
        val root = currentVisualRoot ?: return
        val node = root.findById(nodeId) ?: return
        if (!node.isEnabled) return
        val keyArgs = ManagedObject("System.Windows.Input.KeyEventArgs").apply {
            hostState["key"] = keyCode
            hostState["platformKeyCode"] = if (keyCode == 3) 13 else keyCode
        }
        dispatchEvent(node, "KeyUp", node.keyUpHandlerName, keyArgs)
        drainDispatcherSafely()
    }

    /** Called by Android WebView when a link/redirect starts navigating. Returns true if cancelled by guest. */
    fun onWebBrowserNavigating(nodeId: Int, uri: String): Boolean {
        val node = currentVisualRoot?.findById(nodeId) ?: return false
        val cancelled = webBrowserBridge.notifyHostNavigating(node, uri)
        drainDispatcherSafely()
        return cancelled
    }

    /** Called by Android WebView when navigation commits. */
    fun onWebBrowserNavigated(nodeId: Int, uri: String, canGoBack: Boolean, canGoForward: Boolean) {
        val node = currentVisualRoot?.findById(nodeId) ?: return
        webBrowserBridge.notifyHostNavigated(node, uri, canGoBack, canGoForward)
        drainDispatcherSafely()
    }

    /** Called by Android WebView when a document finishes loading. */
    fun onWebBrowserLoadCompleted(nodeId: Int, uri: String, htmlSnapshot: String? = null) {
        val node = currentVisualRoot?.findById(nodeId) ?: return
        webBrowserBridge.notifyHostLoadCompleted(node, uri, htmlSnapshot)
        drainDispatcherSafely()
    }

    /** Called by Android WebView when navigation fails. */
    fun onWebBrowserNavigationFailed(nodeId: Int, uri: String, errorDescription: String) {
        val node = currentVisualRoot?.findById(nodeId) ?: return
        webBrowserBridge.notifyHostNavigationFailed(node, uri, errorDescription)
        drainDispatcherSafely()
    }

    /** Called by Android WebView when page JS calls `window.external.notify(value)`. */
    fun onWebBrowserScriptNotify(nodeId: Int, value: String) {
        val node = currentVisualRoot?.findById(nodeId) ?: return
        webBrowserBridge.notifyHostScriptNotify(node, value)
        drainDispatcherSafely()
    }

    fun invokeAppBarAction(actionId: Int) {
        val root = currentVisualRoot ?: return
        val action = root.appBarActions.firstOrNull { it.id == actionId } ?: return
        if (!action.isEnabled) return
        val handler = action.clickHandlerName
        val page = currentPageInstance
        if (!handler.isNullOrBlank() && page != null) {
            val senderType = if (action.isMenuItem) {
                "Microsoft.Phone.Shell.ApplicationBarMenuItem"
            } else {
                "Microsoft.Phone.Shell.ApplicationBarIconButton"
            }
            runCatching {
                vm.invokeInstanceMethod(page, handler, listOf(ManagedObject(senderType), ManagedObject("System.EventArgs")))
            }.onFailure { e ->
                recordDiagnostic("ApplicationBar handler '$handler' failed: ${e.message}")
            }
        }
        drainDispatcherSafely()
    }

    fun dismissDialog() {
        activeDialog = null
    }

    /** Returns true when the guest page or navigation stack consumed the Back press. */
    fun pressBack(): Boolean {
        if (activeDialog != null) {
            activeDialog = null
            return true
        }
        val page = currentPageInstance
        // XAML-declared BackKeyPress="Handler" on the page root (PhoneApplicationPage.BackKeyPress event).
        val backHandler = currentVisualRoot?.backKeyPressHandlerName
        if (page != null && !backHandler.isNullOrBlank()) {
            val cancelArgs = ManagedObject("System.ComponentModel.CancelEventArgs")
            runCatching {
                vm.invokeInstanceMethod(page, backHandler, listOf(bclHost.wrapVisualNode(currentVisualRoot!!), cancelArgs))
            }.onFailure { recordDiagnostic("BackKeyPress handler '$backHandler' note: ${it.message}") }
            if (cancelArgs.hostState["cancel"] == true || cancelArgs.fields["Cancel"] == 1 || cancelArgs.fields["<Cancel>k__BackingField"] == 1) {
                drainDispatcherSafely()
                return true
            }
        }
        if (page != null && assemblySet.findMethod(page.typeFullName, "OnBackKeyPress", 1) != null) {
            val cancelArgs = ManagedObject("System.ComponentModel.CancelEventArgs")
            runCatching {
                vm.invokeInstanceMethod(page, "OnBackKeyPress", listOf(cancelArgs))
            }.onFailure { recordDiagnostic("OnBackKeyPress note: ${it.message}") }
            if (cancelArgs.hostState["cancel"] == true) {
                drainDispatcherSafely()
                return true
            }
        }
        if (navigationService.canGoBack) {
            navigationService.goBack()
            drainDispatcherSafely()
            return true
        }
        return false
    }

    /** Suspends the guest app to background, invoking Deactivated and saving state. */
    fun suspendToBackground() {
        val app = appInstance
        val handler = appLifetimeHandlers["Deactivated"]
        if (app != null && !handler.isNullOrBlank()) {
            runCatching {
                vm.invokeInstanceMethod(app, handler, listOf(ManagedObject("System.Object"), ManagedObject("Microsoft.Phone.Shell.DeactivatedEventArgs")))
            }.onFailure { recordDiagnostic("Deactivated handler note ($handler): ${it.message}") }
        }
        lifecycle.onDeactivated()
        trace?.record(TraceStage.SUSPEND, TraceOutcome.OK)
        runCatching { isolatedStorage.saveSettings() }
        drainDispatcherSafely()
    }

    /** Resumes the guest app from background/tombstoning, invoking Activated. */
    fun resumeFromBackground(isApplicationInstancePreserved: Boolean = true) {
        lifecycle.onActivated()
        trace?.record(TraceStage.RESUME, TraceOutcome.OK)
        val app = appInstance
        val handler = appLifetimeHandlers["Activated"]
        if (app != null && !handler.isNullOrBlank()) {
            val argsObj = ManagedObject("Microsoft.Phone.Shell.ActivatedEventArgs").apply {
                hostState["isApplicationInstancePreserved"] = isApplicationInstancePreserved
            }
            runCatching {
                vm.invokeInstanceMethod(app, handler, listOf(ManagedObject("System.Object"), argsObj))
            }.onFailure { recordDiagnostic("Activated handler note ($handler): ${it.message}") }
        }
        drainDispatcherSafely()
    }

    fun close() {
        onAsyncDispatcherWork = null
        if (::streamSocketBridge.isInitialized) {
            runCatching { streamSocketBridge.close() }
        }
        if (::networkBridge.isInitialized) {
            runCatching { networkBridge.close() }
        }
        val app = appInstance
        val closingHandler = appLifetimeHandlers["Closing"]
        if (app != null && !closingHandler.isNullOrBlank()) {
            runCatching {
                vm.invokeInstanceMethod(app, closingHandler, listOf(ManagedObject("System.Object"), ManagedObject("Microsoft.Phone.Shell.ClosingEventArgs")))
            }.onFailure { recordDiagnostic("Closing handler note ($closingHandler): ${it.message}") }
        }
        lifecycle.onDeactivated()
        lifecycle.onClosing()
        trace?.record(TraceStage.CLOSE, TraceOutcome.OK)
        runCatching { isolatedStorage.saveSettings() }
    }

    fun readImageResource(sourcePath: String): ByteArray? {
        val cleaned = sourcePath.substringBefore('?').replace('\\', '/')
        val compIdx = cleaned.indexOf(";component/", ignoreCase = true)
        val rel = (if (compIdx >= 0) cleaned.substring(compIdx + ";component/".length) else cleaned)
            .trimStart('/')
        val vfsHit = packageFilesIndex[rel.lowercase()]
            ?: packageFilesIndex.entries.firstOrNull { it.key.endsWith("/${rel.lowercase()}") }?.value
        if (vfsHit != null && vfs.exists(vfsHit)) {
            return runCatching { vfs.read(vfsHit) }.getOrNull()
        }
        for (asm in assemblySet.assemblies) {
            val embedded = asm.xamlAndComponentResources[rel.lowercase()]
                ?: asm.xamlAndComponentResources.entries.firstOrNull { it.key.endsWith("/${rel.lowercase()}") }?.value
            if (embedded != null) return embedded
        }
        return null
    }

    fun snapshot(): SilverlightSessionSnapshot = SilverlightSessionSnapshot(
        productId = packageInfo.identity.productId,
        appTitle = packageInfo.identity.title,
        currentPageUri = navigationService.currentSource ?: "/",
        canGoBack = navigationService.canGoBack || activeDialog != null,
        lifecycleState = lifecycle.state,
        rootNode = currentVisualRoot?.toSnapshot(),
        activeDialog = activeDialog,
        loadedAssemblies = assemblySet.assemblies.map { it.assemblyName }.distinct(),
        diagnostics = (diagnosticsList + diagnosticsCollector.toFormattedLines()).distinct(),
        mediaRequest = lastMediaRequest,
        structuredDiagnostics = diagnosticsCollector.snapshot(),
        pageConstructionFailed = pageConstructionFailed,
    )

    private fun dispatchEvent(node: XamlNode, eventName: String, methodName: String?, eventArgs: ManagedObject) {
        val sender = bclHost.wrapVisualNode(node)
        if (!eventArgs.hostState.containsKey("sender")) eventArgs.hostState["sender"] = sender
        val delegates = node.programmaticDelegates[eventName].orEmpty().toList()
        for (del in delegates) {
            if (del is ManagedDelegate) {
                runCatching {
                    vm.invokeDelegate(del, listOf(sender, eventArgs))
                }.onFailure { e ->
                    recordDiagnostic("$eventName delegate error: ${e.message}")
                }
            }
        }
        val pageInstance = currentPageInstance
        // Handlers declared in an expanded UserControl's XAML live on that control's class.
        val ownerInstance = if (!methodName.isNullOrBlank()) {
            node.ownerRoot?.let { controlInstanceFor(it, node.ownerNs, node.ownerTag) }
        } else null
        // Handlers set on the custom element in the page's own XAML (Click/Tap) still belong to the page.
        val page = if (ownerInstance != null && assemblySet.findMethod(ownerInstance.typeFullName, methodName!!, null) != null) {
            ownerInstance
        } else {
            pageInstance
        }
        if (!methodName.isNullOrBlank() && page != null) {
            runCatching {
                vm.invokeInstanceMethod(page, methodName, listOf(sender, eventArgs))
            }.onFailure { e ->
                recordDiagnostic("Handler '${page.typeFullName}::$methodName' error: ${e.message}")
            }
        }
    }

    private val controlInstances = HashMap<Int, ManagedObject>()
    private val controlInstanceFailures = HashSet<Int>()

    /**
     * The guest object behind an expanded UserControl, bound to the subtree that is actually rendered
     * (its named fields point at the rendered nodes rather than at a second parse of the control's XAML).
     */
    private fun controlInstanceFor(root: XamlNode, ns: String?, tag: String?): ManagedObject? {
        controlInstances[root.id]?.let { return it }
        if (tag == null || root.id in controlInstanceFailures) return null
        val clrNs = ns?.takeIf { it.startsWith("clr-namespace:") }?.removePrefix("clr-namespace:")?.substringBefore(';')
        val fullName = (if (!clrNs.isNullOrBlank()) "$clrNs.$tag" else null)?.takeIf { assemblySet.findType(it) != null }
            ?: resolveGuestControlType(tag)
        if (fullName == null) { controlInstanceFailures += root.id; return null }
        val instance = runCatching { vm.createInstance(fullName) }.getOrElse { e ->
            controlInstanceFailures += root.id
            recordDiagnostic("Control '$fullName' could not be constructed: ${e.message}")
            return null
        }
        controlInstances[root.id] = instance
        instance.visualNode = root
        bclHost.registerNodeWrapper(root, instance)
        for (field in assemblySet.collectInstanceFields(fullName)) {
            root.findByName(field.name)?.let { instance.fields[field.name] = bclHost.wrapVisualNode(it) }
        }
        return instance
    }

    private fun fireLoadedRecursive(node: XamlNode, firedIds: MutableSet<Int>): Int {
        var count = 0
        if (firedIds.add(node.id)) {
            if (!node.loadedHandlerName.isNullOrBlank() || !node.programmaticDelegates["Loaded"].isNullOrEmpty()) {
                dispatchEvent(node, "Loaded", node.loadedHandlerName, ManagedObject("System.Windows.RoutedEventArgs"))
                count++
            }
            if (!node.sizeChangedHandlerName.isNullOrBlank() || !node.programmaticDelegates["SizeChanged"].isNullOrEmpty()) {
                dispatchEvent(node, "SizeChanged", node.sizeChangedHandlerName, ManagedObject("System.Windows.SizeChangedEventArgs"))
                count++
            }
        }
        for (child in node.children.toList()) {
            count += fireLoadedRecursive(child, firedIds)
        }
        return count
    }

    private fun materializeClrResources(dict: XamlResourceDictionary) {
        for ((key, value) in dict.localEntries()) {
            if (value is XamlClrResource && assemblySet.findType(value.clrTypeFullName) != null) {
                runCatching {
                    val created = vm.createInstance(value.clrTypeFullName)
                    dict[key] = created
                    if (assemblySet.findMethod(value.clrTypeFullName, "Convert", null) != null) {
                        bclHost.registerGuestValueConverter(key, created)
                    }
                }.onFailure { e ->
                    recordDiagnostic("Resource '${value.clrTypeFullName}' note: ${e.message}")
                }
            }
        }
    }

    private fun drainDispatcherSafely() {
        runCatching { dispatcher.drain() }.onFailure { recordDiagnostic("Dispatcher error: ${it.message}") }
        currentVisualRoot?.let { root ->
            runCatching { bclHost.refreshLiveBindings(root) }
        }
    }

    private fun buildNavigationEventArgs(uri: String): ManagedObject {
        val uriObj = ManagedObject("System.Uri").apply {
            hostState["uri"] = uri
            hostState["stringValue"] = uri
        }
        return ManagedObject("System.Windows.Navigation.NavigationEventArgs").apply {
            hostState["uriObj"] = uriObj
            hostState["content"] = currentPageInstance
            hostState["navigationMode"] = navigationService.lastNavigationMode
        }
    }

    private fun readXamlByPath(rawUriOrPath: String): String? {
        assemblySet.findEmbeddedXaml(rawUriOrPath)?.let { return it }
        val clean = rawUriOrPath.substringBefore('?').replace('\\', '/')
        val compIdx = clean.indexOf(";component/", ignoreCase = true)
        val rawRel = if (compIdx >= 0) clean.substring(compIdx + ";component/".length) else clean
        val relParts = ArrayDeque<String>()
        for (seg in rawRel.trimStart('/').split('/')) {
            when {
                seg.isEmpty() || seg == "." -> Unit
                seg == ".." -> if (relParts.isNotEmpty()) relParts.removeLast()
                else -> relParts.addLast(seg.lowercase())
            }
        }
        val rel = relParts.joinToString("/")
        val vfsPath = packageFilesIndex[rel]
            ?: packageFilesIndex.entries.firstOrNull { it.key.endsWith("/$rel") }?.value
        if (vfsPath != null && vfs.exists(vfsPath)) {
            return String(vfs.read(vfsPath), StandardCharsets.UTF_8)
        }
        return null
    }

    private fun recordDiagnostic(note: String) {
        if (diagnosticsList.size < 64 && note !in diagnosticsList) {
            diagnosticsList += note
        }
    }

    companion object {
        private data class AppManifestInfo(
            val entryPointAssembly: String?,
            val entryPointType: String?,
            val assemblySources: List<String>,
        )

        fun launch(
            packageInfo: WpPackageInfo,
            vfs: VirtualFileSystem,
            extractedRoot: String,
            virtualOs: LumiaVirtualOs? = null,
            trace: RuntimeTrace? = null,
            socketTransport: StreamSocketBridge.SocketTransport? = null,
        ): SilverlightAppSession {
            trace?.record(TraceStage.START, TraceOutcome.BEGIN)
            val filesIndex = LinkedHashMap<String, String>()
            if (vfs.exists(extractedRoot) && vfs.isDirectory(extractedRoot)) {
                indexFilesRecursive(vfs, extractedRoot, "", filesIndex)
            }

            val diagnostics = ArrayList<String>()
            val collector = CompatibilityDiagnosticsCollector()
            val appManifestPath = filesIndex["appmanifest.xaml"]
            val appManifest = appManifestPath?.let { path ->
                try { parseAppManifest(vfs.read(path)) } catch (_: Exception) { null }
            }
            val assemblyCounts = AssemblyLoading()
            fun failed(reason: TraceReason, label: String) {
                assemblyCounts.failed++
                trace?.record(TraceStage.ASSEMBLY_LOAD, TraceOutcome.FAILED, reason)
                collector.record(DiagnosticCategory.MISSING_ASSEMBLY, label,
                    "A declared or managed assembly did not load", DiagnosticSeverity.ERROR)
            }
            fun skipped(reason: TraceReason) {
                trace?.record(TraceStage.ASSEMBLY_LOAD, TraceOutcome.SKIPPED, reason)
            }
            if (appManifestPath != null && appManifest == null) {
                failed(TraceReason.MANIFEST_UNREADABLE, "Assembly manifest could not be read")
            }
            val knownImages = packageInfo.nativeBinaries.associateBy { assemblyKey(it.path) }
            // Sources declared by AppManifest are required, except ordinary satellite resources.
            // An explicitly named entry assembly below is still required even if it looks like a satellite.
            val declaredKeys = appManifest?.assemblySources.orEmpty().map(::assemblyKey)
            val candidates = LinkedHashSet<String>()
            candidates += declaredKeys
            candidates += filesIndex.keys.filter { it.endsWith(".dll") || it.endsWith(".exe") || it.endsWith(".winmd") }
            candidates += knownImages.filter { (key, image) -> image.isManaged && !key.endsWith(".resources.dll") }.keys
            val declaredSet = declaredKeys.toSet()
            val loaded = ArrayList<CliAssembly>()
            val resolvedVirtualOs = virtualOs ?: DefaultLumiaVirtualOs(collector)
            var nativeProcess: NativeProcess? = null
            var nativeDependencyService: NativeDependencyService? = null
            val nativeModuleSource = NativeModuleSource { reqName ->
                val clean = reqName.replace('\\', '/').substringAfterLast('/').lowercase()
                val withDll = if (clean.endsWith(".dll")) clean else "$clean.dll"
                val matchPath = filesIndex[withDll]
                    ?: filesIndex.entries.firstOrNull { (k, _) ->
                        val leaf = k.substringAfterLast('/')
                        leaf == withDll || leaf == clean
                    }?.value
                matchPath?.let { mp -> runCatching { vfs.read(mp) }.getOrNull() }
            }
            val loadedNativeModules = ArrayList<LoadedNativeModule>()
            for (key in candidates) {
                if (key.endsWith(".resources.dll") && !matchesEntryAssembly(key, appManifest?.entryPointAssembly)) {
                    if (key !in filesIndex) continue
                    assemblyCounts.resourcesSkipped++
                    skipped(TraceReason.RESOURCE_IMAGE_SKIPPED)
                    continue
                }
                val required = key in declaredSet || knownImages[key]?.isManaged == true ||
                    matchesEntryAssembly(key, appManifest?.entryPointAssembly)
                val path = filesIndex[key]
                if (path == null) {
                    if (required) failed(TraceReason.REQUIRED_FILE_MISSING, "Required assembly file missing")
                    continue
                }
                val bytes = try { vfs.read(path) } catch (_: Exception) { null }
                if (bytes == null) {
                    if (required) failed(TraceReason.REQUIRED_IMAGE_UNREADABLE, "Required assembly file unreadable")
                    else {
                        assemblyCounts.unclassifiedSkipped++
                        skipped(TraceReason.UNCLASSIFIED_IMAGE_SKIPPED)
                    }
                    continue
                }
                val asm = try { CliAssemblyLoader.load(bytes) } catch (_: Exception) { null }
                if (asm != null) {
                    loaded += asm
                    trace?.record(TraceStage.ASSEMBLY_LOAD, TraceOutcome.OK)
                    continue
                }
                // The PE inspector is only a classifier here. No native or resource code is executed.
                val pe = knownImages[key] ?: try { JvmPeBinaryAnalyzer.analyze(bytes, key) } catch (_: Exception) { null }
                when {
                    pe != null && !pe.isManaged && pe.isResourceOnly -> {
                        assemblyCounts.resourcesSkipped++
                        skipped(TraceReason.RESOURCE_IMAGE_SKIPPED)
                    }
                    pe != null && !pe.isManaged -> {
                        val nativeMod = runCatching {
                            val service = nativeDependencyService ?: run {
                                val proc = nativeProcess ?: NativeProcess(
                                    diagnostics = collector,
                                    virtualOs = resolvedVirtualOs,
                                    trace = trace,
                                    appStorageRoot = resolvedVirtualOs.storage.appDataRoot(
                                        packageInfo.identity.productId.ifBlank { packageInfo.identity.title },
                                    ),
                                ).also { nativeProcess = it }
                                NativeDependencyService(proc, nativeModuleSource).also { nativeDependencyService = it }
                            }
                            val modName = key.substringAfterLast('/').removeSuffix(".dll").removeSuffix(".DLL")
                            service.loadLibrary(modName, explicitBytes = bytes, runInitializers = true)
                        }.getOrNull()
                        if (nativeMod != null) {
                            if (loadedNativeModules.none { it.baseAddress == nativeMod.baseAddress }) {
                                loadedNativeModules += nativeMod
                                assemblyCounts.nativeLoaded++
                            }
                        } else {
                            assemblyCounts.nativeSkipped++
                            skipped(TraceReason.NATIVE_IMAGE_SKIPPED)
                        }
                    }
                    key.endsWith(".winmd") -> {
                        assemblyCounts.nativeSkipped++
                        skipped(TraceReason.NATIVE_IMAGE_SKIPPED)
                    }
                    required || pe?.isManaged == true ->
                        failed(TraceReason.MANAGED_LOAD_FAILED, "Required or managed assembly could not be loaded")
                    else -> {
                        assemblyCounts.unclassifiedSkipped++
                        skipped(TraceReason.UNCLASSIFIED_IMAGE_SKIPPED)
                    }
                }
            }
            val entryAssembly = appManifest?.entryPointAssembly
            if (entryAssembly != null && loaded.none { matchesEntryAssembly(it.assemblyName, entryAssembly) ||
                    matchesEntryAssembly(it.moduleName, entryAssembly) }) {
                failed(TraceReason.ENTRY_ASSEMBLY_MISSING, "Declared entry assembly did not load")
            }
            if (assemblyCounts.nativeSkipped > 0) {
                collector.record(DiagnosticCategory.MISSING_NATIVE_DEPENDENCY,
                    "${assemblyCounts.nativeSkipped} non-managed PE companion image(s) skipped",
                    "Non-managed PE companions are not executed in the Silverlight host", DiagnosticSeverity.WARNING)
            }
            assemblyCounts.loaded = loaded.size
            if (assemblyCounts.failed + assemblyCounts.nativeLoaded + assemblyCounts.nativeSkipped + assemblyCounts.resourcesSkipped + assemblyCounts.unclassifiedSkipped > 0) {
                val nativeNote = if (assemblyCounts.nativeLoaded > 0) " (+${assemblyCounts.nativeLoaded} ARM native)" else ""
                diagnostics += "Assemblies: ${assemblyCounts.loaded} loaded$nativeNote, ${assemblyCounts.failed} failed checks; " +
                    "skipped ${assemblyCounts.nativeSkipped} non-managed PE, ${assemblyCounts.resourcesSkipped} satellite, " +
                    "${assemblyCounts.unclassifiedSkipped} unclassified."
            }

            val primary = selectPrimaryAssembly(loaded, appManifest?.entryPointAssembly, packageInfo)
            val assemblySet = CliAssemblySet(primary = primary, assemblies = loaded)
            val session = SilverlightAppSession(
                packageInfo = packageInfo,
                vfs = vfs,
                extractedRoot = extractedRoot,
                lifecycle = DefaultSilverlightLifecycle(),
                dispatcher = QueueSilverlightDispatcher(),
                isolatedStorage = VfsIsolatedStorage(vfs, packageInfo.identity.productId.ifBlank { packageInfo.identity.title }),
                assemblySet = assemblySet,
                packageFilesIndex = filesIndex,
                diagnosticsList = diagnostics,
                diagnosticsCollector = collector,
                virtualOs = resolvedVirtualOs,
                trace = trace,
                assemblyLoading = assemblyCounts,
                customSocketTransport = socketTransport,
            )
            val proc = nativeProcess
            if (proc != null && loadedNativeModules.isNotEmpty()) {
                for (mod in loadedNativeModules) {
                    for ((exportName, addr) in mod.exportsByName) {
                        session.nativeInteropBridge.registerNativeExport(mod.moduleName, exportName) { call ->
                            val intArgs = call.arguments.map { arg ->
                                when (arg) {
                                    is Number -> arg.toInt()
                                    is Boolean -> if (arg) 1 else 0
                                    else -> 0
                                }
                            }
                            runCatching {
                                NativeInteropResult(handled = true, returnValue = proc.callExport(addr, intArgs))
                            }.getOrElse { e ->
                                NativeInteropResult(handled = false, error = e.message)
                            }
                        }
                    }
                }
            }
            try {
                session.start(appManifest?.entryPointType)
                trace?.record(TraceStage.START, if (session.currentVisualRoot == null ||
                    session.lifecycle.state == ApplicationLifecycleState.FAULTED) TraceOutcome.FAILED else TraceOutcome.OK)
            } catch (e: Exception) {
                trace?.record(TraceStage.START, TraceOutcome.FAILED)
                throw e
            }
            return session
        }

        private fun assemblyKey(path: String): String = path.replace('\\', '/').trimStart('/').lowercase()

        private fun matchesEntryAssembly(name: String, entry: String?): Boolean {
            fun stem(s: String) = assemblyKey(s).substringAfterLast('/').removeSuffix(".dll").removeSuffix(".exe")
            return !entry.isNullOrBlank() && stem(name) == stem(entry)
        }

        private fun selectPrimaryAssembly(
            loaded: List<CliAssembly>,
            entryPointAssembly: String?,
            info: WpPackageInfo,
        ): CliAssembly? {
            if (loaded.isEmpty()) return null
            if (!entryPointAssembly.isNullOrBlank()) {
                loaded.firstOrNull {
                    matchesEntryAssembly(it.assemblyName, entryPointAssembly) || matchesEntryAssembly(it.moduleName, entryPointAssembly)
                }?.let { return it }
            }
            loaded.firstOrNull { it.xamlAndComponentResources.isNotEmpty() }?.let { return it }
            val titleClean = info.identity.title.replace(" ", "")
            loaded.firstOrNull { it.assemblyName.equals(titleClean, ignoreCase = true) }?.let { return it }
            return loaded.first()
        }

        private fun indexFilesRecursive(
            vfs: VirtualFileSystem,
            baseRoot: String,
            relativePrefix: String,
            target: MutableMap<String, String>,
        ) {
            val dir = if (relativePrefix.isEmpty()) baseRoot else "$baseRoot/$relativePrefix"
            for (child in vfs.list(dir)) {
                val rel = if (relativePrefix.isEmpty()) child else "$relativePrefix/$child"
                val full = "$baseRoot/$rel"
                if (vfs.isDirectory(full)) {
                    indexFilesRecursive(vfs, baseRoot, rel, target)
                } else {
                    target[rel.lowercase()] = full
                }
            }
        }

        private fun parseAppManifest(bytes: ByteArray): AppManifestInfo {
            val root = XamlXml.newSecureBuilder().parse(ByteArrayInputStream(bytes)).documentElement
            val entryAsm = root.getAttribute("EntryPointAssembly").takeIf { it.isNotBlank() }
            val entryType = root.getAttribute("EntryPointType").takeIf { it.isNotBlank() }
            val sources = ArrayList<String>()
            val nodes = root.getElementsByTagName("*")
            for (i in 0 until nodes.length) {
                val elem = nodes.item(i) as? Element ?: continue
                val local = elem.localName ?: elem.tagName.substringAfter(':')
                if (local == "AssemblyPart") {
                    val src = elem.getAttribute("Source").takeIf { it.isNotBlank() }
                    if (src != null) sources += src
                }
            }
            return AppManifestInfo(entryAsm, entryType, sources)
        }
    }
}
