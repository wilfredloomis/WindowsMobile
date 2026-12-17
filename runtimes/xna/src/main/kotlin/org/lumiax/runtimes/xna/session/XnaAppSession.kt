package org.lumiax.runtimes.xna.session

import java.io.ByteArrayInputStream
import java.io.InputStream
import kotlin.math.PI
import kotlin.math.sqrt
import org.lumiax.packages.WpPackageInfo
import org.lumiax.runtime.DefaultLumiaVirtualOs
import org.lumiax.runtime.LumiaVirtualOs
import org.lumiax.runtimes.native.NativeDependencyService
import org.lumiax.runtimes.native.NativeModuleSource
import org.lumiax.runtimes.native.NativeProcess
import org.lumiax.runtimes.native.pe.LoadedNativeModule
import org.lumiax.runtimes.silverlight.clr.CliAssembly
import org.lumiax.runtimes.silverlight.clr.CliAssemblyLoader
import org.lumiax.runtimes.silverlight.host.DefaultSilverlightNavigationService
import org.lumiax.runtimes.silverlight.host.QueueSilverlightDispatcher
import org.lumiax.runtimes.silverlight.host.VfsIsolatedStorage
import org.lumiax.runtimes.silverlight.vm.CilVirtualMachine
import org.lumiax.runtimes.silverlight.vm.CliAssemblySet
import org.lumiax.runtimes.silverlight.vm.HostCallResult
import org.lumiax.runtimes.silverlight.vm.ManagedArray
import org.lumiax.runtimes.silverlight.vm.ManagedObject
import org.lumiax.runtimes.silverlight.vm.SilverlightBclHost
import org.lumiax.runtimes.silverlight.xaml.XamlResourceDictionary
import org.lumiax.runtimes.xna.content.ContentManager
import org.lumiax.runtimes.xna.game.DrawableGameComponent
import org.lumiax.runtimes.xna.game.FrameworkDispatcher
import org.lumiax.runtimes.xna.game.GameTime
import org.lumiax.runtimes.xna.game.XnaColor
import org.lumiax.runtimes.xna.game.XnaGame
import org.lumiax.runtimes.xna.game.XnaRectangle
import org.lumiax.runtimes.xna.game.XnaVector2
import org.lumiax.runtimes.xna.graphics.GraphicsDevice
import org.lumiax.runtimes.xna.graphics.SpriteBatch
import org.lumiax.runtimes.xna.graphics.SpriteFont
import org.lumiax.runtimes.xna.graphics.Texture2D
import org.lumiax.runtimes.xna.input.SoundEffect
import org.lumiax.runtimes.xna.input.TouchPanel
import org.lumiax.runtimes.xna.input.XnaAccelerometer
import org.lumiax.runtimes.xna.input.XnaAudioOutputSink
import org.lumiax.runtimes.xna.input.XnaMediaPlayer
import org.lumiax.vfs.VirtualFileSystem

/**
 * Integrates XNA `System.IO.IsolatedStorage` with [LumiaVirtualOs.storage],
 * scoped to the active application's data root.
 */
class XnaIsolatedStorage(
    private val virtualOs: LumiaVirtualOs,
    private val appId: String,
) {
    private val root: String = virtualOs.storage.appDataRoot(appId).trimEnd('/')

    private fun resolve(relativePath: String): String =
        "$root/${relativePath.replace('\\', '/').trimStart('/')}"

    fun fileExists(path: String): Boolean = virtualOs.storage.exists(resolve(path))
    fun readAllBytes(path: String): ByteArray? = virtualOs.storage.readBytes(resolve(path))
    fun writeAllBytes(path: String, data: ByteArray) = virtualOs.storage.writeBytes(resolve(path), data)
    fun deleteFile(path: String): Boolean = virtualOs.storage.delete(resolve(path))
}

/**
 * Windows Phone 7.1/8.0 Silverlight + XNA mixed application `GameTimer`.
 */
class XnaGameTimer(
    var updateIntervalMillis: Long = 33L,
) {
    var isRunning: Boolean = false
        private set
    private var totalMillis: Long = 0L
    private val updateHandlers = ArrayList<(GameTime) -> Unit>()
    private val drawHandlers = ArrayList<(GameTime) -> Unit>()

    fun onUpdate(handler: (GameTime) -> Unit) {
        updateHandlers += handler
    }

    fun onDraw(handler: (GameTime) -> Unit) {
        drawHandlers += handler
    }

    fun start() {
        isRunning = true
    }

    fun stop() {
        isRunning = false
    }

    fun tick(elapsedMillis: Long = updateIntervalMillis) {
        if (!isRunning) return
        totalMillis += elapsedMillis
        val gt = GameTime(totalMillis, elapsedMillis, false)
        FrameworkDispatcher.update()
        for (h in updateHandlers) h(gt)
        for (h in drawHandlers) h(gt)
    }
}

/**
 * Windows Phone `Microsoft.Xna.Framework.Graphics.UIElementRenderer` for
 * Silverlight/XNA mixed applications: renders Silverlight UI overlays into an
 * XNA [Texture2D] that can be drawn by [SpriteBatch].
 */
