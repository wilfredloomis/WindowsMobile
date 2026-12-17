package org.lumiax.runtimes.silverlight.vm

import org.lumiax.runtime.RuntimeTrace
import org.lumiax.runtime.TraceOutcome
import org.lumiax.runtime.TraceStage
import org.lumiax.runtime.TraceReason
import org.lumiax.runtimes.silverlight.clr.CliTypeTag
import org.lumiax.emulator.hardware.VirtualHardwareBus
import org.lumiax.runtime.CompatibilityDiagnosticsCollector
import org.lumiax.runtime.DiagnosticCategory
import org.lumiax.runtime.DiagnosticSeverity
import org.lumiax.runtime.LumiaVirtualOs
import org.lumiax.runtimes.silverlight.host.BindingEngine
import org.lumiax.runtimes.silverlight.host.LauncherBridge
import org.lumiax.runtimes.silverlight.host.MediaPlayerBridge
import org.lumiax.runtimes.silverlight.host.NetworkBridge
import org.lumiax.runtimes.silverlight.host.SilverlightDispatcher
import org.lumiax.runtimes.silverlight.host.SilverlightNavigationService
import org.lumiax.runtimes.silverlight.host.StreamSocketBridge
import org.lumiax.runtimes.silverlight.host.VfsIsolatedStorage
import org.lumiax.runtimes.silverlight.host.WebBrowserBridge
import org.lumiax.runtimes.silverlight.xaml.XamlBinding
import org.lumiax.runtimes.silverlight.xaml.XamlColor
import org.lumiax.runtimes.silverlight.xaml.XamlNode
import org.lumiax.runtimes.silverlight.xaml.XamlParser
import org.lumiax.runtimes.silverlight.xaml.XamlResourceDictionary
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sqrt

data class HostCallResult(
    val handled: Boolean,
    val returnValue: Any? = null,
    /** Fixed diagnostic text only. Never interpolate guest values or metadata names. */
    val missingCallDetail: String? = null,
)

/**
 * Implements the Silverlight 8.0 / 8.1 BCL (`mscorlib`, `System`) and Windows
 * Phone UI / host surface (`System.Windows`, `Microsoft.Phone`) for the CIL VM.
 */