class UIElementRenderer(
    val graphicsDevice: GraphicsDevice,
    val width: Int,
    val height: Int,
) {
    val texture: Texture2D = Texture2D(graphicsDevice, width, height)
    var renderCount: Int = 0
        private set

    fun render(fillColor: XnaColor = XnaColor.TRANSPARENT, painter: ((IntArray, Int, Int) -> Unit)? = null) {
        val pixels = IntArray(width * height) { fillColor.toArgb() }
        painter?.invoke(pixels, width, height)
        texture.setData(pixels)
        renderCount++
    }

    fun dispose() {
        texture.dispose()
    }
}

/**
 * Coordinates a Silverlight/XNA mixed application (`SharedGraphicsDeviceManager`,
 * `GameTimer`, `UIElementRenderer`) without rewriting or duplicating the
 * Silverlight runtime.
 */
class SilverlightXnaMixedHost(
    val graphicsDevice: GraphicsDevice = GraphicsDevice(),
) {
    var isSharingModeEnabled: Boolean = false
        private set
    val gameTimer: XnaGameTimer = XnaGameTimer()

    fun setSharingMode(enabled: Boolean) {
        isSharingModeEnabled = enabled
    }

    fun createUiElementRenderer(width: Int, height: Int): UIElementRenderer =
        UIElementRenderer(graphicsDevice, width, height)
}

/** Result of attaching and instantiating a guest managed XNA `Game` subclass in [XnaAppSession]. */
data class ManagedXnaExecutionResult(
    val started: Boolean,
    val gameTypeName: String? = null,
    val errorDetail: String? = null,
)

/**
 * Top-level Phase 4 XNA Application Session.
 *
 * Reuses the existing managed CIL loader (`CliAssemblyLoader`) and CIL VM
 * (`CilVirtualMachine`) so guest `Microsoft.Xna.Framework.Game` subclasses
 * execute their real `Initialize`, `LoadContent`, `Update`, and `Draw` methods,
 * while routing any native ARM DLL dependencies through the shared Phase 1
 * [NativeDependencyService].
 */
class XnaAppSession(
    val packageInfo: WpPackageInfo,
    val game: XnaGame = XnaGame(),
    val virtualOs: LumiaVirtualOs = DefaultLumiaVirtualOs(),
    moduleSource: NativeModuleSource = NativeModuleSource { null },
    audioSink: XnaAudioOutputSink? = null,
    assetLoader: (String) -> ByteArray? = { null },
    private val vfs: VirtualFileSystem? = null,
) {
    val nativeProcess: NativeProcess = NativeProcess(
        diagnostics = virtualOs.diagnostics,
        virtualOs = virtualOs,
        appStorageRoot = virtualOs.storage.appDataRoot(
            packageInfo.identity.productId.ifBlank { packageInfo.identity.title.ifBlank { "xna-app" } },
        ),
    )
    val nativeDependencyService: NativeDependencyService = NativeDependencyService(
        process = nativeProcess,
        moduleSource = moduleSource,
    )
    val content: ContentManager = ContentManager(
        graphicsDevice = game.graphicsDevice,
        audioSink = audioSink,
        assetLoader = assetLoader,
    )
    val touchPanel: TouchPanel = TouchPanel()
    val accelerometer: XnaAccelerometer = XnaAccelerometer(virtualOs)
    val mediaPlayer: XnaMediaPlayer = XnaMediaPlayer(audioSink)
    val isolatedStorage: XnaIsolatedStorage = XnaIsolatedStorage(
        virtualOs = virtualOs,
        appId = packageInfo.identity.productId.ifBlank { packageInfo.identity.title },
    )
    val mixedHost: SilverlightXnaMixedHost = SilverlightXnaMixedHost(game.graphicsDevice)

    private val loadedManagedAssemblies = ArrayList<CliAssembly>()
    private val loadedNativeModules = ArrayList<LoadedNativeModule>()

    var managedVm: CilVirtualMachine? = null
        private set
    var managedGameInstance: ManagedObject? = null
        private set
    var managedGameTypeName: String? = null
        private set
    var managedUpdateCount: Int = 0
        private set
    var managedDrawCount: Int = 0
        private set
    var lastManagedError: String? = null
        private set

    /** Loads a managed CIL assembly using the shared Silverlight CIL assembly loader. */
    fun loadManagedAssembly(bytes: ByteArray): CliAssembly {
        val asm = CliAssemblyLoader.load(bytes)
        loadedManagedAssemblies += asm
        return asm
    }

    fun managedAssemblySet(): CliAssemblySet =
        CliAssemblySet(primary = loadedManagedAssemblies.firstOrNull(), assemblies = loadedManagedAssemblies.toList())

    /**
     * Instantiates the guest `Microsoft.Xna.Framework.Game` subclass inside
     * [CilVirtualMachine] and registers a [DrawableGameComponent] that drives
     * the guest's CIL `Initialize`, `LoadContent`, `Update`, and `Draw` methods
     * on every [XnaGame.tick].
     */
    fun startManagedGame(entryTypeOverride: String? = null): ManagedXnaExecutionResult {
        if (loadedManagedAssemblies.isEmpty()) {
            return ManagedXnaExecutionResult(
                started = false,
                errorDetail = "No managed XNA assemblies loaded.",
            )
        }
        val asmSet = managedAssemblySet()
        val gameType = resolveGuestGameType(asmSet, entryTypeOverride)
            ?: return ManagedXnaExecutionResult(
                started = false,
                errorDetail = "No Microsoft.Xna.Framework.Game subclass found in loaded assemblies.",
            )

        val vm = CilVirtualMachine(
            assemblySet = asmSet,
            diagnostics = virtualOs.diagnostics,
        )
        val effectiveVfs = vfs ?: VirtualOsVfsAdapter(virtualOs)
        val appKey = packageInfo.identity.productId.ifBlank { packageInfo.identity.title.ifBlank { "xna-app" } }
        val bclHost = SilverlightBclHost(
            assemblySet = asmSet,
            isolatedStorage = VfsIsolatedStorage(effectiveVfs, appKey),
            dispatcher = QueueSilverlightDispatcher(),
            navigationService = DefaultSilverlightNavigationService(),
            appResources = XamlResourceDictionary(),
            loadComponentHandler = { _, _ -> },
            showMessageBoxHandler = { _, _ -> },
            invokeDelegateCallback = { del, callArgs -> vm.invokeDelegate(del, callArgs) },
        )
        bclHost.externalConstructorHandler = { declaringType, args ->
            constructXnaObject(declaringType, args)
        }
        bclHost.externalCallHandler = { declaringType, methodName, receiver, args ->
            handleXnaHostCall(declaringType, methodName, receiver, args)
        }
        vm.bclHost = bclHost

        return try {
            val instance = vm.createInstance(gameType)
            managedVm = vm
            managedGameInstance = instance
            managedGameTypeName = gameType
            lastManagedError = null

            val bridgeComponent = object : DrawableGameComponent(this@XnaAppSession.game) {
                override fun initialize() {
                    super.initialize()
                    invokeGuestLifecycle(vm, instance, "Initialize", emptyList())
                }

                override fun loadContent() {
                    super.loadContent()
                    invokeGuestLifecycle(vm, instance, "LoadContent", emptyList())
                }

                override fun unloadContent() {
                    super.unloadContent()
                    invokeGuestLifecycle(vm, instance, "UnloadContent", emptyList())
                }

                override fun update(gameTime: GameTime) {
                    val gtObj = wrapGameTime(gameTime)
                    if (invokeGuestLifecycle(vm, instance, "Update", listOf(gtObj))) {
                        managedUpdateCount++
                    }
                }

                override fun draw(gameTime: GameTime) {
                    val gtObj = wrapGameTime(gameTime)
                    if (invokeGuestLifecycle(vm, instance, "Draw", listOf(gtObj))) {
                        managedDrawCount++
                    }
                }
            }
            game.components += bridgeComponent
            ManagedXnaExecutionResult(started = true, gameTypeName = gameType)
        } catch (t: Throwable) {
            val detail = "${t::class.simpleName}: ${t.message}"
            lastManagedError = detail
            ManagedXnaExecutionResult(started = false, gameTypeName = gameType, errorDetail = detail)
        }
    }

    private fun invokeGuestLifecycle(
        vm: CilVirtualMachine,
        instance: ManagedObject,
        methodName: String,
        args: List<Any?>,
    ): Boolean {
        val asmSet = managedAssemblySet()
        if (asmSet.findMethod(instance.typeFullName, methodName, args.size) == null &&
            asmSet.findMethod(instance.typeFullName, methodName, null) == null
        ) {
            return false
        }
        return try {
            vm.invokeInstanceMethod(instance, methodName, args)
            true
        } catch (t: Throwable) {
            lastManagedError = "$methodName failed: ${t.message ?: t::class.simpleName}"
            false
        }
    }

    private fun resolveGuestGameType(asmSet: CliAssemblySet, overrideName: String?): String? {
        if (!overrideName.isNullOrBlank() && asmSet.findType(overrideName) != null) {
            return overrideName
        }
        val allTypes = loadedManagedAssemblies.flatMap { it.typeList }
        val directGame = allTypes.firstOrNull { td ->
            val base = td.baseTypeFullName.orEmpty()
            base == "Microsoft.Xna.Framework.Game" || base.endsWith(".Game")
        }
        if (directGame != null) return directGame.fullName

        val loopCandidate = allTypes.firstOrNull { td ->
            val names = td.methods.map { it.name }.toSet()
            "Update" in names && "Draw" in names
        }
        return loopCandidate?.fullName
    }

    private fun constructXnaObject(declaringType: String, args: List<Any?>): Any? {
        val baseType = declaringType.substringBefore('<').substringBefore('`')
        return when (baseType) {
            "Microsoft.Xna.Framework.GraphicsDeviceManager" -> ManagedObject(baseType).apply {
                hostState["xnaGraphicsDeviceManager"] = game.graphicsDeviceManager
            }
            "Microsoft.Xna.Framework.Graphics.SpriteBatch" -> ManagedObject(baseType).apply {
                val dev = (args.firstOrNull() as? ManagedObject)?.hostState?.get("xnaGraphicsDevice") as? GraphicsDevice
                    ?: game.graphicsDevice
                hostState["xnaSpriteBatch"] = SpriteBatch(dev)
            }
            "Microsoft.Xna.Framework.Graphics.Texture2D" -> ManagedObject(baseType).apply {
                val dev = (args.getOrNull(0) as? ManagedObject)?.hostState?.get("xnaGraphicsDevice") as? GraphicsDevice
                    ?: game.graphicsDevice
                val w = asInt(args.getOrNull(1)).coerceAtLeast(1)
                val h = asInt(args.getOrNull(2)).coerceAtLeast(1)
                hostState["xnaTexture"] = Texture2D(dev, w, h)
            }
            "Microsoft.Xna.Framework.Color" -> {
                val color = when (args.size) {
                    3 -> XnaColor(toColorByte(args[0]), toColorByte(args[1]), toColorByte(args[2]), 255)
                    4 -> XnaColor(toColorByte(args[0]), toColorByte(args[1]), toColorByte(args[2]), toColorByte(args[3]))
                    else -> XnaColor.WHITE
                }
                wrapColor(color)
            }
            "Microsoft.Xna.Framework.Vector2" -> {
                val x = asFloat(args.getOrNull(0))
                val y = if (args.size >= 2) asFloat(args.getOrNull(1)) else x
                wrapVector2(XnaVector2(x, y))
            }
            "Microsoft.Xna.Framework.Rectangle" -> wrapRectangle(
                XnaRectangle(
                    asInt(args.getOrNull(0)),
                    asInt(args.getOrNull(1)),
                    asInt(args.getOrNull(2)),
                    asInt(args.getOrNull(3)),
                ),
            )
            "Microsoft.Xna.Framework.Content.ContentManager" -> ManagedObject(baseType).apply {
                if (args.size >= 2 && args[1] is String) {
                    content.rootDirectory = args[1].toString()
                }
                hostState["xnaContent"] = content
            }
            else -> null
        }
    }

    private fun handleXnaHostCall(
        declaringType: String,
        methodName: String,
        receiver: Any?,
        args: List<Any?>,
    ): HostCallResult? {
        val baseType = declaringType.substringBefore('<').substringBefore('`')
        if (!baseType.startsWith("Microsoft.Xna.Framework")) return null
        val obj = receiver as? ManagedObject

        return when (baseType) {
            "Microsoft.Xna.Framework.Game" -> when (methodName) {
                "get_GraphicsDevice" -> HostCallResult(true, wrapGraphicsDevice(game.graphicsDevice))
                "get_Content" -> HostCallResult(true, wrapContentManager(content))
                "get_Window" -> HostCallResult(true, ManagedObject("Microsoft.Xna.Framework.GameWindow"))
                "get_Components" -> HostCallResult(true, ManagedObject("Microsoft.Xna.Framework.GameComponentCollection"))
                "get_IsFixedTimeStep" -> HostCallResult(true, if (game.isFixedTimeStep) 1 else 0)
                "set_IsFixedTimeStep" -> {
                    game.isFixedTimeStep = asBool(args.firstOrNull())
                    HostCallResult(true, null)
                }
                "get_TargetElapsedTime" -> HostCallResult(true, wrapTimeSpan(game.targetElapsedTimeMillis))
                "set_TargetElapsedTime" -> {
                    val ms = (args.firstOrNull() as? ManagedObject)?.hostState?.get("totalMs") as? Long
                    if (ms != null && ms > 0L) game.targetElapsedTimeMillis = ms
                    HostCallResult(true, null)
                }
                "Exit" -> {
                    game.exit()
                    HostCallResult(true, null)
                }
                "SuppressDraw" -> {
                    game.suppressDraw()
                    HostCallResult(true, null)
                }
                "Initialize", "LoadContent", "UnloadContent", "Update", "Draw", "Run", "Dispose" ->
                    HostCallResult(true, null)
                else -> null
            }

            "Microsoft.Xna.Framework.GraphicsDeviceManager" -> when (methodName) {
                "get_GraphicsDevice" -> HostCallResult(true, wrapGraphicsDevice(game.graphicsDevice))
                "get_PreferredBackBufferWidth" -> HostCallResult(true, game.graphicsDeviceManager.preferredBackBufferWidth)
                "set_PreferredBackBufferWidth" -> {
                    game.graphicsDeviceManager.preferredBackBufferWidth = asInt(args.firstOrNull()).coerceAtLeast(1)
                    HostCallResult(true, null)
                }
                "get_PreferredBackBufferHeight" -> HostCallResult(true, game.graphicsDeviceManager.preferredBackBufferHeight)
                "set_PreferredBackBufferHeight" -> {
                    game.graphicsDeviceManager.preferredBackBufferHeight = asInt(args.firstOrNull()).coerceAtLeast(1)
                    HostCallResult(true, null)
                }
                "get_IsFullScreen" -> HostCallResult(true, if (game.graphicsDeviceManager.isFullScreen) 1 else 0)
                "set_IsFullScreen" -> {
                    game.graphicsDeviceManager.isFullScreen = asBool(args.firstOrNull())
                    HostCallResult(true, null)
                }
                "ApplyChanges" -> {
                    game.graphicsDeviceManager.applyChanges()
                    HostCallResult(true, null)
                }
                "set_SupportedOrientations", "Dispose" -> HostCallResult(true, null)
                else -> null
            }

            "Microsoft.Xna.Framework.Graphics.GraphicsDevice" -> {
                val dev = obj?.hostState?.get("xnaGraphicsDevice") as? GraphicsDevice ?: game.graphicsDevice
                when (methodName) {
                    "Clear" -> {
                        val color = extractColor(args.firstOrNull()) ?: XnaColor.CORNFLOWER_BLUE
                        dev.clear(color)
                        HostCallResult(true, null)
                    }
                    "Present" -> {
                        dev.present()
                        HostCallResult(true, null)
                    }
                    "get_Viewport" -> HostCallResult(
                        true,
                        ManagedObject("Microsoft.Xna.Framework.Graphics.Viewport").apply {
                            fields["Width"] = dev.viewport.width
                            fields["Height"] = dev.viewport.height
                            hostState["width"] = dev.viewport.width
                            hostState["height"] = dev.viewport.height
                        },
                    )
                    else -> null
                }
            }

            "Microsoft.Xna.Framework.Graphics.Viewport" -> when (methodName) {
                "get_Width" -> HostCallResult(true, obj?.hostState?.get("width") as? Int ?: game.graphicsDevice.viewport.width)
                "get_Height" -> HostCallResult(true, obj?.hostState?.get("height") as? Int ?: game.graphicsDevice.viewport.height)
                "get_X", "get_Y" -> HostCallResult(true, 0)
                else -> null
            }

            "Microsoft.Xna.Framework.Graphics.SpriteBatch" -> {
                val sb = obj?.hostState?.get("xnaSpriteBatch") as? SpriteBatch ?: return null
                when (methodName) {
                    "Begin" -> {
                        sb.begin()
                        HostCallResult(true, null)
                    }
                    "End" -> {
                        sb.end()
                        HostCallResult(true, null)
                    }
                    "Draw" -> {
                        val tex = (args.getOrNull(0) as? ManagedObject)?.hostState?.get("xnaTexture") as? Texture2D
                        if (tex != null) {
                            val second = args.getOrNull(1)
                            val color = args.asReversed().firstNotNullOfOrNull { extractColor(it) } ?: XnaColor.WHITE
                            val rect = extractRectangle(second)
                            val pos = extractVector2(second)
                            when {
                                rect != null -> {
                                    val src = extractRectangle(args.getOrNull(2))
                                    sb.draw(tex, rect, src, color)
                                }
                                pos != null -> sb.draw(tex, pos, color)
                                else -> sb.draw(tex, XnaVector2.ZERO, color)
                            }
                        }
                        HostCallResult(true, null)
                    }
                    "DrawString" -> {
                        val font = (args.getOrNull(0) as? ManagedObject)?.hostState?.get("xnaSpriteFont") as? SpriteFont
                        val text = args.getOrNull(1)?.toString().orEmpty()
                        val pos = extractVector2(args.getOrNull(2)) ?: XnaVector2.ZERO
                        val color = extractColor(args.getOrNull(3)) ?: XnaColor.WHITE
                        if (font != null) {
                            sb.drawString(font, text, pos, color)
                        }
                        HostCallResult(true, null)
                    }
                    "Dispose" -> HostCallResult(true, null)
                    else -> null
                }
            }

            "Microsoft.Xna.Framework.Content.ContentManager" -> when (methodName) {
                "get_RootDirectory" -> HostCallResult(true, content.rootDirectory)
                "set_RootDirectory" -> {
                    content.rootDirectory = args.firstOrNull()?.toString().orEmpty()
                    HostCallResult(true, null)
                }
                "Load" -> {
                    val assetName = args.firstOrNull()?.toString().orEmpty()
                    val loaded: Any? = runCatching { content.load<Any>(assetName) }.getOrNull()
                    val wrapped = when (loaded) {
                        is Texture2D -> ManagedObject("Microsoft.Xna.Framework.Graphics.Texture2D").apply {
                            hostState["xnaTexture"] = loaded
                        }
                        is SpriteFont -> ManagedObject("Microsoft.Xna.Framework.Graphics.SpriteFont").apply {
                            hostState["xnaSpriteFont"] = loaded
                        }
                        is SoundEffect -> ManagedObject("Microsoft.Xna.Framework.Audio.SoundEffect").apply {
                            hostState["xnaSoundEffect"] = loaded
                            hostState["name"] = loaded.name
                        }
                        else -> ManagedObject("Microsoft.Xna.Framework.Graphics.Texture2D").apply {
                            hostState["xnaTexture"] = Texture2D(game.graphicsDevice, 1, 1)
                        }
                    }
                    HostCallResult(true, wrapped)
                }
                "Unload", "Dispose" -> {
                    content.unload()
                    HostCallResult(true, null)
                }
                else -> null
            }

            "Microsoft.Xna.Framework.Graphics.Texture2D" -> {
                val tex = obj?.hostState?.get("xnaTexture") as? Texture2D ?: return null
                when (methodName) {
                    "get_Width" -> HostCallResult(true, tex.width)
                    "get_Height" -> HostCallResult(true, tex.height)
                    "get_Bounds" -> HostCallResult(true, wrapRectangle(XnaRectangle(0, 0, tex.width, tex.height)))
                    "SetData" -> {
                        val arr = args.firstOrNull() as? ManagedArray
                        if (arr != null && arr.length > 0) {
                            val pixels = IntArray(arr.length) { i ->
                                val item = arr.elements[i]
                                extractColor(item)?.toArgb() ?: asInt(item)
                            }
                            tex.setData(pixels)
                        }
                        HostCallResult(true, null)
                    }
                    "Dispose" -> {
                        tex.dispose()
                        HostCallResult(true, null)
                    }
                    else -> null
                }
            }

            "Microsoft.Xna.Framework.Graphics.SpriteFont" -> {
                val font = obj?.hostState?.get("xnaSpriteFont") as? SpriteFont
                when (methodName) {
                    "MeasureString" -> {
                        val text = args.firstOrNull()?.toString().orEmpty()
                        val w = (text.length * 8).toFloat()
                        val h = (font?.lineSpacing ?: 16).toFloat()
                        HostCallResult(true, wrapVector2(XnaVector2(w, h)))
                    }
                    "get_LineSpacing" -> HostCallResult(true, font?.lineSpacing ?: 16)
                    else -> null
                }
            }

            "Microsoft.Xna.Framework.GameTime" -> {
                val gt = obj?.hostState?.get("xnaGameTime") as? GameTime ?: GameTime(0L, 16L, false)
                when (methodName) {
                    "get_TotalGameTime" -> HostCallResult(true, wrapTimeSpan(gt.totalGameTimeMillis))
                    "get_ElapsedGameTime" -> HostCallResult(true, wrapTimeSpan(gt.elapsedGameTimeMillis))
                    "get_IsRunningSlowly" -> HostCallResult(true, if (gt.isRunningSlowly) 1 else 0)
                    else -> null
                }
            }

            "Microsoft.Xna.Framework.Input.Touch.TouchPanel" -> when (methodName) {
                "GetState" -> {
                    val locs = touchPanel.getState()
                    val listObj = ManagedObject("Microsoft.Xna.Framework.Input.Touch.TouchCollection").apply {
                        val wrapped = locs.map { loc ->
                            ManagedObject("Microsoft.Xna.Framework.Input.Touch.TouchLocation").apply {
                                hostState["id"] = loc.id
                                hostState["state"] = loc.state.ordinal
                                hostState["position"] = wrapVector2(loc.position)
                            }
                        }
                        hostState["list"] = ArrayList<Any?>(wrapped)
                    }
                    HostCallResult(true, listObj)
                }
                "get_IsGestureAvailable" -> HostCallResult(true, if (touchPanel.isGestureAvailable) 1 else 0)
                "get_EnabledGestures" -> HostCallResult(true, 0)
                "set_EnabledGestures" -> HostCallResult(true, null)
                else -> null
            }

            "Microsoft.Xna.Framework.Input.Touch.TouchLocation" -> when (methodName) {
                "get_Id" -> HostCallResult(true, obj?.hostState?.get("id") as? Int ?: 0)
                "get_State" -> HostCallResult(true, obj?.hostState?.get("state") as? Int ?: 0)
                "get_Position" -> HostCallResult(true, obj?.hostState?.get("position") ?: wrapVector2(XnaVector2.ZERO))
                else -> null
            }

            "Microsoft.Xna.Framework.Audio.SoundEffect" -> {
                val se = obj?.hostState?.get("xnaSoundEffect") as? SoundEffect
                when (methodName) {
                    "Play" -> {
                        se?.play()
                        HostCallResult(true, 1)
                    }
                    "Dispose" -> HostCallResult(true, null)
                    else -> null
                }
            }

            "Microsoft.Xna.Framework.Media.MediaPlayer" -> when (methodName) {
                "Stop" -> { mediaPlayer.stop(); HostCallResult(true, null) }
                "Pause" -> { mediaPlayer.pause(); HostCallResult(true, null) }
                "Resume" -> { mediaPlayer.resume(); HostCallResult(true, null) }
                "get_Volume" -> HostCallResult(true, mediaPlayer.volume.toDouble())
                "set_Volume" -> { mediaPlayer.volume = asFloat(args.firstOrNull()); HostCallResult(true, null) }
                "get_IsMuted" -> HostCallResult(true, if (mediaPlayer.isMuted) 1 else 0)
                "set_IsMuted" -> { mediaPlayer.isMuted = asBool(args.firstOrNull()); HostCallResult(true, null) }
                else -> null
            }

            "Microsoft.Xna.Framework.Color" -> when (methodName) {
                "get_CornflowerBlue" -> HostCallResult(true, wrapColor(XnaColor.CORNFLOWER_BLUE))
                "get_Black" -> HostCallResult(true, wrapColor(XnaColor.BLACK))
                "get_White" -> HostCallResult(true, wrapColor(XnaColor.WHITE))
                "get_Red" -> HostCallResult(true, wrapColor(XnaColor(255, 0, 0, 255)))
                "get_Green" -> HostCallResult(true, wrapColor(XnaColor(0, 128, 0, 255)))
                "get_Blue" -> HostCallResult(true, wrapColor(XnaColor(0, 0, 255, 255)))
                "get_Yellow" -> HostCallResult(true, wrapColor(XnaColor(255, 255, 0, 255)))
                "get_Cyan" -> HostCallResult(true, wrapColor(XnaColor(0, 255, 255, 255)))
                "get_Magenta" -> HostCallResult(true, wrapColor(XnaColor(255, 0, 255, 255)))
                "get_Gray" -> HostCallResult(true, wrapColor(XnaColor(128, 128, 128, 255)))
                "get_Orange" -> HostCallResult(true, wrapColor(XnaColor(255, 165, 0, 255)))
                "get_Purple" -> HostCallResult(true, wrapColor(XnaColor(128, 0, 128, 255)))
                "get_Transparent" -> HostCallResult(true, wrapColor(XnaColor.TRANSPARENT))
                else -> null
            }

            "Microsoft.Xna.Framework.Vector2" -> when (methodName) {
                "get_Zero" -> HostCallResult(true, wrapVector2(XnaVector2.ZERO))
                "get_One" -> HostCallResult(true, wrapVector2(XnaVector2(1f, 1f)))
                "get_UnitX" -> HostCallResult(true, wrapVector2(XnaVector2(1f, 0f)))
                "get_UnitY" -> HostCallResult(true, wrapVector2(XnaVector2(0f, 1f)))
                "Length" -> {
                    val v = extractVector2(receiver) ?: XnaVector2.ZERO
                    HostCallResult(true, sqrt((v.x * v.x + v.y * v.y).toDouble()))
                }
                "op_Addition" -> {
                    val a = extractVector2(args.getOrNull(0)) ?: XnaVector2.ZERO
                    val b = extractVector2(args.getOrNull(1)) ?: XnaVector2.ZERO
                    HostCallResult(true, wrapVector2(a + b))
                }
                "op_Subtraction" -> {
                    val a = extractVector2(args.getOrNull(0)) ?: XnaVector2.ZERO
                    val b = extractVector2(args.getOrNull(1)) ?: XnaVector2.ZERO
                    HostCallResult(true, wrapVector2(a - b))
                }
                "op_Multiply" -> {
                    val a = extractVector2(args.getOrNull(0)) ?: XnaVector2.ZERO
                    val s = asFloat(args.getOrNull(1))
                    HostCallResult(true, wrapVector2(a * s))
                }
                else -> null
            }

            "Microsoft.Xna.Framework.Rectangle" -> {
                val r = extractRectangle(receiver) ?: XnaRectangle(0, 0, 0, 0)
                when (methodName) {
                    "get_Left" -> HostCallResult(true, r.left)
                    "get_Top" -> HostCallResult(true, r.top)
                    "get_Right" -> HostCallResult(true, r.right)
                    "get_Bottom" -> HostCallResult(true, r.bottom)
                    "Contains" -> {
                        val px = asInt(args.getOrNull(0))
                        val py = asInt(args.getOrNull(1))
                        HostCallResult(true, if (r.contains(px, py)) 1 else 0)
                    }
                    "Intersects" -> {
                        val o = extractRectangle(args.firstOrNull())
                        val hit = o != null && r.left < o.right && r.right > o.left && r.top < o.bottom && r.bottom > o.top
                        HostCallResult(true, if (hit) 1 else 0)
                    }
                    else -> null
                }
            }

            "Microsoft.Xna.Framework.MathHelper" -> when (methodName) {
                "Clamp" -> {
                    val v = asDouble(args.getOrNull(0))
                    val min = asDouble(args.getOrNull(1))
                    val max = asDouble(args.getOrNull(2))
                    HostCallResult(true, v.coerceIn(min, max))
                }
                "Lerp" -> {
                    val a = asDouble(args.getOrNull(0))
                    val b = asDouble(args.getOrNull(1))
                    val t = asDouble(args.getOrNull(2))
                    HostCallResult(true, a + (b - a) * t)
                }
                "ToRadians" -> HostCallResult(true, asDouble(args.firstOrNull()) * (PI / 180.0))
                "ToDegrees" -> HostCallResult(true, asDouble(args.firstOrNull()) * (180.0 / PI))
                else -> null
            }

            else -> null
        }
    }

    private fun wrapGraphicsDevice(dev: GraphicsDevice): ManagedObject =
        ManagedObject("Microsoft.Xna.Framework.Graphics.GraphicsDevice").apply {
            hostState["xnaGraphicsDevice"] = dev
        }

    private fun wrapContentManager(cm: ContentManager): ManagedObject =
        ManagedObject("Microsoft.Xna.Framework.Content.ContentManager").apply {
            hostState["xnaContent"] = cm
        }

    private fun wrapGameTime(gt: GameTime): ManagedObject =
        ManagedObject("Microsoft.Xna.Framework.GameTime").apply {
            hostState["xnaGameTime"] = gt
        }

    private fun wrapTimeSpan(totalMs: Long): ManagedObject =
        ManagedObject("System.TimeSpan").apply {
            hostState["totalMs"] = totalMs
            hostState["ticks"] = totalMs * 10_000L
        }

    private fun wrapColor(color: XnaColor): ManagedObject =
        ManagedObject("Microsoft.Xna.Framework.Color").apply {
            hostState["xnaColor"] = color
            fields["R"] = color.r
            fields["G"] = color.g
            fields["B"] = color.b
            fields["A"] = color.a
        }

    private fun wrapVector2(v: XnaVector2): ManagedObject =
        ManagedObject("Microsoft.Xna.Framework.Vector2").apply {
            hostState["xnaVector2"] = v
            fields["X"] = v.x.toDouble()
            fields["Y"] = v.y.toDouble()
        }

    private fun wrapRectangle(r: XnaRectangle): ManagedObject =
        ManagedObject("Microsoft.Xna.Framework.Rectangle").apply {
            hostState["xnaRectangle"] = r
            fields["X"] = r.x
            fields["Y"] = r.y
            fields["Width"] = r.width
            fields["Height"] = r.height
        }

    private fun extractColor(value: Any?): XnaColor? {
        val m = value as? ManagedObject ?: return null
        (m.hostState["xnaColor"] as? XnaColor)?.let { return it }
        if (!m.typeFullName.endsWith(".Color")) return null
        return XnaColor(
            toColorByte(m.fields["R"]),
            toColorByte(m.fields["G"]),
            toColorByte(m.fields["B"]),
            if (m.fields.containsKey("A")) toColorByte(m.fields["A"]) else 255,
        )
    }

    private fun extractVector2(value: Any?): XnaVector2? {
        val m = value as? ManagedObject ?: return null
        if (!m.typeFullName.endsWith(".Vector2") && m.hostState["xnaVector2"] == null) return null
        val x = (m.fields["X"] as? Number)?.toFloat() ?: (m.hostState["xnaVector2"] as? XnaVector2)?.x ?: 0f
        val y = (m.fields["Y"] as? Number)?.toFloat() ?: (m.hostState["xnaVector2"] as? XnaVector2)?.y ?: 0f
        return XnaVector2(x, y)
    }

    private fun extractRectangle(value: Any?): XnaRectangle? {
        val m = value as? ManagedObject ?: return null
        if (!m.typeFullName.endsWith(".Rectangle") && m.hostState["xnaRectangle"] == null) return null
        val base = m.hostState["xnaRectangle"] as? XnaRectangle
        val x = (m.fields["X"] as? Number)?.toInt() ?: base?.x ?: 0
        val y = (m.fields["Y"] as? Number)?.toInt() ?: base?.y ?: 0
        val w = (m.fields["Width"] as? Number)?.toInt() ?: base?.width ?: 0
        val h = (m.fields["Height"] as? Number)?.toInt() ?: base?.height ?: 0
        return XnaRectangle(x, y, w, h)
    }

    private fun toColorByte(v: Any?): Int = when (v) {
        is Float -> if (v in 0f..1f) (v * 255f).toInt().coerceIn(0, 255) else v.toInt().coerceIn(0, 255)
        is Double -> if (v in 0.0..1.0) (v * 255.0).toInt().coerceIn(0, 255) else v.toInt().coerceIn(0, 255)
        is Number -> v.toInt().coerceIn(0, 255)
        else -> 255
    }

    private fun asInt(v: Any?): Int = when (v) {
        is Number -> v.toInt()
        is Boolean -> if (v) 1 else 0
        else -> 0
    }

    private fun asFloat(v: Any?): Float = when (v) {
        is Number -> v.toFloat()
        else -> 0f
    }

    private fun asDouble(v: Any?): Double = when (v) {
        is Number -> v.toDouble()
        else -> 0.0
    }

    private fun asBool(v: Any?): Boolean = when (v) {
        is Boolean -> v
        is Number -> v.toInt() != 0
        else -> false
    }

    /** Routes a required native ARM dependency through the shared [NativeDependencyService]. */
    fun loadNativeDependency(dllName: String, explicitBytes: ByteArray? = null): LoadedNativeModule? {
        val mod = nativeDependencyService.loadLibrary(dllName, explicitBytes = explicitBytes)
        if (mod != null && loadedNativeModules.none { it.baseAddress == mod.baseAddress }) {
            loadedNativeModules += mod
        }
        return mod
    }

    fun loadedNativeDependencies(): List<LoadedNativeModule> = loadedNativeModules.toList()
}

private class VirtualOsVfsAdapter(
    private val virtualOs: LumiaVirtualOs,
) : VirtualFileSystem {
    override fun exists(path: String): Boolean = virtualOs.storage.exists(path)
    override fun isDirectory(path: String): Boolean = false
    override fun list(path: String): List<String> = emptyList()
    override fun mkdirs(path: String) {}
    override fun open(path: String): InputStream = ByteArrayInputStream(read(path))
    override fun read(path: String): ByteArray = virtualOs.storage.readBytes(path) ?: ByteArray(0)
    override fun write(path: String, data: ByteArray) = virtualOs.storage.writeBytes(path, data)
    override fun copy(path: String, source: InputStream): Long {
        val bytes = source.readBytes()
        virtualOs.storage.writeBytes(path, bytes)
        return bytes.size.toLong()
    }
    override fun delete(path: String) {
        virtualOs.storage.delete(path)
    }
    override fun move(from: String, to: String) {
        val data = virtualOs.storage.readBytes(from) ?: return
        virtualOs.storage.writeBytes(to, data)
        virtualOs.storage.delete(from)
    }
}