class SilverlightBclHost(
    private val assemblySet: CliAssemblySet,
    private val isolatedStorage: VfsIsolatedStorage,
    private val dispatcher: SilverlightDispatcher,
    private val navigationService: SilverlightNavigationService,
    private val appResources: XamlResourceDictionary,
    private val loadComponentHandler: (ManagedObject, String) -> Unit,
    private val showMessageBoxHandler: (title: String?, body: String) -> Unit,
    private val invokeDelegateCallback: (ManagedDelegate, List<Any?>) -> Any?,
    private val onDiagnosticNote: (String) -> Unit = {},
    val bindingEngine: BindingEngine = BindingEngine(),
    val networkBridge: NetworkBridge? = null,
    val launcherBridge: LauncherBridge? = null,
    val mediaBridge: MediaPlayerBridge? = null,
    val diagnostics: CompatibilityDiagnosticsCollector? = null,
    val hardwareBus: VirtualHardwareBus? = null,
    val capabilitiesProvider: () -> Set<String> = { emptySet() },
    private val invokeGuestMethodCallback: ((ManagedObject, String, List<Any?>) -> Any?)? = null,
    val virtualOs: LumiaVirtualOs? = null,
    private val appId: String = "default",
    private val trace: RuntimeTrace? = null,
    val streamSocketBridge: StreamSocketBridge? = null,
    private val onAsyncWorkQueued: (() -> Unit)? = null,
    val webBrowserBridge: WebBrowserBridge? = null,
) {
    var createInstanceCallback: ((String, List<Any?>) -> ManagedObject)? = null
    var externalConstructorHandler: ((declaringType: String, args: List<Any?>) -> Any?)? = null
    var externalCallHandler: ((declaringType: String, methodName: String, receiver: Any?, args: List<Any?>) -> HostCallResult?)? = null
    private val winrtStaticProps = LinkedHashMap<String, Any?>()
    private val bclLayer = BclCompatibilityLayer(
        assemblySet = assemblySet,
        dispatcher = dispatcher,
        invokeDelegateCallback = invokeDelegateCallback,
        invokeGuestMethodCallback = invokeGuestMethodCallback,
        hardwareBus = hardwareBus,
        capabilitiesProvider = capabilitiesProvider,
        virtualOs = virtualOs,
        appId = appId,
        trace = trace,
        streamSocketBridge = streamSocketBridge,
        networkBridge = networkBridge,
        onAsyncWorkQueued = onAsyncWorkQueued,
        invokeHostMethodCallback = { owner, method, target, callArgs ->
            invoke(owner, method, target != null, true, target, callArgs)
        },
        createInstanceCallback = { typeName, ctorArgs -> createInstanceCallback?.invoke(typeName, ctorArgs) },
    )
    private val dataLinqLayer = DataLinqCompatibility(
        assemblySet = assemblySet,
        isolatedStorage = isolatedStorage,
        invokeDelegateCallback = invokeDelegateCallback,
        invokeGuestMethodCallback = invokeGuestMethodCallback,
        createInstanceCallback = { typeName, ctorArgs -> createInstanceCallback?.invoke(typeName, ctorArgs) },
    )
    private val boundItemsSourceNodes = LinkedHashSet<XamlNode>()

    init {
        bindingEngine.managedPropertyReader = { obj, propName ->
            readGuestPropertyForBinding(obj, propName)
        }
        bindingEngine.managedPropertyWriter = { obj, propName, value ->
            val cb = invokeGuestMethodCallback
            if (cb != null && assemblySet.findMethod(obj.typeFullName, "set_$propName", 1) != null) {
                runCatching { cb.invoke(obj, "set_$propName", listOf(value)) }.isSuccess
            } else {
                false
            }
        }
    }
    /** The guest `Application.Current`: a placeholder until the App entry point instance exists. */
    var applicationObject: ManagedObject = ManagedObject("System.Windows.Application")
        private set

    /** Makes the guest App instance `Application.Current`, keeping any root visual already set. */
    fun adoptApplicationInstance(app: ManagedObject) {
        if (app.hostState["rootVisual"] == null) {
            app.hostState["rootVisual"] = applicationObject.hostState["rootVisual"]
        }
        applicationObject = app
    }
    private val deploymentObject = ManagedObject("System.Windows.Deployment")
    private val dispatcherObject = ManagedObject("System.Windows.Threading.Dispatcher")
    private val navServiceObject = ManagedObject("System.Windows.Navigation.NavigationService")
    private val navContextObject = ManagedObject("System.Windows.Navigation.NavigationContext")
    private val queryStringDictObject = ManagedObject("System.Collections.Generic.IDictionary<System.String,System.String>")
    private val appSettingsObject = ManagedObject("System.IO.IsolatedStorage.IsolatedStorageSettings")
    private val isoFileObject = ManagedObject("System.IO.IsolatedStorage.IsolatedStorageFile")
    private val appResourcesWrapper = ManagedObject("System.Windows.ResourceDictionary")
    private val invariantCultureObject = ManagedObject("System.Globalization.CultureInfo")

    private val nodeWrapperCache = HashMap<Int, ManagedObject>()

    fun wrapVisualNode(node: XamlNode): ManagedObject =
        nodeWrapperCache.getOrPut(node.id) {
            ManagedObject(clrTypeForXamlTag(node.tag), visualNode = node)
        }

    fun registerNodeWrapper(node: XamlNode, instance: ManagedObject) {
        nodeWrapperCache[node.id] = instance
    }

    fun constructObject(
        declaringType: String,
        args: List<Any?>,
    ): Any? {
        val baseType = normalizeClrTypeName(declaringType)
        externalConstructorHandler?.invoke(baseType, args)?.let { return it }
        return when {
            baseType == "System.Version" -> versionObject(GuestVersion.create(args))
            baseType == "System.Uri" -> {
                val obj = ManagedObject(declaringType)
                obj.hostState["uri"] = args.firstOrNull()?.toString() ?: ""
                obj.hostState["stringValue"] = obj.hostState["uri"]
                obj
            }
            baseType == "System.Text.StringBuilder" -> {
                val obj = ManagedObject(declaringType)
                val initial = args.firstOrNull()?.toString() ?: ""
                obj.hostState["sb"] = StringBuilder(initial)
                obj
            }
            baseType == "System.Collections.Generic.List" || isListBackedCollection(baseType) -> {
                val obj = ManagedObject(declaringType)
                obj.hostState["list"] = ArrayList<Any?>()
                obj
            }
            baseType == "System.Collections.Generic.Dictionary" -> {
                val obj = ManagedObject(declaringType)
                obj.hostState["map"] = LinkedHashMap<Any?, Any?>()
                val comparer = unwrapSlot(args.firstOrNull()) as? ManagedObject
                if (comparer?.hostState?.get("ignoreCase") == true) {
                    obj.hostState["ignoreCase"] = true
                    obj.hostState["originalKeys"] = LinkedHashMap<String, Any?>()
                }
                obj
            }
            baseType == "System.Nullable" -> args.firstOrNull()
            baseType == "System.Collections.IEnumerator" ||
                baseType == "System.Collections.Generic.IEnumerator" -> ManagedEnumerator(emptyList())
            isDelegateType(baseType) -> {
                val target = args.getOrNull(0)
                val ptr = args.getOrNull(1) as? ManagedMethodPointer
                ManagedDelegate(target, ptr)
            }
            baseType == "System.Windows.Media.SolidColorBrush" -> {
                val obj = ManagedObject(declaringType)
                val color = unwrapSlot(args.firstOrNull())
                obj.hostState["color"] = extractBrushColor(color) ?: XamlColor.Transparent
                obj
            }
            xamlTagForControlType(baseType) != null -> wrapVisualNode(XamlNode(tag = xamlTagForControlType(baseType)!!))
            baseType == "System.String" -> {
                val first = args.firstOrNull()
                when {
                    first is ManagedArray && args.size == 1 ->
                        String(CharArray(first.length) { asInt(first.elements[it]).toChar() })
                    first is ManagedArray && args.size >= 3 -> {
                        val start = asInt(args[1]).coerceAtLeast(0)
                        val len = asInt(args[2]).coerceIn(0, (first.length - start).coerceAtLeast(0))
                        String(CharArray(len) { asInt(first.elements[start + it]).toChar() })
                    }
                    args.size == 2 -> {
                        val ch = when (first) { is Char -> first; else -> asInt(first).toChar() }
                        val count = asInt(args[1]).coerceIn(0, 100_000)
                        String(CharArray(count) { ch })
                    }
                    else -> ""
                }
            }
            baseType == "System.Windows.PropertyMetadata" -> ManagedObject(declaringType).apply {
                hostState["defaultValue"] = args.firstOrNull()
            }
            baseType == "System.Windows.GridLength" -> ManagedObject(declaringType).apply {
                val value = if (args.isNotEmpty()) asDouble(args[0]) else 1.0
                val unitType = if (args.size >= 2) asInt(args[1]) else if (args.isEmpty()) 0 else 1
                hostState["value"] = value
                hostState["unitType"] = unitType // 0=Auto, 1=Pixel, 2=Star
            }
            baseType == "System.Resources.ResourceManager" -> ManagedObject(declaringType)
            baseType == "System.Net.WebClient" -> networkBridge?.createWebClientObject()
                ?: ManagedObject(declaringType)
            baseType == "System.Net.Http.HttpClient" -> networkBridge?.createHttpClientObject()
                ?: ManagedObject(declaringType)
            baseType == "System.Windows.Controls.MediaElement" -> mediaBridge?.createMediaElement()
                ?: ManagedObject(declaringType)
            baseType == "System.Windows.Data.Binding" -> ManagedObject(declaringType).apply {
                args.firstOrNull()?.toString()?.let { hostState["path"] = it }
            }
            isTaskType(baseType) -> ManagedObject(declaringType).apply {
                hostState["taskName"] = baseType
                for ((idx, value) in args.withIndex()) hostState["arg$idx"] = value
            }
            else -> dataLinqLayer.constructObject(baseType, declaringType, args)
                ?: bclLayer.constructObject(baseType, declaringType, args)
                ?: ManagedObject(declaringType)
        }
    }

    fun invoke(
        declaringType: String,
        methodName: String,
        hasThis: Boolean,
        returnsValue: Boolean,
        receiver: Any?,
        args: List<Any?>,
        parameterTypes: List<CliTypeTag>? = null,
    ): HostCallResult {
        val actualReceiver = unwrapSlot(receiver)
        val baseType = normalizeClrTypeName(declaringType)

        // 0. Constructors on base/host classes called via `call BaseType::.ctor()`
        if (methodName == ".ctor") {
            if (actualReceiver is ManagedObject) {
                initExistingHostInstance(baseType, actualReceiver, args)
            }
            return HostCallResult(true, null)
        }

        // IDisposable.Dispose() on a host object: nothing the model holds needs releasing.
        if (methodName == "Dispose" && args.isEmpty()) {
            return HostCallResult(true, null)
        }

        HostCallTrail.record("$baseType::$methodName")

        // 1. Delegate Invoke / Combine / Remove
        if (actualReceiver is ManagedDelegate && methodName == "Invoke") {
            return HostCallResult(true, invokeDelegateCallback(actualReceiver, args))
        }

        externalCallHandler?.invoke(baseType, methodName, actualReceiver, args)?.let { return it }
        if (actualReceiver is ManagedDelegate && methodName == "BeginInvoke") {
            val invokeArgs = if (args.size >= 2) args.dropLast(2) else args
            val asyncRes = ManagedObject("System.IAsyncResult").apply {
                hostState["result"] = invokeDelegateCallback(actualReceiver, invokeArgs)
                hostState["isCompleted"] = true
                hostState["asyncState"] = args.lastOrNull()
            }
            val cb = if (args.size >= 2) unwrapSlot(args[args.size - 2]) as? ManagedDelegate else null
            if (cb != null) invokeDelegateCallback(cb, listOf(asyncRes))
            return HostCallResult(true, asyncRes)
        }
        if (actualReceiver is ManagedDelegate && methodName == "EndInvoke") {
            val ar = unwrapSlot(args.firstOrNull()) as? ManagedObject
            return HostCallResult(true, ar?.hostState?.get("result"))
        }
        if (actualReceiver == null && isDelegateType(baseType) && methodName == "Invoke") {
            return HostCallResult(true, null)
        }
        if (baseType == "System.Delegate") {
            when (methodName) {
                "Combine" -> {
                    val a = args.getOrNull(0) as? ManagedDelegate
                    val b = args.getOrNull(1) as? ManagedDelegate
                    val combined = when {
                        a == null -> b
                        b == null -> a
                        else -> ManagedDelegate(null, null, a.invocationList + b.invocationList)
                    }
                    return HostCallResult(true, combined)
                }
                "Remove" -> {
                    val a = args.getOrNull(0) as? ManagedDelegate
                    val b = args.getOrNull(1) as? ManagedDelegate
                    if (a == null || b == null) return HostCallResult(true, a)
                    val remaining = a.invocationList.filterNot { it in b.invocationList }
                    return HostCallResult(true, if (remaining.isEmpty()) null else ManagedDelegate(null, null, remaining))
                }
                "op_Equality", "op_Inequality" -> {
                    val a = unwrapSlot(args.getOrNull(0)) as? ManagedDelegate
                    val b = unwrapSlot(args.getOrNull(1)) as? ManagedDelegate
                    val eq = when {
                        a == null && b == null -> true
                        a == null || b == null -> false
                        else -> a === b || a.invocationList == b.invocationList
                    }
                    return HostCallResult(true, boolInt(if (methodName == "op_Equality") eq else !eq))
                }
            }
        }

        // 2. System.Object universal methods
        if (methodName == "ToString" && args.size <= 2 &&
            (baseType == "System.Object" || actualReceiver is Number || actualReceiver is String || actualReceiver is Boolean || actualReceiver is Char)
        ) {
            if (baseType == "System.Char" || actualReceiver is Char) {
                val ch = if (actualReceiver is Char) actualReceiver else asInt(actualReceiver).toChar()
                return HostCallResult(true, ch.toString())
            }
            return HostCallResult(true, formatClrValue(actualReceiver, args.firstOrNull() as? String))
        }
        if (methodName == "GetType" && args.isEmpty() && actualReceiver != null) {
            val runtimeType = when (actualReceiver) {
                is ManagedObject -> actualReceiver.typeFullName
                is ManagedArray -> "${actualReceiver.elementTypeName}[]"
                is String -> "System.String"
                is Int -> "System.Int32"
                is Long -> "System.Int64"
                is Double -> "System.Double"
                is Float -> "System.Single"
                is Boolean -> "System.Boolean"
                is Char -> "System.Char"
                is XamlColor -> "System.Windows.Media.Color"
                else -> declaringType
            }
            return HostCallResult(true, ManagedObject("System.Type").apply {
                hostState["typeName"] = runtimeType
                hostState["stringValue"] = runtimeType
            })
        }
        if (methodName in setOf("DatabaseExists", "CreateDatabase", "DeleteDatabase", "SubmitChanges") &&
            (baseType == "System.Object" || baseType == "System.Data.Linq.DataContext")
        ) {
            val obj = actualReceiver as? ManagedObject
            return when (methodName) {
                "DatabaseExists" -> HostCallResult(true, boolInt(obj?.hostState?.get("dbExists") == true))
                "CreateDatabase" -> { obj?.hostState?.set("dbExists", true); HostCallResult(true, null) }
                "DeleteDatabase" -> { obj?.hostState?.set("dbExists", false); HostCallResult(true, null) }
                else -> HostCallResult(true, null)
            }
        }
        if (methodName == "MemberwiseClone" && args.isEmpty() && actualReceiver != null) {
            val cloned = when (actualReceiver) {
                is ManagedObject -> ManagedObject(actualReceiver.typeFullName, visualNode = actualReceiver.visualNode).apply {
                    fields.putAll(actualReceiver.fields)
                    hostState.putAll(actualReceiver.hostState)
                }
                is ManagedArray -> ManagedArray(actualReceiver.elementTypeName, actualReceiver.length) { null }.apply {
                    for (i in 0 until actualReceiver.length) elements[i] = actualReceiver.elements[i]
                }
                else -> actualReceiver
            }
            return HostCallResult(true, cloned)
        }
        if (baseType == "System.Object") {
            when (methodName) {
                "Equals" -> return HostCallResult(true, if (args.size == 2) boolInt(clrEquals(args[0], args[1])) else boolInt(clrEquals(actualReceiver, args.firstOrNull())))
                "ReferenceEquals" -> return HostCallResult(true, boolInt(args.getOrNull(0) === args.getOrNull(1)))
                "GetHashCode" -> return HostCallResult(true, actualReceiver?.hashCode() ?: 0)
            }
        }

        // 3. Primitives (Int32, Int64, Double, Single, Boolean, Char)
        when (baseType) {
            "System.Int32", "System.UInt32", "System.Int16", "System.UInt16", "System.Byte", "System.SByte" -> {
                when (methodName) {
                    "ToString" -> return HostCallResult(true, formatClrValue(actualReceiver, args.firstOrNull() as? String))
                    "Parse" -> return HostCallResult(true, (args.firstOrNull()?.toString()?.trim()?.toIntOrNull()) ?: throw SilverlightExecutionException("FormatException: invalid Int32"))
                    "TryParse" -> {
                        val parsed = args.firstOrNull()?.toString()?.trim()?.toIntOrNull()
                        val outSlot = args.lastOrNull() as? ManagedSlotRef
                        outSlot?.set(parsed ?: 0)
                        return HostCallResult(true, boolInt(parsed != null))
                    }
                    "Equals" -> return HostCallResult(true, boolInt(asInt(actualReceiver) == asInt(args.firstOrNull())))
                    "CompareTo" -> return HostCallResult(true, asInt(actualReceiver).compareTo(asInt(args.firstOrNull())))
                }
            }
            "System.Int64", "System.UInt64" -> {
                when (methodName) {
                    "ToString" -> return HostCallResult(true, asLong(actualReceiver).toString())
                    "Parse" -> return HostCallResult(true, args.firstOrNull()?.toString()?.trim()?.toLongOrNull() ?: 0L)
                    "TryParse" -> {
                        val parsed = args.firstOrNull()?.toString()?.trim()?.toLongOrNull()
                        (args.lastOrNull() as? ManagedSlotRef)?.set(parsed ?: 0L)
                        return HostCallResult(true, boolInt(parsed != null))
                    }
                }
            }
            "System.Double", "System.Single" -> {
                when (methodName) {
                    "ToString" -> return HostCallResult(true, formatClrValue(actualReceiver, args.firstOrNull() as? String))
                    "Parse" -> return HostCallResult(true, args.firstOrNull()?.toString()?.trim()?.toDoubleOrNull() ?: 0.0)
                    "TryParse" -> {
                        val parsed = args.firstOrNull()?.toString()?.trim()?.toDoubleOrNull()
                        (args.lastOrNull() as? ManagedSlotRef)?.set(parsed ?: 0.0)
                        return HostCallResult(true, boolInt(parsed != null))
                    }
                    "IsNaN" -> return HostCallResult(true, boolInt(asDouble(args.firstOrNull()).isNaN()))
                }
            }
            "System.Boolean" -> {
                when (methodName) {
                    "ToString" -> return HostCallResult(true, if (asBool(actualReceiver)) "True" else "False")
                    "Parse" -> return HostCallResult(true, boolInt(args.firstOrNull()?.toString()?.trim().equals("true", ignoreCase = true)))
                    "TryParse" -> {
                        val raw = args.firstOrNull()?.toString()?.trim()?.lowercase()
                        val parsed = when (raw) {
                            "true" -> true
                            "false" -> false
                            else -> null
                        }
                        (args.lastOrNull() as? ManagedSlotRef)?.set(boolInt(parsed == true))
                        return HostCallResult(true, boolInt(parsed != null))
                    }
                }
            }
            "System.Char" -> {
                fun toCh(v: Any?): Char = when (val u = unwrapSlot(v)) {
                    is Char -> u
                    is Number -> (u.toInt() and 0xffff).toChar()
                    is String -> u.firstOrNull() ?: '\u0000'
                    else -> '\u0000'
                }
                when (methodName) {
                    "ToString" -> {
                        val target = if (hasThis) actualReceiver else args.firstOrNull()
                        return HostCallResult(true, toCh(target).toString())
                    }
                    "IsDigit" -> return HostCallResult(true, boolInt(toCh(args.firstOrNull()).isDigit()))
                    "IsLetter" -> return HostCallResult(true, boolInt(toCh(args.firstOrNull()).isLetter()))
                    "IsLetterOrDigit" -> return HostCallResult(true, boolInt(toCh(args.firstOrNull()).isLetterOrDigit()))
                    "IsWhiteSpace" -> return HostCallResult(true, boolInt(toCh(args.firstOrNull()).isWhitespace()))
                    "IsUpper" -> return HostCallResult(true, boolInt(toCh(args.firstOrNull()).isUpperCase()))
                    "IsLower" -> return HostCallResult(true, boolInt(toCh(args.firstOrNull()).isLowerCase()))
                    "ToUpper", "ToUpperInvariant" -> return HostCallResult(true, toCh(args.firstOrNull()).uppercaseChar().code)
                    "ToLower", "ToLowerInvariant" -> return HostCallResult(true, toCh(args.firstOrNull()).lowercaseChar().code)
                    "Equals" -> return HostCallResult(true, boolInt(toCh(actualReceiver) == toCh(args.firstOrNull())))
                    "CompareTo" -> return HostCallResult(true, toCh(actualReceiver).compareTo(toCh(args.firstOrNull())))
                }
            }
        }

        // 4. System.String & StringBuilder
        if (baseType == "System.String") {
            return handleString(methodName, actualReceiver as? String, args, parameterTypes)
        }
        if (baseType == "System.StringComparer") {
            val ignoreCase = (actualReceiver as? ManagedObject)?.hostState?.get("ignoreCase") == true
            return when (methodName) {
                "get_OrdinalIgnoreCase", "get_InvariantCultureIgnoreCase", "get_CurrentCultureIgnoreCase" ->
                    HostCallResult(true, ManagedObject("System.StringComparer").apply { hostState["ignoreCase"] = true })
                "get_Ordinal", "get_InvariantCulture", "get_CurrentCulture" ->
                    HostCallResult(true, ManagedObject("System.StringComparer").apply { hostState["ignoreCase"] = false })
                "Compare" -> {
                    val a = unwrapSlot(args.getOrNull(0))?.toString()
                    val b = unwrapSlot(args.getOrNull(1))?.toString()
                    val cmp = when {
                        a == null && b == null -> 0
                        a == null -> -1
                        b == null -> 1
                        else -> a.compareTo(b, ignoreCase = ignoreCase)
                    }
                    HostCallResult(true, cmp)
                }
                "Equals" -> {
                    val a = unwrapSlot(args.getOrNull(0))?.toString()
                    val b = unwrapSlot(args.getOrNull(1))?.toString()
                    val eq = when {
                        a == null || b == null -> a == b
                        else -> a.equals(b, ignoreCase = ignoreCase)
                    }
                    HostCallResult(true, boolInt(eq))
                }
                "GetHashCode" -> {
                    val s = unwrapSlot(args.firstOrNull())?.toString()
                    val h = when {
                        s == null -> 0
                        ignoreCase -> s.lowercase(Locale.ROOT).hashCode()
                        else -> s.hashCode()
                    }
                    HostCallResult(true, h)
                }
                else -> HostCallResult(false)
            }
        }
        if (baseType == "System.Text.StringBuilder" && actualReceiver is ManagedObject) {
            val sb = actualReceiver.hostState.getOrPut("sb") { StringBuilder() } as StringBuilder
            val firstParamIsChar = parameterTypes?.firstOrNull()?.let {
                it.kind == org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind.CHAR || it.typeName == "System.Char"
            } == true
            fun formatSbArg(v: Any?): String {
                val u = unwrapSlot(v)
                return when {
                    u is Char -> u.toString()
                    firstParamIsChar && u is Number -> (u.toInt() and 0xffff).toChar().toString()
                    else -> formatClrValue(u, null)
                }
            }
            return when (methodName) {
                "Append" -> {
                    if (args.size >= 3 && args[0] is ManagedArray) {
                        val arr = args[0] as ManagedArray
                        val start = asInt(args[1]).coerceAtLeast(0)
                        val count = asInt(args[2]).coerceIn(0, (arr.length - start).coerceAtLeast(0))
                        for (i in 0 until count) sb.append((asInt(arr.elements[start + i]) and 0xffff).toChar())
                    } else if (args.size == 2 && firstParamIsChar) {
                        val ch = (asInt(args[0]) and 0xffff).toChar()
                        val repeatCount = asInt(args[1]).coerceIn(0, 100_000)
                        repeat(repeatCount) { sb.append(ch) }
                    } else {
                        sb.append(formatSbArg(args.firstOrNull()))
                    }
                    HostCallResult(true, actualReceiver)
                }
                "AppendLine" -> {
                    if (args.isNotEmpty()) sb.append(formatSbArg(args[0]))
                    sb.append('\n')
                    HostCallResult(true, actualReceiver)
                }
                "Remove" -> {
                    val start = asInt(args.getOrNull(0)).coerceIn(0, sb.length)
                    val len = asInt(args.getOrNull(1)).coerceIn(0, sb.length - start)
                    sb.delete(start, start + len)
                    HostCallResult(true, actualReceiver)
                }
                "Clear" -> {
                    sb.clear()
                    HostCallResult(true, actualReceiver)
                }
                "get_Length" -> HostCallResult(true, sb.length)
                "set_Length" -> {
                    val newLen = asInt(args.firstOrNull()).coerceAtLeast(0)
                    sb.setLength(newLen)
                    HostCallResult(true, null)
                }
                "ToString" -> {
                    val out = if (args.size >= 2) {
                        val start = asInt(args[0]).coerceIn(0, sb.length)
                        val len = asInt(args[1]).coerceIn(0, sb.length - start)
                        sb.substring(start, start + len)
                    } else {
                        sb.toString()
                    }
                    HostCallResult(true, out)
                }
                else -> HostCallResult(true, if (returnsValue) actualReceiver else null)
            }
        }

        // 5. System.Globalization.CultureInfo, Math, Convert, Environment, Nullable, Guid, DateTime
        when (baseType) {
            "System.Globalization.CultureInfo" -> return HostCallResult(true, invariantCultureObject)
            "System.Math" -> return handleMath(methodName, args)
            "System.Convert" -> return if (methodName == "ToInt16") managedToInt16(args, parameterTypes) else handleConvert(methodName, args)
            "System.Enum" -> {
                if (methodName == "Parse" && !hasThis) return parseGuestEnum(assemblySet, args, parameterTypes)
                if (methodName == "TryParse" && !hasThis && args.size in 2..3) {
                    val outSlot = args.last() as? ManagedSlotRef
                    val typeName = GenericCallContext.typeArguments?.firstOrNull()?.typeName
                    if (outSlot != null && typeName != null) {
                        val typeObj = ManagedObject("System.Type").apply { hostState["stringValue"] = typeName }
                        val parseArgs = if (args.size == 3) listOf(typeObj, unwrapSlot(args[0]), unwrapSlot(args[1]))
                        else listOf(typeObj, unwrapSlot(args[0]))
                        val parsed = runCatching { parseGuestEnum(assemblySet, parseArgs, null) }.getOrNull()
                        val box = (parsed?.takeIf { it.handled }?.returnValue as? ManagedObject)?.hostState?.get("guestEnum") as? GuestEnumBox
                        return if (box != null) {
                            outSlot.set(box.value.toInt())
                            HostCallResult(true, 1)
                        } else {
                            outSlot.set(0)
                            HostCallResult(true, 0)
                        }
                    }
                }
            }
            "System.Buffer" -> if (methodName == "BlockCopy" && args.size == 5) {
                val src = unwrapSlot(args[0]) as? ManagedArray ?: managedFault("System.ArgumentNullException")
                val dst = unwrapSlot(args[2]) as? ManagedArray ?: managedFault("System.ArgumentNullException")
                val srcOff = asInt(args[1]); val dstOff = asInt(args[3]); val count = asInt(args[4])
                if (srcOff < 0 || dstOff < 0 || count < 0) managedFault("System.ArgumentOutOfRangeException")
                val ss = blockElementSize(src.elementTypeName); val ds = blockElementSize(dst.elementTypeName)
                if (srcOff + count > src.length * ss || dstOff + count > dst.length * ds) managedFault("System.ArgumentException")
                val bytes = java.nio.ByteBuffer.allocate(src.length * ss).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                for (e in src.elements) blockPut(bytes, src.elementTypeName, ss, e)
                val raw = bytes.array()
                val dbuf = java.nio.ByteBuffer.allocate(dst.length * ds).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                for (e in dst.elements) blockPut(dbuf, dst.elementTypeName, ds, e)
                val draw = dbuf.array()
                System.arraycopy(raw, srcOff, draw, dstOff, count)
                val rd = java.nio.ByteBuffer.wrap(draw).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until dst.length) dst.elements[i] = blockGet(rd, dst.elementTypeName, ds)
                return HostCallResult(true, null)
            }
            "System.Version" -> {
                fun extractVersion(v: Any?): GuestVersion? =
                    (unwrapSlot(v) as? ManagedObject)?.hostState?.get("version") as? GuestVersion
                fun compareVersions(a: GuestVersion?, b: GuestVersion?): Int {
                    if (a == null && b == null) return 0
                    if (a == null) return -1
                    if (b == null) return 1
                    if (a.major != b.major) return a.major.compareTo(b.major)
                    if (a.minor != b.minor) return a.minor.compareTo(b.minor)
                    if (a.build != b.build) return a.build.compareTo(b.build)
                    return a.revision.compareTo(b.revision)
                }
                if (!hasThis) {
                    when (methodName) {
                        "Parse" -> if (args.size == 1) {
                            return HostCallResult(true, versionObject(GuestVersion.parse(args[0])))
                        }
                        "op_Equality" -> if (args.size == 2) {
                            return HostCallResult(true, boolInt(compareVersions(extractVersion(args[0]), extractVersion(args[1])) == 0))
                        }
                        "op_Inequality" -> if (args.size == 2) {
                            return HostCallResult(true, boolInt(compareVersions(extractVersion(args[0]), extractVersion(args[1])) != 0))
                        }
                        "op_LessThan" -> if (args.size == 2) {
                            return HostCallResult(true, boolInt(compareVersions(extractVersion(args[0]), extractVersion(args[1])) < 0))
                        }
                        "op_LessThanOrEqual" -> if (args.size == 2) {
                            return HostCallResult(true, boolInt(compareVersions(extractVersion(args[0]), extractVersion(args[1])) <= 0))
                        }
                        "op_GreaterThan" -> if (args.size == 2) {
                            return HostCallResult(true, boolInt(compareVersions(extractVersion(args[0]), extractVersion(args[1])) > 0))
                        }
                        "op_GreaterThanOrEqual" -> if (args.size == 2) {
                            return HostCallResult(true, boolInt(compareVersions(extractVersion(args[0]), extractVersion(args[1])) >= 0))
                        }
                    }
                }
                val version = extractVersion(actualReceiver)
                if (hasThis && version != null) {
                    when (methodName) {
                        "get_Major" -> if (args.isEmpty()) return HostCallResult(true, version.major)
                        "get_Minor" -> if (args.isEmpty()) return HostCallResult(true, version.minor)
                        "get_Build" -> if (args.isEmpty()) return HostCallResult(true, version.build)
                        "get_Revision" -> if (args.isEmpty()) return HostCallResult(true, version.revision)
                        "ToString" -> if (args.isEmpty()) return HostCallResult(true, version.toString())
                        "CompareTo" -> if (args.size == 1) return HostCallResult(true, compareVersions(version, extractVersion(args[0])))
                        "Equals" -> if (args.size == 1) return HostCallResult(true, boolInt(compareVersions(version, extractVersion(args[0])) == 0))
                        "GetHashCode" -> if (args.isEmpty()) return HostCallResult(true, version.hashCode())
                    }
                }
                return HostCallResult(false)
            }
            "System.OperatingSystem" -> if (methodName == "get_Version" && hasThis && args.isEmpty()) {
                val version = (actualReceiver as? ManagedObject)?.hostState?.get("version") as? GuestVersion
                if (version != null) return HostCallResult(true, versionObject(version))
                return HostCallResult(false)
            }
            "System.Environment" -> when (methodName) {
                "get_OSVersion" -> {
                    val profile = virtualOs?.hardware?.osVersion ?: return HostCallResult(false)
                    return HostCallResult(true, ManagedObject("System.OperatingSystem").apply {
                        hostState["version"] = GuestVersion.parse(profile)
                    })
                }
                "get_NewLine" -> return HostCallResult(true, "\n")
                "get_TickCount" -> return HostCallResult(true, (System.currentTimeMillis() and 0x7fffffffL).toInt())
            }
            "System.IDisposable" -> if (methodName == "Dispose") {
                return HostCallResult(true, null)
            }
            "System.Diagnostics.Debugger" -> when (methodName) {
                "get_IsAttached" -> return HostCallResult(true, 0)
                "Break" -> return HostCallResult(true, null)
            }
            "System.Windows.Markup.XmlLanguage" -> when (methodName) {
                "GetLanguage" -> return HostCallResult(
                    true,
                    ManagedObject("System.Windows.Markup.XmlLanguage").apply { hostState["stringValue"] = "en-US" },
                )
                "get_LanguageName" -> return HostCallResult(true, "en-US")
            }
            "System.Guid" -> if (methodName == "NewGuid") {
                return HostCallResult(true, ManagedObject("System.Guid").apply { hostState["stringValue"] = java.util.UUID.randomUUID().toString() })
            }
            "System.DateTime" -> when (methodName) {
                "get_Now", "get_UtcNow" -> return HostCallResult(true, ManagedObject("System.DateTime").apply { hostState["ticks"] = System.currentTimeMillis(); hostState["stringValue"] = java.time.Instant.now().toString() })
                "ToString" -> return HostCallResult(true, (actualReceiver as? ManagedObject)?.hostState?.get("stringValue") ?: "")
            }
            "System.Nullable" -> when (methodName) {
                "get_HasValue" -> return HostCallResult(true, boolInt(actualReceiver != null))
                "get_Value", "GetValueOrDefault" -> return HostCallResult(true, actualReceiver ?: 0)
            }
            "System.Uri" -> {
                if (!hasThis) {
                    fun uriStr(v: Any?): String? {
                        val u = unwrapSlot(v) ?: return null
                        return (u as? ManagedObject)?.hostState?.get("uri")?.toString()
                            ?: (u as? ManagedObject)?.hostState?.get("stringValue")?.toString()
                            ?: u.toString()
                    }
                    return when (methodName) {
                        "op_Equality" -> HostCallResult(true, boolInt(uriStr(args.getOrNull(0)) == uriStr(args.getOrNull(1))))
                        "op_Inequality" -> HostCallResult(true, boolInt(uriStr(args.getOrNull(0)) != uriStr(args.getOrNull(1))))
                        "EscapeDataString" -> {
                            val raw = args.firstOrNull()?.toString() ?: ""
                            // RFC 3986 percent-encoding (spaces as %20, not '+')
                            val encoded = URLEncoder.encode(raw, StandardCharsets.UTF_8.name())
                                .replace("+", "%20")
                                .replace("%7E", "~")
                            HostCallResult(true, encoded)
                        }
                        "EscapeUriString" -> {
                            val raw = args.firstOrNull()?.toString() ?: ""
                            HostCallResult(true, raw.replace(" ", "%20"))
                        }
                        "UnescapeDataString" -> {
                            val raw = args.firstOrNull()?.toString() ?: ""
                            val decoded = runCatching {
                                URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8.name())
                            }.getOrDefault(raw)
                            HostCallResult(true, decoded)
                        }
                        "TryCreate" -> {
                            val raw = args.getOrNull(0)?.toString()?.trim()
                            val kind = if (args.size >= 3) asInt(args[1]) else 0 // 0=RelOrAbs, 1=Abs, 2=Rel
                            val outSlot = args.lastOrNull() as? ManagedSlotRef
                            if (raw.isNullOrEmpty()) {
                                outSlot?.set(null)
                                return HostCallResult(true, 0)
                            }
                            val parsed = runCatching { URI(raw.replace(" ", "%20")) }.getOrNull()
                            val isAbs = parsed?.isAbsolute == true && !parsed.scheme.isNullOrBlank()
                            val ok = when (kind) {
                                1 -> isAbs
                                2 -> !isAbs
                                else -> parsed != null || raw.startsWith("/")
                            }
                            if (ok) {
                                outSlot?.set(ManagedObject("System.Uri").apply {
                                    hostState["uri"] = raw
                                    hostState["stringValue"] = raw
                                })
                            } else {
                                outSlot?.set(null)
                            }
                            HostCallResult(true, boolInt(ok))
                        }
                        else -> HostCallResult(false)
                    }
                }
                val uriStr = (actualReceiver as? ManagedObject)?.hostState?.get("uri")?.toString() ?: actualReceiver?.toString() ?: ""
                val parsed = runCatching { URI(uriStr.replace(" ", "%20")) }.getOrNull()
                return when (methodName) {
                    "get_OriginalString", "ToString", "get_AbsoluteUri" -> HostCallResult(true, uriStr)
                    "get_AbsolutePath", "get_LocalPath" -> HostCallResult(true, parsed?.path ?: uriStr.substringBefore('?'))
                    "get_Scheme" -> HostCallResult(true, parsed?.scheme.orEmpty())
                    "get_Host", "get_DnsSafeHost" -> HostCallResult(true, parsed?.host.orEmpty())
                    "get_Port" -> HostCallResult(true, parsed?.port?.takeIf { it > 0 } ?: -1)
                    "get_Query" -> HostCallResult(true, parsed?.rawQuery?.let { "?$it" }.orEmpty())
                    "get_IsAbsoluteUri" -> HostCallResult(true, boolInt(parsed?.isAbsolute == true))
                    else -> HostCallResult(true, if (returnsValue) uriStr else null)
                }
            }
            "System.Resources.ResourceManager" -> {
                if (methodName == "GetString") {
                    val key = args.firstOrNull()?.toString()?.lowercase() ?: ""
                    return HostCallResult(true, assemblySet.localizedStrings[key] ?: key)
                }
            }
            "System.Runtime.CompilerServices.RuntimeHelpers" -> {
                when (methodName) {
                    "InitializeArray" -> {
                        val arr = args.getOrNull(0) as? ManagedArray
                        val fieldHandle = args.getOrNull(1) as? ManagedObject
                        if (arr != null && fieldHandle != null) {
                            initializeArrayFromFieldRva(arr, fieldHandle)
                        }
                        return HostCallResult(true, null)
                    }
                    "GetHashCode" -> return HostCallResult(true, System.identityHashCode(args.firstOrNull()))
                }
            }
        }

        // 6. Collections: List<T>, ObservableCollection<T>, Dictionary<K, V>, IDictionary
        if (baseType == "System.Collections.Generic.List" ||
            baseType == "System.Collections.Generic.IList" ||
            baseType == "System.Collections.Generic.ICollection" ||
            baseType == "System.Collections.IList" ||
            baseType == "System.Collections.ICollection" ||
            isListBackedCollection(baseType)
        ) {
            if (actualReceiver == null) {
                return when (methodName) {
                    "get_Item" -> HostCallResult(true, 0)
                    "get_Count" -> HostCallResult(true, 0)
                    "Contains" -> HostCallResult(true, 0)
                    else -> HostCallResult(true, if (returnsValue) null else null)
                }
            }
            if (actualReceiver is ManagedArray) {
                return when (methodName) {
                    "get_Item" -> HostCallResult(true, actualReceiver.elements.getOrNull(asInt(args.firstOrNull())))
                    "get_Count" -> HostCallResult(true, actualReceiver.length)
                    "GetEnumerator" -> HostCallResult(true, ManagedEnumerator(actualReceiver.elements.toList()))
                    else -> HostCallResult(false)
                }
            }
            if (actualReceiver is ManagedObject) {
                @Suppress("UNCHECKED_CAST")
                val list = actualReceiver.hostState.getOrPut("list") { ArrayList<Any?>() } as MutableList<Any?>
                return when (methodName) {
                    "Add" -> {
                        list.add(copyIfGuestStruct(unwrapSlot(args.firstOrNull())))
                        notifyCollectionMutated(actualReceiver)
                        HostCallResult(true, null)
                    }
                    "Insert" -> {
                        val idx = asInt(args.getOrNull(0)).coerceIn(0, list.size)
                        list.add(idx, copyIfGuestStruct(unwrapSlot(args.getOrNull(1))))
                        notifyCollectionMutated(actualReceiver)
                        HostCallResult(true, null)
                    }
                    "Remove" -> {
                        val removed = list.remove(unwrapSlot(args.firstOrNull()))
                        if (removed) notifyCollectionMutated(actualReceiver)
                        HostCallResult(true, boolInt(removed))
                    }
                    "RemoveAt" -> {
                        val idx = asInt(args.firstOrNull())
                        if (idx in list.indices) {
                            list.removeAt(idx)
                            notifyCollectionMutated(actualReceiver)
                        }
                        HostCallResult(true, null)
                    }
                    "Clear" -> {
                        if (list.isNotEmpty()) {
                            list.clear()
                            notifyCollectionMutated(actualReceiver)
                        }
                        HostCallResult(true, null)
                    }
                    "Contains" -> HostCallResult(true, boolInt(list.contains(unwrapSlot(args.firstOrNull()))))
                    "IndexOf" -> HostCallResult(true, list.indexOf(unwrapSlot(args.firstOrNull())))
                    "get_Count" -> HostCallResult(true, list.size)
                    "get_Item" -> HostCallResult(true, list[asInt(args.firstOrNull())])
                    "set_Item" -> {
                        val idx = asInt(args[0])
                        if (idx in list.indices) {
                            list[idx] = copyIfGuestStruct(unwrapSlot(args[1]))
                            notifyCollectionMutated(actualReceiver)
                        }
                        HostCallResult(true, null)
                    }
                    "add_CollectionChanged" -> {
                        val del = args.firstOrNull() as? ManagedDelegate
                        if (del != null) {
                            @Suppress("UNCHECKED_CAST")
                            val subs = actualReceiver.hostState.getOrPut("collectionChanged") {
                                ArrayList<ManagedDelegate>()
                            } as MutableList<ManagedDelegate>
                            subs += del
                        }
                        HostCallResult(true, null)
                    }
                    "remove_CollectionChanged" -> {
                        val del = args.firstOrNull() as? ManagedDelegate
                        @Suppress("UNCHECKED_CAST")
                        (actualReceiver.hostState["collectionChanged"] as? MutableList<ManagedDelegate>)?.remove(del)
                        HostCallResult(true, null)
                    }
                    "ToArray" -> {
                        val arr = ManagedArray("System.Object", list.size) { null }
                        list.forEachIndexed { idx, v -> arr.elements[idx] = v }
                        HostCallResult(true, arr)
                    }
                    "GetEnumerator" -> HostCallResult(true, ManagedEnumerator(list.toList()))
                    else -> HostCallResult(true, if (returnsValue) 0 else null)
                }
            }
        }

        if (baseType == "System.Collections.Generic.KeyValuePair") {
            val kv = actualReceiver as? ManagedObject
            return when (methodName) {
                "get_Key" -> HostCallResult(true, kv?.hostState?.get("key"))
                "get_Value" -> HostCallResult(true, kv?.hostState?.get("value"))
                "ToString" -> HostCallResult(true, "[${kv?.hostState?.get("key")}, ${kv?.hostState?.get("value")}]")
                else -> HostCallResult(false)
            }
        }

        if (baseType == "System.Collections.Generic.Dictionary" ||
            baseType == "System.Collections.Generic.IDictionary" ||
            baseType == "System.Collections.IDictionary" ||
            baseType == "System.Collections.Hashtable"
        ) {
            if (actualReceiver == null) {
                return when (methodName) {
                    "get_Count", "ContainsKey", "Remove", "TryGetValue" -> HostCallResult(true, 0)
                    "get_Keys", "get_Values" -> HostCallResult(
                        true,
                        ManagedObject("System.Collections.Generic.List").apply { hostState["list"] = ArrayList<Any?>() },
                    )
                    "GetEnumerator" -> HostCallResult(true, ManagedEnumerator(emptyList()))
                    else -> HostCallResult(true, if (returnsValue) null else null)
                }
            }
            if (actualReceiver === queryStringDictObject) {
                val qs = navigationService.current?.queryString.orEmpty()
                val key = args.firstOrNull()?.toString() ?: ""
                return when (methodName) {
                    "ContainsKey" -> HostCallResult(true, boolInt(qs.containsKey(key)))
                    "get_Item" -> HostCallResult(true, qs[key] ?: "")
                    "get_Count" -> HostCallResult(true, qs.size)
                    "get_Keys" -> HostCallResult(
                        true,
                        ManagedObject("System.Collections.Generic.List").apply { hostState["list"] = ArrayList<Any?>(qs.keys) },
                    )
                    "get_Values" -> HostCallResult(
                        true,
                        ManagedObject("System.Collections.Generic.List").apply { hostState["list"] = ArrayList<Any?>(qs.values) },
                    )
                    "GetEnumerator" -> HostCallResult(
                        true,
                        ManagedEnumerator(
                            qs.entries.map { (k, v) ->
                                ManagedObject("System.Collections.Generic.KeyValuePair").apply {
                                    hostState["key"] = k
                                    hostState["value"] = v
                                }
                            },
                        ),
                    )
                    "TryGetValue" -> {
                        val hit = qs.containsKey(key)
                        (args.lastOrNull() as? ManagedSlotRef)?.set(qs[key] ?: "")
                        HostCallResult(true, boolInt(hit))
                    }
                    else -> HostCallResult(true, if (returnsValue) null else null)
                }
            }
            if (actualReceiver is ManagedObject) {
                @Suppress("UNCHECKED_CAST")
                val map = actualReceiver.hostState.getOrPut("map") {
                    actualReceiver.hostState["dict"] as? MutableMap<Any?, Any?> ?: LinkedHashMap<Any?, Any?>()
                } as MutableMap<Any?, Any?>
                val ignoreCase = actualReceiver.hostState["ignoreCase"] == true
                @Suppress("UNCHECKED_CAST")
                val origKeys = if (ignoreCase) {
                    actualReceiver.hostState.getOrPut("originalKeys") { LinkedHashMap<String, Any?>() } as MutableMap<String, Any?>
                } else null
                fun normKey(k: Any?): Any? {
                    val u = unwrapSlot(k)
                    return if (ignoreCase && u is String) u.lowercase(Locale.ROOT) else u
                }
                return when (methodName) {
                    "Add", "set_Item" -> {
                        val rawK = unwrapSlot(args.getOrNull(0))
                        val nk = normKey(rawK)
                        if (origKeys != null && nk is String) origKeys.putIfAbsent(nk, rawK)
                        map[nk] = unwrapSlot(args.getOrNull(1))
                        HostCallResult(true, null)
                    }
                    "get_Item" -> HostCallResult(true, map[normKey(args.firstOrNull())])
                    "ContainsKey" -> HostCallResult(true, boolInt(map.containsKey(normKey(args.firstOrNull()))))
                    "Remove" -> {
                        val nk = normKey(args.firstOrNull())
                        if (origKeys != null && nk is String) origKeys.remove(nk)
                        HostCallResult(true, boolInt(map.remove(nk) != null))
                    }
                    "Clear" -> {
                        map.clear()
                        origKeys?.clear()
                        HostCallResult(true, null)
                    }
                    "get_Count" -> HostCallResult(true, map.size)
                    "get_Keys" -> {
                        val keys = map.keys.map { k -> if (origKeys != null && k is String) (origKeys[k] ?: k) else k }
                        HostCallResult(true, ManagedObject("System.Collections.Generic.List").apply {
                            hostState["list"] = ArrayList(keys)
                        })
                    }
                    "get_Values" -> {
                        HostCallResult(true, ManagedObject("System.Collections.Generic.List").apply {
                            hostState["list"] = ArrayList(map.values)
                        })
                    }
                    "GetEnumerator" -> {
                        val kvPairs = map.entries.map { (k, v) ->
                            val displayKey = if (origKeys != null && k is String) (origKeys[k] ?: k) else k
                            ManagedObject("System.Collections.Generic.KeyValuePair").apply {
                                hostState["key"] = displayKey
                                hostState["value"] = v
                            }
                        }
                        HostCallResult(true, ManagedEnumerator(kvPairs))
                    }
                    "TryGetValue" -> {
                        val key = normKey(args.firstOrNull())
                        val hit = map.containsKey(key)
                        (args.lastOrNull() as? ManagedSlotRef)?.set(map[key])
                        HostCallResult(true, boolInt(hit))
                    }
                    else -> HostCallResult(true, if (returnsValue) 0 else null)
                }
            }
        }

        // 6b. IEnumerator / IEnumerable cursors used by guest `foreach` loops
        // Also covers value-type enumerators such as List<T>.Enumerator, which foreach calls by their own type name.
        if (actualReceiver is ManagedEnumerator ||
            baseType == "System.Collections.IEnumerator" ||
            baseType == "System.Collections.Generic.IEnumerator"
        ) {
            val cursor = actualReceiver as? ManagedEnumerator
                ?: return HostCallResult(true, if (returnsValue) null else null)
            return when (methodName) {
                "MoveNext" -> HostCallResult(true, boolInt(cursor.moveNext()))
                "get_Current" -> HostCallResult(true, cursor.current)
                "Reset" -> { cursor.reset(); HostCallResult(true, null) }
                "Dispose" -> HostCallResult(true, null)
                else -> HostCallResult(false)
            }
        }
        if (methodName == "GetEnumerator") {
            val values = when (val source = unwrapClrBox(actualReceiver)) {
                is ManagedArray -> source.elements.toList()
                is ManagedEnumerator -> source.values
                is ManagedObject -> when (val map = source.hostState["map"]) {
                    is Map<*, *> -> {
                        @Suppress("UNCHECKED_CAST")
                        val origKeys = source.hostState["originalKeys"] as? Map<String, Any?>
                        map.entries.map { (k, v) ->
                            val displayKey = if (origKeys != null && k is String) (origKeys[k] ?: k) else k
                            ManagedObject("System.Collections.Generic.KeyValuePair").apply {
                                hostState["key"] = displayKey
                                hostState["value"] = v
                            }
                        }
                    }
                    else -> source.hostState["list"] as? List<*> ?: emptyList()
                }
                is Map<*, *> -> source.keys.toList()
                is List<*> -> source.toList()
                is String -> source.toList()
                else -> emptyList()
            }
            return HostCallResult(true, ManagedEnumerator(values))
        }

        // 7. IsolatedStorageSettings & IsolatedStorageFile
        if (baseType == "System.IO.IsolatedStorage.IsolatedStorageSettings") {
            return when (methodName) {
                "get_ApplicationSettings" -> HostCallResult(true, appSettingsObject)
                "Contains" -> HostCallResult(true, boolInt(isolatedStorage.containsSetting(args.firstOrNull()?.toString() ?: "")))
                "get_Item" -> HostCallResult(true, isolatedStorage.getSetting(args.firstOrNull()?.toString() ?: ""))
                "set_Item" -> {
                    isolatedStorage.setSetting(args.getOrNull(0)?.toString() ?: "", unwrapClrBox(args.getOrNull(1)))
                    isolatedStorage.saveSettings()
                    HostCallResult(true, null)
                }
                "Add" -> {
                    isolatedStorage.setSetting(args.getOrNull(0)?.toString() ?: "", unwrapClrBox(args.getOrNull(1)))
                    isolatedStorage.saveSettings()
                    HostCallResult(true, null)
                }
                "Remove" -> {
                    val removed = isolatedStorage.removeSetting(args.firstOrNull()?.toString() ?: "")
                    isolatedStorage.saveSettings()
                    HostCallResult(true, boolInt(removed))
                }
                "Clear" -> {
                    isolatedStorage.clearSettings()
                    isolatedStorage.saveSettings()
                    HostCallResult(true, null)
                }
                "TryGetValue" -> {
                    val key = args.firstOrNull()?.toString() ?: ""
                    val exists = isolatedStorage.containsSetting(key)
                    // A missing key leaves `out T` as default(T): null for classes, but a zeroed struct / 0 for value
                    // types. Returning null for a struct made guests fault on the first field write (NullReference).
                    val missingDefault = GenericCallContext.typeArguments?.firstOrNull()
                        ?.let { CliAssemblySet.defaultValueFor(it) }
                    (args.lastOrNull() as? ManagedSlotRef)?.set(if (exists) isolatedStorage.getSetting(key) else missingDefault)
                    HostCallResult(true, boolInt(exists))
                }
                "Save" -> {
                    isolatedStorage.saveSettings()
                    HostCallResult(true, null)
                }
                "get_Count" -> HostCallResult(true, isolatedStorage.settingsCount)
                else -> HostCallResult(true, if (returnsValue) null else null)
            }
        }

        if (baseType == "System.IO.IsolatedStorage.IsolatedStorageFile") {
            return when (methodName) {
                "GetUserStoreForApplication" -> HostCallResult(true, isoFileObject)
                "FileExists" -> HostCallResult(true, boolInt(isolatedStorage.fileExists(args.firstOrNull()?.toString() ?: "")))
                "DirectoryExists" -> HostCallResult(true, boolInt(isolatedStorage.directoryExists(args.firstOrNull()?.toString() ?: "")))
                "CreateDirectory" -> { isolatedStorage.createDirectory(args.firstOrNull()?.toString() ?: ""); HostCallResult(true, null) }
                "DeleteFile" -> { isolatedStorage.deleteFile(args.firstOrNull()?.toString() ?: ""); HostCallResult(true, null) }
                "Dispose" -> HostCallResult(true, null)
                else -> HostCallResult(true, if (returnsValue) null else null)
            }
        }

        if (baseType == "System.IO.File") {
            return when (methodName) {
                "Exists" -> HostCallResult(true, boolInt(isolatedStorage.fileExists(args.firstOrNull()?.toString() ?: "")))
                "WriteAllText" -> {
                    val p = args.getOrNull(0)?.toString() ?: ""
                    val content = args.getOrNull(1)?.toString() ?: ""
                    isolatedStorage.writeFile(p, content.toByteArray(StandardCharsets.UTF_8))
                    HostCallResult(true, null)
                }
                "ReadAllText" -> {
                    val p = args.firstOrNull()?.toString() ?: ""
                    HostCallResult(true, String(isolatedStorage.readFile(p), StandardCharsets.UTF_8))
                }
                else -> HostCallResult(true, if (returnsValue) null else null)
            }
        }

        // 8. Application, Deployment, Dispatcher, ResourceDictionary, NavigationService, MessageBox, SystemTray
        when (baseType) {
            "System.Windows.Application" -> {
                return when (methodName) {
                    "get_Current" -> HostCallResult(true, applicationObject)
                    "get_Resources" -> HostCallResult(true, appResourcesWrapper)
                    "get_RootVisual" -> HostCallResult(true, applicationObject.hostState["rootVisual"])
                    "set_RootVisual" -> { applicationObject.hostState["rootVisual"] = args.firstOrNull(); HostCallResult(true, null) }
                    "get_Host" -> HostCallResult(true, ManagedObject("System.Windows.Interop.SilverlightHost"))
                    "add_UnhandledException", "remove_UnhandledException" -> HostCallResult(true, null)
                    "LoadComponent" -> {
                        val comp = args.getOrNull(0) as? ManagedObject
                        val uriArg = args.getOrNull(1)
                        val uriStr = (uriArg as? ManagedObject)?.hostState?.get("uri")?.toString() ?: uriArg?.toString() ?: ""
                        if (comp != null && uriStr.isNotBlank()) {
                            loadComponentHandler(comp, uriStr)
                        }
                        HostCallResult(true, null)
                    }
                    else -> HostCallResult(true, if (returnsValue) null else null)
                }
            }
            "System.Windows.ApplicationUnhandledExceptionEventArgs" -> {
                val obj = actualReceiver as? ManagedObject
                return when (methodName) {
                    "get_Handled" -> HostCallResult(true, boolInt(obj?.hostState?.get("handled") == true))
                    "set_Handled" -> { obj?.hostState?.set("handled", asBool(args.firstOrNull())); HostCallResult(true, null) }
                    "get_ExceptionObject" -> HostCallResult(true, obj?.hostState?.get("exception"))
                    else -> HostCallResult(true, null)
                }
            }
            "System.Windows.Deployment" -> {
                return when (methodName) {
                    "get_Current" -> HostCallResult(true, deploymentObject)
                    "get_Dispatcher" -> HostCallResult(true, dispatcherObject)
                    else -> HostCallResult(true, null)
                }
            }
            "System.Windows.Threading.Dispatcher" -> {
                return when (methodName) {
                    "CheckAccess" -> HostCallResult(true, boolInt(dispatcher.checkAccess()))
                    "BeginInvoke" -> {
                        val del = args.firstOrNull() as? ManagedDelegate
                        val invokeArgs = (args.getOrNull(1) as? ManagedArray)?.elements?.toList().orEmpty()
                        if (del != null) {
                            dispatcher.beginInvoke { invokeDelegateCallback(del, invokeArgs) }
                        }
                        HostCallResult(true, ManagedObject("System.Windows.Threading.DispatcherOperation"))
                    }
                    else -> HostCallResult(true, null)
                }
            }
            "System.Windows.ResourceDictionary" -> {
                return when (methodName) {
                    "get_Item" -> HostCallResult(true, appResources[args.firstOrNull()?.toString() ?: ""])
                    "set_Item", "Add" -> {
                        val k = args.getOrNull(0)?.toString() ?: ""
                        appResources[k] = args.getOrNull(1)
                        HostCallResult(true, null)
                    }
                    "Contains" -> HostCallResult(true, boolInt(appResources.contains(args.firstOrNull()?.toString() ?: "")))
                    else -> HostCallResult(true, null)
                }
            }
            "System.Windows.Navigation.NavigationService" -> {
                return when (methodName) {
                    "Navigate" -> {
                        val uriObj = args.firstOrNull()
                        val uriStr = (uriObj as? ManagedObject)?.hostState?.get("uri")?.toString() ?: uriObj?.toString() ?: ""
                        HostCallResult(true, boolInt(navigationService.navigate(uriStr)))
                    }
                    "get_CanGoBack" -> HostCallResult(true, boolInt(navigationService.canGoBack))
                    "GoBack" -> { navigationService.goBack(); HostCallResult(true, null) }
                    "RemoveBackEntry" -> {
                        val removed = navigationService.removeBackEntry()
                        val journal = removed?.let {
                            ManagedObject("System.Windows.Navigation.JournalEntry").apply {
                                hostState["source"] = ManagedObject("System.Uri").apply {
                                    hostState["uri"] = it.sourceUri
                                    hostState["stringValue"] = it.sourceUri
                                }
                            }
                        }
                        HostCallResult(true, journal)
                    }
                    "get_CurrentSource" -> {
                        val cur = navigationService.currentSource
                        val uriObj = if (cur != null) ManagedObject("System.Uri").apply { hostState["uri"] = cur; hostState["stringValue"] = cur } else null
                        HostCallResult(true, uriObj)
                    }
                    else -> HostCallResult(true, if (returnsValue) 0 else null)
                }
            }
            "System.Windows.Navigation.NavigationContext" -> {
                if (methodName == "get_QueryString") {
                    return HostCallResult(true, queryStringDictObject)
                }
            }
            "System.Windows.Navigation.NavigationEventArgs" -> {
                when (methodName) {
                    "get_Uri" -> return HostCallResult(true, (actualReceiver as? ManagedObject)?.hostState?.get("uriObj"))
                    "get_Content" -> return HostCallResult(true, (actualReceiver as? ManagedObject)?.hostState?.get("content"))
                    "get_NavigationMode" -> return HostCallResult(
                        true,
                        (actualReceiver as? ManagedObject)?.hostState?.get("navigationMode") as? Int
                            ?: navigationService.lastNavigationMode,
                    )
                }
            }
            "System.Windows.Input.KeyEventArgs" -> {
                val obj = actualReceiver as? ManagedObject
                return when (methodName) {
                    "get_Key" -> HostCallResult(true, obj?.hostState?.get("key") as? Int ?: 0)
                    "get_PlatformKeyCode" -> HostCallResult(true, obj?.hostState?.get("platformKeyCode") as? Int ?: 0)
                    "get_Handled" -> HostCallResult(true, boolInt(obj?.hostState?.get("handled") == true))
                    "set_Handled" -> { obj?.hostState?.set("handled", asBool(args.firstOrNull())); HostCallResult(true, null) }
                    else -> HostCallResult(true, null)
                }
            }
            "System.Windows.Input.GestureEventArgs" -> {
                val obj = actualReceiver as? ManagedObject
                return when (methodName) {
                    "get_Handled" -> HostCallResult(true, boolInt(obj?.hostState?.get("handled") == true))
                    "set_Handled" -> { obj?.hostState?.set("handled", asBool(args.firstOrNull())); HostCallResult(true, null) }
                    else -> HostCallResult(true, null)
                }
            }
            "System.ComponentModel.CancelEventArgs" -> {
                when (methodName) {
                    "get_Cancel" -> return HostCallResult(true, boolInt((actualReceiver as? ManagedObject)?.hostState?.get("cancel") == true))
                    "set_Cancel" -> {
                        (actualReceiver as? ManagedObject)?.hostState?.set("cancel", asBool(args.firstOrNull()))
                        return HostCallResult(true, null)
                    }
                }
            }
            "System.Windows.MessageBox" -> {
                if (methodName == "Show") {
                    val body = args.getOrNull(0)?.toString() ?: ""
                    val title = args.getOrNull(1)?.toString()
                    showMessageBoxHandler(title, body)
                    return HostCallResult(true, 1) // MessageBoxResult.OK
                }
            }
            "System.Windows.Media.SolidColorBrush" -> {
                return when (methodName) {
                    "get_Color" -> {
                        val color = when (actualReceiver) {
                            is XamlColor -> actualReceiver
                            is ManagedObject -> (actualReceiver.hostState["color"] as? XamlColor) ?: XamlColor.Transparent
                            else -> XamlColor.Transparent
                        }
                        HostCallResult(true, color)
                    }
                    "set_Color" -> {
                        val color = extractBrushColor(unwrapSlot(args.firstOrNull())) ?: XamlColor.Transparent
                        if (actualReceiver is ManagedObject) {
                            actualReceiver.hostState["color"] = color
                        }
                        HostCallResult(true, null)
                    }
                    "get_Opacity" -> {
                        val opacity = (actualReceiver as? ManagedObject)?.hostState?.get("opacity") as? Double ?: 1.0
                        HostCallResult(true, opacity)
                    }
                    "set_Opacity" -> {
                        if (actualReceiver is ManagedObject) {
                            actualReceiver.hostState["opacity"] = asDouble(args.firstOrNull()).coerceIn(0.0, 1.0)
                        }
                        HostCallResult(true, null)
                    }
                    else -> HostCallResult(false)
                }
            }
            "System.Windows.Media.Color" -> {
                when (methodName) {
                    "FromArgb" -> {
                        val a = asInt(args.getOrNull(0)) and 0xff
                        val r = asInt(args.getOrNull(1)) and 0xff
                        val g = asInt(args.getOrNull(2)) and 0xff
                        val b = asInt(args.getOrNull(3)) and 0xff
                        val argb = ((a.toLong() shl 24) or (r.toLong() shl 16) or (g.toLong() shl 8) or b.toLong()) and 0xffffffffL
                        return HostCallResult(true, XamlColor(argb))
                    }
                    "op_Equality" -> {
                        val left = extractColorArgb(unwrapSlot(args.getOrNull(0)))
                        val right = extractColorArgb(unwrapSlot(args.getOrNull(1)))
                        return HostCallResult(true, boolInt(left == right))
                    }
                    "op_Inequality" -> {
                        val left = extractColorArgb(unwrapSlot(args.getOrNull(0)))
                        val right = extractColorArgb(unwrapSlot(args.getOrNull(1)))
                        return HostCallResult(true, boolInt(left != right))
                    }
                    "Equals" -> {
                        val eq = if (args.size >= 2) {
                            extractColorArgb(unwrapSlot(args[0])) == extractColorArgb(unwrapSlot(args[1]))
                        } else {
                            extractColorArgb(actualReceiver) == extractColorArgb(unwrapSlot(args.firstOrNull()))
                        }
                        return HostCallResult(true, boolInt(eq))
                    }
                    "get_A" -> return HostCallResult(true, ((extractColorArgb(actualReceiver) ushr 24) and 0xffL).toInt())
                    "get_R" -> return HostCallResult(true, ((extractColorArgb(actualReceiver) ushr 16) and 0xffL).toInt())
                    "get_G" -> return HostCallResult(true, ((extractColorArgb(actualReceiver) ushr 8) and 0xffL).toInt())
                    "get_B" -> return HostCallResult(true, (extractColorArgb(actualReceiver) and 0xffL).toInt())
                    "set_A", "set_R", "set_G", "set_B" -> {
                        val cur = extractColorArgb(actualReceiver)
                        val v = (asInt(args.firstOrNull()) and 0xff).toLong()
                        val updated = when (methodName) {
                            "set_A" -> (cur and 0x00FFFFFFL) or (v shl 24)
                            "set_R" -> (cur and 0xFF00FFFFL) or (v shl 16)
                            "set_G" -> (cur and 0xFFFF00FFL) or (v shl 8)
                            else -> (cur and 0xFFFFFF00L) or v
                        } and 0xFFFFFFFFL
                        val newColor = XamlColor(updated)
                        if (receiver is ManagedSlotRef) {
                            receiver.set(newColor)
                        } else if (actualReceiver is ManagedObject) {
                            actualReceiver.hostState["color"] = newColor
                        }
                        return HostCallResult(true, null)
                    }
                    "ToString" -> return HostCallResult(true, "#%08X".format(extractColorArgb(actualReceiver)))
                }
            }
            "System.Windows.GridLength" -> {
                val obj = actualReceiver as? ManagedObject
                val value = (obj?.hostState?.get("value") as? Double) ?: 1.0
                val unitType = (obj?.hostState?.get("unitType") as? Int) ?: 0
                return when (methodName) {
                    "get_Auto" -> HostCallResult(
                        true,
                        ManagedObject("System.Windows.GridLength").apply {
                            hostState["value"] = 1.0
                            hostState["unitType"] = 0
                        },
                    )
                    "get_Value" -> HostCallResult(true, value)
                    "get_GridUnitType" -> HostCallResult(true, unitType)
                    "get_IsAuto" -> HostCallResult(true, boolInt(unitType == 0))
                    "get_IsAbsolute" -> HostCallResult(true, boolInt(unitType == 1))
                    "get_IsStar" -> HostCallResult(true, boolInt(unitType == 2))
                    "op_Equality", "Equals" -> {
                        val l = (if (args.size >= 2) unwrapSlot(args[0]) else actualReceiver) as? ManagedObject
                        val r = (if (args.size >= 2) unwrapSlot(args[1]) else unwrapSlot(args.firstOrNull())) as? ManagedObject
                        val eq = l?.hostState?.get("value") == r?.hostState?.get("value") &&
                            l?.hostState?.get("unitType") == r?.hostState?.get("unitType")
                        HostCallResult(true, boolInt(eq))
                    }
                    "op_Inequality" -> {
                        val l = unwrapSlot(args.getOrNull(0)) as? ManagedObject
                        val r = unwrapSlot(args.getOrNull(1)) as? ManagedObject
                        val eq = l?.hostState?.get("value") == r?.hostState?.get("value") &&
                            l?.hostState?.get("unitType") == r?.hostState?.get("unitType")
                        HostCallResult(true, boolInt(!eq))
                    }
                    else -> HostCallResult(false)
                }
            }
            "System.Windows.Controls.Canvas" -> {
                if (!hasThis) {
                    val elem = unwrapSlot(args.getOrNull(0)) as? ManagedObject
                    return when (methodName) {
                        "SetLeft" -> { elem?.visualNode?.canvasLeft = asDouble(args.getOrNull(1)).toFloat(); HostCallResult(true, null) }
                        "GetLeft" -> HostCallResult(true, (elem?.visualNode?.canvasLeft ?: 0f).toDouble())
                        "SetTop" -> { elem?.visualNode?.canvasTop = asDouble(args.getOrNull(1)).toFloat(); HostCallResult(true, null) }
                        "GetTop" -> HostCallResult(true, (elem?.visualNode?.canvasTop ?: 0f).toDouble())
                        "SetZIndex" -> { elem?.hostState?.set("canvasZIndex", asInt(args.getOrNull(1))); HostCallResult(true, null) }
                        "GetZIndex" -> HostCallResult(true, (elem?.hostState?.get("canvasZIndex") as? Int) ?: 0)
                        else -> HostCallResult(false)
                    }
                }
            }
            "System.Windows.Controls.Grid" -> {
                if (!hasThis) {
                    val elem = unwrapSlot(args.getOrNull(0)) as? ManagedObject
                    return when (methodName) {
                        "SetRow" -> { elem?.visualNode?.gridRow = asInt(args.getOrNull(1)).coerceAtLeast(0); HostCallResult(true, null) }
                        "GetRow" -> HostCallResult(true, elem?.visualNode?.gridRow ?: 0)
                        "SetColumn" -> { elem?.visualNode?.gridColumn = asInt(args.getOrNull(1)).coerceAtLeast(0); HostCallResult(true, null) }
                        "GetColumn" -> HostCallResult(true, elem?.visualNode?.gridColumn ?: 0)
                        "SetRowSpan" -> { elem?.visualNode?.gridRowSpan = asInt(args.getOrNull(1)).coerceAtLeast(1); HostCallResult(true, null) }
                        "GetRowSpan" -> HostCallResult(true, elem?.visualNode?.gridRowSpan ?: 1)
                        "SetColumnSpan" -> { elem?.visualNode?.gridColumnSpan = asInt(args.getOrNull(1)).coerceAtLeast(1); HostCallResult(true, null) }
                        "GetColumnSpan" -> HostCallResult(true, elem?.visualNode?.gridColumnSpan ?: 1)
                        else -> HostCallResult(false)
                    }
                }
            }
            "System.Windows.Markup.XamlReader" -> {
                if (methodName == "Load" && !hasThis) {
                    val xaml = unwrapSlot(args.firstOrNull())?.toString()
                        ?: managedFault("System.ArgumentNullException")
                    val node = try {
                        org.lumiax.runtimes.silverlight.xaml.XamlParser.parsePage(xaml, appResources)
                    } catch (e: Exception) {
                        managedFault("System.Windows.Markup.XamlParseException")
                    }
                    return HostCallResult(true, wrapVisualNode(node))
                }
            }
            "Microsoft.Phone.Shell.ProgressIndicator" -> {
                val pi = actualReceiver as? ManagedObject
                if (pi != null) {
                    if (methodName.startsWith("set_")) {
                        pi.hostState[methodName.removePrefix("set_")] = unwrapSlot(args.firstOrNull())
                        return HostCallResult(true, null)
                    }
                    if (methodName.startsWith("get_")) {
                        val key = methodName.removePrefix("get_")
                        val v = pi.hostState[key]
                        return HostCallResult(true, v ?: when (key) { "Text" -> null; "Value" -> 0.0; else -> 0 })
                    }
                }
            }
            "Microsoft.Phone.Shell.SystemTray" -> {
                when (methodName) {
                    "GetProgressIndicator" -> {
                        val page = unwrapSlot(args.firstOrNull()) as? ManagedObject
                        val existing = page?.hostState?.get("systemTrayProgress") as? ManagedObject
                        if (existing != null) return HostCallResult(true, existing)
                        return HostCallResult(true, null)
                    }
                    "SetProgressIndicator" -> {
                        val page = unwrapSlot(args.getOrNull(0)) as? ManagedObject
                        page?.hostState?.set("systemTrayProgress", unwrapSlot(args.getOrNull(1)))
                        return HostCallResult(true, null)
                    }
                }
                return HostCallResult(true, if (returnsValue) 1 else null)
            }
            "System.Windows.DependencyProperty" -> {
                if (methodName == "Register" || methodName == "RegisterAttached") {
                    val propName = args.getOrNull(0)?.toString() ?: "Property"
                    val meta = args.getOrNull(3) as? ManagedObject
                    val defaultVal = meta?.hostState?.get("defaultValue")
                    return HostCallResult(
                        true,
                        ManagedObject("System.Windows.DependencyProperty").apply {
                            hostState["propName"] = propName
                            hostState["defaultValue"] = defaultVal
                        },
                    )
                }
            }
            "System.Windows.Interop.SilverlightHost" -> {
                return when (methodName) {
                    "get_Content" -> HostCallResult(true, ManagedObject("System.Windows.Interop.Content"))
                    "get_Settings" -> HostCallResult(true, ManagedObject("System.Windows.Interop.Settings"))
                    else -> HostCallResult(true, null)
                }
            }
            "System.Windows.Interop.Settings" -> {
                val obj = actualReceiver as? ManagedObject
                return when (methodName) {
                    "get_EnableFrameRateCounter" -> HostCallResult(true, boolInt(obj?.hostState?.get("fps") == true))
                    "set_EnableFrameRateCounter" -> { obj?.hostState?.set("fps", asBool(args.firstOrNull())); HostCallResult(true, null) }
                    "get_EnableRedrawRegions" -> HostCallResult(true, 0)
                    "set_EnableRedrawRegions", "set_MaxFrameRate", "set_EnableCacheVisualization" -> HostCallResult(true, null)
                    "get_MaxFrameRate" -> HostCallResult(true, 60)
                    else -> HostCallResult(true, if (returnsValue) 0 else null)
                }
            }
            "System.Windows.Interop.Content" -> {
                return when (methodName) {
                    "get_ScaleFactor" -> HostCallResult(true, 100)
                    "get_ActualWidth" -> HostCallResult(true, 480.0)
                    "get_ActualHeight" -> HostCallResult(true, 800.0)
                    "add_Resized", "remove_Resized", "add_FullScreenChanged", "remove_FullScreenChanged" -> HostCallResult(true, null)
                    else -> HostCallResult(true, if (returnsValue) 0 else null)
                }
            }
        }

        // 8b. DependencyObject GetValue / SetValue on any ManagedObject (including custom UserControls)
        if (actualReceiver is ManagedObject && (methodName == "GetValue" || methodName == "SetValue") &&
            (args.firstOrNull() as? ManagedObject)?.typeFullName == "System.Windows.DependencyProperty"
        ) {
            val dp = args[0] as ManagedObject
            val propKey = "dp:${dp.hostState["propName"] ?: System.identityHashCode(dp)}"
            return if (methodName == "GetValue") {
                val v = if (actualReceiver.hostState.containsKey(propKey)) {
                    actualReceiver.hostState[propKey]
                } else {
                    dp.hostState["defaultValue"]
                }
                HostCallResult(true, v)
            } else {
                actualReceiver.hostState[propKey] = unwrapSlot(args.getOrNull(1))
                HostCallResult(true, null)
            }
        }

        // 8c. Safe no-op on null UIElement FlowDirection setter during early InitializeLanguage
        if (actualReceiver == null && isUiType(baseType) && (methodName == "set_FlowDirection" || methodName == "get_FlowDirection")) {
            return HostCallResult(true, if (methodName.startsWith("get_")) 0 else null)
        }

        // 9. UIElementCollection, ItemCollection & PresentationFrameworkCollection<T>
        // Must run BEFORE handleVisualElement because isUiType("System.Windows.PresentationFrameworkCollection") is true!
        if (actualReceiver is ManagedObject && actualReceiver.typeFullName == "System.Windows.Controls.UIElementCollection") {
            val ownerNode = actualReceiver.hostState["ownerNode"] as? XamlNode
            if (ownerNode != null) {
                return when (methodName) {
                    "Add" -> {
                        val childObj = unwrapSlot(args.firstOrNull()) as? ManagedObject
                        childObj?.visualNode?.let { ownerNode.children.add(it) }
                        HostCallResult(true, null)
                    }
                    "Insert" -> {
                        val idx = asInt(args.getOrNull(0)).coerceIn(0, ownerNode.children.size)
                        val childObj = unwrapSlot(args.getOrNull(1)) as? ManagedObject
                        childObj?.visualNode?.let { ownerNode.children.add(idx, it) }
                        HostCallResult(true, null)
                    }
                    "Remove" -> {
                        val childObj = unwrapSlot(args.firstOrNull()) as? ManagedObject
                        val removed = childObj?.visualNode?.let { ownerNode.children.remove(it) } == true
                        HostCallResult(true, boolInt(removed))
                    }
                    "RemoveAt" -> {
                        val idx = asInt(args.firstOrNull())
                        if (idx in ownerNode.children.indices) ownerNode.children.removeAt(idx)
                        HostCallResult(true, null)
                    }
                    "Clear" -> { ownerNode.children.clear(); HostCallResult(true, null) }
                    "Contains" -> {
                        val childObj = unwrapSlot(args.firstOrNull()) as? ManagedObject
                        HostCallResult(true, boolInt(childObj?.visualNode?.let { ownerNode.children.contains(it) } == true))
                    }
                    "IndexOf" -> {
                        val childObj = unwrapSlot(args.firstOrNull()) as? ManagedObject
                        HostCallResult(true, childObj?.visualNode?.let { ownerNode.children.indexOf(it) } ?: -1)
                    }
                    "get_Count" -> HostCallResult(true, ownerNode.children.size)
                    "get_Item" -> HostCallResult(true, ownerNode.children.getOrNull(asInt(args.firstOrNull()))?.let(::wrapVisualNode))
                    "GetEnumerator" -> HostCallResult(true, ManagedEnumerator(ownerNode.children.map(::wrapVisualNode)))
                    else -> HostCallResult(true, if (returnsValue) 0 else null)
                }
            }
            return HostCallResult(true, if (returnsValue) 0 else null)
        }

        if (actualReceiver is ManagedObject && actualReceiver.typeFullName == "System.Windows.Controls.ItemCollection") {
            val ownerNode = actualReceiver.hostState["ownerNode"] as? XamlNode
            if (ownerNode != null) {
                return when (methodName) {
                    "Add" -> {
                        val item = unwrapSlot(args.firstOrNull())
                        if (item is ManagedObject && item.visualNode != null) {
                            ownerNode.children.add(item.visualNode!!)
                        } else {
                            ownerNode.items.add(formatClrValue(item, null))
                        }
                        HostCallResult(true, null)
                    }
                    "Insert" -> {
                        val idx = asInt(args.getOrNull(0))
                        val item = unwrapSlot(args.getOrNull(1))
                        if (item is ManagedObject && item.visualNode != null) {
                            ownerNode.children.add(idx.coerceIn(0, ownerNode.children.size), item.visualNode!!)
                        } else {
                            ownerNode.items.add(idx.coerceIn(0, ownerNode.items.size), formatClrValue(item, null))
                        }
                        HostCallResult(true, null)
                    }
                    "Remove" -> {
                        val item = unwrapSlot(args.firstOrNull())
                        val removed = if (item is ManagedObject && item.visualNode != null) {
                            ownerNode.children.remove(item.visualNode!!)
                        } else {
                            ownerNode.items.remove(formatClrValue(item, null))
                        }
                        HostCallResult(true, boolInt(removed))
                    }
                    "RemoveAt" -> {
                        val idx = asInt(args.firstOrNull())
                        if (idx in ownerNode.items.indices) ownerNode.items.removeAt(idx)
                        else if (idx in ownerNode.children.indices) ownerNode.children.removeAt(idx)
                        HostCallResult(true, null)
                    }
                    "Clear" -> { ownerNode.items.clear(); ownerNode.children.clear(); HostCallResult(true, null) }
                    "get_Count" -> HostCallResult(true, ownerNode.items.size + ownerNode.children.size)
                    "get_Item" -> {
                        val idx = asInt(args.firstOrNull())
                        val itemVal = if (idx in ownerNode.items.indices) ownerNode.items[idx] else ownerNode.children.getOrNull(idx)?.let(::wrapVisualNode)
                        HostCallResult(true, itemVal)
                    }
                    "GetEnumerator" -> {
                        val all = if (ownerNode.items.isNotEmpty()) ownerNode.items.toList() else ownerNode.children.map(::wrapVisualNode)
                        HostCallResult(true, ManagedEnumerator(all))
                    }
                    else -> HostCallResult(true, if (returnsValue) 0 else null)
                }
            }
            return HostCallResult(true, if (returnsValue) 0 else null)
        }

        if (baseType == "System.Windows.PresentationFrameworkCollection") {
            val colObj = actualReceiver as? ManagedObject
                ?: return HostCallResult(true, if (returnsValue) 0 else null)
            @Suppress("UNCHECKED_CAST")
            val list = colObj.hostState.getOrPut("list") { ArrayList<Any?>() } as MutableList<Any?>
            return when (methodName) {
                "Add" -> { list.add(unwrapSlot(args.firstOrNull())); HostCallResult(true, null) }
                "Insert" -> {
                    val idx = asInt(args.getOrNull(0)).coerceIn(0, list.size)
                    list.add(idx, unwrapSlot(args.getOrNull(1)))
                    HostCallResult(true, null)
                }
                "Remove" -> HostCallResult(true, boolInt(list.remove(unwrapSlot(args.firstOrNull()))))
                "RemoveAt" -> {
                    val idx = asInt(args.firstOrNull())
                    if (idx in list.indices) list.removeAt(idx)
                    HostCallResult(true, null)
                }
                "Clear" -> { list.clear(); HostCallResult(true, null) }
                "Contains" -> HostCallResult(true, boolInt(list.contains(unwrapSlot(args.firstOrNull()))))
                "IndexOf" -> HostCallResult(true, list.indexOf(unwrapSlot(args.firstOrNull())))
                "get_Count" -> HostCallResult(true, list.size)
                "get_Item" -> HostCallResult(true, list.getOrNull(asInt(args.firstOrNull())))
                "set_Item" -> {
                    val idx = asInt(args.getOrNull(0))
                    if (idx in list.indices) list[idx] = unwrapSlot(args.getOrNull(1))
                    HostCallResult(true, null)
                }
                "GetEnumerator" -> HostCallResult(true, ManagedEnumerator(list.toList()))
                else -> HostCallResult(true, if (returnsValue) 0 else null)
            }
        }

        // 10. UIElement / FrameworkElement / Controls / PhoneApplicationPage
        if (actualReceiver is ManagedObject && (actualReceiver.visualNode != null || isUiType(baseType))) {
            return handleVisualElement(baseType, methodName, returnsValue, actualReceiver, args)
        }
        if (actualReceiver == null && hasThis && isUiType(baseType)) {
            return when (methodName) {
                "get_Children" -> HostCallResult(true, ManagedObject("System.Windows.Controls.UIElementCollection").apply {
                    hostState["list"] = ArrayList<Any?>()
                })
                "get_ActualWidth", "get_ActualHeight", "get_Width", "get_Height", "get_Opacity", "get_Angle" -> HostCallResult(true, 0.0)
                "get_Visibility", "get_IsEnabled", "get_IsHitTestVisible" -> HostCallResult(true, 0)
                else -> HostCallResult(true, if (returnsValue) null else null)
            }
        }

        // 11. Phase 7: networking, launchers/choosers, media, converters & bindings
        val phase7Handled = handlePhase7Api(
            baseType = baseType,
            methodName = methodName,
            returnsValue = returnsValue,
            receiver = actualReceiver,
            args = args,
        )
        if (phase7Handled.handled) return phase7Handled

        // 11a. System.Windows.Media.Colors static properties, with the exact WPF values.
        if (baseType == "System.Windows.Media.Colors" && methodName.startsWith("get_")) {
            WPF_COLORS[methodName.removePrefix("get_")]?.let { return HostCallResult(true, XamlColor(it)) }
        }

        // 11b. Reflection-free type handles and the visual tree helpers.
        if (baseType == "System.Type" && methodName == "GetTypeFromHandle") {
            val handle = unwrapSlot(args.firstOrNull()) as? ManagedObject
            val typeName = handle?.fields?.get("type") as? String
                ?: throw SilverlightExecutionException("ArgumentException: value is not a RuntimeTypeHandle")
            return HostCallResult(true, ManagedObject("System.Type").apply {
                hostState["stringValue"] = typeName
                handle.hostState["typeAssembly"]?.let { hostState["typeAssembly"] = it }
                handle.hostState["typeScopeAssembly"]?.let { hostState["typeScopeAssembly"] = it }
                if (handle.hostState["typeTokenUnresolved"] == true) hostState["typeTokenUnresolved"] = true
            })
        }
        if (baseType == "System.Windows.Media.VisualTreeHelper") {
            handleVisualTreeHelper(methodName, args)?.let { return it }
        }

        // 11c. LINQ-to-SQL / Queryable / Expressions (System.Data.Linq, Microsoft.Phone.Data.Linq, System.Linq.Queryable)
        dataLinqLayer.invoke(
            baseType = baseType,
            rawDeclaringType = declaringType,
            methodName = methodName,
            receiver = actualReceiver,
            args = args,
        )?.let { return it }

        // 11d. Systematic modular BCL compatibility layer (Reflection, LINQ, Threading/Async, IO/JSON, Core, WP Services)
        val bclLayerResult = bclLayer.invoke(
            baseType = baseType,
            methodName = methodName,
            returnsValue = returnsValue,
            receiver = actualReceiver,
            args = args,
        )
        if (bclLayerResult.handled) return bclLayerResult

        // 12. Graceful stubbing for unimplemented / 3rd-party SDK references
        if (isUnimplementedExternalNamespace(baseType)) {
            val category = if (baseType.startsWith("Windows.") || baseType.startsWith("Microsoft.Phone.")) {
                DiagnosticCategory.UNSUPPORTED_OS_SERVICE
            } else {
                DiagnosticCategory.MISSING_METHOD
            }
            diagnostics?.record(
                category = category,
                symbol = "$baseType::$methodName",
                detail = if (baseType == "Microsoft.Phone.Marketplace.LicenseInformation") "Marketplace licensing is unavailable"
                    else "Stubbed unimplemented external API",
                severity = DiagnosticSeverity.WARNING,
            )
            trace?.record(TraceStage.COMPATIBILITY_GAP, TraceOutcome.FAILED, TraceReason.UNSUPPORTED_API)
            if (baseType == "Microsoft.Phone.Marketplace.LicenseInformation" && methodName == "IsTrial") {
                // A lack of marketplace integration is not proof of a full or trial license.
                managedFault("System.PlatformNotSupportedException")
            }
            onDiagnosticNote("Unimplemented API stubbed: $baseType::$methodName")
            val fallback = if (!returnsValue) null else defaultReturnForUnimplemented(methodName)
            return HostCallResult(true, fallback)
        }

        // 13. Native WinRT (.winmd) component fallback (e.g. OperaMiniRuntime.winmd)
        val winrtTypePair = assemblySet.findType(baseType)
        val winrtMatchedMethod = winrtTypePair?.second?.methods?.firstOrNull {
            it.name == methodName && it.paramCount == args.size
        } ?: winrtTypePair?.second?.methods?.firstOrNull { it.name == methodName }
        val isWinRtComponent = winrtTypePair != null && !isDelegateType(baseType) && (
            winrtTypePair.first.moduleName.endsWith(".winmd", ignoreCase = true) ||
                (winrtMatchedMethod != null && winrtMatchedMethod.body == null && (winrtMatchedMethod.implFlags and 0x0003) == 3)
            )
        if (isWinRtComponent) {
            diagnostics?.record(
                category = DiagnosticCategory.MISSING_NATIVE_DEPENDENCY,
                symbol = "$baseType::$methodName",
                detail = "Native WinRT component (.winmd) method stubbed",
                severity = DiagnosticSeverity.WARNING,
            )
            trace?.record(TraceStage.COMPATIBILITY_GAP, TraceOutcome.FAILED, TraceReason.UNSUPPORTED_API)
            onDiagnosticNote("Native WinRT component stubbed: $baseType::$methodName")
            val targetObj = actualReceiver as? ManagedObject
            if (methodName == ".ctor" || methodName == ".cctor") {
                return HostCallResult(true, null)
            }
            if (methodName.startsWith("add_") || methodName.startsWith("remove_")) {
                val evName = methodName.substringAfter('_')
                val dlg = unwrapSlot(args.firstOrNull()) as? ManagedDelegate
                if (targetObj != null && dlg != null) {
                    val key = "winrtEvent:$evName"
                    val current = (targetObj.hostState[key] as? List<*>)?.filterIsInstance<ManagedDelegate>().orEmpty()
                    targetObj.hostState[key] = if (methodName.startsWith("add_")) {
                        current + dlg
                    } else {
                        current.toMutableList().apply {
                            val idx = lastIndexOf(dlg)
                            if (idx >= 0) removeAt(idx)
                        }
                    }
                }
                val tokenRet = if (returnsValue) {
                    ManagedObject("System.Runtime.InteropServices.WindowsRuntime.EventRegistrationToken")
                } else {
                    null
                }
                return HostCallResult(true, tokenRet)
            }
            if (methodName.startsWith("set_") && args.isNotEmpty()) {
                val propName = methodName.removePrefix("set_")
                val propVal = unwrapSlot(args.firstOrNull())
                if (targetObj != null) {
                    targetObj.hostState["winrtProp:$propName"] = propVal
                } else {
                    winrtStaticProps["$baseType::$propName"] = propVal
                }
                return HostCallResult(true, null)
            }
            if (methodName.startsWith("get_")) {
                val propName = methodName.removePrefix("get_")
                if (targetObj != null && targetObj.hostState.containsKey("winrtProp:$propName")) {
                    return HostCallResult(true, targetObj.hostState["winrtProp:$propName"])
                }
                if (targetObj == null && winrtStaticProps.containsKey("$baseType::$propName")) {
                    return HostCallResult(true, winrtStaticProps["$baseType::$propName"])
                }
            }
            val fallback = if (!returnsValue) {
                null
            } else {
                defaultReturnForWinRtMethod(baseType, methodName, winrtMatchedMethod?.returnType)
            }
            if (methodName.startsWith("get_") && fallback != null) {
                val propName = methodName.removePrefix("get_")
                if (targetObj != null) {
                    targetObj.hostState["winrtProp:$propName"] = fallback
                } else {
                    winrtStaticProps["$baseType::$propName"] = fallback
                }
            }
            return HostCallResult(true, fallback)
        }

        return HostCallResult(false)
    }

    /**
     * Phase 7 APIs: WebClient / HttpClient (System.Net), Microsoft.Phone.Tasks
     * launchers and choosers, MediaElement playback, IValueConverter registration,
     * and ItemsSource / DataContext bindings.
     */
    private fun handlePhase7Api(
        baseType: String,
        methodName: String,
        returnsValue: Boolean,
        receiver: Any?,
        args: List<Any?>,
    ): HostCallResult {
        if (baseType == "System.Net.WebClient") {
            val bridge = networkBridge ?: return HostCallResult(false)
            val client = receiver as? ManagedObject ?: return HostCallResult(false)
            val operation = client.hostState["networkOperation"] as? Int
            val eventNames = setOf("DownloadStringCompleted", "DownloadDataCompleted", "UploadStringCompleted")
            val eventName = methodName.substringAfter('_', "")
            if (eventName in eventNames && (methodName.startsWith("add_") || methodName.startsWith("remove_"))) {
                val value = args.singleOrNull() as? ManagedDelegate ?: return HostCallResult(false)
                val key = "networkEvent:$eventName"
                val current = (client.hostState[key] as? List<*>)?.filterIsInstance<ManagedDelegate>().orEmpty()
                client.hostState[key] = if (methodName.startsWith("add_")) current + value else current.toMutableList().apply {
                    val index = lastIndexOf(value)
                    if (index >= 0) removeAt(index)
                }
                return HostCallResult(true)
            }
            return when (methodName) {
                "DownloadStringAsync", "DownloadDataAsync", "UploadStringAsync" -> {
                    if (operation != null) throw SilverlightExecutionException("WebClient already has a pending request")
                    val upload = methodName == "UploadStringAsync"
                    if (args.size !in (if (upload) 2..4 else 1..2)) return HostCallResult(false)
                    val event = methodName.removeSuffix("Async") + "Completed"
                    val request = NetworkBridge.Request(
                        url = resolveUriString(args.firstOrNull()),
                        method = if (upload) (if (args.size >= 3) args[1]?.toString() ?: "POST" else "POST") else "GET",
                        body = if (upload) args[if (args.size >= 3) 2 else 1]?.toString() ?: "" else null,
                        userState = if (upload) args.getOrNull(3) else args.getOrNull(1),
                    )
                    val id = bridge.beginHostRequest(request) { completion ->
                        client.hostState.remove("networkOperation")
                        val subscribers = (client.hostState["networkEvent:$event"] as? List<*>)
                            ?.filterIsInstance<ManagedDelegate>().orEmpty()
                        if (subscribers.isNotEmpty()) {
                            val completed = bridge.buildCompletedEventArgs(completion, event)
                            subscribers.forEach { invokeDelegateCallback(it, listOf(client, completed)) }
                        }
                    }
                    client.hostState["networkOperation"] = id
                    HostCallResult(true)
                }
                "CancelAsync" -> {
                    operation?.let(bridge::cancelAsync)
                    HostCallResult(true)
                }
                "get_IsBusy" -> HostCallResult(true, boolInt(operation != null))
                else -> HostCallResult(false)
            }
        }
        if (baseType == "Microsoft.Phone.Controls.NavigatingEventArgs" ||
            baseType == "Microsoft.Phone.Controls.NotifyEventArgs" ||
            baseType == "System.Windows.Navigation.NavigationFailedEventArgs"
        ) {
            val evObj = receiver as? ManagedObject
            return when (methodName) {
                "get_Uri" -> HostCallResult(
                    true,
                    (evObj?.hostState?.get("uri") as? String)?.let { u ->
                        ManagedObject("System.Uri").apply { hostState["uri"] = u; hostState["stringValue"] = u }
                    },
                )
                "get_Cancel" -> HostCallResult(true, boolInt(evObj?.hostState?.get("cancel") == true))
                "set_Cancel" -> { evObj?.hostState?.set("cancel", asBool(args.firstOrNull())); HostCallResult(true, null) }
                "get_Value" -> HostCallResult(true, evObj?.hostState?.get("value")?.toString().orEmpty())
                "get_Handled" -> HostCallResult(true, boolInt(evObj?.hostState?.get("handled") == true))
                "set_Handled" -> { evObj?.hostState?.set("handled", asBool(args.firstOrNull())); HostCallResult(true, null) }
                "get_Exception" -> HostCallResult(
                    true,
                    ManagedObject("System.Exception").apply {
                        hostState["message"] = evObj?.hostState?.get("error")?.toString().orEmpty()
                    },
                )
                else -> HostCallResult(false)
            }
        }
        if (baseType == "Microsoft.Phone.Controls.WebBrowser" || baseType == "Windows.UI.Xaml.Controls.WebView") {
            val wbObj = receiver as? ManagedObject
            val node = wbObj?.visualNode
            val bridge = webBrowserBridge
            return when (methodName) {
                "Navigate" -> {
                    val uri = resolveUriString(args.firstOrNull())
                    val postData = args.getOrNull(1) as? ByteArray
                    val headers = args.getOrNull(2)?.toString()
                    if (node != null && uri.isNotEmpty()) {
                        if (bridge != null) {
                            bridge.navigate(node, uri, postData, headers)
                        } else {
                            node.navigateUri = uri
                            node.htmlContent = null
                        }
                    }
                    HostCallResult(true, null)
                }
                "NavigateToString" -> {
                    val html = args.firstOrNull()?.toString().orEmpty()
                    if (node != null) {
                        if (bridge != null) bridge.navigateToString(node, html) else node.htmlContent = html
                    }
                    HostCallResult(true, null)
                }
                "get_Source" -> HostCallResult(
                    true,
                    node?.navigateUri?.let { u ->
                        ManagedObject("System.Uri").apply { hostState["uri"] = u; hostState["stringValue"] = u }
                    },
                )
                "set_Source" -> {
                    val uri = resolveUriString(args.firstOrNull())
                    if (node != null && uri.isNotEmpty()) {
                        if (bridge != null) bridge.navigate(node, uri) else {
                            node.navigateUri = uri
                            node.htmlContent = null
                        }
                    }
                    HostCallResult(true, null)
                }
                "get_Base" -> HostCallResult(true, node?.browserBase.orEmpty())
                "set_Base" -> { node?.browserBase = args.firstOrNull()?.toString().orEmpty(); HostCallResult(true, null) }
                "get_IsScriptEnabled" -> HostCallResult(true, boolInt(node?.isScriptEnabled ?: (wbObj?.hostState?.get("isScriptEnabled") != false)))
                "set_IsScriptEnabled" -> {
                    val enabled = asBool(args.firstOrNull())
                    node?.isScriptEnabled = enabled
                    wbObj?.hostState?.set("isScriptEnabled", enabled)
                    HostCallResult(true, null)
                }
                "get_CanGoBack" -> HostCallResult(true, boolInt(node != null && (bridge?.canGoBack(node) ?: node.browserCanGoBack)))
                "get_CanGoForward" -> HostCallResult(true, boolInt(node != null && (bridge?.canGoForward(node) ?: node.browserCanGoForward)))
                "GoBack" -> {
                    if (node != null) bridge?.goBack(node)
                    HostCallResult(true, null)
                }
                "GoForward" -> {
                    if (node != null) bridge?.goForward(node)
                    HostCallResult(true, null)
                }
                "SaveToString" -> HostCallResult(true, if (node != null) (bridge?.saveToString(node) ?: node.htmlContent.orEmpty()) else "")
                "InvokeScript" -> {
                    val scriptName = args.firstOrNull()?.toString().orEmpty()
                    val rawParams = args.getOrNull(1)
                    val scriptArgs = when (rawParams) {
                        is ManagedArray -> rawParams.elements.map { it?.toString().orEmpty() }
                        is Array<*> -> rawParams.map { it?.toString().orEmpty() }
                        is Collection<*> -> rawParams.map { it?.toString().orEmpty() }
                        null -> emptyList()
                        else -> listOf(rawParams.toString())
                    }
                    val res = if (node != null && bridge != null) bridge.invokeScript(node, scriptName, scriptArgs) else ""
                    HostCallResult(true, res)
                }
                "add_Navigating", "add_Navigated", "add_LoadCompleted", "add_NavigationFailed", "add_ScriptNotify" -> {
                    val evName = methodName.removePrefix("add_")
                    val del = args.firstOrNull()
                    if (node != null && del != null) {
                        node.programmaticDelegates.getOrPut(evName) { ArrayList() }.add(del)
                    }
                    HostCallResult(true, null)
                }
                "remove_Navigating", "remove_Navigated", "remove_LoadCompleted", "remove_NavigationFailed", "remove_ScriptNotify" -> {
                    val evName = methodName.removePrefix("remove_")
                    val del = args.firstOrNull()
                    if (node != null && del != null) {
                        node.programmaticDelegates[evName]?.remove(del)
                    }
                    HostCallResult(true, null)
                }
                else -> HostCallResult(false)
            }
        }
                if (baseType == "System.Net.Http.HttpClient") return HostCallResult(false)
        if (baseType == "System.ComponentModel.AsyncCompletedEventArgs" ||
            baseType in setOf("System.Net.DownloadStringCompletedEventArgs", "System.Net.DownloadDataCompletedEventArgs",
                "System.Net.UploadStringCompletedEventArgs")) {
            val event = receiver as? ManagedObject ?: return HostCallResult(false)
            return when (methodName) {
                "get_Cancelled" -> HostCallResult(true, boolInt(event.hostState["cancelled"] == true))
                "get_Error" -> HostCallResult(true, (event.hostState["error"] as? String)?.let { message ->
                    ManagedObject("System.Net.WebException").apply { hostState["stringValue"] = message }
                })
                "get_UserState" -> HostCallResult(true, event.hostState["userState"])
                "get_Result" -> {
                    if (event.hostState["cancelled"] == true || event.hostState["error"] != null) {
                        throw SilverlightExecutionException("Network result is unavailable because the request failed or was cancelled")
                    }
                    HostCallResult(true, event.hostState["result"])
                }
                else -> HostCallResult(false)
            }
        }

        if (baseType == "Microsoft.Phone.Tasks.TaskEventArgs" ||
            baseType == "Microsoft.Phone.Tasks.PhotoResult" ||
            baseType == "Microsoft.Phone.Tasks.TaskResult"
        ) {
            val evt = receiver as? ManagedObject ?: return HostCallResult(false)
            return when (methodName) {
                "get_TaskResult" -> HostCallResult(true, evt.hostState["taskResult"] as? Int ?: evt.hostState["result"] as? Int ?: 2)
                "get_Error" -> HostCallResult(true, evt.hostState["error"])
                "get_ChosenPhoto" -> HostCallResult(true, evt.hostState["chosenPhoto"])
                "get_OriginalFileName" -> HostCallResult(true, evt.hostState["originalFileName"]?.toString() ?: "photo.jpg")
                else -> HostCallResult(false)
            }
        }

        if (isTaskType(baseType)) {
            val bridge = launcherBridge ?: return HostCallResult(true, null)
            val task = (receiver as? ManagedObject)
            val taskKind = (task?.hostState?.get("taskName") as? String) ?: task?.typeFullName ?: baseType
            val props = LinkedHashMap<String, Any?>()
            if (task != null) {
                for ((key, value) in task.hostState) {
                    if (key.startsWith("arg") || key == "taskName" || key == "Completed") continue
                    props[key] = value
                }
            }
            for ((idx, value) in args.withIndex()) props["arg$idx"] = value
            when (methodName) {
                "Show" -> {
                    val delegate = task?.hostState?.get("Completed") as? ManagedDelegate
                    val callback: ((LauncherBridge.ChooserResult) -> Unit)? = delegate?.let { del ->
                        { result ->
                            dispatcher.beginInvoke {
                                val isPhoto = taskKind.contains("PhotoChooser", ignoreCase = true) ||
                                    taskKind.contains("CameraCapture", ignoreCase = true)
                                val resultType = if (isPhoto) "Microsoft.Phone.Tasks.PhotoResult" else "Microsoft.Phone.Tasks.TaskEventArgs"
                                val evtObj = ManagedObject(resultType).apply {
                                    // TaskResult: None = 0, OK = 1, Cancel = 2
                                    val tr = if (result.cancelled) 2 else 1
                                    hostState["taskResult"] = tr
                                    hostState["result"] = if (result.cancelled) 0 else 1
                                    for ((key, value) in result.values) hostState[key] = value
                                    if (isPhoto && !result.cancelled) {
                                        hostState["originalFileName"] = result.values["fileName"] ?: "photo.jpg"
                                        val photoBytes = result.values["photoBase64"]?.let {
                                            runCatching { Base64.getDecoder().decode(it) }.getOrNull()
                                        } ?: MINIMAL_PNG_BYTES
                                        hostState["chosenPhoto"] = ManagedObject("System.IO.MemoryStream").apply {
                                            val buf = ByteArrayOutputStream()
                                            buf.write(photoBytes)
                                            hostState["streamBytes"] = buf
                                            hostState["position"] = 0
                                        }
                                    }
                                }
                                invokeDelegateCallback(
                                    del,
                                    listOf(
                                        task ?: ManagedObject("System.Object").apply { hostState["chooserResult"] = result },
                                        evtObj,
                                    ),
                                )
                            }
                        }
                    }
                    bridge.show(taskKind, props, callback)
                    return HostCallResult(true, null)
                }
                "add_Completed" -> {
                    task?.hostState?.set("Completed", args.firstOrNull())
                    return HostCallResult(true, null)
                }
                "remove_Completed" -> {
                    task?.hostState?.remove("Completed")
                    return HostCallResult(true, null)
                }
                else -> {
                    if (methodName.startsWith("set_")) {
                        task?.hostState?.set(methodName.removePrefix("set_"), args.firstOrNull())
                        return HostCallResult(true, null)
                    }
                    if (methodName.startsWith("get_")) {
                        return HostCallResult(true, task?.hostState?.get(methodName.removePrefix("get_")))
                    }
                }
            }
        }

        if (baseType == "System.Windows.Controls.MediaElement" || baseType == "Microsoft.Phone.Controls.MediaElement") {
            val bridge = mediaBridge ?: return HostCallResult(true, if (returnsValue) null else null)
            return when (methodName) {
                "set_Source" -> { bridge.setSource(receiver, resolveUriString(args.firstOrNull())); HostCallResult(true, null) }
                "get_Source" -> HostCallResult(true, bridge.getSource(receiver))
                "Play" -> { bridge.play(receiver); HostCallResult(true, null) }
                "Pause" -> { bridge.pause(receiver); HostCallResult(true, null) }
                "Stop" -> { bridge.stop(receiver); HostCallResult(true, null) }
                "set_Volume" -> { bridge.setVolume(receiver, asDouble(args.firstOrNull())); HostCallResult(true, null) }
                "get_Volume" -> HostCallResult(true, 1.0)
                "set_IsMuted" -> { bridge.setMuted(receiver, asBool(args.firstOrNull())); HostCallResult(true, null) }
                "get_IsMuted" -> HostCallResult(true, boolInt(false))
                "set_Loop" -> { bridge.setLoop(receiver, asBool(args.firstOrNull())); HostCallResult(true, null) }
                "get_CurrentState" -> HostCallResult(true, bridge.getState(receiver))
                "add_MediaEnded" -> { bridge.addMediaEnded(receiver, args.firstOrNull() as? ManagedDelegate); HostCallResult(true, null) }
                "add_MediaFailed" -> { bridge.addMediaFailed(receiver, args.firstOrNull() as? ManagedDelegate); HostCallResult(true, null) }
                else -> HostCallResult(false)
            }
        }

        if (receiver is ManagedObject && receiver.typeFullName == "System.Windows.Data.Binding") {
            return when (methodName) {
                "set_Path", "set_PropertyPath" -> {
                    receiver.hostState["path"] = args.firstOrNull()?.toString()
                    HostCallResult(true, null)
                }
                "set_Mode" -> { receiver.hostState["mode"] = args.firstOrNull()?.toString(); HostCallResult(true, null) }
                "set_Converter" -> { receiver.hostState["converter"] = args.firstOrNull(); HostCallResult(true, null) }
                "set_StringFormat" -> { receiver.hostState["stringFormat"] = args.firstOrNull()?.toString(); HostCallResult(true, null) }
                else -> HostCallResult(false)
            }
        }

        // IValueConverter.Convert / ConvertBack from a guest converter object.
        if ((methodName == "Convert" || methodName == "ConvertBack") &&
            receiver is ManagedObject && isConverterType(receiver.typeFullName)
        ) {
            return try {
                val converted = invokeDelegateCallback(
                    ManagedDelegate(receiver, null),
                    listOf(receiver, args[0], args.getOrNull(1), args.getOrNull(2), args.getOrNull(3)),
                )
                HostCallResult(true, converted)
            } catch (_: Exception) {
                HostCallResult(true, args.firstOrNull())
            }
        }

        // FrameworkElement.SetBinding / BindingOperations.SetBinding.
        if (methodName == "SetBinding" && args.size >= 2) {
            val targetNode = (receiver as? ManagedObject)?.visualNode
            val bindingObj = args[1] as? ManagedObject
            val path = bindingObj?.hostState?.get("path")?.toString()
            val property = when (val dp = args.firstOrNull()) {
                is ManagedObject -> dp.hostState["stringValue"]?.toString() ?: dp.typeFullName.substringAfterLast('.')
                else -> dp?.toString() ?: "Text"
            }
            if (targetNode != null && !path.isNullOrBlank()) {
                targetNode.bindings[property] = XamlBinding(path = path, targetProperty = property)
                return HostCallResult(true, null)
            }
        }

        return HostCallResult(false)
    }

    private fun resolveUriString(uri: Any?): String = when (uri) {
        is ManagedObject -> (uri.hostState["uri"] as? String)
            ?: (uri.hostState["stringValue"] as? String) ?: uri.typeFullName
        else -> uri?.toString() ?: ""
    }

    private fun isTaskType(type: String): Boolean =
        type.startsWith("Microsoft.Phone.Tasks.") &&
            (type.substringAfterLast('.').endsWith("Task") || type.substringAfterLast('.') == "ChooserBase")

    private fun isConverterType(type: String): Boolean =
        type.contains("Converter", ignoreCase = true) ||
            type == "System.Windows.Data.IValueConverter"

    private fun handleVisualElement(
        baseType: String,
        methodName: String,
        returnsValue: Boolean,
        target: ManagedObject,
        args: List<Any?>,
    ): HostCallResult {
        val node = target.visualNode
        when (methodName) {
            "FindName" -> {
                val wanted = args.firstOrNull()?.toString() ?: return HostCallResult(true, null)
                val found = node?.findByName(wanted) ?: return HostCallResult(true, null)
                return HostCallResult(true, wrapVisualNode(found))
            }
            "get_Dispatcher" -> return HostCallResult(true, dispatcherObject)
            "get_Resources" -> return HostCallResult(true, appResourcesWrapper)
            "get_NavigationService" -> return HostCallResult(true, navServiceObject)
            "get_NavigationContext" -> return HostCallResult(true, navContextObject)
            "get_Text", "get_Password" -> return HostCallResult(true, node?.text ?: "")
            "get_Content" -> return HostCallResult(true, target.hostState["contentObject"] ?: node?.text ?: "")
            "set_Text", "set_Password" -> {
                node?.text = formatClrValue(args.firstOrNull(), null)
                return HostCallResult(true, null)
            }
            "set_Content" -> {
                val contentVal = unwrapSlot(args.firstOrNull())
                if (contentVal is ManagedObject && contentVal.visualNode != null) {
                    target.hostState["contentObject"] = contentVal
                    node?.children?.clear()
                    node?.children?.add(contentVal.visualNode!!)
                    node?.text = ""
                } else {
                    target.hostState.remove("contentObject")
                    node?.text = formatClrValue(contentVal, null)
                }
                return HostCallResult(true, null)
            }
            "get_Header" -> return HostCallResult(true, node?.header ?: "")
            "set_Header" -> { node?.header = formatClrValue(args.firstOrNull(), null); return HostCallResult(true, null) }
            "get_Title" -> return HostCallResult(true, node?.title ?: "")
            "set_Title" -> { node?.title = formatClrValue(args.firstOrNull(), null); return HostCallResult(true, null) }
            "get_FontSize" -> return HostCallResult(true, (node?.fontSize ?: 20f).toDouble())
            "set_FontSize" -> { node?.fontSize = asDouble(args.firstOrNull()).toFloat(); return HostCallResult(true, null) }
            "get_Visibility" -> return HostCallResult(true, if (node?.visible != false) 0 else 1)
            "set_Visibility" -> { node?.visible = asInt(args.firstOrNull()) == 0; return HostCallResult(true, null) }
            "get_IsOpen", "get_IsRunning", "get_IsBusy" -> if (node != null) return HostCallResult(true, if (node.isOpen) 1 else 0)
            "set_IsOpen", "set_IsRunning", "set_IsBusy" -> if (node != null) {
                val open = asBool(args.firstOrNull())
                node.isOpen = open
                // Overlay controls are collapsed by the parser until opened; mirror that on state change.
                if (node.tag in setOf("RadModalWindow", "RadWindow", "RadBusyIndicator", "BusyIndicatorAnimation", "RadMessageBox")) node.visible = open
                return HostCallResult(true, null)
            }
            "get_IsEnabled" -> return HostCallResult(true, boolInt(node?.isEnabled != false))
            "set_IsEnabled" -> { node?.isEnabled = asBool(args.firstOrNull()); return HostCallResult(true, null) }
            "get_IsReadOnly" -> return HostCallResult(true, boolInt(node?.isReadOnly == true))
            "set_IsReadOnly" -> { node?.isReadOnly = asBool(args.firstOrNull()); return HostCallResult(true, null) }
            "get_IsChecked" -> return HostCallResult(true, boolInt(node?.isChecked == true))
            "set_IsChecked" -> { node?.isChecked = asBool(args.firstOrNull()); return HostCallResult(true, null) }
            "get_Value" -> return HostCallResult(true, node?.numericValue ?: 0.0)
            "set_Value" -> { node?.numericValue = asDouble(args.firstOrNull()); return HostCallResult(true, null) }
            "get_Minimum" -> return HostCallResult(true, node?.minimum ?: 0.0)
            "set_Minimum" -> { node?.minimum = asDouble(args.firstOrNull()); return HostCallResult(true, null) }
            "get_Maximum" -> return HostCallResult(true, node?.maximum ?: 100.0)
            "set_Maximum" -> { node?.maximum = asDouble(args.firstOrNull()); return HostCallResult(true, null) }
            "get_SelectedIndex" -> return HostCallResult(true, node?.selectedIndex ?: -1)
            "set_SelectedIndex" -> { node?.selectedIndex = asInt(args.firstOrNull()); return HostCallResult(true, null) }
            "get_SelectedItem" -> {
                val idx = node?.selectedIndex ?: -1
                if (node == null || idx < 0) return HostCallResult(true, null)
                val sourceValues = if (node.itemsSource != null) extractItemsSourceValues(node.itemsSource) else emptyList()
                val item = when {
                    idx in sourceValues.indices -> sourceValues[idx]
                    else -> {
                        val generated = node.children.filter { it.isGeneratedItem }
                        when {
                            idx in generated.indices -> generated[idx].dataContext
                            idx in node.items.indices -> node.items[idx]
                            else -> null
                        }
                    }
                }
                return HostCallResult(true, item)
            }
            "set_SelectedItem" -> {
                val targetItem = unwrapSlot(args.firstOrNull())
                if (node != null) {
                    if (targetItem == null) {
                        node.selectedIndex = -1
                    } else {
                        val sourceValues = if (node.itemsSource != null) extractItemsSourceValues(node.itemsSource) else emptyList()
                        val idx = if (sourceValues.isNotEmpty()) sourceValues.indexOf(targetItem) else node.items.indexOf(targetItem.toString())
                        node.selectedIndex = idx
                    }
                }
                return HostCallResult(true, null)
            }
            "ScrollIntoView" -> return HostCallResult(true, null)
            "RemoveBackEntry" -> {
                val removed = navigationService.removeBackEntry()
                val journal = removed?.let {
                    ManagedObject("System.Windows.Navigation.JournalEntry").apply {
                        hostState["source"] = ManagedObject("System.Uri").apply {
                            hostState["uri"] = it.sourceUri
                            hostState["stringValue"] = it.sourceUri
                        }
                    }
                }
                return HostCallResult(true, journal)
            }
            "get_Tag" -> return HostCallResult(true, node?.tagValue)
            "set_Tag" -> { node?.tagValue = args.firstOrNull(); return HostCallResult(true, null) }
            "get_DataContext" -> return HostCallResult(true, node?.dataContext)
            "set_DataContext" -> {
                node?.dataContext = unwrapClrBox(args.firstOrNull())
                if (node != null) applyBindings(node)
                return HostCallResult(true, null)
            }
            "set_ItemsSource" -> {
                val source = unwrapClrBox(args.firstOrNull())
                node?.itemsSource = source
                if (node != null) applyItemsSource(node, source)
                return HostCallResult(true, null)
            }
            "get_ItemsSource" -> return HostCallResult(true, node?.itemsSource)
            "set_ItemTemplate" -> {
                val template = args.firstOrNull() as? ManagedObject
                val key = template?.hostState?.get("templateKey")?.toString()
                if (key != null) {
                    val resolved = appResources[key]
                    if (resolved is org.lumiax.runtimes.silverlight.xaml.XamlDataTemplate) node?.itemTemplate = resolved
                }
                val currentNode = node
                if (currentNode != null && currentNode.itemsSource != null) {
                    applyItemsSource(currentNode, currentNode.itemsSource)
                }
                return HostCallResult(true, null)
            }
            "get_Name" -> return HostCallResult(true, node?.name ?: "")
            "set_Name" -> { node?.name = args.firstOrNull()?.toString(); return HostCallResult(true, null) }
            "get_FlowDirection" -> return HostCallResult(true, 0)
            "set_FlowDirection" -> return HostCallResult(true, null)
            "get_Width", "get_ActualWidth" -> return HostCallResult(true, (node?.width ?: 480f).toDouble())
            "set_Width" -> { node?.width = asDouble(args.firstOrNull()).toFloat(); return HostCallResult(true, null) }
            "get_Height", "get_ActualHeight" -> return HostCallResult(true, (node?.height ?: 800f).toDouble())
            "set_Height" -> { node?.height = asDouble(args.firstOrNull()).toFloat(); return HostCallResult(true, null) }
            "set_Foreground" -> {
                extractBrushColor(args.firstOrNull())?.let { node?.foreground = it }
                return HostCallResult(true, null)
            }
            "set_Background" -> {
                extractBrushColor(args.firstOrNull())?.let { node?.background = it }
                return HostCallResult(true, null)
            }
            "get_Children" -> {
                val col = ManagedObject("System.Windows.Controls.UIElementCollection").apply {
                    hostState["ownerNode"] = node
                }
                return HostCallResult(true, col)
            }
            "get_Items" -> {
                val col = ManagedObject("System.Windows.Controls.ItemCollection").apply {
                    hostState["ownerNode"] = node
                }
                return HostCallResult(true, col)
            }
            "get_RowDefinitions" -> {
                val col = target.hostState.getOrPut("rowDefinitions") {
                    ManagedObject("System.Windows.Controls.RowDefinitionCollection").apply {
                        hostState["list"] = ArrayList<Any?>()
                    }
                }
                return HostCallResult(true, col)
            }
            "get_ColumnDefinitions" -> {
                val col = target.hostState.getOrPut("columnDefinitions") {
                    ManagedObject("System.Windows.Controls.ColumnDefinitionCollection").apply {
                        hostState["list"] = ArrayList<Any?>()
                    }
                }
                return HostCallResult(true, col)
            }
            "get_Child" -> return HostCallResult(true, node?.children?.firstOrNull()?.let(::wrapVisualNode))
            "set_Child" -> {
                node?.children?.clear()
                (args.firstOrNull() as? ManagedObject)?.visualNode?.let { node?.children?.add(it) }
                return HostCallResult(true, null)
            }
            "get_NavigateUri" -> return HostCallResult(true, node?.navigateUri?.let { ManagedObject("System.Uri").apply { hostState["uri"] = it } })
            "set_NavigateUri" -> {
                val u = args.firstOrNull()
                node?.navigateUri = (u as? ManagedObject)?.hostState?.get("uri")?.toString() ?: u?.toString()
                return HostCallResult(true, null)
            }
            "Focus" -> return HostCallResult(true, 1)
            "OnNavigatedTo", "OnNavigatedFrom", "OnBackKeyPress", "SelectAll" -> return HostCallResult(true, null)
        }

        if (methodName.startsWith("add_") && node != null) {
            val eventName = methodName.removePrefix("add_")
            val del = args.firstOrNull() as? ManagedDelegate
            if (del != null) {
                node.programmaticDelegates.getOrPut(eventName) { ArrayList() }.add(del)
            }
            return HostCallResult(true, null)
        }
        if (methodName.startsWith("remove_") && node != null) {
            val eventName = methodName.removePrefix("remove_")
            val del = args.firstOrNull()
            if (del != null) {
                node.programmaticDelegates[eventName]?.remove(del)
            }
            return HostCallResult(true, null)
        }

        return HostCallResult(true, if (returnsValue) null else null)
    }

    /** Registers a guest CLR `IValueConverter` instance declared in XAML resources. */
    fun registerGuestValueConverter(key: String, converterInstance: ManagedObject) {
        val cb = invokeGuestMethodCallback ?: return
        bindingEngine.registerConverter(key, BindingEngine.ValueConverter { value, parameter ->
            runCatching {
                val targetTypeObj = ManagedObject("System.Type").apply { hostState["stringValue"] = "System.Object" }
                cb.invoke(converterInstance, "Convert", listOf(value, targetTypeObj, parameter, invariantCultureObject))
            }.getOrDefault(value)
        })
    }

    /** Re-evaluates live bindings and bound ItemsSource collections on the active visual tree. */
    fun refreshLiveBindings(root: XamlNode) {
        refreshNodeTreeRecursive(root, root.dataContext)
    }

    private fun refreshNodeTreeRecursive(node: XamlNode, inheritedContext: Any?) {
        if (node.dataContext == null && inheritedContext != null) node.dataContext = inheritedContext
        if (node.itemsSource != null) {
            boundItemsSourceNodes += node
        }
        applyBindings(node)
        for (child in node.children.toList()) {
            refreshNodeTreeRecursive(child, node.dataContext)
        }
    }

    /** Applies all bound properties of a node using its current data context. */
    fun applyBindings(node: XamlNode) {
        val context = node.dataContext
        for ((property, binding) in node.bindings) {
            if (property == "ItemsSource") continue
            val desc = BindingEngine.BindingDescription(
                path = binding.path,
                elementName = binding.elementName,
                mode = binding.mode,
                stringFormat = binding.stringFormat,
                converter = BindingEngine.Conversion(
                    converterKey = binding.converterKey,
                    parameter = binding.converterParameter,
                ),
                fallbackValue = binding.fallbackValue,
            )
            val value = bindingEngine.resolve(desc, context)
            val display = when (value) {
                null -> binding.fallbackValue ?: ""
                is String -> value
                else -> formatClrValue(value, null)
            }
            when (property) {
                "Text", "Content" -> node.text = display
                "Header", "Hint" -> node.header = display
                "Title" -> node.title = display
                "PlaceholderText", "Watermark" -> node.placeholder = display
                "Tag" -> node.tagValue = value
                "Visibility" -> node.visible = resolveVisibilityValue(value, display)
                "IsEnabled" -> node.isEnabled = asBool(value)
                "IsChecked" -> node.isChecked = asBool(value)
                "Background", "Fill" -> extractBrushColor(value)?.let { node.background = it }
                "Foreground" -> extractBrushColor(value)?.let { node.foreground = it }
                "BorderBrush", "Stroke" -> extractBrushColor(value)?.let { node.borderBrush = it }
                "HorizontalAlignment" -> node.horizontalAlignment = resolveHorizontalAlignmentValue(value, display)
                "VerticalAlignment" -> node.verticalAlignment = resolveVerticalAlignmentValue(value, display)
                "Source" -> {
                    val src = resolveUriString(value).trim()
                    node.imageSource = src.takeIf { it.isNotEmpty() }
                }
            }
        }
    }

    /** Expands an ItemsSource collection into XAML items using an optional DataTemplate. */
    fun applyItemsSource(node: XamlNode, source: Any?) {
        if (source != null) boundItemsSourceNodes += node else boundItemsSourceNodes.remove(node)
        val values = extractItemsSourceValues(source)
        node.renderedItemsSource = source
        node.items.clear()
        node.children.removeAll { it.isGeneratedItem }
        val template = node.itemTemplate
        if (template == null) {
            node.items.addAll(values.map { formatClrValue(it, null) })
            return
        }
        for (item in values) {
            val generated = try {
                XamlParser.parsePage(
                    xaml = template.rootXml,
                    appResources = appResources,
                    resolveUserControlXaml = { _, _ -> null },
                )
            } catch (e: Exception) {
                onDiagnosticNote("DataTemplate parse error: ${e.message}")
                null
            }
            if (generated != null) {
                generated.isGeneratedItem = true
                generated.dataContext = item
                applyBindingsRecursive(generated)
                node.children.add(generated)
            }
        }
    }

    private fun extractItemsSourceValues(source: Any?): List<Any?> = when (val unwrapped = unwrapClrBox(source)) {
        null -> emptyList()
        is ManagedArray -> unwrapped.elements.toList()
        is ManagedObject -> {
            val list = unwrapped.hostState["list"] as? List<*>
            val map = unwrapped.hostState["map"] as? Map<*, *>
            when {
                list != null -> list.toList()
                map != null -> map.values.toList()
                else -> emptyList()
            }
        }
        is List<*> -> unwrapped.toList()
        is Map<*, *> -> unwrapped.values.toList()
        is String -> listOf(unwrapped)
        else -> emptyList()
    }

    private fun notifyCollectionMutated(collection: ManagedObject) {
        @Suppress("UNCHECKED_CAST")
        val subs = (collection.hostState["collectionChanged"] as? List<ManagedDelegate>)?.toList().orEmpty()
        if (subs.isNotEmpty()) {
            val evt = ManagedObject("System.Collections.Specialized.NotifyCollectionChangedEventArgs")
            for (del in subs) {
                runCatching { invokeDelegateCallback(del, listOf(collection, evt)) }
            }
        }
        for (node in boundItemsSourceNodes.toList()) {
            if (unwrapClrBox(node.itemsSource) === collection) {
                applyItemsSource(node, node.itemsSource)
            }
        }
    }

    private fun readGuestPropertyForBinding(obj: ManagedObject, propName: String): Any? {
        val cb = invokeGuestMethodCallback
        val getter = assemblySet.findMethod(obj.typeFullName, "get_$propName", 0)
        if (cb != null && getter != null) {
            val raw = runCatching { cb.invoke(obj, "get_$propName", emptyList()) }.getOrNull()
            return boxClrReturnForBinding(raw, getter.second.returnType)
        }
        val fieldDef = assemblySet.collectInstanceFields(obj.typeFullName).firstOrNull {
            it.name == propName || it.name == "<${propName}>k__BackingField"
        }
        if (fieldDef != null) {
            val raw = obj.fields[fieldDef.name]
            return boxClrReturnForBinding(raw, fieldDef.typeTag)
        }
        return null
    }

    private fun boxClrReturnForBinding(raw: Any?, typeTag: CliTypeTag): Any? {
        val u = unwrapSlot(raw) ?: return null
        if (typeTag.kind == org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind.BOOLEAN || typeTag.typeName == "System.Boolean") {
            return asBool(u)
        }
        val tn = typeTag.typeName
        if (tn != null && u is Number) {
            val found = assemblySet.findType(tn)
            if (found != null) {
                val storage = GuestEnumStorage.forType(found.second)
                if (storage != null) {
                    return boxGuestEnum(found.first, tn, storage, u.toLong())
                }
            } else {
                val fwEnum = knownSilverlightFrameworkEnums[tn]
                if (fwEnum != null) {
                    return boxGuestEnum(null, tn, fwEnum.storage, u.toLong(), fwEnum.declaringAssembly)
                }
            }
        }
        return u
    }

    private fun resolveVisibilityValue(value: Any?, display: String): Boolean {
        val u = unwrapSlot(value)
        val enumBox = (u as? ManagedObject)?.hostState?.get("guestEnum") as? GuestEnumBox
        if (enumBox != null) return enumBox.value.toInt() == 0
        if (u is Boolean) return u
        if (u is Number) return u.toInt() == 0 // 0 = Visible, 1 = Collapsed
        return !display.equals("Collapsed", ignoreCase = true) && display != "1"
    }

    private fun resolveHorizontalAlignmentValue(value: Any?, display: String): String {
        val u = unwrapSlot(value)
        val ordinal = ((u as? ManagedObject)?.hostState?.get("guestEnum") as? GuestEnumBox)?.value?.toInt()
            ?: (u as? Number)?.toInt()
        return when (ordinal) {
            0 -> "Left"
            1 -> "Center"
            2 -> "Right"
            3 -> "Stretch"
            else -> display.ifBlank { "Stretch" }
        }
    }

    private fun resolveVerticalAlignmentValue(value: Any?, display: String): String {
        val u = unwrapSlot(value)
        val ordinal = ((u as? ManagedObject)?.hostState?.get("guestEnum") as? GuestEnumBox)?.value?.toInt()
            ?: (u as? Number)?.toInt()
        return when (ordinal) {
            0 -> "Top"
            1 -> "Center"
            2 -> "Bottom"
            3 -> "Stretch"
            else -> display.ifBlank { "Stretch" }
        }
    }

    /** Recursively applies bindings to a subtree, inheriting the data context. */
    fun applyBindingsRecursive(node: XamlNode, inheritedContext: Any? = null) {
        if (node.dataContext == null && inheritedContext != null) node.dataContext = inheritedContext
        applyBindings(node)
        for (child in node.children) applyBindingsRecursive(child, node.dataContext)
    }

    private fun handleString(
        methodName: String,
        receiver: String?,
        args: List<Any?>,
        parameterTypes: List<CliTypeTag>? = null,
    ): HostCallResult {
        val s = receiver ?: ""
        val firstParamIsChar = parameterTypes?.firstOrNull()?.let {
            it.kind == org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind.CHAR || it.typeName == "System.Char"
        } == true
        fun isIgnoreCaseComparison(arg: Any?): Boolean {
            val code = ((unwrapSlot(arg) as? ManagedObject)?.hostState?.get("guestEnum") as? GuestEnumBox)?.value?.toInt()
                ?: (unwrapSlot(arg) as? Number)?.toInt()
            return code == 1 || code == 3 || code == 5
        }
        fun extractTrimChars(arg: Any?): CharArray? {
            val arr = unwrapSlot(arg) as? ManagedArray ?: return null
            if (arr.length == 0) return null
            return CharArray(arr.length) { i -> (asInt(arr.elements[i]) and 0xffff).toChar() }
        }
        return when (methodName) {
            "Concat" -> {
                if (args.size == 1 && args[0] is ManagedArray) {
                    val arr = args[0] as ManagedArray
                    HostCallResult(true, arr.elements.joinToString("") { formatClrValue(it, null) })
                } else {
                    HostCallResult(true, args.joinToString("") { formatClrValue(it, null) })
                }
            }
            "Format" -> {
                val fmtArgs = args.dropWhile { it is ManagedObject && it.typeFullName.contains("CultureInfo") }
                val template = fmtArgs.firstOrNull()?.toString() ?: ""
                val values = if (fmtArgs.size == 2 && fmtArgs[1] is ManagedArray) {
                    (fmtArgs[1] as ManagedArray).elements.toList()
                } else {
                    fmtArgs.drop(1)
                }
                HostCallResult(true, formatDotNetTemplate(template, values))
            }
            "CompareOrdinal", "Compare" -> {
                if (args.size >= 5) {
                    val a = unwrapSlot(args.getOrNull(0))?.toString()
                    val b = unwrapSlot(args.getOrNull(2))?.toString()
                    val len = asInt(args.getOrNull(4)).coerceAtLeast(0)
                    val ign = methodName == "Compare" && args.size >= 6 &&
                        (asBool(args[5]) || isIgnoreCaseComparison(args[5]))
                    val cmp = when {
                        a == null && b == null -> 0
                        a == null -> -1
                        b == null -> 1
                        len == 0 -> 0
                        else -> {
                            val aStart = asInt(args[1]).coerceIn(0, a.length)
                            val bStart = asInt(args[3]).coerceIn(0, b.length)
                            val subA = a.substring(aStart, (aStart + len).coerceAtMost(a.length))
                            val subB = b.substring(bStart, (bStart + len).coerceAtMost(b.length))
                            subA.compareTo(subB, ignoreCase = ign)
                        }
                    }
                    HostCallResult(true, cmp)
                } else {
                    val a = unwrapSlot(args.getOrNull(0))?.toString()
                    val b = unwrapSlot(args.getOrNull(1))?.toString()
                    val ign = methodName == "Compare" && args.size >= 3 &&
                        (asBool(args[2]) || isIgnoreCaseComparison(args[2]))
                    val cmp = when {
                        a === b -> 0
                        a == null -> -1
                        b == null -> 1
                        ign -> a.compareTo(b, ignoreCase = true)
                        else -> a.compareTo(b)
                    }
                    HostCallResult(true, cmp)
                }
            }
            "IsNullOrEmpty" -> HostCallResult(true, boolInt(unwrapSlot(args.firstOrNull())?.toString().isNullOrEmpty()))
            "IsNullOrWhiteSpace" -> HostCallResult(true, boolInt(unwrapSlot(args.firstOrNull())?.toString().isNullOrBlank()))
            "op_Equality", "Equals" -> {
                val a = if (receiver != null) s else unwrapSlot(args.getOrNull(0))?.toString()
                val b = if (receiver != null) unwrapSlot(args.getOrNull(0))?.toString() else unwrapSlot(args.getOrNull(1))?.toString()
                val compArg = if (receiver != null) args.getOrNull(1) else args.getOrNull(2)
                val ign = isIgnoreCaseComparison(compArg)
                val eq = if (a == null || b == null) a == b else a.equals(b, ignoreCase = ign)
                HostCallResult(true, boolInt(eq))
            }
            "op_Inequality" -> {
                val a = unwrapSlot(args.getOrNull(0))?.toString()
                val b = unwrapSlot(args.getOrNull(1))?.toString()
                HostCallResult(true, boolInt(a != b))
            }
            "get_Length" -> HostCallResult(true, s.length)
            "get_Chars" -> HostCallResult(true, s[asInt(args.firstOrNull())].code)
            "Trim" -> {
                val chars = extractTrimChars(args.firstOrNull())
                HostCallResult(true, if (chars != null) s.trim(*chars) else s.trim())
            }
            "TrimStart" -> {
                val chars = extractTrimChars(args.firstOrNull())
                HostCallResult(true, if (chars != null) s.trimStart(*chars) else s.trimStart())
            }
            "TrimEnd" -> {
                val chars = extractTrimChars(args.firstOrNull())
                HostCallResult(true, if (chars != null) s.trimEnd(*chars) else s.trimEnd())
            }
            "ToLower", "ToLowerInvariant" -> HostCallResult(true, s.lowercase(Locale.ROOT))
            "ToUpper", "ToUpperInvariant" -> HostCallResult(true, s.uppercase(Locale.ROOT))
            "Contains" -> HostCallResult(true, boolInt(s.contains(unwrapSlot(args.firstOrNull())?.toString() ?: "")))
            "StartsWith" -> {
                val prefix = unwrapSlot(args.getOrNull(0))?.toString() ?: ""
                val ign = isIgnoreCaseComparison(args.getOrNull(1))
                HostCallResult(true, boolInt(s.startsWith(prefix, ignoreCase = ign)))
            }
            "EndsWith" -> {
                val suffix = unwrapSlot(args.getOrNull(0))?.toString() ?: ""
                val ign = isIgnoreCaseComparison(args.getOrNull(1))
                HostCallResult(true, boolInt(s.endsWith(suffix, ignoreCase = ign)))
            }
            "IndexOf" -> {
                val a0 = unwrapSlot(args.getOrNull(0))
                val startIdx = if (args.size >= 2 && parameterTypes?.getOrNull(1)?.typeName == "System.Int32") {
                    asInt(args[1]).coerceIn(0, s.length)
                } else 0
                val lastIsComparison = args.size >= 2 && (
                    parameterTypes?.lastOrNull()?.typeName?.endsWith("StringComparison") == true ||
                        (parameterTypes == null && unwrapSlot(args.lastOrNull()) is ManagedObject)
                    )
                val ign = if (lastIsComparison) isIgnoreCaseComparison(args.lastOrNull()) else false
                val idx = if (firstParamIsChar || a0 is Char || (parameterTypes == null && a0 is Int)) {
                    val ch = if (a0 is Char) a0 else (asInt(a0) and 0xffff).toChar()
                    s.indexOf(ch, startIndex = startIdx, ignoreCase = ign)
                } else {
                    s.indexOf(a0?.toString() ?: "", startIndex = startIdx, ignoreCase = ign)
                }
                HostCallResult(true, idx)
            }
            "LastIndexOf" -> {
                val a0 = unwrapSlot(args.getOrNull(0))
                val startIdx = if (args.size >= 2 && parameterTypes?.getOrNull(1)?.typeName == "System.Int32") {
                    asInt(args[1]).coerceIn(0, (s.length - 1).coerceAtLeast(0))
                } else (s.length - 1).coerceAtLeast(0)
                val lastIsComparison = args.size >= 2 && (
                    parameterTypes?.lastOrNull()?.typeName?.endsWith("StringComparison") == true ||
                        (parameterTypes == null && unwrapSlot(args.lastOrNull()) is ManagedObject)
                    )
                val ign = if (lastIsComparison) isIgnoreCaseComparison(args.lastOrNull()) else false
                val idx = if (s.isEmpty()) -1
                else if (firstParamIsChar || a0 is Char || (parameterTypes == null && a0 is Int)) {
                    val ch = if (a0 is Char) a0 else (asInt(a0) and 0xffff).toChar()
                    s.lastIndexOf(ch, startIndex = startIdx, ignoreCase = ign)
                } else {
                    s.lastIndexOf(a0?.toString() ?: "", startIndex = startIdx, ignoreCase = ign)
                }
                HostCallResult(true, idx)
            }
            "Substring" -> {
                val start = asInt(args.getOrNull(0)).coerceIn(0, s.length)
                val out = if (args.size >= 2) {
                    val len = asInt(args[1]).coerceIn(0, s.length - start)
                    s.substring(start, start + len)
                } else s.substring(start)
                HostCallResult(true, out)
            }
            "Replace" -> {
                val a0 = unwrapSlot(args.getOrNull(0))
                val a1 = unwrapSlot(args.getOrNull(1))
                val out = if (firstParamIsChar || a0 is Char) {
                    val oldCh = if (a0 is Char) a0 else (asInt(a0) and 0xffff).toChar()
                    val newCh = if (a1 is Char) a1 else (asInt(a1) and 0xffff).toChar()
                    s.replace(oldCh, newCh)
                } else {
                    s.replace(a0?.toString() ?: "", a1?.toString() ?: "")
                }
                HostCallResult(true, out)
            }
            "Join" -> {
                val sep = args.getOrNull(0)?.toString() ?: ""
                val second = unwrapSlot(args.getOrNull(1))
                val items = when (second) {
                    is ManagedArray -> second.elements.map { formatClrValue(it, null) }
                    is ManagedObject -> (second.hostState["list"] as? List<*>)?.map { formatClrValue(it, null) }.orEmpty()
                    else -> emptyList()
                }
                HostCallResult(true, items.joinToString(sep))
            }
            "PadLeft" -> {
                val width = asInt(args.getOrNull(0))
                val padChar = args.getOrNull(1)?.let { asInt(it).toChar() } ?: ' '
                HostCallResult(true, s.padStart(width, padChar))
            }
            "PadRight" -> {
                val width = asInt(args.getOrNull(0))
                val padChar = args.getOrNull(1)?.let { asInt(it).toChar() } ?: ' '
                HostCallResult(true, s.padEnd(width, padChar))
            }
            "Split" -> {
                val sepArg = unwrapSlot(args.firstOrNull())
                val delims = when (sepArg) {
                    null -> arrayOf(" ", "\t", "\r", "\n")
                    is ManagedArray -> if (sepArg.length == 0) {
                        arrayOf(" ", "\t", "\r", "\n")
                    } else {
                        sepArg.elements.mapNotNull {
                            when (it) {
                                is Char -> it.toString()
                                is Number -> (it.toInt() and 0xffff).toChar().toString()
                                is String -> it
                                else -> null
                            }
                        }.toTypedArray()
                    }
                    is Char -> arrayOf(sepArg.toString())
                    is Number -> arrayOf((sepArg.toInt() and 0xffff).toChar().toString())
                    is String -> arrayOf(sepArg)
                    else -> arrayOf(" ")
                }
                // Overloads: Split(char[]), Split(char[], int count), Split(char[], StringSplitOptions), Split(char[], int count, StringSplitOptions)
                var maxCount = 0
                var removeEmpty = false
                if (args.size == 2) {
                    val p1Name = parameterTypes?.getOrNull(1)?.typeName
                    if (p1Name == "System.StringSplitOptions") {
                        removeEmpty = asInt(args[1]) == 1
                    } else if (p1Name == "System.Int32") {
                        maxCount = asInt(args[1])
                    } else {
                        // Fallback when signature unavailable: StringSplitOptions is 0 or 1
                        val v1 = asInt(args[1])
                        if (v1 == 1 && parameterTypes == null) removeEmpty = true else maxCount = v1
                    }
                } else if (args.size >= 3) {
                    maxCount = asInt(args[1])
                    removeEmpty = asInt(args[2]) == 1
                }
                var parts = if (delims.isEmpty()) {
                    listOf(s)
                } else if (!removeEmpty && maxCount > 0) {
                    s.split(*delims, limit = maxCount)
                } else {
                    s.split(*delims)
                }
                if (removeEmpty) {
                    parts = parts.filter { it.isNotEmpty() }
                    if (maxCount > 0 && parts.size > maxCount) {
                        // Re-split with limit after skipping empty segments if needed
                        parts = parts.take(maxCount - 1) + listOf(parts.drop(maxCount - 1).joinToString(delims.firstOrNull() ?: ""))
                    }
                }
                val arr = ManagedArray("System.String", parts.size) { "" }
                parts.forEachIndexed { i, p -> arr.elements[i] = p }
                HostCallResult(true, arr)
            }
            "ToCharArray" -> {
                val arr = ManagedArray("System.Char", s.length) { 0 }
                s.forEachIndexed { i, c -> arr.elements[i] = c.code }
                HostCallResult(true, arr)
            }
            else -> HostCallResult(false)
        }
    }

    private fun handleMath(methodName: String, args: List<Any?>): HostCallResult {
        val a0 = args.getOrNull(0)
        val a1 = args.getOrNull(1)
        val isFloating = a0 is Double || a0 is Float || a1 is Double || a1 is Float
        return when (methodName) {
            "Abs" -> HostCallResult(true, if (isFloating) abs(asDouble(a0)) else if (a0 is Long) abs(a0) else abs(asInt(a0)))
            "Max" -> HostCallResult(true, if (isFloating) max(asDouble(a0), asDouble(a1)) else if (a0 is Long || a1 is Long) max(asLong(a0), asLong(a1)) else max(asInt(a0), asInt(a1)))
            "Min" -> HostCallResult(true, if (isFloating) min(asDouble(a0), asDouble(a1)) else if (a0 is Long || a1 is Long) min(asLong(a0), asLong(a1)) else min(asInt(a0), asInt(a1)))
            "Round" -> HostCallResult(true, asDouble(a0).roundToLong().toDouble())
            "Floor" -> HostCallResult(true, floor(asDouble(a0)))
            "Ceiling" -> HostCallResult(true, ceil(asDouble(a0)))
            "Sqrt" -> HostCallResult(true, sqrt(asDouble(a0)))
            "Pow" -> HostCallResult(true, asDouble(a0).pow(asDouble(a1)))
            "Sin" -> HostCallResult(true, kotlin.math.sin(asDouble(a0)))
            "Cos" -> HostCallResult(true, kotlin.math.cos(asDouble(a0)))
            "Tan" -> HostCallResult(true, kotlin.math.tan(asDouble(a0)))
            "Asin" -> HostCallResult(true, kotlin.math.asin(asDouble(a0)))
            "Acos" -> HostCallResult(true, kotlin.math.acos(asDouble(a0)))
            "Atan" -> HostCallResult(true, kotlin.math.atan(asDouble(a0)))
            "Atan2" -> HostCallResult(true, kotlin.math.atan2(asDouble(a0), asDouble(a1)))
            "Sinh" -> HostCallResult(true, kotlin.math.sinh(asDouble(a0)))
            "Cosh" -> HostCallResult(true, kotlin.math.cosh(asDouble(a0)))
            "Tanh" -> HostCallResult(true, kotlin.math.tanh(asDouble(a0)))
            "Log" -> HostCallResult(true, kotlin.math.ln(asDouble(a0)))
            "Log10" -> HostCallResult(true, kotlin.math.log10(asDouble(a0)))
            "Exp" -> HostCallResult(true, kotlin.math.exp(asDouble(a0)))
            "Sign" -> HostCallResult(true, kotlin.math.sign(asDouble(a0)).toInt())
            "Truncate" -> HostCallResult(true, kotlin.math.truncate(asDouble(a0)))
            else -> HostCallResult(false)
        }
    }

    private fun handleConvert(methodName: String, args: List<Any?>): HostCallResult {
        val v = args.firstOrNull()
        return when (methodName) {
            "ToInt32" -> HostCallResult(true, when (v) {
                null -> 0
                is Number -> v.toInt()
                is Boolean -> boolInt(v)
                else -> v.toString().trim().toIntOrNull() ?: 0
            })
            "ToInt64" -> HostCallResult(true, when (v) {
                null -> 0L
                is Number -> v.toLong()
                else -> v.toString().trim().toLongOrNull() ?: 0L
            })
            "ToDouble" -> HostCallResult(true, when (v) {
                null -> 0.0
                is Number -> v.toDouble()
                else -> v.toString().trim().toDoubleOrNull() ?: 0.0
            })
            "ToBoolean" -> HostCallResult(true, boolInt(asBool(v)))
            "ToString" -> HostCallResult(true, formatClrValue(v, null))
            "ToBase64String" -> {
                val arr = unwrapSlot(v) as? ManagedArray ?: return HostCallResult(true, "")
                val offset = if (args.size >= 3) asInt(args[1]).coerceIn(0, arr.length) else 0
                val len = if (args.size >= 3) asInt(args[2]).coerceIn(0, arr.length - offset) else arr.length
                val raw = ByteArray(len) { idx -> (asInt(arr.elements[offset + idx]) and 0xFF).toByte() }
                HostCallResult(true, Base64.getEncoder().encodeToString(raw))
            }
            "FromBase64String" -> {
                val text = unwrapSlot(v)?.toString()?.trim().orEmpty()
                val decoded = if (text.isEmpty()) ByteArray(0) else Base64.getDecoder().decode(text)
                val arr = ManagedArray("System.Byte", decoded.size) { 0 }
                decoded.forEachIndexed { idx, b -> arr.elements[idx] = b.toInt() and 0xFF }
                HostCallResult(true, arr)
            }
            else -> HostCallResult(false)
        }
    }

    private fun initExistingHostInstance(baseType: String, instance: ManagedObject, args: List<Any?>) {
        when (baseType) {
            "System.Version" -> instance.setGuestVersion(GuestVersion.create(args))
            "System.Uri" -> {
                instance.hostState["uri"] = args.firstOrNull()?.toString() ?: ""
                instance.hostState["stringValue"] = instance.hostState["uri"]
            }
            "System.Text.StringBuilder" -> {
                instance.hostState["sb"] = StringBuilder(args.firstOrNull()?.toString() ?: "")
            }
            "System.Collections.Generic.List",
            "System.Collections.ObjectModel.ObservableCollection",
            "System.Collections.ObjectModel.Collection" -> {
                instance.hostState.putIfAbsent("list", ArrayList<Any?>())
            }
            "System.Collections.Generic.Dictionary" -> {
                instance.hostState.putIfAbsent("map", LinkedHashMap<Any?, Any?>())
                val comparer = unwrapSlot(args.firstOrNull()) as? ManagedObject
                if (comparer?.hostState?.get("ignoreCase") == true) {
                    instance.hostState["ignoreCase"] = true
                    instance.hostState.putIfAbsent("originalKeys", LinkedHashMap<String, Any?>())
                }
            }
            "System.Data.Linq.DataContext" -> {
                dataLinqLayer.initDataContextInstance(instance, args)
            }
            else -> {
                if (instance.visualNode == null) {
                    xamlTagForControlType(baseType)?.let { tag ->
                        val node = XamlNode(tag = tag)
                        instance.visualNode = node
                        nodeWrapperCache[node.id] = instance
                    }
                }
            }
        }
    }

    private fun xamlTagForControlType(baseType: String): String? = when (baseType) {
        "System.Windows.Controls.TextBlock" -> "TextBlock"
        "System.Windows.Controls.Button" -> "Button"
        "System.Windows.Controls.HyperlinkButton" -> "HyperlinkButton"
        "System.Windows.Controls.Primitives.ToggleButton" -> "ToggleButton"
        "System.Windows.Controls.TextBox" -> "TextBox"
        "System.Windows.Controls.PasswordBox" -> "PasswordBox"
        "System.Windows.Controls.CheckBox" -> "CheckBox"
        "System.Windows.Controls.RadioButton" -> "RadioButton"
        "System.Windows.Controls.StackPanel" -> "StackPanel"
        "System.Windows.Controls.Grid" -> "Grid"
        "System.Windows.Controls.Canvas" -> "Canvas"
        "System.Windows.Controls.Border" -> "Border"
        "System.Windows.Controls.Image" -> "Image"
        "System.Windows.Controls.ScrollViewer" -> "ScrollViewer"
        "System.Windows.Controls.ListBox" -> "ListBox"
        "System.Windows.Controls.ItemsControl" -> "ItemsControl"
        "System.Windows.Controls.ContentControl",
        "System.Windows.Controls.ContentPresenter",
        "System.Windows.Controls.UserControl",
        "System.Windows.Controls.Control",
        "System.Windows.Controls.Panel",
        "System.Windows.FrameworkElement",
        "System.Windows.UIElement" -> "UserControl"
        "System.Windows.Controls.Viewbox" -> "Viewbox"
        "System.Windows.Controls.Primitives.Popup" -> "Grid"
        "System.Windows.Controls.ProgressBar" -> "ProgressBar"
        "System.Windows.Controls.Slider" -> "Slider"
        "System.Windows.Shapes.Rectangle" -> "Rectangle"
        "System.Windows.Shapes.Ellipse" -> "Ellipse"
        "System.Windows.Shapes.Line" -> "Line"
        "System.Windows.Shapes.Path" -> "Path"
        "Microsoft.Phone.Controls.WebBrowser" -> "WebBrowser"
        "Microsoft.Phone.Controls.Pivot" -> "Pivot"
        "Microsoft.Phone.Controls.PivotItem" -> "PivotItem"
        "Microsoft.Phone.Controls.Panorama" -> "Panorama"
        "Microsoft.Phone.Controls.PanoramaItem" -> "PanoramaItem"
        "Microsoft.Phone.Controls.PhoneApplicationPage" -> "PhoneApplicationPage"
        "Microsoft.Phone.Controls.PhoneApplicationFrame",
        "System.Windows.Controls.Frame" -> "Frame"
        else -> null
    }

    private fun extractBrushColor(brush: Any?): XamlColor? = when (brush) {
        is XamlColor -> brush
        is ManagedObject -> brush.hostState["color"] as? XamlColor
        is String -> XamlColor.parse(brush)
        else -> null
    }

    private fun extractColorArgb(value: Any?): Long = when (value) {
        is XamlColor -> value.argb and 0xFFFFFFFFL
        is ManagedObject -> (value.hostState["color"] as? XamlColor)?.argb?.and(0xFFFFFFFFL)
            ?: (value.hostState["argb"] as? Long)?.and(0xFFFFFFFFL)
            ?: 0L
        is String -> XamlColor.parse(value)?.argb?.and(0xFFFFFFFFL) ?: 0L
        is Number -> value.toLong() and 0xFFFFFFFFL
        else -> 0L
    }

    private fun formatDotNetTemplate(template: String, values: List<Any?>): String =
        Regex("\\{(\\d+)(?::([^}]+))?\\}").replace(template) { m ->
            val index = m.groupValues[1].toIntOrNull() ?: return@replace m.value
            val fmt = m.groupValues.getOrNull(2)?.takeIf { it.isNotEmpty() }
            if (index in values.indices) formatClrValue(values[index], fmt) else m.value
        }

    private fun formatClrValue(value: Any?, format: String?): String {
        val unwrapped = unwrapSlot(value) ?: return ""
        return when (unwrapped) {
            is String -> unwrapped
            is Char -> unwrapped.toString()
            is Boolean -> if (unwrapped) "True" else "False"
            is Double, is Float -> {
                val d = (unwrapped as Number).toDouble()
                if (format != null && (format.startsWith("F", ignoreCase = true) || format.startsWith("N", ignoreCase = true))) {
                    val digits = format.substring(1).toIntOrNull() ?: 2
                    String.format(Locale.US, "%.${digits}f", d)
                } else if (d == d.toLong().toDouble()) {
                    d.toLong().toString()
                } else {
                    d.toString()
                }
            }
            is Int, is Long -> unwrapped.toString()
            is ManagedObject -> (unwrapped.hostState["stringValue"] as? String)
                ?: (unwrapped.hostState["sb"] as? StringBuilder)?.toString()
                ?: unwrapped.visualNode?.text?.takeIf { it.isNotEmpty() }
                ?: unwrapped.typeFullName
            else -> unwrapped.toString()
        }
    }

    private fun unwrapSlot(value: Any?): Any? = if (value is ManagedSlotRef) value.get() else value

    private fun unwrapClrBox(value: Any?): Any? = unwrapSlot(value)

    private fun clrEquals(a: Any?, b: Any?): Boolean {
        val u1 = unwrapSlot(a)
        val u2 = unwrapSlot(b)
        if (u1 is Number && u2 is Number) {
            return if (u1 is Double || u2 is Double) u1.toDouble() == u2.toDouble() else u1.toLong() == u2.toLong()
        }
        return u1 == u2
    }

    private fun asInt(v: Any?): Int = when (val u = unwrapSlot(v)) {
        null -> 0
        is Int -> u
        is Char -> u.code
        is Long -> u.toInt()
        is Number -> u.toInt()
        is Boolean -> if (u) 1 else 0
        else -> u.toString().toIntOrNull() ?: 0
    }

    private fun asLong(v: Any?): Long = when (val u = unwrapSlot(v)) {
        null -> 0L
        is Long -> u
        is Number -> u.toLong()
        is Boolean -> if (u) 1L else 0L
        else -> u.toString().toLongOrNull() ?: 0L
    }

    private fun asDouble(v: Any?): Double = when (val u = unwrapSlot(v)) {
        null -> 0.0
        is Number -> u.toDouble()
        else -> u.toString().toDoubleOrNull() ?: 0.0
    }

    private fun asBool(v: Any?): Boolean = when (val u = unwrapSlot(v)) {
        null -> false
        is Boolean -> u
        is Number -> u.toInt() != 0
        else -> u.toString().equals("true", ignoreCase = true)
    }

    private fun boolInt(value: Boolean): Int = if (value) 1 else 0

    /**
     * ECMA-335 generic type names use a backtick arity suffix (`List`1`) and may
     * be followed by instantiated arguments (`List`1<System.String>`). Host
     * dispatch matches the open generic definition, so strip both.
     */
    /** Concrete collection types the host backs with a plain list (`Collection<T>` and `ObservableCollection<T>`). */
    private fun isListBackedCollection(baseType: String): Boolean =
        baseType == "System.Collections.ObjectModel.ObservableCollection" ||
            baseType == "System.Collections.ObjectModel.Collection" ||
            baseType == "System.Collections.ObjectModel.ReadOnlyCollection" ||
            baseType == "System.Collections.Generic.Dictionary/KeyCollection" ||
            baseType == "System.Collections.Generic.Dictionary+KeyCollection" ||
            baseType == "System.Collections.Generic.Dictionary/ValueCollection" ||
            baseType == "System.Collections.Generic.Dictionary+ValueCollection"

    private fun normalizeClrTypeName(raw: String): String =
        raw.substringBefore('<').replace(Regex("`\\d+"), "")

    /**
     * Guest structs are modelled as shared [ManagedObject]s; storing one in a collection must copy it,
     * otherwise later mutation of the original variable (e.g. Json.NET's `_currentPosition`) rewrites
     * the stored element too.
     */
    private fun copyIfGuestStruct(v: Any?): Any? {
        val o = v as? ManagedObject ?: return v
        if (assemblySet.findType(o.typeFullName)?.second?.baseTypeFullName != "System.ValueType") return v
        return ManagedObject(o.typeFullName).also { c ->
            c.fields.putAll(o.fields)
            c.hostState.putAll(o.hostState)
        }
    }

    private fun blockElementSize(t: String): Int = when (t) {
        "System.Byte", "System.SByte", "System.Boolean" -> 1
        "System.Int16", "System.UInt16", "System.Char" -> 2
        "System.Int32", "System.UInt32", "System.Single" -> 4
        "System.Int64", "System.UInt64", "System.Double" -> 8
        else -> managedFault("System.ArgumentException")
    }

    private fun blockPut(b: java.nio.ByteBuffer, t: String, size: Int, v: Any?) {
        val u = unwrapSlot(v)
        val bits: Long = when (u) {
            null -> 0L
            is Char -> u.code.toLong()
            is Boolean -> if (u) 1L else 0L
            is Float -> java.lang.Float.floatToIntBits(u).toLong()
            is Double -> java.lang.Double.doubleToLongBits(u)
            is Number -> if (t == "System.Single") java.lang.Float.floatToIntBits(u.toFloat()).toLong()
                else if (t == "System.Double") java.lang.Double.doubleToLongBits(u.toDouble()) else u.toLong()
            else -> 0L
        }
        when (size) { 1 -> b.put(bits.toByte()); 2 -> b.putShort(bits.toShort()); 4 -> b.putInt(bits.toInt()); else -> b.putLong(bits) }
    }

    private fun blockGet(b: java.nio.ByteBuffer, t: String, size: Int): Any = when (t) {
        "System.Byte" -> b.get().toInt() and 0xff
        "System.SByte" -> b.get().toInt()
        "System.Boolean" -> b.get().toInt()
        "System.Int16" -> b.short.toInt()
        "System.UInt16" -> b.short.toInt() and 0xffff
        "System.Char" -> b.short.toInt() and 0xffff
        "System.Int32", "System.UInt32" -> b.int
        "System.Single" -> b.float
        "System.Double" -> b.double
        else -> b.long
    }

    private fun isDelegateType(baseType: String): Boolean {
        val tdBase = assemblySet.findType(baseType)?.second?.baseTypeFullName
        if (tdBase == "System.MulticastDelegate" || tdBase == "System.Delegate") return true
        return baseType.endsWith("EventHandler") ||
            baseType.endsWith("Callback") ||
            baseType.endsWith("Handler") ||
            baseType.endsWith("Delegate") ||
            baseType == "System.Action" ||
            baseType == "System.Func" ||
            baseType == "System.Predicate" ||
            baseType == "System.Comparison" ||
            baseType == "System.Converter" ||
            baseType == "System.Threading.ThreadStart" ||
            baseType == "System.Threading.ParameterizedThreadStart"
    }

    private fun isUiType(baseType: String): Boolean =
        baseType.startsWith("System.Windows.") ||
            baseType.startsWith("Microsoft.Phone.Controls.") ||
            baseType in setOf("Microsoft.Phone.Shell.ApplicationBar", "Microsoft.Phone.Shell.ApplicationBarIconButton", "Microsoft.Phone.Shell.ApplicationBarMenuItem")

    private fun isUnimplementedExternalNamespace(baseType: String): Boolean =
        baseType.startsWith("System.") ||
            baseType.startsWith("Microsoft.") ||
            baseType.startsWith("Windows.") ||
            baseType.startsWith("GoogleAds") ||
            baseType.startsWith("AdDuplex") ||
            baseType.startsWith("InMobi") ||
            baseType.startsWith("MobFox")

    /**
     * VisualTreeHelper statics over the XAML node tree. Returns null for methods this helper
     * does not own, so the caller can fall through to the generic handling.
     */
    private fun handleVisualTreeHelper(methodName: String, args: List<Any?>): HostCallResult? {
        val target = unwrapSlot(args.firstOrNull())
        val node = (target as? ManagedObject)?.visualNode
        return when (methodName) {
            "GetChildrenCount" -> {
                if (target == null) throw SilverlightExecutionException("ArgumentNullException: reference")
                HostCallResult(true, node?.children?.size ?: 0)
            }
            "GetChild" -> {
                if (target == null) throw SilverlightExecutionException("ArgumentNullException: reference")
                val index = asInt(args.getOrNull(1))
                val child = node?.children?.getOrNull(index)
                    ?: throw SilverlightExecutionException("ArgumentOutOfRangeException: child index $index")
                HostCallResult(true, wrapVisualNode(child))
            }
            "GetParent" -> {
                val parent = node?.let { findVisualParent(it.id) }
                HostCallResult(true, parent?.let(::wrapVisualNode))
            }
            else -> null
        }
    }

    /** Finds the parent of [childId] by walking the visual tree from the application root. */
    private fun findVisualParent(childId: Int): XamlNode? {
        val root = (applicationObject.hostState["rootVisual"] as? ManagedObject)?.visualNode ?: return null
        return parentWithin(root, childId)
    }

    private fun parentWithin(node: XamlNode, childId: Int): XamlNode? {
        if (node.children.any { it.id == childId }) return node
        for (child in node.children) {
            parentWithin(child, childId)?.let { return it }
        }
        return null
    }

    private fun defaultReturnForUnimplemented(methodName: String): Any? = when {
        methodName.startsWith("get_Is") || methodName.startsWith("get_Can") || methodName.startsWith("get_Has") -> 0
        methodName.startsWith("get_Count") || methodName.startsWith("get_Length") -> 0
        else -> null
    }

    private fun defaultReturnForWinRtMethod(
        baseType: String,
        methodName: String,
        returnType: org.lumiax.runtimes.silverlight.clr.CliTypeTag?,
    ): Any? {
        val kind = returnType?.kind
        val retTypeName = returnType?.typeName
        return when (kind) {
            org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind.VOID -> null
            org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind.BOOLEAN,
            org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind.CHAR,
            org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind.INT32 -> 0
            org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind.INT64 -> 0L
            org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind.FLOAT32,
            org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind.FLOAT64 -> 0.0
            org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind.STRING -> ""
            org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind.VALUE_TYPE -> {
                when {
                    retTypeName == "System.Guid" -> ManagedObject("System.Guid").apply {
                        hostState["guid"] = java.util.UUID.randomUUID().toString()
                    }
                    retTypeName != null && assemblySet.findType(retTypeName)?.second?.baseTypeFullName == "System.Enum" -> 0
                    else -> ManagedObject(retTypeName ?: "System.ValueType")
                }
            }
            org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind.OBJECT -> {
                when {
                    retTypeName != null && retTypeName.endsWith("[]") ->
                        ManagedArray(retTypeName.removeSuffix("[]"), 0) { null }
                    retTypeName != null && (
                        retTypeName.startsWith("System.Collections.Generic.IList") ||
                            retTypeName.startsWith("System.Collections.Generic.IEnumerable") ||
                            retTypeName.startsWith("System.Collections.Generic.IReadOnlyList") ||
                            retTypeName.startsWith("Windows.Foundation.Collections.IVector")
                        ) -> ManagedObject(retTypeName).apply { hostState["list"] = ArrayList<Any?>() }
                    retTypeName != null && (
                        retTypeName.startsWith("Windows.Foundation.IAsyncAction") ||
                            retTypeName.startsWith("Windows.Foundation.IAsyncOperation")
                        ) -> ManagedObject(retTypeName).apply {
                        hostState["completed"] = true
                        hostState["status"] = 1
                    }
                    else -> ManagedObject(retTypeName ?: "$baseType.$methodName")
                }
            }
            else -> when {
                methodName.startsWith("get_Is") || methodName.startsWith("get_Can") || methodName.startsWith("get_Has") -> 0
                methodName.startsWith("get_Count") || methodName.startsWith("get_Length") -> 0
                methodName.startsWith("get_") -> ManagedObject("$baseType.${methodName.removePrefix("get_")}")
                else -> null
            }
        }
    }

    private fun initializeArrayFromFieldRva(arr: ManagedArray, fieldHandle: ManagedObject) {
        val asm = fieldHandle.hostState["handleAssembly"] as? org.lumiax.runtimes.silverlight.clr.CliAssembly ?: return
        val tok = fieldHandle.fields["token"] as? Int ?: return
        if (((tok ushr 24) and 0xff) != 0x04) return
        val field = asm.fields.getOrNull((tok and 0x00ffffff) - 1) ?: return
        val raw = field.rvaBytes ?: return
        fun u8(o: Int) = raw[o].toInt() and 0xff
        fun u16(o: Int) = u8(o) or (u8(o + 1) shl 8)
        fun i32(o: Int) = u16(o) or (u16(o + 2) shl 16)
        fun i64(o: Int) = (i32(o).toLong() and 0xffffffffL) or (i32(o + 4).toLong() shl 32)
        for (i in 0 until arr.length) {
            when (arr.elementTypeName) {
                "System.Byte" -> if (i < raw.size) arr.elements[i] = u8(i)
                "System.SByte" -> if (i < raw.size) arr.elements[i] = raw[i].toInt()
                "System.Boolean" -> if (i < raw.size) arr.elements[i] = if (raw[i].toInt() != 0) 1 else 0
                "System.Int16" -> if (i * 2 + 2 <= raw.size) arr.elements[i] = u16(i * 2).toShort().toInt()
                "System.UInt16", "System.Char" -> if (i * 2 + 2 <= raw.size) arr.elements[i] = u16(i * 2)
                "System.Int32", "System.UInt32" -> if (i * 4 + 4 <= raw.size) arr.elements[i] = i32(i * 4)
                "System.Int64", "System.UInt64" -> if (i * 8 + 8 <= raw.size) arr.elements[i] = i64(i * 8)
                "System.Single" -> if (i * 4 + 4 <= raw.size) arr.elements[i] = Float.fromBits(i32(i * 4)).toDouble()
                "System.Double" -> if (i * 8 + 8 <= raw.size) arr.elements[i] = Double.fromBits(i64(i * 8))
            }
        }
    }

    companion object {
        /** System.Windows.Media.Colors as ARGB, matching the WPF definitions. */
        private val WPF_COLORS: Map<String, Long> = mapOf(
            "Black" to 0xFF000000L,
            "White" to 0xFFFFFFFFL,
            "Transparent" to 0x00FFFFFFL,
            "Red" to 0xFFFF0000L,
            "Green" to 0xFF008000L,
            "Blue" to 0xFF0000FFL,
            "Yellow" to 0xFFFFFF00L,
            "Cyan" to 0xFF00FFFFL,
            "Magenta" to 0xFFFF00FFL,
            "Orange" to 0xFFFFA500L,
            "Purple" to 0xFF800080L,
            "Brown" to 0xFFA52A2AL,
            "Pink" to 0xFFFFC0CBL,
            "Gray" to 0xFF808080L,
            "LightGray" to 0xFFD3D3D3L,
            "DarkGray" to 0xFFA9A9A9L,
        )

        /** Minimal valid 1x1 transparent PNG payload for headless chooser callbacks. */
        private val MINIMAL_PNG_BYTES: ByteArray = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==",
        )

        fun clrTypeForXamlTag(tag: String): String = when (tag) {
            "PhoneApplicationPage" -> "Microsoft.Phone.Controls.PhoneApplicationPage"
            "Pivot" -> "Microsoft.Phone.Controls.Pivot"
            "PivotItem" -> "Microsoft.Phone.Controls.PivotItem"
            "Panorama" -> "Microsoft.Phone.Controls.Panorama"
            "PanoramaItem" -> "Microsoft.Phone.Controls.PanoramaItem"
            "LongListSelector" -> "Microsoft.Phone.Controls.LongListSelector"
            "ToggleSwitch" -> "Microsoft.Phone.Controls.ToggleSwitch"
            else -> "System.Windows.Controls.$tag"
        }
    }
}
