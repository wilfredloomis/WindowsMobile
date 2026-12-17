package org.lumiax.runtimes.silverlight.vm

import org.lumiax.runtime.RuntimeTrace
import org.lumiax.runtime.TraceOutcome
import org.lumiax.runtime.TraceStage
import org.lumiax.emulator.hardware.VirtualHardwareBus
import org.lumiax.runtime.LumiaVirtualOs
import java.net.URLDecoder
import java.net.URLEncoder
import org.lumiax.runtimes.silverlight.host.GuestTaskContinuations
import org.lumiax.runtimes.silverlight.host.NetworkBridge
import org.lumiax.runtimes.silverlight.host.SilverlightDispatcher
import org.lumiax.runtimes.silverlight.host.StreamSocketBridge
import org.lumiax.runtimes.silverlight.xaml.XamlXml
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.Pattern

/**
 * Systematic, modular .NET / Silverlight BCL compatibility layer organized by
 * functional subsystem instead of ad-hoc per-app method stubs.
 *
 * Covers:
 * - Reflection (`System.Type`, `MethodInfo`, `PropertyInfo`, `Assembly`)
 * - LINQ (`System.Linq.Enumerable`)
 * - Threading & Async (`Task`, `TaskAwaiter`, `ThreadPool`, `Monitor`, `Interlocked`, `CancellationToken`)
 * - Streams, Encoding & JSON Serialization (`MemoryStream`, `StreamReader`, `StreamWriter`, `Encoding`, `DataContractJsonSerializer`)
 * - Core value/collection types (`DateTime`, `TimeSpan`, `Guid`, `Regex`, `Array`, `HashSet`, `Queue`, `Stack`, `Exception`)
 * - Windows Phone device/network/vibration services (`DeviceStatus`, `NetworkInterface`, `VibrateController`)
 */
internal class BclCompatibilityLayer(
    private val assemblySet: CliAssemblySet,
    private val dispatcher: SilverlightDispatcher,
    private val invokeDelegateCallback: (ManagedDelegate, List<Any?>) -> Any?,
    private val invokeGuestMethodCallback: ((ManagedObject, String, List<Any?>) -> Any?)? = null,
    private val hardwareBus: VirtualHardwareBus? = null,
    private val capabilitiesProvider: () -> Set<String> = { emptySet() },
    private val virtualOs: LumiaVirtualOs? = null,
    private val appId: String = "default",
    private val trace: RuntimeTrace? = null,
    private val streamSocketBridge: StreamSocketBridge? = null,
    private val networkBridge: NetworkBridge? = null,
    private val onAsyncWorkQueued: (() -> Unit)? = null,
    private val invokeHostMethodCallback: ((String, String, Any?, List<Any?>) -> HostCallResult)? = null,
    private val createInstanceCallback: ((String, List<Any?>) -> ManagedObject?)? = null,
) {
    private val phoneServiceState = ManagedObject("System.Collections.Generic.Dictionary<System.String,System.Object>").apply {
        hostState["dict"] = LinkedHashMap<Any?, Any?>()
        hostState["map"] = LinkedHashMap<Any?, Any?>()
    }
    private val scheduledActions = LinkedHashMap<String, ManagedObject>()
    private val xmlScratchDoc: Document by lazy { XamlXml.newSecureBuilder().newDocument() }
    private var nextThreadId: Int = 2
    private var consecutiveMonitorWaits: Int = 0
    private var consecutiveIdleWaits: Int = 0
    private var waitPumpDepth: Int = 0
    private var guestThreadDepth: Int = 0

    /**
     * Runs [body] as a cooperative guest "thread" on the dispatcher. If it would block on a wait
     * handle that nothing can signal right now, it is parked (not killed) and run again from the
     * start when that handle is signaled, which suits worker loops of the form
     * `while (true) { if (queue.Count == 0) { evt.WaitOne(); continue; } ... }`.
     */
    private fun scheduleGuestThread(threadObj: ManagedObject?, restartCount: Int = 0, body: () -> Unit) {
        dispatcher.beginInvoke {
            var parked = false
            guestThreadDepth++
            try {
                body()
            } catch (p: GuestThreadParkedException) {
                if (restartCount < MAX_THREAD_RESTARTS) {
                    parked = true
                    @Suppress("UNCHECKED_CAST")
                    val waiters = p.handle.hostState.getOrPut("parkedRestarts") { ArrayList<() -> Unit>() } as MutableList<() -> Unit>
                    waiters += { scheduleGuestThread(threadObj, restartCount + 1, body) }
                }
            } finally {
                guestThreadDepth--
                if (!parked) {
                    threadObj?.hostState?.set("threadState", 16) // ThreadState.Stopped
                    threadObj?.hostState?.set("isAlive", false)
                }
            }
        }
    }
    private var idleBlockedMs: Long = 0L
    private val currentThreadObject = ManagedObject("System.Threading.Thread").apply {
        hostState["managedThreadId"] = 1
        hostState["isBackground"] = false
        hostState["threadState"] = 0 // ThreadState.Running
        hostState["isAlive"] = true
        hostState["name"] = "MainThread"
    }

    fun constructObject(baseType: String, declaringType: String, args: List<Any?>): ManagedObject? = when (baseType) {
        "System.DateTime" -> {
            val epochMs = when (args.size) {
                1 -> (asLong(args[0]) - DOTNET_EPOCH_TICKS) / TICKS_PER_MS
                in 3..7 -> {
                    val year = asInt(args[0]).coerceIn(1, 9999)
                    val month = asInt(args[1]).coerceIn(1, 12)
                    val day = asInt(args[2]).coerceIn(1, 31)
                    val hour = asInt(args.getOrNull(3)).coerceIn(0, 23)
                    val minute = asInt(args.getOrNull(4)).coerceIn(0, 59)
                    val second = asInt(args.getOrNull(5)).coerceIn(0, 59)
                    val ms = asInt(args.getOrNull(6)).coerceIn(0, 999)
                    runCatching {
                        ZonedDateTime.of(year, month, day, hour, minute, second, ms * 1_000_000, ZoneOffset.UTC)
                            .toInstant().toEpochMilli()
                    }.getOrDefault(0L)
                }
                else -> System.currentTimeMillis()
            }
            makeDateTime(epochMs)
        }
        "System.DateTimeOffset" -> {
            val first = unwrapArg(args.firstOrNull())
            val epochMs = when {
                first is ManagedObject && first.typeFullName == "System.DateTime" ->
                    first.hostState["epochMs"] as? Long ?: System.currentTimeMillis()
                args.size == 1 || args.size == 2 ->
                    (asLong(first) - DOTNET_EPOCH_TICKS) / TICKS_PER_MS
                args.size >= 6 -> {
                    val year = asInt(args[0]).coerceIn(1, 9999)
                    val month = asInt(args[1]).coerceIn(1, 12)
                    val day = asInt(args[2]).coerceIn(1, 31)
                    val hour = asInt(args[3]).coerceIn(0, 23)
                    val minute = asInt(args[4]).coerceIn(0, 59)
                    val second = asInt(args[5]).coerceIn(0, 59)
                    runCatching {
                        ZonedDateTime.of(year, month, day, hour, minute, second, 0, ZoneOffset.UTC)
                            .toInstant().toEpochMilli()
                    }.getOrDefault(0L)
                }
                else -> System.currentTimeMillis()
            }
            ManagedObject("System.DateTimeOffset").apply {
                hostState["epochMs"] = epochMs
                hostState["offsetMs"] = 0L
            }
        }
        "System.TimeSpan" -> {
            val totalMs = when (args.size) {
                1 -> asLong(args[0]) / TICKS_PER_MS
                3 -> ((asLong(args[0]) * 3600L) + (asLong(args[1]) * 60L) + asLong(args[2])) * 1000L
                4 -> ((asLong(args[0]) * 86400L) + (asLong(args[1]) * 3600L) + (asLong(args[2]) * 60L) + asLong(args[3])) * 1000L
                5 -> ((asLong(args[0]) * 86400L) + (asLong(args[1]) * 3600L) + (asLong(args[2]) * 60L) + asLong(args[3])) * 1000L + asLong(args[4])
                else -> 0L
            }
            makeTimeSpan(totalMs)
        }
        "System.Guid" -> {
            val raw = args.firstOrNull()?.toString()?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
            ManagedObject("System.Guid").apply { hostState["stringValue"] = raw }
        }
        "System.Collections.Generic.HashSet" -> ManagedObject(declaringType).apply {
            hostState["set"] = LinkedHashSet<Any?>()
        }
        "System.Collections.Generic.Queue" -> ManagedObject(declaringType).apply {
            hostState["queue"] = ArrayDeque<Any?>()
        }
        "System.Collections.Generic.Stack" -> ManagedObject(declaringType).apply {
            hostState["stack"] = ArrayDeque<Any?>()
        }
        "System.Collections.Generic.LinkedList" -> ManagedObject(declaringType).apply {
            val nodes = ArrayList<ManagedObject>()
            val init = unwrapArg(args.firstOrNull())
            val initItems: List<Any?> = when (init) {
                is ManagedArray -> init.elements.toList()
                is ManagedObject -> (init.hostState["list"] as? List<*>)
                    ?: (init.hostState["items"] as? List<*>)
                    ?: (init.hostState["nodes"] as? List<*>)?.map { (it as? ManagedObject)?.hostState?.get("value") }
                    ?: emptyList()
                is List<*> -> init
                else -> emptyList()
            }
            for (item in initItems) {
                nodes.add(ManagedObject("System.Collections.Generic.LinkedListNode").apply {
                    hostState["value"] = item
                    hostState["list"] = this@apply
                })
            }
            hostState["nodes"] = nodes
        }
        "System.Collections.Generic.LinkedListNode" -> ManagedObject(declaringType).apply {
            hostState["value"] = args.firstOrNull()
        }
        "System.WeakReference" -> ManagedObject(declaringType).apply {
            hostState["target"] = args.firstOrNull()
        }
        "System.IO.MemoryStream" -> ManagedObject(declaringType).apply {
            val initial = when (val first = args.firstOrNull()) {
                is ManagedArray -> ByteArray(first.length) { asInt(first.elements[it]).toByte() }
                is ByteArray -> first.copyOf()
                else -> ByteArray(0)
            }
            val buffer = ByteArrayOutputStream()
            if (initial.isNotEmpty()) buffer.write(initial)
            hostState["streamBytes"] = buffer
            hostState["position"] = 0
        }
        "System.IO.StreamReader" -> ManagedObject(declaringType).apply {
            hostState["sourceStream"] = args.firstOrNull()
            hostState["readOffset"] = 0
        }
        "System.IO.StringReader" -> ManagedObject(declaringType).apply {
            hostState["sourceText"] = args.firstOrNull()?.toString() ?: ""
            hostState["readOffset"] = 0
        }
        "System.IO.StreamWriter" -> ManagedObject(declaringType).apply {
            hostState["targetStream"] = args.firstOrNull()
        }
        "System.IO.BinaryReader" -> ManagedObject(declaringType).apply {
            hostState["sourceStream"] = unwrapArg(args.firstOrNull())
        }
        "System.IO.BinaryWriter" -> ManagedObject(declaringType).apply {
            hostState["targetStream"] = unwrapArg(args.firstOrNull())
        }
        "System.Runtime.Serialization.Json.DataContractJsonSerializer" -> ManagedObject(declaringType).apply {
            hostState["targetType"] = (args.firstOrNull() as? ManagedObject)?.hostState?.get("stringValue")?.toString()
                ?: args.firstOrNull()?.toString()
                ?: "System.Object"
        }
        "System.Text.RegularExpressions.Regex" -> ManagedObject(declaringType).apply {
            hostState["pattern"] = args.firstOrNull()?.toString() ?: ""
        }
        "System.Threading.CancellationTokenSource" -> ManagedObject(declaringType).apply {
            hostState["cancelled"] = false
        }
        "System.Random" -> ManagedObject(declaringType).apply {
            val seed = args.firstOrNull()?.let { asInt(it).toLong() }
            hostState["random"] = if (seed != null) java.util.Random(seed) else java.util.Random()
        }
        "System.Security.Cryptography.MD5",
        "System.Security.Cryptography.MD5CryptoServiceProvider",
        "System.Security.Cryptography.SHA1",
        "System.Security.Cryptography.SHA1Managed",
        "System.Security.Cryptography.SHA1CryptoServiceProvider",
        "System.Security.Cryptography.SHA256",
        "System.Security.Cryptography.SHA256Managed",
        "System.Security.Cryptography.SHA256CryptoServiceProvider",
        "System.Security.Cryptography.SHA384",
        "System.Security.Cryptography.SHA384Managed",
        "System.Security.Cryptography.SHA512",
        "System.Security.Cryptography.SHA512Managed",
        "System.Security.Cryptography.HMACSHA1",
        "System.Security.Cryptography.HMACSHA256",
        "System.Security.Cryptography.HMACMD5",
        "System.Security.Cryptography.HashAlgorithm" -> ManagedObject(declaringType).apply {
            hostState["hashAlgorithm"] = baseType.substringAfterLast('.')
            val keyArr = unwrapArg(args.firstOrNull()) as? ManagedArray
            if (keyArr != null) {
                hostState["hmacKey"] = ByteArray(keyArr.length) { i -> (asInt(keyArr.elements[i]) and 0xFF).toByte() }
            }
        }
        "System.Threading.Tasks.TaskCompletionSource" -> ManagedObject(declaringType).apply {
            hostState["task"] = GuestTaskContinuations.createTask(completed = false)
        }
        "System.Threading.Tasks.Task" -> ManagedObject(declaringType).apply {
            hostState["completed"] = false
            hostState["action"] = args.firstOrNull() as? ManagedDelegate
        }
        "System.Threading.Thread" -> ManagedObject(declaringType).apply {
            hostState["startDelegate"] = unwrapArg(args.firstOrNull()) as? ManagedDelegate
            hostState["isBackground"] = false
            hostState["threadState"] = 8 // ThreadState.Unstarted
            hostState["isAlive"] = false
            hostState["name"] = ""
            hostState["managedThreadId"] = nextThreadId++
        }
        "System.Threading.EventWaitHandle",
        "System.Threading.ManualResetEvent",
        "System.Threading.AutoResetEvent" -> ManagedObject(declaringType).apply {
            val initialState = asBool(args.firstOrNull())
            val autoReset = baseType == "System.Threading.AutoResetEvent" ||
                (baseType == "System.Threading.EventWaitHandle" && asInt(args.getOrNull(1)) == 0)
            hostState["signaled"] = initialState
            hostState["autoReset"] = autoReset
        }
        "System.Threading.Timer" -> ManagedObject(declaringType).apply {
            val callback = unwrapArg(args.getOrNull(0)) as? ManagedDelegate
            val state = args.getOrNull(1)
            val dueTimeMs = if (args.size >= 3) extractTimerMillis(args[2]) else -1L
            val periodMs = if (args.size >= 4) extractTimerMillis(args[3]) else -1L
            hostState["callback"] = callback
            hostState["state"] = state
            hostState["dueTimeMs"] = dueTimeMs
            hostState["periodMs"] = periodMs
            hostState["disposed"] = false
            if (callback != null && dueTimeMs == 0L) {
                dispatcher.beginInvoke {
                    if (hostState["disposed"] != true) {
                        invokeDelegateCallback(callback, listOf(state))
                    }
                }
                onAsyncWorkQueued?.invoke()
            }
        }
        "System.Xml.Linq.XElement" -> createXmlElementObject(args)
        "System.Xml.Linq.XAttribute" -> createXmlAttributeObject(args)
        "Windows.Networking.HostName" -> {
            val raw = args.firstOrNull()?.toString()?.trim().orEmpty()
            ManagedObject(declaringType).apply {
                hostState["host"] = raw
                hostState["stringValue"] = raw
            }
        }
        "Windows.Networking.Sockets.StreamSocket" ->
            streamSocketBridge?.createStreamSocket() ?: ManagedObject(declaringType)
        "Windows.Storage.Streams.DataReader" -> {
            val input = (unwrapArg(args.firstOrNull()) as? ManagedObject)
                ?: ManagedObject("Windows.Storage.Streams.IInputStream")
            streamSocketBridge?.createDataReader(input) ?: ManagedObject(declaringType)
        }
        "Windows.Storage.Streams.DataWriter" -> {
            val output = (unwrapArg(args.firstOrNull()) as? ManagedObject)
                ?: ManagedObject("Windows.Storage.Streams.IOutputStream")
            streamSocketBridge?.createDataWriter(output) ?: ManagedObject(declaringType)
        }
        "System.Net.Http.HttpClient" -> ManagedObject(declaringType).apply {
            hostState["defaultHeaders"] = ManagedObject("System.Net.Http.Headers.HttpRequestHeaders").apply {
                hostState["headers"] = LinkedHashMap<String, String>()
            }
        }
        "System.Net.Http.StringContent" -> ManagedObject(declaringType).apply {
            val contentStr = unwrapArg(args.getOrNull(0))?.toString().orEmpty()
            val mediaType = unwrapArg(args.getOrNull(2))?.toString()
                ?: (unwrapArg(args.getOrNull(1)) as? String)
                ?: "text/plain"
            hostState["stringBody"] = contentStr
            hostState["bytes"] = contentStr.toByteArray(StandardCharsets.UTF_8)
            hostState["contentType"] = mediaType
        }
        "System.Net.Http.ByteArrayContent" -> ManagedObject(declaringType).apply {
            val raw = when (val a0 = unwrapArg(args.getOrNull(0))) {
                is ManagedArray -> {
                    val off = if (args.size >= 3) asInt(args[1]).coerceIn(0, a0.length) else 0
                    val cnt = if (args.size >= 3) asInt(args[2]).coerceIn(0, a0.length - off) else a0.length
                    ByteArray(cnt) { i -> (asInt(a0.elements[off + i]) and 0xFF).toByte() }
                }
                is ByteArray -> a0.copyOf()
                else -> ByteArray(0)
            }
            hostState["bytes"] = raw
            hostState["contentType"] = "application/octet-stream"
        }
        "System.Net.Http.StreamContent" -> ManagedObject(declaringType).apply {
            val st = unwrapArg(args.getOrNull(0)) as? ManagedObject
            val raw = (st?.hostState?.get("streamBytes") as? ByteArrayOutputStream)?.toByteArray()
                ?: (st?.hostState?.get("bytes") as? ByteArray)
                ?: ByteArray(0)
            hostState["bytes"] = raw
            hostState["contentType"] = "application/octet-stream"
        }
        "System.Net.Http.FormUrlEncodedContent" -> ManagedObject(declaringType).apply {
            val pairs = extractSequence(args.getOrNull(0))
            val encoded = pairs.mapNotNull { item ->
                val obj = unwrapArg(item) as? ManagedObject ?: return@mapNotNull null
                val k = (obj.hostState["key"] ?: obj.fields["key"] ?: obj.fields["Key"])?.toString() ?: return@mapNotNull null
                val v = (obj.hostState["value"] ?: obj.fields["value"] ?: obj.fields["Value"])?.toString().orEmpty()
                "${java.net.URLEncoder.encode(k, "UTF-8")}=${java.net.URLEncoder.encode(v, "UTF-8")}"
            }.joinToString("&")
            hostState["stringBody"] = encoded
            hostState["bytes"] = encoded.toByteArray(StandardCharsets.UTF_8)
            hostState["contentType"] = "application/x-www-form-urlencoded"
        }
        "System.Net.Http.HttpRequestMessage" -> ManagedObject(declaringType).apply {
            val m = unwrapArg(args.getOrNull(0))
            val methodStr = (m as? ManagedObject)?.hostState?.get("method")?.toString()
                ?: (m as? ManagedObject)?.hostState?.get("stringValue")?.toString()
                ?: m?.toString()
                ?: "GET"
            val u = unwrapArg(args.getOrNull(1))
            val urlStr = (u as? ManagedObject)?.hostState?.get("uri")?.toString()
                ?: (u as? ManagedObject)?.hostState?.get("stringValue")?.toString()
                ?: u?.toString().orEmpty()
            hostState["method"] = methodStr
            hostState["url"] = urlStr
            hostState["headers"] = ManagedObject("System.Net.Http.Headers.HttpRequestHeaders").apply {
                hostState["headers"] = LinkedHashMap<String, String>()
            }
        }
        "System.Net.Http.HttpMethod" -> ManagedObject(declaringType).apply {
            val m = unwrapArg(args.firstOrNull())?.toString() ?: "GET"
            hostState["method"] = m
            hostState["stringValue"] = m
        }
        "System.Net.Http.HttpResponseMessage" -> ManagedObject(declaringType).apply {
            hostState["statusCode"] = if (args.isNotEmpty()) asInt(args[0]) else 200
            hostState["bytes"] = ByteArray(0)
        }
        "Windows.Web.Http.HttpClient" -> ManagedObject(declaringType).apply {
            hostState["defaultHeaders"] = ManagedObject("Windows.Web.Http.Headers.HttpRequestHeaderCollection").apply {
                hostState["headers"] = LinkedHashMap<String, String>()
            }
        }
        "Windows.Web.Http.HttpStreamContent" -> ManagedObject(declaringType).apply {
            hostState["inputStream"] = unwrapArg(args.firstOrNull())
            hostState["headers"] = ManagedObject("Windows.Web.Http.Headers.HttpContentHeaderCollection")
        }
        "Windows.Web.Http.HttpStringContent" -> ManagedObject(declaringType).apply {
            hostState["stringBody"] = args.firstOrNull()?.toString().orEmpty()
            hostState["headers"] = ManagedObject("Windows.Web.Http.Headers.HttpContentHeaderCollection")
        }
        "Windows.Web.Http.Headers.HttpMediaTypeHeaderValue" -> {
            val mt = args.firstOrNull()?.toString()?.trim().orEmpty()
            ManagedObject(declaringType).apply {
                hostState["mediaType"] = mt
                hostState["stringValue"] = mt
            }
        }
        "Windows.Devices.Geolocation.Geolocator" -> ManagedObject(declaringType).apply {
            hostState["desiredAccuracy"] = 0
            hostState["movementThreshold"] = 0.0
            hostState["reportInterval"] = 0
        }
        "Microsoft.Phone.Scheduler.PeriodicTask",
        "Microsoft.Phone.Scheduler.ResourceIntensiveTask" -> {
            val name = args.firstOrNull()?.toString().orEmpty()
            ManagedObject(declaringType).apply {
                hostState["name"] = name
                hostState["stringValue"] = name
                hostState["isEnabled"] = true
                hostState["isScheduled"] = true
            }
        }
        "Microsoft.Phone.Scheduler.ScheduledTaskAgent",
        "Microsoft.Phone.BackgroundAgent" -> ManagedObject(declaringType)
        else -> {
            if (isExceptionType(baseType)) {
                ManagedObject(declaringType).apply {
                    val msg = args.firstOrNull()?.toString() ?: declaringType
                    hostState["message"] = msg
                    hostState["stringValue"] = msg
                    hostState["innerException"] = args.getOrNull(1)
                }
            } else {
                null
            }
        }
    }

    fun invoke(
        baseType: String,
        methodName: String,
        returnsValue: Boolean,
        receiver: Any?,
        args: List<Any?>,
    ): HostCallResult {
        handleReflection(baseType, methodName, receiver, args)?.let {
            trace?.record(TraceStage.REFLECTION_CALL, TraceOutcome.OK)
            return it
        }
        handleExtraCompat(baseType, methodName, receiver, args)?.let { return it }
        handleLinq(baseType, methodName, args)?.let { return it }
        handleThreadingAndAsync(baseType, methodName, returnsValue, receiver, args)?.let { return it }
        handleSerializationAndIo(baseType, methodName, receiver, args)?.let { return it }
        handleCoreTypes(baseType, methodName, returnsValue, receiver, args)?.let { return it }
        handleXmlLinq(baseType, methodName, receiver, args)?.let { return it }
        handleWinRtNetworkingAndHttp(baseType, methodName, receiver, args)?.let { return it }
        handleWindowsPhoneServices(baseType, methodName, receiver, args)?.let { return it }
        return HostCallResult(false)
    }

    // --- 1. Reflection -----------------------------------------------------

    private fun handleReflection(
        baseType: String,
        methodName: String,
        receiver: Any?,
        args: List<Any?>,
    ): HostCallResult? {
        when (baseType) {
            "System.Reflection.IntrospectionExtensions" -> {
                return when (methodName) {
                    "GetTypeInfo" -> HostCallResult(true, unwrapArg(args.firstOrNull()))
                    else -> null
                }
            }
            "System.Reflection.CustomAttributeExtensions" -> {
                return when (methodName) {
                    "GetCustomAttributes" -> HostCallResult(true, ManagedArray("System.Attribute", 0) { null })
                    "GetCustomAttribute" -> HostCallResult(true, null)
                    "IsDefined" -> HostCallResult(true, 0)
                    else -> null
                }
            }
            "System.Type", "System.Reflection.TypeInfo" -> {
                val typeName = (unwrapArg(receiver) as? ManagedObject)?.hostState?.get("stringValue")?.toString().orEmpty()
                fun parseGenericArgs(name: String): List<String> {
                    val openIdx = name.indexOf('<').takeIf { it >= 0 } ?: name.indexOf('[').takeIf { it >= 0 && !name.endsWith("[]") } ?: return emptyList()
                    val openChar = name[openIdx]
                    val closeChar = if (openChar == '<') '>' else ']'
                    val closeIdx = name.lastIndexOf(closeChar)
                    if (closeIdx <= openIdx) return emptyList()
                    val inner = name.substring(openIdx + 1, closeIdx)
                    val out = ArrayList<String>()
                    var depth = 0
                    val cur = StringBuilder()
                    for (ch in inner) {
                        when (ch) {
                            '<', '[' -> { depth++; cur.append(ch) }
                            '>', ']' -> { depth--; cur.append(ch) }
                            ',' -> if (depth == 0) {
                                val token = cur.toString().trim().removePrefix("[").removeSuffix("]").substringBefore(',').trim()
                                if (token.isNotEmpty()) out.add(token)
                                cur.setLength(0)
                            } else cur.append(ch)
                            else -> cur.append(ch)
                        }
                    }
                    val last = cur.toString().trim().removePrefix("[").removeSuffix("]").substringBefore(',').trim()
                    if (last.isNotEmpty()) out.add(last)
                    return out
                }
                return when (methodName) {
                    "get_GenericTypeArguments", "GetGenericArguments" -> {
                        val gArgs = parseGenericArgs(typeName)
                        val arr = ManagedArray("System.Type", gArgs.size) { null }
                        gArgs.forEachIndexed { idx, argName -> arr.elements[idx] = makeTypeObject(argName) }
                        HostCallResult(true, arr)
                    }
                    "get_IsGenericType" -> HostCallResult(true, boolInt(parseGenericArgs(typeName).isNotEmpty() || '`' in typeName))
                    "get_IsGenericTypeDefinition" -> HostCallResult(true, boolInt(parseGenericArgs(typeName).isEmpty() && '`' in typeName))
                    "GetGenericTypeDefinition" -> {
                        val baseDef = typeName.substringBefore('<').substringBefore('[')
                        HostCallResult(true, makeTypeObject(baseDef))
                    }
                    "get_IsArray" -> HostCallResult(true, boolInt(typeName.endsWith("[]")))
                    "GetElementType" -> HostCallResult(true, if (typeName.endsWith("[]")) makeTypeObject(typeName.removeSuffix("[]")) else null)
                    "get_IsEnum" -> HostCallResult(true, boolInt(assemblySet.findType(typeName)?.second?.baseTypeFullName == "System.Enum"))
                    "get_IsValueType" -> {
                        val base = assemblySet.findType(typeName)?.second?.baseTypeFullName
                        val isVal = base == "System.ValueType" || base == "System.Enum" || typeName in setOf(
                            "System.Boolean", "System.Byte", "System.SByte", "System.Char",
                            "System.Int16", "System.UInt16", "System.Int32", "System.UInt32",
                            "System.Int64", "System.UInt64", "System.Single", "System.Double",
                            "System.Decimal", "System.DateTime", "System.TimeSpan", "System.Guid",
                        )
                        HostCallResult(true, boolInt(isVal))
                    }
                    "get_IsInterface" -> {
                        val td = assemblySet.findType(typeName)?.second
                        HostCallResult(true, boolInt(td != null && (td.flags and 0x20) != 0))
                    }
                    "get_IsAbstract" -> {
                        val td = assemblySet.findType(typeName)?.second
                        HostCallResult(true, boolInt(td != null && (td.flags and 0x80) != 0))
                    }
                    "get_IsClass" -> {
                        val td = assemblySet.findType(typeName)?.second
                        val isInterface = td != null && (td.flags and 0x20) != 0
                        val base = td?.baseTypeFullName
                        HostCallResult(true, boolInt(!isInterface && base != "System.ValueType" && base != "System.Enum"))
                    }
                    "get_IsPublic" -> HostCallResult(true, 1)
                    "AsType" -> HostCallResult(true, unwrapArg(receiver))
                    "GetType" -> {
                        val wanted = args.firstOrNull()?.toString()?.substringBefore(',')?.trim() ?: return HostCallResult(true, null)
                        HostCallResult(true, makeTypeObject(wanted))
                    }
                    "GetConstructor" -> {
                        if (typeName.isBlank()) HostCallResult(true, null)
                        else HostCallResult(true, ManagedObject("System.Reflection.ConstructorInfo").apply {
                            hostState["targetType"] = typeName
                            hostState["declaringType"] = typeName
                        })
                    }
                    "GetConstructors" -> {
                        val arr = if (typeName.isBlank()) {
                            ManagedArray("System.Reflection.ConstructorInfo", 0) { null }
                        } else {
                            val ctorInfo = ManagedObject("System.Reflection.ConstructorInfo").apply {
                                hostState["targetType"] = typeName
                                hostState["declaringType"] = typeName
                            }
                            ManagedArray("System.Reflection.ConstructorInfo", 1) { ctorInfo }
                        }
                        HostCallResult(true, arr)
                    }
                    "get_Name" -> HostCallResult(true, typeName.substringAfterLast('.'))
                    "get_FullName", "ToString" -> HostCallResult(true, typeName)
                    "get_Namespace" -> HostCallResult(true, typeName.substringBeforeLast('.', ""))
                    "get_BaseType" -> {
                        val base = assemblySet.findType(typeName)?.second?.baseTypeFullName
                        HostCallResult(true, base?.let(::makeTypeObject))
                    }
                    "get_Assembly" -> {
                        val ownerAsm = ((receiver as? ManagedObject)?.hostState?.get("typeAssembly") as? org.lumiax.runtimes.silverlight.clr.CliAssembly)?.assemblyName
                            ?: (receiver as? ManagedObject)?.hostState?.get("typeScopeAssembly")?.toString()
                            ?: assemblySet.findType(typeName)?.first?.assemblyName
                            ?: assemblySet.primary?.assemblyName
                            ?: "LumiaXGuest"
                        HostCallResult(true, ManagedObject("System.Reflection.Assembly").apply {
                            hostState["assemblyName"] = ownerAsm
                            hostState["stringValue"] = ownerAsm
                        })
                    }
                    "GetMethod" -> {
                        val wanted = args.firstOrNull()?.toString() ?: return HostCallResult(true, null)
                        val found = assemblySet.findMethod(typeName, wanted, null)
                        val info = found?.let {
                            ManagedObject("System.Reflection.MethodInfo").apply {
                                hostState["ownerType"] = it.second.ownerFullName
                                hostState["methodName"] = it.second.name
                                hostState["stringValue"] = it.second.name
                            }
                        }
                        HostCallResult(true, info)
                    }
                    "GetMethods" -> {
                        val methods = assemblySet.findType(typeName)?.second?.methods.orEmpty()
                        val arr = ManagedArray("System.Reflection.MethodInfo", methods.size) { null }
                        methods.forEachIndexed { idx, m ->
                            arr.elements[idx] = ManagedObject("System.Reflection.MethodInfo").apply {
                                hostState["ownerType"] = m.ownerFullName
                                hostState["methodName"] = m.name
                                hostState["stringValue"] = m.name
                            }
                        }
                        HostCallResult(true, arr)
                    }
                    "GetProperty" -> {
                        val wanted = args.firstOrNull()?.toString() ?: return HostCallResult(true, null)
                        val getter = assemblySet.findMethod(typeName, "get_$wanted", 0)
                        val setter = assemblySet.findMethod(typeName, "set_$wanted", 1)
                        val isHostProp = getter == null && setter == null && hasHostProperty(typeName, wanted)
                        val prop = if (getter != null || setter != null || isHostProp) {
                            ManagedObject("System.Reflection.PropertyInfo").apply {
                                hostState["ownerType"] = typeName
                                hostState["propertyName"] = wanted
                                hostState["stringValue"] = wanted
                                if (isHostProp) hostState["isHostProperty"] = true
                            }
                        } else null
                        HostCallResult(true, prop)
                    }
                    "GetProperties" -> {
                        val td = assemblySet.findType(typeName)?.second
                        val propNames = td?.methods.orEmpty()
                            .mapNotNull {
                                when {
                                    it.name.startsWith("get_") -> it.name.removePrefix("get_")
                                    it.name.startsWith("set_") -> it.name.removePrefix("set_")
                                    else -> null
                                }
                            }.distinct()
                        val arr = ManagedArray("System.Reflection.PropertyInfo", propNames.size) { null }
                        propNames.forEachIndexed { idx, p ->
                            arr.elements[idx] = ManagedObject("System.Reflection.PropertyInfo").apply {
                                hostState["ownerType"] = typeName
                                hostState["propertyName"] = p
                                hostState["stringValue"] = p
                            }
                        }
                        HostCallResult(true, arr)
                    }
                    "GetField" -> {
                        val wanted = args.firstOrNull()?.toString() ?: return HostCallResult(true, null)
                        val fld = assemblySet.findType(typeName)?.second?.fields?.firstOrNull { it.name == wanted }
                        val fi = fld?.let {
                            ManagedObject("System.Reflection.FieldInfo").apply {
                                hostState["ownerType"] = typeName
                                hostState["fieldName"] = it.name
                                hostState["fieldType"] = it.typeTag.typeName ?: "System.Object"
                                hostState["isStatic"] = it.isStatic
                                hostState["isLiteral"] = it.isLiteral
                                hostState["fieldFlags"] = it.flags
                                hostState["constantValue"] = it.constantValue
                                hostState["stringValue"] = it.name
                            }
                        }
                        HostCallResult(true, fi)
                    }
                    "GetFields" -> {
                        val fields = assemblySet.findType(typeName)?.second?.fields.orEmpty()
                        val arr = ManagedArray("System.Reflection.FieldInfo", fields.size) { null }
                        fields.forEachIndexed { idx, f ->
                            arr.elements[idx] = ManagedObject("System.Reflection.FieldInfo").apply {
                                hostState["ownerType"] = typeName
                                hostState["fieldName"] = f.name
                                hostState["fieldType"] = f.typeTag.typeName ?: "System.Object"
                                hostState["isStatic"] = f.isStatic
                                hostState["isLiteral"] = f.isLiteral
                                hostState["fieldFlags"] = f.flags
                                hostState["constantValue"] = f.constantValue
                                hostState["stringValue"] = f.name
                            }
                        }
                        HostCallResult(true, arr)
                    }
                    "get_DeclaredFields" -> {
                        val fields = assemblySet.findType(typeName)?.second?.fields.orEmpty()
                        val arr = ManagedArray("System.Reflection.FieldInfo", fields.size) { null }
                        fields.forEachIndexed { idx, f ->
                            arr.elements[idx] = ManagedObject("System.Reflection.FieldInfo").apply {
                                hostState["ownerType"] = typeName
                                hostState["fieldName"] = f.name
                                hostState["fieldType"] = f.typeTag.typeName ?: "System.Object"
                                hostState["isStatic"] = f.isStatic
                                hostState["isLiteral"] = f.isLiteral
                                hostState["fieldFlags"] = f.flags
                                hostState["constantValue"] = f.constantValue
                                hostState["stringValue"] = f.name
                            }
                        }
                        HostCallResult(true, arr)
                    }
                    "get_DeclaredProperties" -> {
                        val td = assemblySet.findType(typeName)?.second
                        val propNames = td?.methods.orEmpty()
                            .mapNotNull {
                                when {
                                    it.name.startsWith("get_") -> it.name.removePrefix("get_")
                                    it.name.startsWith("set_") -> it.name.removePrefix("set_")
                                    else -> null
                                }
                            }.distinct()
                        val arr = ManagedArray("System.Reflection.PropertyInfo", propNames.size) { null }
                        propNames.forEachIndexed { idx, p ->
                            arr.elements[idx] = ManagedObject("System.Reflection.PropertyInfo").apply {
                                hostState["ownerType"] = typeName
                                hostState["propertyName"] = p
                                hostState["stringValue"] = p
                            }
                        }
                        HostCallResult(true, arr)
                    }
                    "get_DeclaredMethods" -> {
                        val methods = assemblySet.findType(typeName)?.second?.methods.orEmpty()
                        val arr = ManagedArray("System.Reflection.MethodInfo", methods.size) { null }
                        methods.forEachIndexed { idx, m ->
                            arr.elements[idx] = ManagedObject("System.Reflection.MethodInfo").apply {
                                hostState["ownerType"] = m.ownerFullName
                                hostState["methodName"] = m.name
                                hostState["stringValue"] = m.name
                            }
                        }
                        HostCallResult(true, arr)
                    }
                    "get_DeclaredConstructors" -> {
                        val arr = if (typeName.isBlank()) {
                            ManagedArray("System.Reflection.ConstructorInfo", 0) { null }
                        } else {
                            val ctorInfo = ManagedObject("System.Reflection.ConstructorInfo").apply {
                                hostState["targetType"] = typeName
                                hostState["declaringType"] = typeName
                            }
                            ManagedArray("System.Reflection.ConstructorInfo", 1) { ctorInfo }
                        }
                        HostCallResult(true, arr)
                    }
                    "GetDeclaredField" -> {
                        val wanted = args.firstOrNull()?.toString() ?: return HostCallResult(true, null)
                        val fld = assemblySet.findType(typeName)?.second?.fields?.firstOrNull { it.name == wanted }
                        val fi = fld?.let {
                            ManagedObject("System.Reflection.FieldInfo").apply {
                                hostState["ownerType"] = typeName
                                hostState["fieldName"] = it.name
                                hostState["fieldType"] = it.typeTag.typeName ?: "System.Object"
                                hostState["isStatic"] = it.isStatic
                                hostState["isLiteral"] = it.isLiteral
                                hostState["fieldFlags"] = it.flags
                                hostState["constantValue"] = it.constantValue
                                hostState["stringValue"] = it.name
                            }
                        }
                        HostCallResult(true, fi)
                    }
                    "GetDeclaredProperty" -> {
                        val wanted = args.firstOrNull()?.toString() ?: return HostCallResult(true, null)
                        val getter = assemblySet.findMethod(typeName, "get_$wanted", 0)
                        val setter = assemblySet.findMethod(typeName, "set_$wanted", 1)
                        val isHostProp = getter == null && setter == null && hasHostProperty(typeName, wanted)
                        val prop = if (getter != null || setter != null || isHostProp) {
                            ManagedObject("System.Reflection.PropertyInfo").apply {
                                hostState["ownerType"] = typeName
                                hostState["propertyName"] = wanted
                                hostState["stringValue"] = wanted
                                if (isHostProp) hostState["isHostProperty"] = true
                            }
                        } else null
                        HostCallResult(true, prop)
                    }
                    "GetDeclaredMethod" -> {
                        val wanted = args.firstOrNull()?.toString() ?: return HostCallResult(true, null)
                        val found = assemblySet.findMethod(typeName, wanted, null)
                        val info = found?.let {
                            ManagedObject("System.Reflection.MethodInfo").apply {
                                hostState["ownerType"] = it.second.ownerFullName
                                hostState["methodName"] = it.second.name
                                hostState["stringValue"] = it.second.name
                            }
                        }
                        HostCallResult(true, info)
                    }
                    "get_ImplementedInterfaces", "GetInterfaces" ->
                        HostCallResult(true, ManagedArray("System.Type", 0) { null })
                    "IsSubclassOf" -> {
                        val other = (unwrapArg(args.firstOrNull()) as? ManagedObject)?.hostState?.get("stringValue")?.toString()
                        val sub = other != null && other != typeName && isTypeDerivedFrom(typeName, other)
                        HostCallResult(true, boolInt(sub))
                    }
                    "GetCustomAttributes" -> HostCallResult(true, ManagedArray("System.Object", 0) { null })
                    "IsDefined" -> HostCallResult(true, 0)
                    "IsAssignableFrom" -> {
                        val other = (unwrapArg(args.firstOrNull()) as? ManagedObject)?.hostState?.get("stringValue")?.toString()
                        val assignable = other != null && (typeName == "System.Object" || isTypeDerivedFrom(other, typeName))
                        HostCallResult(true, boolInt(assignable))
                    }
                    else -> null
                }
            }
            "System.Reflection.MethodInfo", "System.Reflection.MethodBase" -> {
                if (methodName == "GetMethodFromHandle") {
                    val handleObj = args.firstOrNull() as? ManagedObject
                    val asm = handleObj?.hostState?.get("handleAssembly") as? org.lumiax.runtimes.silverlight.clr.CliAssembly
                    val tok = handleObj?.fields?.get("token") as? Int
                    val info = if (asm != null && tok != null) {
                        val table = (tok ushr 24) and 0xff
                        val row = (tok and 0x00ffffff) - 1
                        when (table) {
                            0x06 -> asm.methods.getOrNull(row)?.let { m ->
                                val isCtor = m.name == ".ctor" || m.name == ".cctor"
                                ManagedObject(if (isCtor) "System.Reflection.ConstructorInfo" else "System.Reflection.MethodInfo").apply {
                                    hostState["ownerType"] = m.ownerFullName
                                    hostState["targetType"] = m.ownerFullName
                                    hostState["declaringType"] = m.ownerFullName
                                    hostState["methodName"] = m.name
                                    hostState["stringValue"] = m.name
                                }
                            }
                            0x0a -> asm.memberRefs.getOrNull(row)?.let { r ->
                                val isCtor = r.name == ".ctor" || r.name == ".cctor"
                                ManagedObject(if (isCtor) "System.Reflection.ConstructorInfo" else "System.Reflection.MethodInfo").apply {
                                    hostState["ownerType"] = r.declaringTypeFullName
                                    hostState["targetType"] = r.declaringTypeFullName
                                    hostState["declaringType"] = r.declaringTypeFullName
                                    hostState["methodName"] = r.name
                                    hostState["stringValue"] = r.name
                                }
                            }
                            else -> null
                        }
                    } else null
                    return HostCallResult(true, info ?: ManagedObject("System.Reflection.MethodInfo"))
                }
                val obj = unwrapArg(receiver) as? ManagedObject ?: managedFault("System.NullReferenceException")
                val owner = obj.hostState["ownerType"]?.toString().orEmpty()
                val name = obj.hostState["methodName"]?.toString().orEmpty()
                return when (methodName) {
                    "get_Name" -> HostCallResult(true, name)
                    "GetCustomAttributes" -> HostCallResult(true, ManagedArray("System.Object", 0) { null })
                    "IsDefined" -> HostCallResult(true, 0)
                    "get_DeclaringType" -> HostCallResult(true, if (owner.isNotEmpty()) makeTypeObject(owner) else null)
                    "Invoke" -> {
                        val target = unwrapArg(args.getOrNull(0)) as? ManagedObject
                        val paramArr = unwrapArg(args.getOrNull(1)) as? ManagedArray
                        val callArgs = paramArr?.elements?.toList().orEmpty()
                        val res = if (obj.hostState["isHostMethod"] == true && invokeHostMethodCallback != null) {
                            invokeHostMethodCallback.invoke(owner, name, target, callArgs).returnValue
                        } else {
                            val cb = invokeGuestMethodCallback
                            if (target != null && cb != null) cb.invoke(target, name, callArgs) else null
                        }
                        HostCallResult(true, res)
                    }
                    else -> null
                }
            }
            "System.Reflection.PropertyInfo" -> {
                val obj = unwrapArg(receiver) as? ManagedObject ?: managedFault("System.NullReferenceException")
                val ownerType = obj.hostState["ownerType"]?.toString().orEmpty()
                val propName = obj.hostState["propertyName"]?.toString().orEmpty()
                return when (methodName) {
                    "get_Name" -> HostCallResult(true, propName)
                    "GetCustomAttributes" -> HostCallResult(true, ManagedArray("System.Object", 0) { null })
                    "IsDefined" -> HostCallResult(true, 0)
                    "get_CanRead" -> HostCallResult(
                        true,
                        boolInt(ownerType.isEmpty() || obj.hostState["isHostProperty"] == true || assemblySet.findMethod(ownerType, "get_$propName", 0) != null),
                    )
                    "get_CanWrite" -> HostCallResult(true, boolInt(ownerType.isEmpty() || assemblySet.findMethod(ownerType, "set_$propName", 1) != null))
                    "get_PropertyType" -> {
                        val retType = assemblySet.findMethod(ownerType, "get_$propName", 0)?.second?.returnType?.typeName ?: "System.Object"
                        HostCallResult(true, makeTypeObject(retType))
                    }
                    "GetGetMethod" -> {
                        val m = assemblySet.findMethod(ownerType, "get_$propName", 0)?.second
                        val mi = when {
                            m != null -> ManagedObject("System.Reflection.MethodInfo").apply {
                                hostState["ownerType"] = m.ownerFullName
                                hostState["methodName"] = m.name
                                hostState["stringValue"] = m.name
                            }
                            obj.hostState["isHostProperty"] == true || hasHostProperty(ownerType, propName) -> ManagedObject("System.Reflection.MethodInfo").apply {
                                hostState["ownerType"] = ownerType
                                hostState["methodName"] = "get_$propName"
                                hostState["stringValue"] = "get_$propName"
                                hostState["isHostMethod"] = true
                            }
                            else -> null
                        }
                        HostCallResult(true, mi)
                    }
                    "GetSetMethod" -> {
                        val m = assemblySet.findMethod(ownerType, "set_$propName", 1)?.second
                        val mi = if (m != null) {
                            ManagedObject("System.Reflection.MethodInfo").apply {
                                hostState["ownerType"] = m.ownerFullName
                                hostState["methodName"] = m.name
                                hostState["stringValue"] = m.name
                            }
                        } else null
                        HostCallResult(true, mi)
                    }
                    "GetValue" -> {
                        val target = unwrapArg(args.firstOrNull()) as? ManagedObject
                        val res = when {
                            obj.hostState["isHostProperty"] == true && invokeHostMethodCallback != null ->
                                invokeHostMethodCallback.invoke(ownerType, "get_$propName", target, emptyList()).returnValue
                            target == null -> null
                            invokeGuestMethodCallback != null && assemblySet.findMethod(target.typeFullName, "get_$propName", 0) != null ->
                                invokeGuestMethodCallback.invoke(target, "get_$propName", emptyList())
                            else -> target.fields[propName] ?: target.hostState[propName]
                        }
                        HostCallResult(true, res)
                    }
                    "SetValue" -> {
                        val target = args.getOrNull(0) as? ManagedObject
                        val value = args.getOrNull(1)
                        if (target != null) {
                            if (invokeGuestMethodCallback != null && assemblySet.findMethod(target.typeFullName, "set_$propName", 1) != null) {
                                invokeGuestMethodCallback.invoke(target, "set_$propName", listOf(value))
                            } else {
                                target.fields[propName] = value
                            }
                        }
                        HostCallResult(true, null)
                    }
                    else -> null
                }
            }
            "System.Reflection.Assembly" -> {
                return when (methodName) {
                    "GetExecutingAssembly", "GetCallingAssembly", "GetEntryAssembly" -> {
                        val asmName = assemblySet.primary?.assemblyName ?: "LumiaXGuest"
                        HostCallResult(true, ManagedObject("System.Reflection.Assembly").apply {
                            hostState["assemblyName"] = asmName
                            hostState["stringValue"] = asmName
                        })
                    }
                    "Load" -> {
                        val requested = args.firstOrNull()?.toString()?.substringBefore(',')?.trim().orEmpty()
                        val matched = assemblySet.assemblies.firstOrNull { it.assemblyName.equals(requested, ignoreCase = true) }
                        val asmName = matched?.assemblyName ?: requested.ifEmpty { assemblySet.primary?.assemblyName ?: "LumiaXGuest" }
                        HostCallResult(true, ManagedObject("System.Reflection.Assembly").apply {
                            hostState["assemblyName"] = asmName
                            hostState["stringValue"] = asmName
                        })
                    }
                    "get_FullName", "ToString" -> {
                        val name = (receiver as? ManagedObject)?.hostState?.get("assemblyName")?.toString()
                            ?: assemblySet.primary?.assemblyName ?: "LumiaXGuest"
                        HostCallResult(true, name)
                    }
                    "GetName" -> {
                        val name = (receiver as? ManagedObject)?.hostState?.get("assemblyName")?.toString()
                            ?: assemblySet.primary?.assemblyName ?: "LumiaXGuest"
                        HostCallResult(true, ManagedObject("System.Reflection.AssemblyName").apply {
                            hostState["name"] = name
                            hostState["stringValue"] = name
                        })
                    }
                    "GetTypes" -> {
                        val types = assemblySet.primary?.typeList.orEmpty()
                        val arr = ManagedArray("System.Type", types.size) { null }
                        types.forEachIndexed { idx, td -> arr.elements[idx] = makeTypeObject(td.fullName) }
                        HostCallResult(true, arr)
                    }
                    "GetManifestResourceNames" -> {
                        val asmName = (unwrapArg(receiver) as? ManagedObject)?.hostState?.get("assemblyName")?.toString()
                        val asm = assemblySet.assemblies.firstOrNull { asmName != null && it.assemblyName.equals(asmName, ignoreCase = true) }
                            ?: assemblySet.primary
                        val names = asm?.manifestResources?.keys?.toList().orEmpty()
                        val arr = ManagedArray("System.String", names.size) { "" }
                        names.forEachIndexed { idx, n -> arr.elements[idx] = n }
                        HostCallResult(true, arr)
                    }
                    "GetManifestResourceStream" -> {
                        val resName = when (args.size) {
                            1 -> unwrapArg(args[0])?.toString().orEmpty()
                            2 -> {
                                val typeObj = unwrapArg(args[0]) as? ManagedObject
                                val ns = typeObj?.hostState?.get("stringValue")?.toString()?.substringBeforeLast('.', "").orEmpty()
                                val tail = unwrapArg(args[1])?.toString().orEmpty()
                                if (ns.isNotEmpty() && !tail.startsWith(ns)) "$ns.$tail" else tail
                            }
                            else -> ""
                        }
                        val asmName = (unwrapArg(receiver) as? ManagedObject)?.hostState?.get("assemblyName")?.toString()
                        val orderedAsms = buildList {
                            assemblySet.assemblies.firstOrNull { asmName != null && it.assemblyName.equals(asmName, ignoreCase = true) }?.let(::add)
                            for (a in assemblySet.assemblies) if (a !in this) add(a)
                        }
                        val key = resName.lowercase()
                        var bytes: ByteArray? = null
                        for (asm in orderedAsms) {
                            bytes = asm.manifestResources[key]
                                ?: asm.manifestResources.entries.firstOrNull { it.key.endsWith(".$key") || it.key.endsWith("/$key") }?.value
                                ?: asm.xamlAndComponentResources[key]
                            if (bytes != null) break
                        }
                        val streamObj = bytes?.let { raw ->
                            ManagedObject("System.IO.MemoryStream").apply {
                                val buf = ByteArrayOutputStream(raw.size)
                                buf.write(raw)
                                hostState["streamBytes"] = buf
                                hostState["position"] = 0
                            }
                        }
                        HostCallResult(true, streamObj)
                    }
                    else -> null
                }
            }
            "System.Reflection.AssemblyName" -> {
                val name = (receiver as? ManagedObject)?.hostState?.get("name")?.toString().orEmpty()
                return when (methodName) {
                    "get_Name", "get_FullName", "ToString" -> HostCallResult(true, name)
                    else -> null
                }
            }
            "System.Reflection.FieldInfo" -> {
                if (methodName == "GetFieldFromHandle") {
                    val handleObj = unwrapArg(args.firstOrNull()) as? ManagedObject
                    val asm = handleObj?.hostState?.get("handleAssembly") as? org.lumiax.runtimes.silverlight.clr.CliAssembly
                    val tok = handleObj?.fields?.get("token") as? Int
                    val info = if (asm != null && tok != null) {
                        val table = (tok ushr 24) and 0xff
                        val row = (tok and 0x00ffffff) - 1
                        when (table) {
                            0x04 -> asm.fields.getOrNull(row)?.let { f ->
                                ManagedObject("System.Reflection.FieldInfo").apply {
                                    hostState["ownerType"] = f.ownerFullName
                                    hostState["fieldName"] = f.name
                                    hostState["fieldType"] = f.typeTag.typeName ?: "System.Object"
                                    hostState["isStatic"] = f.isStatic
                                    hostState["isLiteral"] = f.isLiteral
                                hostState["fieldFlags"] = f.flags
                                    hostState["constantValue"] = f.constantValue
                                    hostState["stringValue"] = f.name
                                }
                            }
                            0x0a -> asm.memberRefs.getOrNull(row)?.let { r ->
                                ManagedObject("System.Reflection.FieldInfo").apply {
                                    hostState["ownerType"] = r.declaringTypeFullName
                                    hostState["fieldName"] = r.name
                                    hostState["fieldType"] = "System.Object"
                                    hostState["stringValue"] = r.name
                                }
                            }
                            else -> null
                        }
                    } else null
                    return HostCallResult(true, info ?: ManagedObject("System.Reflection.FieldInfo"))
                }
                val obj = unwrapArg(receiver) as? ManagedObject ?: managedFault("System.NullReferenceException")
                val fieldName = obj.hostState["fieldName"]?.toString().orEmpty()
                val fieldType = obj.hostState["fieldType"]?.toString() ?: "System.Object"
                val ownerType = obj.hostState["ownerType"]?.toString() ?: "System.Object"
                val fieldFlags = (obj.hostState["fieldFlags"] as? Int) ?: 0
                val accessMask = fieldFlags and 0x0007
                return when (methodName) {
                    "get_Name" -> HostCallResult(true, fieldName)
                    "get_FieldType" -> HostCallResult(true, makeTypeObject(fieldType))
                    "get_DeclaringType", "get_ReflectedType" -> HostCallResult(true, makeTypeObject(ownerType))
                    "get_IsStatic" -> HostCallResult(true, boolInt(obj.hostState["isStatic"] == true))
                    "get_IsLiteral" -> HostCallResult(true, boolInt(obj.hostState["isLiteral"] == true))
                    "get_IsPublic" -> HostCallResult(true, boolInt(accessMask == 0x0006))
                    "get_IsPrivate" -> HostCallResult(true, boolInt(accessMask == 0x0001))
                    "get_IsFamilyAndAssembly" -> HostCallResult(true, boolInt(accessMask == 0x0002))
                    "get_IsAssembly" -> HostCallResult(true, boolInt(accessMask == 0x0003))
                    "get_IsFamily" -> HostCallResult(true, boolInt(accessMask == 0x0004))
                    "get_IsFamilyOrAssembly" -> HostCallResult(true, boolInt(accessMask == 0x0005))
                    "get_IsInitOnly" -> HostCallResult(true, boolInt((fieldFlags and 0x0020) != 0))
                    "get_IsSpecialName" -> HostCallResult(true, boolInt((fieldFlags and 0x0200) != 0))
                    "get_Attributes" -> HostCallResult(true, fieldFlags)
                    "GetValue" -> {
                        val target = unwrapArg(args.firstOrNull()) as? ManagedObject
                        val v = when {
                            obj.hostState["isLiteral"] == true -> obj.hostState["constantValue"]
                            target != null -> target.fields[fieldName]
                            else -> null
                        }
                        HostCallResult(true, v)
                    }
                    "SetValue" -> {
                        val target = unwrapArg(args.getOrNull(0)) as? ManagedObject
                        if (target != null && fieldName.isNotEmpty()) {
                            target.fields[fieldName] = unwrapArg(args.getOrNull(1))
                        }
                        HostCallResult(true, null)
                    }
                    "GetCustomAttributes" -> HostCallResult(true, ManagedArray("System.Object", 0) { null })
                    "IsDefined" -> HostCallResult(true, 0)
                    else -> null
                }
            }
            "System.Reflection.MemberInfo" -> {
                val obj = unwrapArg(receiver) as? ManagedObject ?: managedFault("System.NullReferenceException")
                val memberName = obj.hostState["propertyName"]?.toString()
                    ?: obj.hostState["fieldName"]?.toString()
                    ?: obj.hostState["methodName"]?.toString()
                    ?: obj.hostState["stringValue"]?.toString()?.substringAfterLast('.')
                    ?: ""
                return when (methodName) {
                    "get_Name" -> HostCallResult(true, memberName)
                    "GetCustomAttributes" -> HostCallResult(true, ManagedArray("System.Object", 0) { null })
                    "IsDefined" -> HostCallResult(true, 0)
                    else -> null
                }
            }
            "System.Attribute" -> {
                return when (methodName) {
                    "GetCustomAttribute" -> HostCallResult(true, null)
                    "GetCustomAttributes" -> HostCallResult(true, ManagedArray("System.Attribute", 0) { null })
                    "IsDefined" -> HostCallResult(true, 0)
                    else -> null
                }
            }
            "System.Reflection.ConstructorInfo" -> {
                val ctorObj = unwrapArg(receiver) as? ManagedObject ?: return null
                val targetType = ctorObj.hostState["targetType"]?.toString().orEmpty()
                return when (methodName) {
                    "Invoke" -> {
                        val rawArg = unwrapArg(args.firstOrNull())
                        val ctorArgs: List<Any?> = when (rawArg) {
                            is ManagedArray -> rawArg.elements.toList()
                            null -> emptyList()
                            else -> args
                        }
                        val created = if (targetType.isNotBlank()) {
                            createInstanceCallback?.invoke(targetType, ctorArgs)
                                ?: constructObject(targetType.substringBefore('<'), targetType, ctorArgs)
                                ?: ManagedObject(targetType)
                        } else null
                        HostCallResult(true, created)
                    }
                    "get_DeclaringType" -> HostCallResult(true, if (targetType.isNotBlank()) makeTypeObject(targetType) else null)
                    "get_Name" -> HostCallResult(true, ".ctor")
                    else -> null
                }
            }
            "System.Activator" -> {
                if (methodName == "CreateInstance") {
                    val first = unwrapArg(args.firstOrNull())
                    // `Activator.CreateInstance<T>()` has no Type argument: the type comes from the call's generic argument.
                    val genericTypeName = if (first == null) GenericCallContext.typeArguments?.firstOrNull()?.typeName else null
                    val typeName = (first as? ManagedObject)?.hostState?.get("stringValue")?.toString()
                        ?: genericTypeName
                        ?: first?.toString()
                        ?: "System.Object"
                    val ctorArgs = if (first == null) args else args.drop(1)
                    val created = createInstanceCallback?.invoke(typeName, ctorArgs)
                        ?: constructObject(typeName.substringBefore('<'), typeName, ctorArgs)
                        ?: ManagedObject(typeName)
                    return HostCallResult(true, created)
                }
            }
        }
        return null
    }

    // --- 2b. Additional compatibility shims (BackgroundWorker, IGrouping, VisualStateManager, ...) -----

    private fun handleExtraCompat(baseType: String, methodName: String, receiver: Any?, args: List<Any?>): HostCallResult? {
        val self = unwrapArg(receiver) as? ManagedObject
        when {
            baseType == "System.Windows.Size" || baseType == "Windows.Foundation.Size" -> return when (methodName) {
                ".ctor" -> HostCallResult(true, ManagedObject(baseType).apply {
                    hostState["width"] = asDouble(args.getOrNull(0))
                    hostState["height"] = asDouble(args.getOrNull(1))
                })
                "get_Width" -> HostCallResult(true, self?.hostState?.get("width") ?: 0.0)
                "get_Height" -> HostCallResult(true, self?.hostState?.get("height") ?: 0.0)
                "ToString" -> HostCallResult(true,
                    "${asDouble(self?.hostState?.get("width"))}x${asDouble(self?.hostState?.get("height"))}")
                else -> null
            }
            baseType == "System.Windows.Point" || baseType == "Windows.Foundation.Point" -> return when (methodName) {
                ".ctor" -> HostCallResult(true, ManagedObject(baseType).apply {
                    hostState["x"] = asDouble(args.getOrNull(0))
                    hostState["y"] = asDouble(args.getOrNull(1))
                })
                "get_X" -> HostCallResult(true, self?.hostState?.get("x") ?: 0.0)
                "get_Y" -> HostCallResult(true, self?.hostState?.get("y") ?: 0.0)
                "ToString" -> HostCallResult(true,
                    "${asDouble(self?.hostState?.get("x"))},${asDouble(self?.hostState?.get("y"))}")
                else -> null
            }
            baseType == "System.Windows.SizeChangedEventArgs" -> return when (methodName) {
                "get_NewSize", "get_OldSize" -> HostCallResult(true, ManagedObject("System.Windows.Size").apply {
                    hostState["width"] = 480.0
                    hostState["height"] = 800.0
                })
                "get_OriginalSource" -> HostCallResult(true, self?.hostState?.get("sender"))
                "get_Handled" -> HostCallResult(true, boolInt(self?.hostState?.get("handled") == true))
                "set_Handled" -> {
                    self?.hostState?.set("handled", asBool(args.firstOrNull()))
                    HostCallResult(true, null)
                }
                else -> null
            }
            baseType == "System.Windows.Input.ManipulationStartedEventArgs" ||
                baseType == "System.Windows.Input.ManipulationDeltaEventArgs" ||
                baseType == "System.Windows.Input.ManipulationCompletedEventArgs" -> return when (methodName) {
                "get_ManipulationContainer", "get_OriginalSource" -> HostCallResult(true, self?.hostState?.get("sender"))
                "get_ManipulationOrigin", "get_Translation" -> HostCallResult(true, zeroPoint())
                "get_DeltaManipulation", "get_CumulativeManipulation", "get_TotalManipulation" ->
                    HostCallResult(true, ManagedObject("System.Windows.Input.ManipulationDelta").apply {
                        hostState["translation"] = zeroPoint()
                        hostState["scale"] = 1.0
                        hostState["rotation"] = 0.0
                    })
                "get_IsInertial" -> HostCallResult(true, 0)
                "get_Handled" -> HostCallResult(true, boolInt(self?.hostState?.get("handled") == true))
                "set_Handled", "Complete", "Cancel" -> {
                    if (methodName == "set_Handled") self?.hostState?.set("handled", asBool(args.firstOrNull()))
                    HostCallResult(true, null)
                }
                else -> null
            }
            baseType == "System.Windows.Input.ManipulationDelta" -> return when (methodName) {
                "get_Translation" -> HostCallResult(true, self?.hostState?.get("translation") ?: zeroPoint())
                "get_Scale", "get_Rotation" -> HostCallResult(true, self?.hostState?.get(methodName.removePrefix("get_").lowercase()) ?: 0.0)
                else -> null
            }
            baseType == "System.Windows.Duration" -> return when (methodName) {
                "op_Implicit", "FromTimeSpan" -> {
                    val value = unwrapArg(args.firstOrNull())
                    val totalMs = when (value) {
                        is ManagedObject -> (value.hostState["totalMs"] as? Number)?.toLong()
                            ?: (value.hostState["ticks"] as? Number)?.toLong()?.div(10_000L)
                            ?: 0L
                        is Number -> (value.toDouble() * 1000.0).toLong()
                        else -> 0L
                    }
                    HostCallResult(true, ManagedObject("System.Windows.Duration").apply {
                        hostState["timeSpan"] = value
                        hostState["totalMs"] = totalMs
                        hostState["hasTimeSpan"] = true
                    })
                }
                "get_TimeSpan", "get_HasTimeSpan" ->
                    HostCallResult(true, if (methodName == "get_HasTimeSpan") 1 else self?.hostState?.get("timeSpan"))
                "op_Equality" -> {
                    val a = (unwrapArg(args.getOrNull(0)) as? ManagedObject)?.hostState?.get("totalMs") as? Number
                    val b = (unwrapArg(args.getOrNull(1)) as? ManagedObject)?.hostState?.get("totalMs") as? Number
                    HostCallResult(true, boolInt(a?.toLong() == b?.toLong()))
                }
                "op_Inequality" -> {
                    val a = (unwrapArg(args.getOrNull(0)) as? ManagedObject)?.hostState?.get("totalMs") as? Number
                    val b = (unwrapArg(args.getOrNull(1)) as? ManagedObject)?.hostState?.get("totalMs") as? Number
                    HostCallResult(true, boolInt(a?.toLong() != b?.toLong()))
                }
                else -> null
            }
            baseType == "Nokia.PureViewOne.Native.RegistryReader" -> return when (methodName) {
                // Optional imaging features are advertised as unavailable rather than failing startup.
                "IsEnhancedAudioRecordingAvailable", "IsLatencyTestEnabled", "IsDualCaptureAvailable", "IsMtbfEnabled",
                "IsIsoETEstimateAvailable", "IsAMBRAvailable", "IsRedEyeRemovalAvailable",
                "IsHighQualityDefaultPipeAvailable", "IsDNGAvailable", "IsCAFAvailable" ->
                    HostCallResult(true, 0)
                "GetFacetrackingCapability" -> HostCallResult(true, 0)
                else -> null
            }
            baseType == "Nokia.PureViewUtils.Native.FileHelper" -> return when (methodName) {
                "GetFreeDiskSpace" -> HostCallResult(true, 8L * 1024L * 1024L * 1024L)
                else -> null
            }
            baseType.startsWith("System.Linq.IGrouping") || baseType == "System.Linq.Grouping" ->
                return if (methodName == "get_Key") HostCallResult(true, self?.hostState?.get("key")) else null
            baseType == "System.Reflection.MethodBase" || baseType == "System.Reflection.MethodInfo" ||
                baseType == "System.Reflection.ConstructorInfo" ->
                return if (methodName == "GetParameters") {
                    HostCallResult(true, ManagedArray("System.Reflection.ParameterInfo", 0) { null })
                } else null
            baseType == "System.Runtime.CompilerServices.ContractHelper" ->
                return if (methodName == "RaiseContractFailedEvent") HostCallResult(true, null) else null
            baseType == "System.Windows.Media.Animation.KeyTime" ->
                return when (methodName) {
                    "op_Implicit", "FromTimeSpan" -> HostCallResult(true, ManagedObject("System.Windows.Media.Animation.KeyTime").apply {
                        hostState["timeSpan"] = unwrapArg(args.firstOrNull())
                    })
                    else -> null
                }
            baseType == "System.Windows.Media.Animation.Storyboard" &&
                (methodName == "SetTarget" || methodName == "SetTargetProperty" ||
                    methodName == "GetTarget" || methodName == "GetTargetProperty") ->
                return HostCallResult(true, null)
            baseType == "System.Windows.VisualStateManager" ->
                return when (methodName) {
                    "GoToState", "GoToElementState" -> {
                        val controlObj = args.getOrNull(0) as? ManagedObject
                        val stateName = args.getOrNull(1)?.toString().orEmpty()
                        val applied = controlObj?.visualNode?.applyVisualState(stateName) == true
                        if (controlObj?.visualNode != null && stateName.isNotEmpty()) {
                            controlObj.visualNode!!.currentVisualState = stateName
                        }
                        HostCallResult(true, if (applied || stateName.isNotEmpty()) 1 else 0)
                    }
                    else -> null
                }
            baseType == "Microsoft.Phone.Shell.PhoneApplicationService" &&
                (methodName == "add_ContractActivated" || methodName == "remove_ContractActivated") ->
                return HostCallResult(true, null)
            baseType == "System.ComponentModel.DoWorkEventArgs" || baseType == "System.ComponentModel.RunWorkerCompletedEventArgs" ||
                baseType == "System.ComponentModel.ProgressChangedEventArgs" -> {
                val state = self?.hostState ?: return null
                return when (methodName) {
                    "get_Argument" -> HostCallResult(true, state["argument"])
                    "get_Result", "get_UserState" -> HostCallResult(true, state["result"])
                    "set_Result" -> { state["result"] = args.firstOrNull(); HostCallResult(true, null) }
                    "get_Cancel", "get_Cancelled" -> HostCallResult(true, boolInt(state["cancel"] == true))
                    "set_Cancel" -> { state["cancel"] = asBool(args.firstOrNull()); HostCallResult(true, null) }
                    "get_Error" -> HostCallResult(true, state["error"])
                    "get_ProgressPercentage" -> HostCallResult(true, state["percent"] ?: 0)
                    else -> null
                }
            }
            baseType == "System.ComponentModel.BackgroundWorker" -> {
                val worker = self ?: return null
                val st = worker.hostState
                fun delegates(key: String): List<ManagedDelegate> =
                    (st[key] as? List<*>)?.filterIsInstance<ManagedDelegate>().orEmpty()
                fun addOrRemove(key: String, add: Boolean) {
                    val d = unwrapArg(args.firstOrNull()) as? ManagedDelegate ?: return
                    val cur = delegates(key)
                    st[key] = if (add) cur + d else cur.toMutableList().apply { remove(d) }
                }
                return when (methodName) {
                    ".ctor" -> HostCallResult(true, null)
                    "set_WorkerReportsProgress" -> { st["reportsProgress"] = asBool(args.firstOrNull()); HostCallResult(true, null) }
                    "set_WorkerSupportsCancellation" -> { st["supportsCancel"] = asBool(args.firstOrNull()); HostCallResult(true, null) }
                    "get_WorkerReportsProgress" -> HostCallResult(true, boolInt(st["reportsProgress"] == true))
                    "get_WorkerSupportsCancellation" -> HostCallResult(true, boolInt(st["supportsCancel"] == true))
                    "get_IsBusy" -> HostCallResult(true, boolInt(st["busy"] == true))
                    "get_CancellationPending" -> HostCallResult(true, boolInt(st["cancelPending"] == true))
                    "CancelAsync" -> { st["cancelPending"] = true; HostCallResult(true, null) }
                    "add_DoWork" -> { addOrRemove("doWork", true); HostCallResult(true, null) }
                    "remove_DoWork" -> { addOrRemove("doWork", false); HostCallResult(true, null) }
                    "add_RunWorkerCompleted" -> { addOrRemove("completed", true); HostCallResult(true, null) }
                    "remove_RunWorkerCompleted" -> { addOrRemove("completed", false); HostCallResult(true, null) }
                    "add_ProgressChanged" -> { addOrRemove("progress", true); HostCallResult(true, null) }
                    "remove_ProgressChanged" -> { addOrRemove("progress", false); HostCallResult(true, null) }
                    "ReportProgress" -> {
                        val evArgs = ManagedObject("System.ComponentModel.ProgressChangedEventArgs").apply {
                            hostState["percent"] = asInt(args.getOrNull(0))
                            hostState["result"] = args.getOrNull(1)
                        }
                        for (d in delegates("progress")) invokeDelegateCallback(d, listOf(worker, evArgs))
                        HostCallResult(true, null)
                    }
                    "RunWorkerAsync" -> {
                        if (st["busy"] == true) throw SilverlightExecutionException("InvalidOperationException: BackgroundWorker is busy")
                        st["busy"] = true
                        st["cancelPending"] = false
                        val argument = args.firstOrNull()
                        scheduleGuestThread(null) {
                            val doWorkArgs = ManagedObject("System.ComponentModel.DoWorkEventArgs").apply {
                                hostState["argument"] = argument
                            }
                            var error: ManagedObject? = null
                            try {
                                for (d in delegates("doWork")) invokeDelegateCallback(d, listOf(worker, doWorkArgs))
                            } catch (e: SilverlightExecutionException) {
                                error = ManagedObject("System.Exception").apply { hostState["message"] = e.message }
                            }
                            st["busy"] = false
                            val done = ManagedObject("System.ComponentModel.RunWorkerCompletedEventArgs").apply {
                                hostState["result"] = doWorkArgs.hostState["result"]
                                hostState["cancel"] = doWorkArgs.hostState["cancel"] == true
                                hostState["error"] = error
                            }
                            for (d in delegates("completed")) invokeDelegateCallback(d, listOf(worker, done))
                        }
                        onAsyncWorkQueued?.invoke()
                        HostCallResult(true, null)
                    }
                    else -> null
                }
            }
        }
        return null
    }

    // --- 2. LINQ (System.Linq.Enumerable) ----------------------------------

    private fun handleLinq(baseType: String, methodName: String, args: List<Any?>): HostCallResult? {
        if (baseType != "System.Linq.Enumerable") return null
        return when (methodName) {
            "Empty" -> HostCallResult(true, wrapList(emptyList()))
            "Range" -> {
                val start = asInt(args.getOrNull(0))
                val count = asInt(args.getOrNull(1)).coerceIn(0, 100_000)
                HostCallResult(true, wrapList(List(count) { start + it }))
            }
            "Repeat" -> {
                val elem = args.getOrNull(0)
                val count = asInt(args.getOrNull(1)).coerceIn(0, 100_000)
                HostCallResult(true, wrapList(List(count) { elem }))
            }
            "Count" -> {
                val items = extractSequence(args.getOrNull(0))
                val predicate = args.getOrNull(1) as? ManagedDelegate
                val count = if (predicate == null) items.size else items.count { asBool(invokeDelegateCallback(predicate, listOf(it))) }
                HostCallResult(true, count)
            }
            "Any" -> {
                val items = extractSequence(args.getOrNull(0))
                val predicate = args.getOrNull(1) as? ManagedDelegate
                val any = if (predicate == null) items.isNotEmpty() else items.any { asBool(invokeDelegateCallback(predicate, listOf(it))) }
                HostCallResult(true, boolInt(any))
            }
            "All" -> {
                val items = extractSequence(args.getOrNull(0))
                val predicate = args.getOrNull(1) as? ManagedDelegate
                val all = predicate == null || items.all { asBool(invokeDelegateCallback(predicate, listOf(it))) }
                HostCallResult(true, boolInt(all))
            }
            "First" -> {
                val items = extractSequence(args.getOrNull(0))
                val predicate = args.getOrNull(1) as? ManagedDelegate
                val hit = if (predicate == null) items.firstOrNull() else items.firstOrNull { asBool(invokeDelegateCallback(predicate, listOf(it))) }
                if (hit == null && items.isEmpty()) throw SilverlightExecutionException("InvalidOperationException: Sequence contains no elements")
                HostCallResult(true, hit)
            }
            "FirstOrDefault" -> {
                val items = extractSequence(args.getOrNull(0))
                val predicate = args.getOrNull(1) as? ManagedDelegate
                val hit = if (predicate == null) items.firstOrNull() else items.firstOrNull { asBool(invokeDelegateCallback(predicate, listOf(it))) }
                HostCallResult(true, hit)
            }
            "Last", "LastOrDefault" -> {
                val items = extractSequence(args.getOrNull(0))
                val predicate = args.getOrNull(1) as? ManagedDelegate
                val hit = if (predicate == null) items.lastOrNull() else items.lastOrNull { asBool(invokeDelegateCallback(predicate, listOf(it))) }
                if (hit == null && methodName == "Last") throw SilverlightExecutionException("InvalidOperationException: Sequence contains no elements")
                HostCallResult(true, hit)
            }
            "Single", "SingleOrDefault" -> {
                val items = extractSequence(args.getOrNull(0))
                val predicate = args.getOrNull(1) as? ManagedDelegate
                val matched = if (predicate == null) items else items.filter { asBool(invokeDelegateCallback(predicate, listOf(it))) }
                if (matched.size > 1) throw SilverlightExecutionException("InvalidOperationException: Sequence contains more than one element")
                if (matched.isEmpty() && methodName == "Single") throw SilverlightExecutionException("InvalidOperationException: Sequence contains no elements")
                HostCallResult(true, matched.firstOrNull())
            }
            "Where" -> {
                val items = extractSequence(args.getOrNull(0))
                val predicate = args.getOrNull(1) as? ManagedDelegate
                val filtered = if (predicate == null) items else items.filter { asBool(invokeDelegateCallback(predicate, listOf(it))) }
                HostCallResult(true, wrapList(filtered))
            }
            "Select" -> {
                val items = extractSequence(args.getOrNull(0))
                val selector = args.getOrNull(1) as? ManagedDelegate
                val mapped = if (selector == null) items else items.map { invokeDelegateCallback(selector, listOf(it)) }
                HostCallResult(true, wrapList(mapped))
            }
            "OrderBy", "OrderByDescending", "ThenBy", "ThenByDescending" -> {
                val items = extractSequence(args.getOrNull(0))
                val keySelector = args.getOrNull(1) as? ManagedDelegate
                val descending = methodName.endsWith("Descending")
                val keyed = items.map { item ->
                    val key = if (keySelector == null) item else invokeDelegateCallback(keySelector, listOf(item))
                    item to key
                }
                val sorted = keyed.sortedWith { a, b ->
                    val cmp = compareOrderKeys(a.second, b.second)
                    if (descending) -cmp else cmp
                }.map { it.first }
                HostCallResult(true, wrapList(sorted))
            }
            "GroupBy" -> {
                val items = extractSequence(args.getOrNull(0))
                val keySelector = args.getOrNull(1) as? ManagedDelegate
                val elementSelector = args.getOrNull(2) as? ManagedDelegate
                val groups = LinkedHashMap<Any?, MutableList<Any?>>()
                for (item in items) {
                    val key = if (keySelector == null) item else invokeDelegateCallback(keySelector, listOf(item))
                    val element = if (elementSelector == null) item else invokeDelegateCallback(elementSelector, listOf(item))
                    groups.getOrPut(key) { ArrayList() }.add(element)
                }
                HostCallResult(true, wrapList(groups.map { (key, members) ->
                    ManagedObject("System.Linq.Grouping").apply {
                        hostState["list"] = ArrayList(members)
                        hostState["key"] = key
                    }
                }))
            }
            "ToList" -> HostCallResult(true, wrapList(extractSequence(args.getOrNull(0))))
            "ToArray" -> {
                val items = extractSequence(args.getOrNull(0))
                val arr = ManagedArray("System.Object", items.size) { null }
                items.forEachIndexed { idx, v -> arr.elements[idx] = v }
                HostCallResult(true, arr)
            }
            "Skip" -> {
                val items = extractSequence(args.getOrNull(0))
                val n = asInt(args.getOrNull(1)).coerceAtLeast(0)
                HostCallResult(true, wrapList(items.drop(n)))
            }
            "Take" -> {
                val items = extractSequence(args.getOrNull(0))
                val n = asInt(args.getOrNull(1)).coerceAtLeast(0)
                HostCallResult(true, wrapList(items.take(n)))
            }
            "Reverse" -> HostCallResult(true, wrapList(extractSequence(args.getOrNull(0)).reversed()))
            "Distinct" -> HostCallResult(true, wrapList(extractSequence(args.getOrNull(0)).distinct()))
            "Concat" -> {
                val a = extractSequence(args.getOrNull(0))
                val b = extractSequence(args.getOrNull(1))
                HostCallResult(true, wrapList(a + b))
            }
            "Union" -> {
                val a = extractSequence(args.getOrNull(0))
                val b = extractSequence(args.getOrNull(1))
                HostCallResult(true, wrapList((a + b).distinct()))
            }
            "Intersect" -> {
                val a = extractSequence(args.getOrNull(0))
                val b = extractSequence(args.getOrNull(1)).toSet()
                HostCallResult(true, wrapList(a.filter { it in b }.distinct()))
            }
            "Except" -> {
                val a = extractSequence(args.getOrNull(0))
                val b = extractSequence(args.getOrNull(1)).toSet()
                HostCallResult(true, wrapList(a.filter { it !in b }.distinct()))
            }
            "SequenceEqual" -> {
                val a = extractSequence(args.getOrNull(0))
                val b = extractSequence(args.getOrNull(1))
                HostCallResult(true, boolInt(a == b))
            }
            "Cast", "OfType" -> HostCallResult(true, wrapList(extractSequence(args.getOrNull(0))))
            "DefaultIfEmpty" -> {
                val items = extractSequence(args.getOrNull(0))
                val out = if (items.isNotEmpty()) items else listOf(args.getOrNull(1))
                HostCallResult(true, wrapList(out))
            }
            "SelectMany" -> {
                val items = extractSequence(args.getOrNull(0))
                val selector = args.getOrNull(1) as? ManagedDelegate
                val flat = ArrayList<Any?>()
                for (item in items) {
                    val sub = if (selector != null) invokeDelegateCallback(selector, listOf(item)) else item
                    flat.addAll(extractSequence(sub))
                }
                HostCallResult(true, wrapList(flat))
            }
            "Contains" -> {
                val items = extractSequence(args.getOrNull(0))
                val wanted = args.getOrNull(1)
                HostCallResult(true, boolInt(items.any { it == wanted }))
            }
            "ElementAt", "ElementAtOrDefault" -> {
                val items = extractSequence(args.getOrNull(0))
                val idx = asInt(args.getOrNull(1))
                HostCallResult(true, items.getOrNull(idx))
            }
            "Sum" -> {
                val items = extractSequence(args.getOrNull(0))
                val selector = args.getOrNull(1) as? ManagedDelegate
                val nums = if (selector == null) items else items.map { invokeDelegateCallback(selector, listOf(it)) }
                val hasDouble = nums.any { it is Double || it is Float }
                val sum: Any = if (hasDouble) nums.sumOf { asDouble(it) } else nums.sumOf { asInt(it) }
                HostCallResult(true, sum)
            }
            "Min" -> {
                val nums = extractSequence(args.getOrNull(0))
                val minVal = nums.minByOrNull { asDouble(it) }
                HostCallResult(true, minVal ?: 0)
            }
            "Max" -> {
                val nums = extractSequence(args.getOrNull(0))
                val maxVal = nums.maxByOrNull { asDouble(it) }
                HostCallResult(true, maxVal ?: 0)
            }
            else -> null
        }
    }

    // --- 3. Threading & Async ----------------------------------------------

    private fun handleThreadingAndAsync(
        baseType: String,
        methodName: String,
        returnsValue: Boolean,
        receiver: Any?,
        args: List<Any?>,
    ): HostCallResult? {
        when (baseType) {
            "System.Threading.Tasks.Task" -> {
                val taskObj = receiver as? ManagedObject
                return when (methodName) {
                    "FromResult" -> HostCallResult(true, GuestTaskContinuations.createTask(completed = true, result = unwrapArg(args.firstOrNull())))
                    "get_CompletedTask" -> HostCallResult(true, GuestTaskContinuations.createTask(completed = true, result = null))
                    "Delay" -> {
                        val first = unwrapArg(args.firstOrNull())
                        val delayMs = if (first is ManagedObject && first.typeFullName.startsWith("System.TimeSpan")) {
                            (first.hostState["totalMs"] as? Long) ?: 0L
                        } else {
                            asLong(first)
                        }
                        val ct = unwrapArg(args.getOrNull(1)) as? ManagedObject
                        HostCallResult(true, GuestTaskContinuations.scheduleDelayTask(delayMs, ct, onAsyncWorkQueued))
                    }
                    "WhenAny" -> {
                        val candidateTasks = collectTasksFromArgs(args)
                        if (candidateTasks.isEmpty()) {
                            return HostCallResult(true, GuestTaskContinuations.createTask(completed = true, result = null))
                        }
                        val already = candidateTasks.firstOrNull { GuestTaskContinuations.isCompleted(it) }
                        if (already != null) {
                            return HostCallResult(true, GuestTaskContinuations.createTask(completed = true, result = already))
                        }
                        val outer = GuestTaskContinuations.createTask(completed = false)
                        val won = AtomicBoolean(false)
                        for (inner in candidateTasks) {
                            GuestTaskContinuations.addContinuation(inner, dispatcher, onAsyncWorkQueued) {
                                if (won.compareAndSet(false, true)) {
                                    GuestTaskContinuations.complete(outer, inner)
                                }
                            }
                        }
                        HostCallResult(true, outer)
                    }
                    "WhenAll" -> {
                        val candidateTasks = collectTasksFromArgs(args)
                        if (candidateTasks.isEmpty() || candidateTasks.all { GuestTaskContinuations.isCompleted(it) }) {
                            return HostCallResult(true, GuestTaskContinuations.createTask(completed = true, result = null))
                        }
                        val outer = GuestTaskContinuations.createTask(completed = false)
                        val remaining = java.util.concurrent.atomic.AtomicInteger(candidateTasks.size)
                        for (inner in candidateTasks) {
                            GuestTaskContinuations.addContinuation(inner, dispatcher, onAsyncWorkQueued) {
                                if (remaining.decrementAndGet() == 0) {
                                    GuestTaskContinuations.complete(outer, null)
                                }
                            }
                        }
                        HostCallResult(true, outer)
                    }
                    "Run" -> {
                        val del = args.firstOrNull() as? ManagedDelegate
                        val result = if (del != null) invokeDelegateCallback(del, emptyList()) else null
                        HostCallResult(true, GuestTaskContinuations.createTask(completed = true, result = result))
                    }
                    "Start" -> {
                        val del = taskObj?.hostState?.get("action") as? ManagedDelegate
                        val res = if (del != null) invokeDelegateCallback(del, emptyList()) else null
                        if (taskObj != null) GuestTaskContinuations.complete(taskObj, res)
                        HostCallResult(true, null)
                    }
                    "Wait" -> HostCallResult(true, if (returnsValue) 1 else null)
                    "get_IsCompleted" -> HostCallResult(true, boolInt(GuestTaskContinuations.isCompleted(taskObj)))
                    "get_IsFaulted" -> HostCallResult(true, boolInt(taskObj?.hostState?.get("exception") != null))
                    "get_IsCanceled" -> HostCallResult(true, boolInt(taskObj?.hostState?.get("cancelled") == true))
                    "get_Exception" -> {
                        val ex = taskObj?.hostState?.get("exception")
                        val agg = ex?.let {
                            ManagedObject("System.AggregateException").apply {
                                hostState["innerException"] = it
                                hostState["message"] = (it as? ManagedObject)?.hostState?.get("message") ?: it.toString()
                                hostState["stringValue"] = hostState["message"]
                            }
                        }
                        HostCallResult(true, agg)
                    }
                    "get_Result" -> HostCallResult(true, GuestTaskContinuations.getResultOrThrow(taskObj))
                    "GetAwaiter" -> HostCallResult(true, ManagedObject("System.Runtime.CompilerServices.TaskAwaiter").apply {
                        hostState["task"] = taskObj
                    })
                    "ConfigureAwait" -> HostCallResult(true, ManagedObject("System.Runtime.CompilerServices.ConfiguredTaskAwaitable").apply {
                        hostState["task"] = taskObj
                    })
                    "get_Factory" -> HostCallResult(true, ManagedObject("System.Threading.Tasks.TaskFactory"))
                    "ContinueWith" -> {
                        val cont = args.firstOrNull() as? ManagedDelegate
                        if (taskObj == null || GuestTaskContinuations.isCompleted(taskObj)) {
                            val res = if (cont != null) invokeDelegateCallback(cont, listOf(taskObj)) else null
                            HostCallResult(true, GuestTaskContinuations.createTask(completed = true, result = res))
                        } else {
                            val nextTask = GuestTaskContinuations.createTask(completed = false)
                            GuestTaskContinuations.addContinuation(taskObj, dispatcher, onAsyncWorkQueued) {
                                try {
                                    val res = if (cont != null) invokeDelegateCallback(cont, listOf(taskObj)) else null
                                    GuestTaskContinuations.complete(nextTask, res)
                                } catch (e: SilverlightExecutionException) {
                                    GuestTaskContinuations.fail(nextTask, e.guestException ?: ManagedObject("System.Exception").apply {
                                        hostState["message"] = e.message.orEmpty()
                                        hostState["stringValue"] = e.message.orEmpty()
                                    })
                                }
                            }
                            HostCallResult(true, nextTask)
                        }
                    }
                    else -> null
                }
            }
            "System.Threading.Tasks.TaskCompletionSource" -> {
                val obj = receiver as? ManagedObject
                val task = (obj?.hostState?.getOrPut("task") {
                    GuestTaskContinuations.createTask(completed = false)
                } as? ManagedObject) ?: GuestTaskContinuations.createTask(completed = true)
                return when (methodName) {
                    "get_Task" -> HostCallResult(true, task)
                    "SetResult", "TrySetResult" -> {
                        val already = GuestTaskContinuations.isCompleted(task)
                        if (!already) {
                            GuestTaskContinuations.complete(task, unwrapArg(args.firstOrNull()))
                        }
                        HostCallResult(true, if (methodName.startsWith("Try")) boolInt(!already) else null)
                    }
                    "SetException", "TrySetException" -> {
                        val already = GuestTaskContinuations.isCompleted(task)
                        if (!already) {
                            GuestTaskContinuations.fail(task, unwrapArg(args.firstOrNull()) ?: ManagedObject("System.Exception"))
                        }
                        HostCallResult(true, if (methodName.startsWith("Try")) boolInt(!already) else null)
                    }
                    "SetCanceled", "TrySetCanceled" -> {
                        val already = GuestTaskContinuations.isCompleted(task)
                        if (!already) {
                            GuestTaskContinuations.cancel(task)
                        }
                        HostCallResult(true, if (methodName.startsWith("Try")) boolInt(!already) else null)
                    }
                    else -> null
                }
            }
            "System.Runtime.CompilerServices.AsyncVoidMethodBuilder",
            "System.Runtime.CompilerServices.AsyncTaskMethodBuilder" -> {
                val rawRec = unwrapArg(receiver)
                val builderObj = (rawRec as? ManagedObject) ?: ManagedObject(baseType)
                return when (methodName) {
                    "Create" -> HostCallResult(true, ManagedObject(baseType).apply {
                        if (baseType.endsWith("AsyncTaskMethodBuilder")) {
                            hostState["task"] = GuestTaskContinuations.createTask(completed = false)
                        }
                    })
                    "Start" -> {
                        val sm = unwrapArg(args.firstOrNull()) as? ManagedObject
                        if (sm != null && invokeGuestMethodCallback != null) {
                            invokeGuestMethodCallback.invoke(sm, "MoveNext", emptyList())
                        }
                        HostCallResult(true, null)
                    }
                    "AwaitOnCompleted", "AwaitUnsafeOnCompleted" -> {
                        val awaiterObj = unwrapArg(args.getOrNull(0)) as? ManagedObject
                        val awaitedTask = (awaiterObj?.hostState?.get("task") as? ManagedObject) ?: awaiterObj
                        val sm = unwrapArg(args.getOrNull(1)) as? ManagedObject
                        if (sm != null && invokeGuestMethodCallback != null) {
                            if (awaitedTask != null) {
                                GuestTaskContinuations.addContinuation(awaitedTask, dispatcher, onAsyncWorkQueued) {
                                    invokeGuestMethodCallback.invoke(sm, "MoveNext", emptyList())
                                }
                            } else {
                                dispatcher.beginInvoke { invokeGuestMethodCallback.invoke(sm, "MoveNext", emptyList()) }
                            }
                        }
                        HostCallResult(true, null)
                    }
                    "get_Task" -> {
                        val t = (builderObj.hostState.getOrPut("task") {
                            GuestTaskContinuations.createTask(completed = false)
                        } as? ManagedObject)
                        HostCallResult(true, t)
                    }
                    "SetResult" -> {
                        val t = builderObj.hostState["task"] as? ManagedObject
                        if (t != null) {
                            GuestTaskContinuations.complete(t, unwrapArg(args.firstOrNull()))
                        }
                        HostCallResult(true, null)
                    }
                    "SetException" -> {
                        val t = builderObj.hostState["task"] as? ManagedObject
                        val ex = unwrapArg(args.firstOrNull()) ?: ManagedObject("System.Exception")
                        if (t != null) {
                            GuestTaskContinuations.fail(t, ex)
                        } else if (baseType.endsWith("AsyncVoidMethodBuilder")) {
                            val msg = (ex as? ManagedObject)?.let {
                                (it.hostState["message"] ?: it.hostState["stringValue"] ?: it.typeFullName).toString()
                            } ?: ex.toString()
                            dispatcher.beginInvoke {
                                throw SilverlightExecutionException("Unhandled async void exception: $msg", ex)
                            }
                        }
                        HostCallResult(true, null)
                    }
                    "SetStateMachine" -> HostCallResult(true, null)
                    else -> null
                }
            }
            "System.Runtime.CompilerServices.ConfiguredTaskAwaitable" -> {
                val awaitableObj = unwrapArg(receiver) as? ManagedObject
                val taskObj = (awaitableObj?.hostState?.get("task") as? ManagedObject) ?: awaitableObj
                return when (methodName) {
                    "GetAwaiter" -> HostCallResult(
                        true,
                        ManagedObject("System.Runtime.CompilerServices.ConfiguredTaskAwaitable+ConfiguredTaskAwaiter").apply {
                            hostState["task"] = taskObj
                        },
                    )
                    else -> null
                }
            }
            "System.Runtime.CompilerServices.TaskAwaiter",
            "System.Runtime.CompilerServices.ConfiguredTaskAwaitable+ConfiguredTaskAwaiter",
            "System.Runtime.CompilerServices.ConfiguredTaskAwaitable/ConfiguredTaskAwaiter" -> {
                val awaiterObj = unwrapArg(receiver) as? ManagedObject
                val taskObj = (awaiterObj?.hostState?.get("task") as? ManagedObject) ?: awaiterObj
                return when (methodName) {
                    "get_IsCompleted" -> HostCallResult(true, boolInt(GuestTaskContinuations.isCompleted(taskObj)))
                    "GetResult" -> HostCallResult(true, GuestTaskContinuations.getResultOrThrow(taskObj))
                    "OnCompleted", "UnsafeOnCompleted" -> {
                        val del = args.firstOrNull() as? ManagedDelegate
                        if (del != null) {
                            if (taskObj != null) {
                                GuestTaskContinuations.addContinuation(taskObj, dispatcher, onAsyncWorkQueued) {
                                    invokeDelegateCallback(del, emptyList())
                                }
                            } else {
                                dispatcher.beginInvoke { invokeDelegateCallback(del, emptyList()) }
                            }
                        }
                        HostCallResult(true, null)
                    }
                    else -> null
                }
            }
            "System.WindowsRuntimeSystemExtensions" -> {
                val opObj = unwrapArg(args.firstOrNull()) as? ManagedObject
                return when (methodName) {
                    "GetAwaiter" -> HostCallResult(
                        true,
                        ManagedObject("System.Runtime.CompilerServices.TaskAwaiter").apply {
                            hostState["task"] = opObj
                        },
                    )
                    "AsTask" -> {
                        val baseTask = opObj ?: GuestTaskContinuations.createTask(completed = true)
                        val ct = unwrapArg(args.getOrNull(1)) as? ManagedObject
                        val cts = ct?.hostState?.get("source") as? ManagedObject
                        if (cts == null) {
                            HostCallResult(true, baseTask)
                        } else if (cts.hostState["cancelled"] == true) {
                            val cancelledTask = GuestTaskContinuations.createTask(completed = false)
                            GuestTaskContinuations.cancel(cancelledTask)
                            HostCallResult(true, cancelledTask)
                        } else {
                            val linked = GuestTaskContinuations.createTask(completed = false)
                            GuestTaskContinuations.addContinuation(baseTask, dispatcher, onAsyncWorkQueued) {
                                val ex = baseTask.hostState["exception"]
                                when {
                                    baseTask.hostState["cancelled"] == true -> GuestTaskContinuations.cancel(linked)
                                    ex != null -> GuestTaskContinuations.fail(linked, ex)
                                    else -> GuestTaskContinuations.complete(linked, baseTask.hostState["result"])
                                }
                            }
                            GuestTaskContinuations.registerCancellationCallback(cts) {
                                GuestTaskContinuations.cancel(linked)
                                onAsyncWorkQueued?.invoke()
                            }
                            HostCallResult(true, linked)
                        }
                    }
                    else -> null
                }
            }
            "System.Threading.SynchronizationContext" -> {
                return when (methodName) {
                    "get_Current" -> HostCallResult(true, ManagedObject("System.Threading.SynchronizationContext"))
                    "SetSynchronizationContext" -> HostCallResult(true, null)
                    "Post" -> {
                        val del = unwrapArg(args.getOrNull(0)) as? ManagedDelegate
                        val state = args.getOrNull(1)
                        if (del != null) {
                            dispatcher.beginInvoke { invokeDelegateCallback(del, listOf(state)) }
                            onAsyncWorkQueued?.invoke()
                        }
                        HostCallResult(true, null)
                    }
                    "Send" -> {
                        val del = unwrapArg(args.getOrNull(0)) as? ManagedDelegate
                        val state = args.getOrNull(1)
                        if (del != null) invokeDelegateCallback(del, listOf(state))
                        HostCallResult(true, null)
                    }
                    else -> null
                }
            }
            "System.Threading.Thread" -> {
                val obj = receiver as? ManagedObject
                return when (methodName) {
                    "get_CurrentThread" -> HostCallResult(true, currentThreadObject)
                    "get_ManagedThreadId" -> HostCallResult(true, (obj?.hostState?.get("managedThreadId") as? Int) ?: 1)
                    "get_IsBackground" -> HostCallResult(true, boolInt(obj?.hostState?.get("isBackground") == true))
                    "set_IsBackground" -> {
                        obj?.hostState?.set("isBackground", asBool(args.firstOrNull()))
                        HostCallResult(true, null)
                    }
                    "get_ThreadState" -> {
                        val baseState = (obj?.hostState?.get("threadState") as? Int) ?: 0
                        val bgFlag = if (obj?.hostState?.get("isBackground") == true && baseState == 0) 4 else 0
                        HostCallResult(true, baseState or bgFlag)
                    }
                    "get_IsAlive" -> HostCallResult(true, boolInt(obj?.hostState?.get("isAlive") == true))
                    "get_Name" -> HostCallResult(true, obj?.hostState?.get("name")?.toString() ?: "")
                    "set_Name" -> {
                        obj?.hostState?.set("name", args.firstOrNull()?.toString() ?: "")
                        HostCallResult(true, null)
                    }
                    "Start" -> {
                        val del = obj?.hostState?.get("startDelegate") as? ManagedDelegate
                        val startArg = args.firstOrNull()
                        if (obj != null) {
                            obj.hostState["threadState"] = 0 // ThreadState.Running
                            obj.hostState["isAlive"] = true
                        }
                        if (del != null) {
                            scheduleGuestThread(obj) {
                                invokeDelegateCallback(del, if (args.isNotEmpty()) listOf(startArg) else emptyList())
                            }
                            onAsyncWorkQueued?.invoke()
                        } else {
                            obj?.hostState?.set("threadState", 16)
                            obj?.hostState?.set("isAlive", false)
                        }
                        HostCallResult(true, null)
                    }
                    "Sleep" -> {
                        consecutiveIdleWaits++
                        if (consecutiveIdleWaits > 16) {
                            consecutiveIdleWaits = 0
                            throw SilverlightExecutionException("Thread.Sleep idle yield")
                        }
                        HostCallResult(true, null)
                    }
                    "Join" -> HostCallResult(true, if (returnsValue) 1 else null)
                    "Abort", "Interrupt" -> {
                        obj?.hostState?.set("threadState", 16)
                        obj?.hostState?.set("isAlive", false)
                        HostCallResult(true, null)
                    }
                    "get_CurrentCulture", "get_CurrentUICulture" -> HostCallResult(
                        true,
                        ManagedObject("System.Globalization.CultureInfo").apply {
                            hostState["name"] = "en-US"
                            hostState["stringValue"] = "en-US"
                        },
                    )
                    "set_CurrentCulture", "set_CurrentUICulture" -> HostCallResult(true, null)
                    else -> null
                }
            }
            "System.Threading.EventWaitHandle",
            "System.Threading.ManualResetEvent",
            "System.Threading.AutoResetEvent",
            "System.Threading.WaitHandle" -> {
                val obj = receiver as? ManagedObject
                return when (methodName) {
                    "Set" -> {
                        consecutiveIdleWaits = 0
                        idleBlockedMs = 0L
                        obj?.hostState?.set("signaled", true)
                        @Suppress("UNCHECKED_CAST")
                        (obj?.hostState?.remove("parkedRestarts") as? List<() -> Unit>)?.let { waiters ->
                            for (wake in waiters) wake()
                            onAsyncWorkQueued?.invoke()
                        }
                        HostCallResult(true, 1)
                    }
                    "Reset" -> {
                        obj?.hostState?.set("signaled", false)
                        HostCallResult(true, 1)
                    }
                    "WaitOne" -> {
                        val nonBlockingPoll = args.isNotEmpty() && extractTimerMillis(args[0]) == 0L
                        if (obj?.hostState?.get("signaled") != true && !nonBlockingPoll) {
                            // Cooperative scheduling: guest "threads" are queued dispatcher tasks, so
                            // before treating this wait as stuck, let other queued work run; it may
                            // be what signals this handle.
                            if (waitPumpDepth < MAX_WAIT_PUMP_DEPTH) {
                                waitPumpDepth++
                                try {
                                    var budget = WAIT_PUMP_BUDGET
                                    while (budget-- > 0 && obj?.hostState?.get("signaled") != true && dispatcher.runNext()) {
                                        // keep pumping until signaled or the queue is empty
                                    }
                                } finally {
                                    waitPumpDepth--
                                }
                            }
                        }
                        // Still unsignaled: the signal may come from host I/O (sockets) that completes on
                        // another thread. Block the owner thread briefly, like a real wait would, but only
                        // within a bounded total budget so a never-signaled event can't freeze the UI.
                        if (obj?.hostState?.get("signaled") != true && !nonBlockingPoll &&
                            waitPumpDepth < MAX_WAIT_PUMP_DEPTH && idleBlockedMs < MAX_IDLE_BLOCK_MS
                        ) {
                            waitPumpDepth++
                            try {
                                val requested = args.firstOrNull()?.let { extractTimerMillis(it) } ?: -1L
                                val limitMs = if (requested > 0) minOf(requested, MAX_IDLE_BLOCK_MS) else MAX_IDLE_BLOCK_MS
                                val start = System.nanoTime()
                                while (obj?.hostState?.get("signaled") != true &&
                                    (System.nanoTime() - start) / 1_000_000L < limitMs &&
                                    idleBlockedMs + (System.nanoTime() - start) / 1_000_000L < MAX_IDLE_BLOCK_MS
                                ) {
                                    if (dispatcher.awaitWork(25L)) dispatcher.runNext()
                                }
                                idleBlockedMs += (System.nanoTime() - start) / 1_000_000L
                            } finally {
                                waitPumpDepth--
                            }
                        }
                        val signaled = obj?.hostState?.get("signaled") == true
                        if (signaled) idleBlockedMs = 0L
                        if (!signaled && !nonBlockingPoll && guestThreadDepth > 0 && obj != null) {
                            throw GuestThreadParkedException(obj)
                        }
                        if (!signaled && !nonBlockingPoll) {
                            consecutiveIdleWaits++
                            if (consecutiveIdleWaits > 16) {
                                consecutiveIdleWaits = 0
                                throw SilverlightExecutionException("WaitHandle.WaitOne idle yield (pending=${dispatcher.pendingCount}, blockedMs=$idleBlockedMs, recent=${HostCallTrail.recent()})")
                            }
                        } else if (signaled) {
                            consecutiveIdleWaits = 0
                        }
                        val acquired = if (nonBlockingPoll) signaled else true
                        if (acquired && signaled && obj?.hostState?.get("autoReset") == true) {
                            obj.hostState["signaled"] = false
                        }
                        HostCallResult(true, boolInt(acquired))
                    }
                    "WaitAll" -> HostCallResult(true, 1)
                    "WaitAny" -> HostCallResult(true, 0)
                    "Close", "Dispose" -> HostCallResult(true, null)
                    else -> null
                }
            }
            "System.Threading.Timer" -> {
                val obj = receiver as? ManagedObject
                return when (methodName) {
                    "Change" -> {
                        if (obj == null || obj.hostState["disposed"] == true) {
                            return HostCallResult(true, 0)
                        }
                        val dueTimeMs = extractTimerMillis(args.getOrNull(0))
                        val periodMs = extractTimerMillis(args.getOrNull(1))
                        obj.hostState["dueTimeMs"] = dueTimeMs
                        obj.hostState["periodMs"] = periodMs
                        val callback = obj.hostState["callback"] as? ManagedDelegate
                        val state = obj.hostState["state"]
                        if (callback != null && dueTimeMs == 0L) {
                            dispatcher.beginInvoke {
                                if (obj.hostState["disposed"] != true) {
                                    invokeDelegateCallback(callback, listOf(state))
                                }
                            }
                            onAsyncWorkQueued?.invoke()
                        }
                        HostCallResult(true, 1)
                    }
                    "Dispose" -> {
                        obj?.hostState?.set("disposed", true)
                        HostCallResult(true, if (returnsValue) 1 else null)
                    }
                    else -> null
                }
            }
            "System.Threading.ThreadPool" -> {
                if (methodName == "QueueUserWorkItem") {
                    val del = args.firstOrNull() as? ManagedDelegate
                    val state = args.getOrNull(1)
                    if (del != null) {
                        scheduleGuestThread(null) { invokeDelegateCallback(del, listOf(state)) }
                    }
                    return HostCallResult(true, 1)
                }
            }
            "System.Threading.Monitor" -> {
                if (methodName == "Pulse" || methodName == "PulseAll") {
                    consecutiveMonitorWaits = 0
                    // Wake guest worker threads parked in Monitor.Wait on this lock object.
                    @Suppress("UNCHECKED_CAST")
                    val pulsed = (args.firstOrNull() as? ManagedObject)?.hostState?.remove("parkedRestarts") as? List<() -> Unit>
                    if (pulsed != null) {
                        for (wake in pulsed) wake()
                        onAsyncWorkQueued?.invoke()
                    }
                    return HostCallResult(true, null)
                }
                if (methodName == "Enter" || methodName == "Exit") {
                    if (methodName == "Enter" && args.size >= 2) {
                        (args[1] as? ManagedSlotRef)?.set(1)
                    }
                    return HostCallResult(true, null)
                }
                if (methodName == "TryEnter") return HostCallResult(true, 1)
                if (methodName == "Wait") {
                    // A background worker blocking on its queue (e.g. BlockingQueue<T>.pop) is parked until
                    // the lock object is pulsed, rather than failing the app with an "idle yield" error.
                    val lockObj = args.firstOrNull() as? ManagedObject
                    if (guestThreadDepth > 0 && lockObj != null && args.size < 2) {
                        throw GuestThreadParkedException(lockObj)
                    }
                    consecutiveMonitorWaits++
                    if (consecutiveMonitorWaits > 32) {
                        consecutiveMonitorWaits = 0
                        throw SilverlightExecutionException("Monitor.Wait idle yield")
                    }
                    return HostCallResult(true, 1)
                }
            }
            "System.Threading.Interlocked" -> {
                val slot = args.firstOrNull() as? ManagedSlotRef
                return when (methodName) {
                    "Increment" -> {
                        val next = asInt(slot?.get()) + 1
                        slot?.set(next)
                        HostCallResult(true, next)
                    }
                    "Decrement" -> {
                        val next = asInt(slot?.get()) - 1
                        slot?.set(next)
                        HostCallResult(true, next)
                    }
                    "Add" -> {
                        val next = asInt(slot?.get()) + asInt(args.getOrNull(1))
                        slot?.set(next)
                        HostCallResult(true, next)
                    }
                    "Exchange" -> {
                        val prev = slot?.get()
                        slot?.set(args.getOrNull(1))
                        HostCallResult(true, prev)
                    }
                    "CompareExchange" -> {
                        val prev = slot?.get()
                        val value = args.getOrNull(1)
                        val comparand = args.getOrNull(2)
                        if (prev == comparand) slot?.set(value)
                        HostCallResult(true, prev)
                    }
                    else -> null
                }
            }
            "System.Threading.Tasks.TaskFactory" -> {
                return when (methodName) {
                    "StartNew" -> {
                        val del = unwrapArg(args.firstOrNull()) as? ManagedDelegate
                        val state = if (args.size >= 2 && unwrapArg(args[1]) !is ManagedObject) args[1] else null
                        val res = if (del != null) {
                            runCatching {
                                invokeDelegateCallback(del, if (state != null) listOf(state) else emptyList())
                            }.getOrNull()
                        } else null
                        HostCallResult(true, GuestTaskContinuations.createTask(completed = true, result = res))
                    }
                    else -> null
                }
            }
            "System.Threading.Tasks.TaskScheduler" -> {
                return when (methodName) {
                    "get_Default", "get_Current", "FromCurrentSynchronizationContext" ->
                        HostCallResult(true, ManagedObject("System.Threading.Tasks.TaskScheduler"))
                    else -> null
                }
            }
            "System.Threading.CancellationTokenSource" -> {
                val obj = receiver as? ManagedObject
                return when (methodName) {
                    "Cancel" -> { GuestTaskContinuations.triggerCancellationSource(obj); HostCallResult(true, null) }
                    "get_IsCancellationRequested" -> HostCallResult(true, boolInt(obj?.hostState?.get("cancelled") == true))
                    "get_Token" -> HostCallResult(true, ManagedObject("System.Threading.CancellationToken").apply {
                        hostState["source"] = obj
                    })
                    "CreateLinkedTokenSource" -> {
                        val tokens = ArrayList<ManagedObject>()
                        for (a in args) {
                            val u = unwrapArg(a)
                            when (u) {
                                is ManagedArray -> u.elements.mapNotNullTo(tokens) { it as? ManagedObject }
                                is ManagedObject -> tokens.add(u)
                            }
                        }
                        val alreadyCancelled = tokens.any { tok ->
                            val src = tok.hostState["source"] as? ManagedObject
                            src?.hostState?.get("cancelled") == true
                        }
                        val linked = ManagedObject("System.Threading.CancellationTokenSource").apply {
                            hostState["cancelled"] = alreadyCancelled
                        }
                        HostCallResult(true, linked)
                    }
                    "Dispose" -> HostCallResult(true, null)
                    else -> null
                }
            }
            "System.Threading.CancellationToken" -> {
                val src = (unwrapArg(receiver) as? ManagedObject)?.hostState?.get("source") as? ManagedObject
                return when (methodName) {
                    "get_None" -> HostCallResult(true, ManagedObject("System.Threading.CancellationToken"))
                    "get_IsCancellationRequested" -> HostCallResult(true, boolInt(src?.hostState?.get("cancelled") == true))
                    "get_CanBeCanceled" -> HostCallResult(true, boolInt(src != null))
                    "ThrowIfCancellationRequested" -> {
                        if (src?.hostState?.get("cancelled") == true) {
                            throw SilverlightExecutionException("OperationCanceledException")
                        }
                        HostCallResult(true, null)
                    }
                    "Register" -> HostCallResult(true, ManagedObject("System.Threading.CancellationTokenRegistration"))
                    else -> null
                }
            }
        }
        return null
    }

    // --- 4. Serialization, Streams & Encoding ------------------------------

    private fun handleSerializationAndIo(
        baseType: String,
        methodName: String,
        receiver: Any?,
        args: List<Any?>,
    ): HostCallResult? {
        when (baseType) {
            "System.Text.Encoding" -> {
                fun makeEncoding(cs: Charset) = ManagedObject("System.Text.Encoding").apply {
                    hostState["charset"] = cs
                }
                fun resolveEncoding(arg: Any?): Charset {
                    val v = unwrapArg(arg)
                    return when (v) {
                        is Int -> when (v) {
                            1200 -> StandardCharsets.UTF_16LE
                            1201 -> StandardCharsets.UTF_16BE
                            20127 -> StandardCharsets.US_ASCII
                            28591, 1252 -> StandardCharsets.ISO_8859_1
                            65001 -> StandardCharsets.UTF_8
                            else -> StandardCharsets.UTF_8
                        }
                        else -> {
                            val name = v?.toString()?.trim().orEmpty()
                            if (name.isEmpty()) StandardCharsets.UTF_8
                            else runCatching { Charset.forName(name) }.getOrDefault(StandardCharsets.UTF_8)
                        }
                    }
                }
                return when (methodName) {
                    "get_UTF8", "get_Default" -> HostCallResult(true, makeEncoding(StandardCharsets.UTF_8))
                    "get_Unicode" -> HostCallResult(true, makeEncoding(StandardCharsets.UTF_16LE))
                    "get_BigEndianUnicode" -> HostCallResult(true, makeEncoding(StandardCharsets.UTF_16BE))
                    "get_ASCII" -> HostCallResult(true, makeEncoding(StandardCharsets.US_ASCII))
                    "GetEncoding" -> HostCallResult(true, makeEncoding(resolveEncoding(args.firstOrNull())))
                    "get_WebName", "get_BodyName", "get_EncodingName" -> {
                        val cs = ((receiver as? ManagedObject)?.hostState?.get("charset") as? Charset) ?: StandardCharsets.UTF_8
                        HostCallResult(true, cs.name().lowercase())
                    }
                    "GetByteCount" -> {
                        val cs = ((receiver as? ManagedObject)?.hostState?.get("charset") as? Charset) ?: StandardCharsets.UTF_8
                        val s = unwrapArg(args.firstOrNull())?.toString().orEmpty()
                        HostCallResult(true, s.toByteArray(cs).size)
                    }
                    "GetBytes" -> {
                        val charset = ((receiver as? ManagedObject)?.hostState?.get("charset") as? java.nio.charset.Charset)
                            ?: StandardCharsets.UTF_8
                        val raw = args.firstOrNull()?.toString()?.toByteArray(charset) ?: ByteArray(0)
                        val arr = ManagedArray("System.Byte", raw.size) { 0 }
                        raw.forEachIndexed { idx, b -> arr.elements[idx] = b.toInt() and 0xFF }
                        HostCallResult(true, arr)
                    }
                    "GetString" -> {
                        val charset = ((receiver as? ManagedObject)?.hostState?.get("charset") as? Charset)
                            ?: StandardCharsets.UTF_8
                        val arr = args.firstOrNull() as? ManagedArray
                        val start = asInt(args.getOrNull(1))
                        val count = if (args.size >= 3) asInt(args[2]) else (arr?.length ?: 0) - start
                        val bytes = if (arr != null && count > 0) {
                            ByteArray(count.coerceAtMost(arr.length - start)) { i ->
                                asInt(arr.elements[start + i]).toByte()
                            }
                        } else ByteArray(0)
                        HostCallResult(true, String(bytes, charset))
                    }
                    "GetDecoder" -> {
                        val charset = ((receiver as? ManagedObject)?.hostState?.get("charset") as? Charset)
                            ?: StandardCharsets.UTF_8
                        HostCallResult(
                            true,
                            ManagedObject("System.Text.Decoder").apply {
                                hostState["charset"] = charset
                                hostState["leftover"] = ByteArray(0)
                            },
                        )
                    }
                    else -> null
                }
            }
            "System.Text.Decoder" -> {
                val obj = receiver as? ManagedObject ?: return null
                val charset = (obj.hostState["charset"] as? Charset) ?: StandardCharsets.UTF_8
                return when (methodName) {
                    "Reset" -> {
                        obj.hostState["leftover"] = ByteArray(0)
                        HostCallResult(true, null)
                    }
                    "GetCharCount" -> {
                        val arr = args.getOrNull(0) as? ManagedArray ?: return HostCallResult(true, 0)
                        val idx = asInt(args.getOrNull(1)).coerceAtLeast(0)
                        val count = asInt(args.getOrNull(2)).coerceIn(0, (arr.length - idx).coerceAtLeast(0))
                        val flush = args.size >= 4 && asBool(args[3])
                        val (chars, _) = previewDecodeChars(obj, charset, arr, idx, count, flush, mutateState = false)
                        HostCallResult(true, chars.length)
                    }
                    "GetChars" -> {
                        val byteArr = args.getOrNull(0) as? ManagedArray ?: return HostCallResult(true, 0)
                        val byteIdx = asInt(args.getOrNull(1)).coerceAtLeast(0)
                        val byteCount = asInt(args.getOrNull(2)).coerceIn(0, (byteArr.length - byteIdx).coerceAtLeast(0))
                        val charArr = args.getOrNull(3) as? ManagedArray ?: return HostCallResult(true, 0)
                        val charIdx = asInt(args.getOrNull(4)).coerceAtLeast(0)
                        val flush = args.size >= 6 && asBool(args[5])
                        val (chars, _) = previewDecodeChars(obj, charset, byteArr, byteIdx, byteCount, flush, mutateState = true)
                        val written = minOf(chars.length, (charArr.length - charIdx).coerceAtLeast(0))
                        for (i in 0 until written) {
                            charArr.elements[charIdx + i] = chars[i].code
                        }
                        HostCallResult(true, written)
                    }
                    else -> null
                }
            }
            "System.IO.Path" -> {
                val p0 = args.getOrNull(0)?.toString()?.replace('\\', '/').orEmpty()
                return when (methodName) {
                    "GetFileName" -> HostCallResult(true, p0.substringAfterLast('/'))
                    "GetExtension" -> {
                        val fn = p0.substringAfterLast('/')
                        val dot = fn.lastIndexOf('.')
                        HostCallResult(true, if (dot >= 0) fn.substring(dot) else "")
                    }
                    "GetFileNameWithoutExtension" -> {
                        val fn = p0.substringAfterLast('/')
                        val dot = fn.lastIndexOf('.')
                        HostCallResult(true, if (dot > 0) fn.substring(0, dot) else fn)
                    }
                    "GetDirectoryName" -> {
                        val slash = p0.lastIndexOf('/')
                        HostCallResult(true, if (slash > 0) p0.substring(0, slash) else "")
                    }
                    "Combine" -> {
                        val a = p0.trimEnd('/')
                        val b = args.getOrNull(1)?.toString()?.replace('\\', '/')?.trimStart('/').orEmpty()
                        HostCallResult(true, if (a.isEmpty()) b else if (b.isEmpty()) a else "$a/$b")
                    }
                    else -> null
                }
            }
            "System.IO.WindowsRuntimeStreamExtensions" -> {
                if (methodName == "AsInputStream") {
                    val stream = unwrapArg(args.firstOrNull()) as? ManagedObject
                    val raw = (stream?.hostState?.get("streamBytes") as? ByteArrayOutputStream)?.toByteArray() ?: ByteArray(0)
                    val pos = (stream?.hostState?.get("position") as? Int ?: 0).coerceIn(0, raw.size)
                    val slice = raw.copyOfRange(pos, raw.size)
                    val inputObj = streamSocketBridge?.wrapBytesAsInputStream(slice)
                        ?: ManagedObject("Windows.Storage.Streams.IInputStream").apply {
                            hostState["backingBytes"] = slice
                            hostState["backingByteStream"] = ByteArrayInputStream(slice)
                        }
                    return HostCallResult(true, inputObj)
                }
            }
            "System.IO.MemoryStream",
            "System.IO.Stream",
            "System.IO.FileStream",
            "System.IO.BufferedStream",
            "System.IO.UnmanagedMemoryStream",
            "System.IO.IsolatedStorage.IsolatedStorageFileStream" -> {
                val obj = unwrapArg(receiver) as? ManagedObject
                if (obj == null) {
                    return when (methodName) {
                        "get_Length", "get_Position", "Seek" -> HostCallResult(true, 0L)
                        "Read" -> HostCallResult(true, 0)
                        "ReadByte" -> HostCallResult(true, -1)
                        "ToArray" -> HostCallResult(true, ManagedArray("System.Byte", 0) { 0 })
                        "get_CanSeek", "get_CanRead", "get_CanWrite" -> HostCallResult(true, 0)
                        "Write", "WriteByte", "CopyTo", "SetLength", "set_Position", "Flush", "Close", "Dispose" ->
                            HostCallResult(true, null)
                        else -> null
                    }
                }
                val out = obj.hostState.getOrPut("streamBytes") {
                    ByteArrayOutputStream().apply {
                        val existing = (obj.hostState["bytes"] as? ByteArray)
                            ?: (obj.hostState["backingBytes"] as? ByteArray)
                        if (existing != null && existing.isNotEmpty()) write(existing)
                    }
                } as ByteArrayOutputStream
                return when (methodName) {
                    "Write" -> {
                        val arr = args.getOrNull(0) as? ManagedArray
                        val offset = asInt(args.getOrNull(1))
                        val count = asInt(args.getOrNull(2))
                        if (arr != null) {
                            for (i in 0 until count) {
                                if (offset + i in arr.elements.indices) {
                                    out.write(asInt(arr.elements[offset + i]) and 0xFF)
                                }
                            }
                        }
                        obj.hostState["position"] = out.size()
                        HostCallResult(true, null)
                    }
                    "Read" -> {
                        val arr = args.getOrNull(0) as? ManagedArray ?: return HostCallResult(true, 0)
                        val offset = asInt(args.getOrNull(1)).coerceAtLeast(0)
                        val count = asInt(args.getOrNull(2)).coerceAtLeast(0)
                        val raw = out.toByteArray()
                        val pos = (obj.hostState["position"] as? Int ?: 0).coerceIn(0, raw.size)
                        val n = minOf(count, raw.size - pos, (arr.length - offset).coerceAtLeast(0))
                        for (i in 0 until n) {
                            arr.elements[offset + i] = raw[pos + i].toInt() and 0xFF
                        }
                        obj.hostState["position"] = pos + n
                        HostCallResult(true, n)
                    }
                    "Seek" -> {
                        val delta = asInt(args.getOrNull(0))
                        val origin = asInt(args.getOrNull(1))
                        val size = out.size()
                        val cur = (obj.hostState["position"] as? Int ?: 0)
                        val next = when (origin) {
                            1 -> cur + delta
                            2 -> size + delta
                            else -> delta
                        }.coerceIn(0, size)
                        obj.hostState["position"] = next
                        HostCallResult(true, next.toLong())
                    }
                    "ToArray" -> {
                        val raw = out.toByteArray()
                        val arr = ManagedArray("System.Byte", raw.size) { 0 }
                        raw.forEachIndexed { idx, b -> arr.elements[idx] = b.toInt() and 0xFF }
                        HostCallResult(true, arr)
                    }
                    "ReadByte" -> {
                        val raw = out.toByteArray()
                        val pos = (obj.hostState["position"] as? Int ?: 0).coerceAtLeast(0)
                        if (pos >= raw.size) {
                            HostCallResult(true, -1)
                        } else {
                            obj.hostState["position"] = pos + 1
                            HostCallResult(true, raw[pos].toInt() and 0xFF)
                        }
                    }
                    "WriteByte" -> {
                        out.write(asInt(args.firstOrNull()) and 0xFF)
                        obj.hostState["position"] = out.size()
                        HostCallResult(true, null)
                    }
                    "CopyTo" -> {
                        val dest = unwrapArg(args.firstOrNull()) as? ManagedObject
                        if (dest != null) {
                            val raw = out.toByteArray()
                            val pos = (obj.hostState["position"] as? Int ?: 0).coerceIn(0, raw.size)
                            val destOut = dest.hostState.getOrPut("streamBytes") { ByteArrayOutputStream() } as ByteArrayOutputStream
                            if (pos < raw.size) {
                                destOut.write(raw, pos, raw.size - pos)
                            }
                            obj.hostState["position"] = raw.size
                            dest.hostState["position"] = destOut.size()
                        }
                        HostCallResult(true, null)
                    }
                    "SetLength" -> {
                        val newLen = asInt(args.firstOrNull()).coerceAtLeast(0)
                        val raw = out.toByteArray()
                        out.reset()
                        if (newLen > 0) {
                            val copyLen = minOf(newLen, raw.size)
                            if (copyLen > 0) out.write(raw, 0, copyLen)
                            if (newLen > copyLen) out.write(ByteArray(newLen - copyLen))
                        }
                        val pos = (obj.hostState["position"] as? Int ?: 0).coerceAtMost(newLen)
                        obj.hostState["position"] = pos
                        HostCallResult(true, null)
                    }
                    "get_CanSeek", "get_CanRead", "get_CanWrite" -> HostCallResult(true, 1)
                    "get_Length" -> HostCallResult(true, out.size().toLong())
                    "get_Position" -> HostCallResult(true, (obj.hostState["position"] as? Int ?: 0).toLong())
                    "set_Position" -> { obj.hostState["position"] = asInt(args.firstOrNull()); HostCallResult(true, null) }
                    "Flush", "Close", "Dispose" -> HostCallResult(true, null)
                    else -> null
                }
            }
            "System.IO.BinaryReader" -> {
                val obj = unwrapArg(receiver) as? ManagedObject
                val srcStream = obj?.hostState?.get("sourceStream") as? ManagedObject
                val raw = (srcStream?.hostState?.get("streamBytes") as? ByteArrayOutputStream)?.toByteArray()
                    ?: (srcStream?.hostState?.get("bytes") as? ByteArray)
                    ?: (srcStream?.hostState?.get("backingBytes") as? ByteArray)
                    ?: ByteArray(0)
                fun curPos(): Int = (srcStream?.hostState?.get("position") as? Int ?: 0).coerceIn(0, raw.size)
                fun advance(n: Int): ByteArray {
                    val p = curPos()
                    val actual = minOf(n.coerceAtLeast(0), raw.size - p)
                    val slice = if (actual > 0) raw.copyOfRange(p, p + actual) else ByteArray(0)
                    srcStream?.hostState?.put("position", p + actual)
                    return slice
                }
                fun readExact(n: Int): ByteArray {
                    val got = advance(n)
                    return if (got.size == n) got else ByteArray(n) { i -> if (i < got.size) got[i] else 0 }
                }
                return when (methodName) {
                    "get_BaseStream" -> HostCallResult(true, srcStream)
                    "ReadBytes" -> {
                        val count = asInt(args.firstOrNull()).coerceAtLeast(0)
                        val got = advance(count)
                        val arr = ManagedArray("System.Byte", got.size) { 0 }
                        got.forEachIndexed { idx, b -> arr.elements[idx] = b.toInt() and 0xFF }
                        HostCallResult(true, arr)
                    }
                    "ReadByte" -> {
                        val got = advance(1)
                        HostCallResult(true, if (got.isEmpty()) 0 else got[0].toInt() and 0xFF)
                    }
                    "ReadSByte" -> {
                        val got = advance(1)
                        HostCallResult(true, if (got.isEmpty()) 0 else got[0].toInt())
                    }
                    "ReadBoolean" -> {
                        val got = advance(1)
                        HostCallResult(true, boolInt(got.isNotEmpty() && got[0].toInt() != 0))
                    }
                    "ReadInt16" -> {
                        val b = readExact(2)
                        val v = ((b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8)).toShort().toInt()
                        HostCallResult(true, v)
                    }
                    "ReadUInt16", "ReadChar" -> {
                        val b = readExact(2)
                        val v = (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8)
                        HostCallResult(true, v)
                    }
                    "ReadInt32", "ReadUInt32" -> {
                        val b = readExact(4)
                        val v = (b[0].toInt() and 0xFF) or
                            ((b[1].toInt() and 0xFF) shl 8) or
                            ((b[2].toInt() and 0xFF) shl 16) or
                            ((b[3].toInt() and 0xFF) shl 24)
                        HostCallResult(true, v)
                    }
                    "ReadInt64", "ReadUInt64" -> {
                        val b = readExact(8)
                        var v = 0L
                        for (i in 0 until 8) v = v or ((b[i].toLong() and 0xFFL) shl (i * 8))
                        HostCallResult(true, v)
                    }
                    "ReadSingle" -> {
                        val b = readExact(4)
                        val bits = (b[0].toInt() and 0xFF) or
                            ((b[1].toInt() and 0xFF) shl 8) or
                            ((b[2].toInt() and 0xFF) shl 16) or
                            ((b[3].toInt() and 0xFF) shl 24)
                        HostCallResult(true, Float.fromBits(bits).toDouble())
                    }
                    "ReadDouble" -> {
                        val b = readExact(8)
                        var bits = 0L
                        for (i in 0 until 8) bits = bits or ((b[i].toLong() and 0xFFL) shl (i * 8))
                        HostCallResult(true, Double.fromBits(bits))
                    }
                    "ReadString" -> {
                        var len = 0
                        var shift = 0
                        while (shift < 35) {
                            val bArr = advance(1)
                            if (bArr.isEmpty()) break
                            val byteVal = bArr[0].toInt() and 0xFF
                            len = len or ((byteVal and 0x7F) shl shift)
                            if ((byteVal and 0x80) == 0) break
                            shift += 7
                        }
                        val strBytes = advance(len)
                        HostCallResult(true, String(strBytes, StandardCharsets.UTF_8))
                    }
                    "ReadChars" -> {
                        val count = asInt(args.firstOrNull()).coerceAtLeast(0)
                        val got = advance(count)
                        val arr = ManagedArray("System.Char", got.size) { 0 }
                        got.forEachIndexed { idx, b -> arr.elements[idx] = b.toInt() and 0xFF }
                        HostCallResult(true, arr)
                    }
                    "Read" -> {
                        if (args.size >= 3 && args[0] is ManagedArray) {
                            val buf = args[0] as ManagedArray
                            val index = asInt(args[1]).coerceAtLeast(0)
                            val count = asInt(args[2]).coerceAtLeast(0)
                            val got = advance(count)
                            val n = minOf(got.size, (buf.length - index).coerceAtLeast(0))
                            for (i in 0 until n) buf.elements[index + i] = got[i].toInt() and 0xFF
                            HostCallResult(true, n)
                        } else {
                            val got = advance(1)
                            HostCallResult(true, if (got.isEmpty()) -1 else got[0].toInt() and 0xFF)
                        }
                    }
                    "PeekChar" -> {
                        val p = curPos()
                        HostCallResult(true, if (p < raw.size) raw[p].toInt() and 0xFF else -1)
                    }
                    "Close", "Dispose" -> HostCallResult(true, null)
                    else -> null
                }
            }
            "System.IO.BinaryWriter" -> {
                val obj = unwrapArg(receiver) as? ManagedObject
                val dst = obj?.hostState?.get("targetStream") as? ManagedObject
                val out = dst?.hostState?.getOrPut("streamBytes") { ByteArrayOutputStream() } as? ByteArrayOutputStream
                return when (methodName) {
                    "get_BaseStream" -> HostCallResult(true, dst)
                    "Write" -> {
                        if (out != null) {
                            when (val v = unwrapArg(args.firstOrNull())) {
                                is ManagedArray -> {
                                    val start = if (args.size >= 3) asInt(args[1]).coerceAtLeast(0) else 0
                                    val cnt = if (args.size >= 3) asInt(args[2]).coerceAtLeast(0) else v.length
                                    for (i in 0 until cnt) {
                                        if (start + i in v.elements.indices) out.write(asInt(v.elements[start + i]) and 0xFF)
                                    }
                                }
                                is String -> {
                                    val bytes = v.toByteArray(StandardCharsets.UTF_8)
                                    var len = bytes.size
                                    while (len >= 0x80) {
                                        out.write((len and 0x7F) or 0x80)
                                        len = len ushr 7
                                    }
                                    out.write(len)
                                    out.write(bytes)
                                }
                                is Long -> {
                                    for (i in 0 until 8) out.write(((v ushr (i * 8)) and 0xFFL).toInt())
                                }
                                is Double -> {
                                    val bits = v.toRawBits()
                                    for (i in 0 until 8) out.write(((bits ushr (i * 8)) and 0xFFL).toInt())
                                }
                                is Number -> {
                                    val n = v.toInt()
                                    out.write(n and 0xFF)
                                    out.write((n ushr 8) and 0xFF)
                                    out.write((n ushr 16) and 0xFF)
                                    out.write((n ushr 24) and 0xFF)
                                }
                            }
                            dst?.hostState?.put("position", out.size())
                        }
                        HostCallResult(true, null)
                    }
                    "Flush", "Close", "Dispose" -> HostCallResult(true, null)
                    else -> null
                }
            }
            "System.IO.StreamReader", "System.IO.TextReader", "System.IO.StringReader" -> {
                val obj = unwrapArg(receiver) as? ManagedObject ?: return null
                val src = unwrapArg(obj.hostState["sourceStream"]) as? ManagedObject
                val bytes = (src?.hostState?.get("streamBytes") as? ByteArrayOutputStream)?.toByteArray() ?: ByteArray(0)
                val text = (obj.hostState["sourceText"] as? String) ?: String(bytes, StandardCharsets.UTF_8)
                return when (methodName) {
                    "Peek" -> {
                        val offset = obj.hostState["readOffset"] as? Int ?: 0
                        HostCallResult(true, if (offset < text.length) text[offset].code else -1)
                    }
                    "Read" -> {
                        val offset = obj.hostState["readOffset"] as? Int ?: 0
                        if (args.isEmpty()) {
                            if (offset >= text.length) HostCallResult(true, -1)
                            else { obj.hostState["readOffset"] = offset + 1; HostCallResult(true, text[offset].code) }
                        } else {
                            // Read(char[] buffer, int index, int count)
                            val buf = unwrapArg(args[0]) as? ManagedArray
                            val index = asInt(args.getOrNull(1)); val count = asInt(args.getOrNull(2))
                            var n = 0
                            while (buf != null && n < count && offset + n < text.length && index + n < buf.length) {
                                buf.elements[index + n] = text[offset + n].code
                                n++
                            }
                            obj.hostState["readOffset"] = offset + n
                            HostCallResult(true, n)
                        }
                    }
                    "ReadToEnd" -> {
                        val offset = (obj.hostState["readOffset"] as? Int ?: 0).coerceIn(0, text.length)
                        obj.hostState["readOffset"] = text.length
                        HostCallResult(true, text.substring(offset))
                    }
                    "ReadLine" -> {
                        val offset = (obj.hostState["readOffset"] as? Int ?: 0)
                        if (offset >= text.length) return HostCallResult(true, null)
                        val nl = text.indexOf('\n', offset)
                        val line = if (nl < 0) {
                            obj.hostState["readOffset"] = text.length
                            text.substring(offset)
                        } else {
                            obj.hostState["readOffset"] = nl + 1
                            text.substring(offset, nl).trimEnd('\r')
                        }
                        HostCallResult(true, line)
                    }
                    "Close" -> HostCallResult(true, null)
                    else -> null
                }
            }
            "System.IO.StreamWriter" -> {
                val obj = receiver as? ManagedObject ?: return null
                val dst = obj.hostState["targetStream"] as? ManagedObject
                val out = dst?.hostState?.getOrPut("streamBytes") { ByteArrayOutputStream() } as? ByteArrayOutputStream
                return when (methodName) {
                    "Write" -> {
                        out?.write((args.firstOrNull()?.toString() ?: "").toByteArray(StandardCharsets.UTF_8))
                        HostCallResult(true, null)
                    }
                    "WriteLine" -> {
                        val s = (args.firstOrNull()?.toString() ?: "") + "\n"
                        out?.write(s.toByteArray(StandardCharsets.UTF_8))
                        HostCallResult(true, null)
                    }
                    "Flush", "Close" -> HostCallResult(true, null)
                    else -> null
                }
            }
            "System.Runtime.Serialization.Json.DataContractJsonSerializer" -> {
                val obj = receiver as? ManagedObject ?: return null
                val targetType = obj.hostState["targetType"]?.toString() ?: "System.Object"
                return when (methodName) {
                    "WriteObject" -> {
                        val stream = args.getOrNull(0) as? ManagedObject
                        val graph = args.getOrNull(1)
                        val out = stream?.hostState?.getOrPut("streamBytes") { ByteArrayOutputStream() } as? ByteArrayOutputStream
                        out?.write(serializeJson(graph).toByteArray(StandardCharsets.UTF_8))
                        HostCallResult(true, null)
                    }
                    "ReadObject" -> {
                        val stream = args.getOrNull(0) as? ManagedObject
                        val bytes = (stream?.hostState?.get("streamBytes") as? ByteArrayOutputStream)?.toByteArray() ?: ByteArray(0)
                        val json = String(bytes, StandardCharsets.UTF_8).trim()
                        HostCallResult(true, deserializeJson(json, targetType))
                    }
                    else -> null
                }
            }
        }
        return null
    }

    // --- 5. Core Types (DateTime, TimeSpan, Guid, Regex, Array, Collections, Exception) ---

    private fun handleCoreTypes(
        baseType: String,
        methodName: String,
        returnsValue: Boolean,
        receiver: Any?,
        args: List<Any?>,
    ): HostCallResult? {
        when (baseType) {
            "System.DateTime" -> {
                val dtObj = unwrapArg(receiver) as? ManagedObject
                val epochMs = dtObj?.hostState?.get("epochMs") as? Long ?: System.currentTimeMillis()
                val zdt = Instant.ofEpochMilli(epochMs).atZone(ZoneOffset.UTC)
                return when (methodName) {
                    "get_Now", "get_UtcNow" -> HostCallResult(true, makeDateTime(System.currentTimeMillis()))
                    "get_Today" -> {
                        val today = ZonedDateTime.now(ZoneOffset.UTC).toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                        HostCallResult(true, makeDateTime(today))
                    }
                    "get_Year" -> HostCallResult(true, zdt.year)
                    "get_Month" -> HostCallResult(true, zdt.monthValue)
                    "get_Day" -> HostCallResult(true, zdt.dayOfMonth)
                    "get_Hour" -> HostCallResult(true, zdt.hour)
                    "get_Minute" -> HostCallResult(true, zdt.minute)
                    "get_Second" -> HostCallResult(true, zdt.second)
                    "get_Millisecond" -> HostCallResult(true, zdt.nano / 1_000_000)
                    "get_Ticks" -> HostCallResult(true, DOTNET_EPOCH_TICKS + epochMs * TICKS_PER_MS)
                    "ToUniversalTime", "ToLocalTime" -> HostCallResult(true, makeDateTime(epochMs))
                    "get_Kind" -> HostCallResult(true, 1) // DateTimeKind.Utc
                    "get_Date" -> {
                        val midnight = zdt.toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                        HostCallResult(true, makeDateTime(midnight))
                    }
                    "ToShortDateString" -> HostCallResult(true, java.time.format.DateTimeFormatter.ofPattern("M/d/yyyy", java.util.Locale.US).format(zdt))
                    "ToLongDateString" -> HostCallResult(true, java.time.format.DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy", java.util.Locale.US).format(zdt))
                    "ToShortTimeString" -> HostCallResult(true, java.time.format.DateTimeFormatter.ofPattern("h:mm a", java.util.Locale.US).format(zdt))
                    "ToLongTimeString" -> HostCallResult(true, java.time.format.DateTimeFormatter.ofPattern("h:mm:ss a", java.util.Locale.US).format(zdt))
                    "SpecifyKind" -> {
                        val src = (unwrapArg(args.firstOrNull()) as? ManagedObject)?.hostState?.get("epochMs") as? Long ?: epochMs
                        HostCallResult(true, makeDateTime(src))
                    }
                    "AddMilliseconds" -> HostCallResult(true, makeDateTime(epochMs + asDouble(args.firstOrNull()).toLong()))
                    "AddSeconds" -> HostCallResult(true, makeDateTime(epochMs + (asDouble(args.firstOrNull()) * 1000.0).toLong()))
                    "AddMinutes" -> HostCallResult(true, makeDateTime(epochMs + (asDouble(args.firstOrNull()) * 60_000.0).toLong()))
                    "AddHours" -> HostCallResult(true, makeDateTime(epochMs + (asDouble(args.firstOrNull()) * 3_600_000.0).toLong()))
                    "AddDays" -> HostCallResult(true, makeDateTime(epochMs + (asDouble(args.firstOrNull()) * 86_400_000.0).toLong()))
                    "op_Subtraction", "Subtract" -> {
                        if (args.size >= 2) {
                            val a = (unwrapArg(args[0]) as? ManagedObject)?.hostState?.get("epochMs") as? Long ?: 0L
                            val bObj = unwrapArg(args[1]) as? ManagedObject
                            if (bObj?.typeFullName == "System.TimeSpan") {
                                val spanMs = bObj.hostState["totalMs"] as? Long ?: 0L
                                HostCallResult(true, makeDateTime(a - spanMs))
                            } else {
                                val b = bObj?.hostState?.get("epochMs") as? Long ?: 0L
                                HostCallResult(true, makeTimeSpan(a - b))
                            }
                        } else {
                            val otherObj = unwrapArg(args.firstOrNull()) as? ManagedObject
                            if (otherObj?.typeFullName == "System.TimeSpan") {
                                val spanMs = otherObj.hostState["totalMs"] as? Long ?: 0L
                                HostCallResult(true, makeDateTime(epochMs - spanMs))
                            } else {
                                val other = otherObj?.hostState?.get("epochMs") as? Long ?: 0L
                                HostCallResult(true, makeTimeSpan(epochMs - other))
                            }
                        }
                    }
                    "op_Addition", "Add" -> {
                        if (args.size >= 2) {
                            val a = (unwrapArg(args[0]) as? ManagedObject)?.hostState?.get("epochMs") as? Long ?: 0L
                            val spanMs = (unwrapArg(args[1]) as? ManagedObject)?.hostState?.get("totalMs") as? Long ?: 0L
                            HostCallResult(true, makeDateTime(a + spanMs))
                        } else {
                            val spanMs = (unwrapArg(args.firstOrNull()) as? ManagedObject)?.hostState?.get("totalMs") as? Long ?: 0L
                            HostCallResult(true, makeDateTime(epochMs + spanMs))
                        }
                    }
                    "GetHashCode" -> HostCallResult(true, epochMs.hashCode())
                    "Parse" -> {
                        val raw = args.firstOrNull()?.toString().orEmpty()
                        val parsed = runCatching { Instant.parse(raw).toEpochMilli() }.getOrDefault(System.currentTimeMillis())
                        HostCallResult(true, makeDateTime(parsed))
                    }
                    "ToString" -> {
                        val fmt = (unwrapArg(args.firstOrNull()) as? String)?.takeIf { it.isNotEmpty() }
                        val rendered = when (fmt) {
                            null -> dtObj?.hostState?.get("stringValue")?.toString() ?: zdt.toInstant().toString()
                            "o", "O" -> zdt.toInstant().toString()
                            "s" -> java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US).format(zdt)
                            "t" -> java.time.format.DateTimeFormatter.ofPattern("HH:mm", java.util.Locale.US).format(zdt)
                            "d" -> java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd", java.util.Locale.US).format(zdt)
                            else -> runCatching {
                                val normalizedFmt = fmt.replace("tt", "a").replace("fffffff", "SSSSSSS").replace("fff", "SSS")
                                java.time.format.DateTimeFormatter.ofPattern(normalizedFmt, java.util.Locale.US).format(zdt)
                            }.getOrElse { dtObj?.hostState?.get("stringValue")?.toString() ?: zdt.toInstant().toString() }
                        }
                        HostCallResult(true, rendered)
                    }
                    else -> null
                }
            }
            "System.Tuple" -> {
                val tObj = unwrapArg(receiver) as? ManagedObject
                return when (methodName) {
                    "Create" -> {
                        val tuple = ManagedObject("System.Tuple").apply {
                            args.forEachIndexed { idx, v -> hostState["item${idx + 1}"] = v }
                        }
                        HostCallResult(true, tuple)
                    }
                    "get_Item1" -> HostCallResult(true, tObj?.hostState?.get("item1"))
                    "get_Item2" -> HostCallResult(true, tObj?.hostState?.get("item2"))
                    "get_Item3" -> HostCallResult(true, tObj?.hostState?.get("item3"))
                    "get_Item4" -> HostCallResult(true, tObj?.hostState?.get("item4"))
                    "get_Item5" -> HostCallResult(true, tObj?.hostState?.get("item5"))
                    "get_Item6" -> HostCallResult(true, tObj?.hostState?.get("item6"))
                    "get_Item7" -> HostCallResult(true, tObj?.hostState?.get("item7"))
                    "get_Rest", "get_Item8" -> HostCallResult(true, tObj?.hostState?.get("item8"))
                    else -> null
                }
            }
            "System.Windows.Media.RotateTransform",
            "System.Windows.Media.TranslateTransform",
            "System.Windows.Media.ScaleTransform",
            "System.Windows.Media.SkewTransform",
            "System.Windows.Media.CompositeTransform" -> {
                val tObj = unwrapArg(receiver) as? ManagedObject
                return when (methodName) {
                    "get_Angle" -> HostCallResult(true, (tObj?.hostState?.get("angle") as? Double) ?: 0.0)
                    "set_Angle" -> { tObj?.hostState?.set("angle", asDouble(args.firstOrNull())); HostCallResult(true, null) }
                    "get_Rotation" -> HostCallResult(true, (tObj?.hostState?.get("rotation") as? Double) ?: 0.0)
                    "set_Rotation" -> { tObj?.hostState?.set("rotation", asDouble(args.firstOrNull())); HostCallResult(true, null) }
                    "get_CenterX" -> HostCallResult(true, (tObj?.hostState?.get("centerX") as? Double) ?: 0.0)
                    "set_CenterX" -> { tObj?.hostState?.set("centerX", asDouble(args.firstOrNull())); HostCallResult(true, null) }
                    "get_CenterY" -> HostCallResult(true, (tObj?.hostState?.get("centerY") as? Double) ?: 0.0)
                    "set_CenterY" -> { tObj?.hostState?.set("centerY", asDouble(args.firstOrNull())); HostCallResult(true, null) }
                    "get_X", "get_TranslateX" -> HostCallResult(true, (tObj?.hostState?.get("x") as? Double) ?: 0.0)
                    "set_X", "set_TranslateX" -> { tObj?.hostState?.set("x", asDouble(args.firstOrNull())); HostCallResult(true, null) }
                    "get_Y", "get_TranslateY" -> HostCallResult(true, (tObj?.hostState?.get("y") as? Double) ?: 0.0)
                    "set_Y", "set_TranslateY" -> { tObj?.hostState?.set("y", asDouble(args.firstOrNull())); HostCallResult(true, null) }
                    "get_ScaleX" -> HostCallResult(true, (tObj?.hostState?.get("scaleX") as? Double) ?: 1.0)
                    "set_ScaleX" -> { tObj?.hostState?.set("scaleX", asDouble(args.firstOrNull())); HostCallResult(true, null) }
                    "get_ScaleY" -> HostCallResult(true, (tObj?.hostState?.get("scaleY") as? Double) ?: 1.0)
                    "set_ScaleY" -> { tObj?.hostState?.set("scaleY", asDouble(args.firstOrNull())); HostCallResult(true, null) }
                    else -> HostCallResult(true, if (returnsValue) 0.0 else null)
                }
            }
            "Microsoft.Xna.Framework.FrameworkDispatcher" -> {
                return when (methodName) {
                    "Update" -> HostCallResult(true, null)
                    else -> HostCallResult(true, null)
                }
            }
            "Microsoft.Xna.Framework.Media.MediaPlayer" -> {
                return when (methodName) {
                    "get_GameHasControl" -> HostCallResult(true, 1)
                    "get_State" -> HostCallResult(true, 0) // MediaState.Stopped
                    "get_Volume" -> HostCallResult(true, 1.0)
                    "set_Volume", "set_IsMuted", "Stop", "Pause", "Resume", "Play" -> HostCallResult(true, null)
                    "get_IsMuted" -> HostCallResult(true, 0)
                    else -> HostCallResult(true, if (returnsValue) 0 else null)
                }
            }
            "System.Net.WebRequest", "System.Net.HttpWebRequest" -> {
                val reqObj = unwrapArg(receiver) as? ManagedObject
                return when (methodName) {
                    "Create", "CreateHttp" -> {
                        val rawUrl = unwrapArg(args.firstOrNull())?.let { u ->
                            (u as? ManagedObject)?.hostState?.get("uri")?.toString()
                                ?: (u as? ManagedObject)?.hostState?.get("stringValue")?.toString()
                                ?: u.toString()
                        }.orEmpty()
                        val req = ManagedObject("System.Net.HttpWebRequest").apply {
                            hostState["url"] = rawUrl
                            hostState["method"] = "GET"
                            hostState["headers"] = LinkedHashMap<String, String>()
                        }
                        HostCallResult(true, req)
                    }
                    "get_RequestUri" -> {
                        val u = reqObj?.hostState?.get("url")?.toString().orEmpty()
                        HostCallResult(true, ManagedObject("System.Uri").apply { hostState["uri"] = u; hostState["stringValue"] = u })
                    }
                    "get_Method" -> HostCallResult(true, reqObj?.hostState?.get("method")?.toString() ?: "GET")
                    "set_Method" -> { reqObj?.hostState?.set("method", unwrapArg(args.firstOrNull())?.toString() ?: "GET"); HostCallResult(true, null) }
                    "get_ContentType" -> HostCallResult(true, reqObj?.hostState?.get("contentType")?.toString().orEmpty())
                    "set_ContentType" -> { reqObj?.hostState?.set("contentType", unwrapArg(args.firstOrNull())?.toString().orEmpty()); HostCallResult(true, null) }
                    "get_UserAgent" -> HostCallResult(true, reqObj?.hostState?.get("userAgent")?.toString().orEmpty())
                    "set_UserAgent" -> { reqObj?.hostState?.set("userAgent", unwrapArg(args.firstOrNull())?.toString().orEmpty()); HostCallResult(true, null) }
                    "get_Accept" -> HostCallResult(true, reqObj?.hostState?.get("accept")?.toString().orEmpty())
                    "set_Accept" -> { reqObj?.hostState?.set("accept", unwrapArg(args.firstOrNull())?.toString().orEmpty()); HostCallResult(true, null) }
                    "get_UseDefaultCredentials" -> HostCallResult(true, boolInt(reqObj?.hostState?.get("useDefaultCredentials") == true))
                    "set_UseDefaultCredentials" -> { reqObj?.hostState?.set("useDefaultCredentials", asBool(args.firstOrNull())); HostCallResult(true, null) }
                    "get_Credentials" -> HostCallResult(true, reqObj?.hostState?.get("credentials"))
                    "set_Credentials" -> { reqObj?.hostState?.set("credentials", unwrapArg(args.firstOrNull())); HostCallResult(true, null) }
                    "get_AllowReadStreamBuffering" -> HostCallResult(true, boolInt(reqObj?.hostState?.get("allowReadStreamBuffering") != false))
                    "set_AllowReadStreamBuffering" -> { reqObj?.hostState?.set("allowReadStreamBuffering", asBool(args.firstOrNull())); HostCallResult(true, null) }
                    "get_AllowAutoRedirect" -> HostCallResult(true, boolInt(reqObj?.hostState?.get("allowAutoRedirect") != false))
                    "set_AllowAutoRedirect" -> { reqObj?.hostState?.set("allowAutoRedirect", asBool(args.firstOrNull())); HostCallResult(true, null) }
                    "get_CookieContainer" -> HostCallResult(true, reqObj?.hostState?.get("cookieContainer"))
                    "set_CookieContainer" -> { reqObj?.hostState?.set("cookieContainer", unwrapArg(args.firstOrNull())); HostCallResult(true, null) }
                    "Abort" -> HostCallResult(true, null)
                    "get_Headers" -> {
                        val hdrObj = (reqObj?.hostState?.get("headersObj") as? ManagedObject)
                            ?: ManagedObject("System.Net.WebHeaderCollection").apply {
                                hostState["map"] = reqObj?.hostState?.getOrPut("headers") { LinkedHashMap<Any?, Any?>() } ?: LinkedHashMap<Any?, Any?>()
                                reqObj?.hostState?.set("headersObj", this)
                            }
                        HostCallResult(true, hdrObj)
                    }
                    "BeginGetResponse" -> {
                        val callback = unwrapArg(args.getOrNull(0)) as? ManagedDelegate
                        val state = args.getOrNull(1)
                        val url = reqObj?.hostState?.get("url")?.toString().orEmpty()
                        val method = reqObj?.hostState?.get("method")?.toString() ?: "GET"
                        val asyncResult = ManagedObject("System.IAsyncResult").apply {
                            hostState["asyncState"] = state
                            hostState["isCompleted"] = false
                            hostState["request"] = reqObj
                        }
                        val bridge = networkBridge
                        if (bridge != null && url.isNotEmpty()) {
                            val reqHeaders = LinkedHashMap<String, String>()
                            (reqObj?.hostState?.get("headers") as? Map<*, *>)?.forEach { (k, v) ->
                                val ks = k?.toString().orEmpty()
                                if (ks.isNotEmpty() && v != null) reqHeaders[ks] = v.toString()
                            }
                            (reqObj?.hostState?.get("userAgent") as? String)?.takeIf { it.isNotEmpty() }?.let {
                                reqHeaders.putIfAbsent("User-Agent", it)
                            }
                            (reqObj?.hostState?.get("accept") as? String)?.takeIf { it.isNotEmpty() }?.let {
                                reqHeaders.putIfAbsent("Accept", it)
                            }
                            val reqContentType = (reqObj?.hostState?.get("contentType") as? String)?.takeIf { it.isNotEmpty() }
                            val reqStream = reqObj?.hostState?.get("lastRequestStream") as? ManagedObject
                            val reqBodyBytes = (reqStream?.hostState?.get("streamBytes") as? ByteArrayOutputStream)
                                ?.toByteArray()?.takeIf { it.isNotEmpty() }
                            bridge.beginHostRequest(
                                NetworkBridge.Request(
                                    url = url,
                                    method = method,
                                    headers = reqHeaders,
                                    bodyBytes = reqBodyBytes,
                                    contentType = reqContentType,
                                    userState = state,
                                ),
                                onCompleted = { completion ->
                                    val respHeaders = LinkedHashMap<String, String>()
                                    completion.response?.headers?.forEach { (k, v) -> respHeaders[k] = v }
                                    val respObj = ManagedObject("System.Net.HttpWebResponse").apply {
                                        hostState["statusCode"] = completion.response?.statusCode ?: 0
                                        hostState["bytes"] = completion.response?.bytes ?: ByteArray(0)
                                        hostState["responseHeaders"] = respHeaders
                                        hostState["contentType"] = completion.response?.headers?.entries?.firstOrNull { it.key.equals("Content-Type", true) }?.value ?: "text/plain"
                                    }
                                    asyncResult.hostState["response"] = respObj
                                    asyncResult.hostState["isCompleted"] = true
                                    if (callback != null) {
                                        runCatching { invokeDelegateCallback(callback, listOf(asyncResult)) }
                                    }
                                },
                            )
                        } else {
                            asyncResult.hostState["response"] = ManagedObject("System.Net.HttpWebResponse").apply {
                                hostState["statusCode"] = 200
                                hostState["bytes"] = ByteArray(0)
                                hostState["contentType"] = "text/plain"
                            }
                            asyncResult.hostState["isCompleted"] = true
                        }
                        HostCallResult(true, asyncResult)
                    }
                    "EndGetResponse" -> {
                        val ar = unwrapArg(args.firstOrNull()) as? ManagedObject
                        val resp = (ar?.hostState?.get("response") as? ManagedObject)
                            ?: ManagedObject("System.Net.HttpWebResponse").apply {
                                hostState["statusCode"] = 200
                                hostState["bytes"] = ByteArray(0)
                                hostState["contentType"] = "text/plain"
                            }
                        HostCallResult(true, resp)
                    }
                    "BeginGetRequestStream" -> {
                        val callback = unwrapArg(args.getOrNull(0)) as? ManagedDelegate
                        val state = args.getOrNull(1)
                        val memStream = ManagedObject("System.IO.MemoryStream").apply {
                            hostState["streamBytes"] = ByteArrayOutputStream()
                            hostState["position"] = 0
                        }
                        reqObj?.hostState?.set("lastRequestStream", memStream)
                        val asyncResult = ManagedObject("System.IAsyncResult").apply {
                            hostState["asyncState"] = state
                            hostState["isCompleted"] = true
                            hostState["requestStream"] = memStream
                        }
                        if (callback != null) {
                            runCatching { invokeDelegateCallback(callback, listOf(asyncResult)) }
                        }
                        HostCallResult(true, asyncResult)
                    }
                    "EndGetRequestStream" -> {
                        val ar = unwrapArg(args.firstOrNull()) as? ManagedObject
                        val st = (ar?.hostState?.get("requestStream") as? ManagedObject)
                            ?: ManagedObject("System.IO.MemoryStream").apply {
                                hostState["streamBytes"] = ByteArrayOutputStream()
                                hostState["position"] = 0
                            }
                        HostCallResult(true, st)
                    }
                    "Abort", "Dispose" -> HostCallResult(true, null)
                    else -> null
                }
            }
            "System.Net.WebResponse", "System.Net.HttpWebResponse" -> {
                val respObj = unwrapArg(receiver) as? ManagedObject
                return when (methodName) {
                    "GetResponseStream" -> {
                        val bytes = (respObj?.hostState?.get("bytes") as? ByteArray) ?: ByteArray(0)
                        val st = ManagedObject("System.IO.MemoryStream").apply {
                            val buf = ByteArrayOutputStream(bytes.size)
                            buf.write(bytes)
                            hostState["streamBytes"] = buf
                            hostState["position"] = 0
                        }
                        HostCallResult(true, st)
                    }
                    "get_StatusCode" -> HostCallResult(true, respObj?.hostState?.get("statusCode") as? Int ?: 200)
                    "get_ContentType" -> HostCallResult(true, respObj?.hostState?.get("contentType")?.toString() ?: "text/plain")
                    "get_ContentLength" -> HostCallResult(true, ((respObj?.hostState?.get("bytes") as? ByteArray)?.size ?: 0).toLong())
                    "get_Headers" -> {
                        val existing = respObj?.hostState?.get("headersObject") as? ManagedObject
                        val hdrs = existing ?: ManagedObject("System.Net.WebHeaderCollection").apply {
                            val map = LinkedHashMap<String, String>()
                            (respObj?.hostState?.get("responseHeaders") as? Map<*, *>)?.forEach { (k, v) ->
                                if (k != null && v != null) map[k.toString()] = v.toString()
                            }
                            (respObj?.hostState?.get("contentType") as? String)?.let { map.putIfAbsent("Content-Type", it) }
                            hostState["headers"] = map
                            respObj?.hostState?.put("headersObject", this)
                        }
                        HostCallResult(true, hdrs)
                    }
                    "Close", "Dispose" -> HostCallResult(true, null)
                    else -> null
                }
            }
            "System.IAsyncResult" -> {
                val ar = unwrapArg(receiver) as? ManagedObject
                return when (methodName) {
                    "get_AsyncState" -> HostCallResult(true, ar?.hostState?.get("asyncState"))
                    "get_IsCompleted" -> HostCallResult(true, boolInt(ar?.hostState?.get("isCompleted") == true))
                    "get_CompletedSynchronously" -> HostCallResult(true, 0)
                    else -> null
                }
            }
            "System.Enum" -> {
                fun enumLong(v: Any?): Long {
                    return when (val u = unwrapArg(v)) {
                        is Long -> u
                        is Int -> u.toLong()
                        is Number -> u.toLong()
                        is ManagedObject -> {
                            val rawVal = u.fields["value__"] ?: u.hostState["value"] ?: u.hostState["boxedValue"]
                            when (rawVal) {
                                is Long -> rawVal
                                is Int -> rawVal.toLong()
                                is Number -> rawVal.toLong()
                                else -> 0L
                            }
                        }
                        else -> 0L
                    }
                }
                return when (methodName) {
                    "HasFlag" -> {
                        val selfVal = enumLong(receiver)
                        val flagVal = enumLong(args.firstOrNull())
                        HostCallResult(true, boolInt((selfVal and flagVal) == flagVal))
                    }
                    "GetNames" -> {
                        val tName = (unwrapArg(args.firstOrNull()) as? ManagedObject)?.hostState?.get("stringValue")?.toString().orEmpty()
                        val fields = assemblySet.findType(tName)?.second?.fields.orEmpty().filter { it.isLiteral }
                        val arr = ManagedArray("System.String", fields.size) { null }
                        fields.forEachIndexed { idx, f -> arr.elements[idx] = f.name }
                        HostCallResult(true, arr)
                    }
                    "GetValues" -> {
                        val tName = (unwrapArg(args.firstOrNull()) as? ManagedObject)?.hostState?.get("stringValue")?.toString().orEmpty()
                        val fields = assemblySet.findType(tName)?.second?.fields.orEmpty().filter { it.isLiteral }
                        val arr = ManagedArray(tName.ifEmpty { "System.Int32" }, fields.size) { 0 }
                        fields.forEachIndexed { idx, f -> arr.elements[idx] = f.constantValue ?: idx }
                        HostCallResult(true, arr)
                    }
                    "GetName" -> {
                        val tName = (unwrapArg(args.getOrNull(0)) as? ManagedObject)?.hostState?.get("stringValue")?.toString().orEmpty()
                        val wanted = enumLong(args.getOrNull(1))
                        val match = assemblySet.findType(tName)?.second?.fields.orEmpty()
                            .firstOrNull { it.isLiteral && enumLong(it.constantValue) == wanted }
                        HostCallResult(true, match?.name)
                    }
                    "IsDefined" -> {
                        val tName = (unwrapArg(args.getOrNull(0)) as? ManagedObject)?.hostState?.get("stringValue")?.toString().orEmpty()
                        val rawArg = unwrapArg(args.getOrNull(1))
                        val fields = assemblySet.findType(tName)?.second?.fields.orEmpty().filter { it.isLiteral }
                        val defined = if (rawArg is String) {
                            fields.any { it.name == rawArg }
                        } else {
                            val wanted = enumLong(rawArg)
                            fields.any { enumLong(it.constantValue) == wanted }
                        }
                        HostCallResult(true, boolInt(defined))
                    }
                    "ToObject" -> HostCallResult(true, enumLong(args.getOrNull(1)).toInt())
                    else -> null
                }
            }
            "System.BitConverter" -> {
                fun readBytes(arrArg: Any?, startArg: Any?, count: Int): ByteArray {
                    val arr = unwrapArg(arrArg) as? ManagedArray ?: return ByteArray(count)
                    val start = asInt(startArg).coerceIn(0, arr.length)
                    return ByteArray(count) { i ->
                        val idx = start + i
                        if (idx in 0 until arr.length) (asInt(arr.elements[idx]) and 0xFF).toByte() else 0
                    }
                }
                fun toByteArray(raw: ByteArray): ManagedArray {
                    val out = ManagedArray("System.Byte", raw.size) { 0 }
                    raw.forEachIndexed { idx, b -> out.elements[idx] = b.toInt() and 0xFF }
                    return out
                }
                return when (methodName) {
                    "get_IsLittleEndian" -> HostCallResult(true, 1)
                    "ToBoolean" -> {
                        val b = readBytes(args.getOrNull(0), args.getOrNull(1), 1)
                        HostCallResult(true, boolInt(b[0].toInt() != 0))
                    }
                    "ToChar", "ToUInt16" -> {
                        val b = readBytes(args.getOrNull(0), args.getOrNull(1), 2)
                        val v = (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8)
                        HostCallResult(true, v)
                    }
                    "ToInt16" -> {
                        val b = readBytes(args.getOrNull(0), args.getOrNull(1), 2)
                        val v = ((b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8)).toShort().toInt()
                        HostCallResult(true, v)
                    }
                    "ToInt32", "ToUInt32" -> {
                        val b = readBytes(args.getOrNull(0), args.getOrNull(1), 4)
                        val v = (b[0].toInt() and 0xFF) or
                            ((b[1].toInt() and 0xFF) shl 8) or
                            ((b[2].toInt() and 0xFF) shl 16) or
                            ((b[3].toInt() and 0xFF) shl 24)
                        HostCallResult(true, v)
                    }
                    "ToInt64", "ToUInt64" -> {
                        val b = readBytes(args.getOrNull(0), args.getOrNull(1), 8)
                        var v = 0L
                        for (i in 0 until 8) v = v or ((b[i].toLong() and 0xFFL) shl (i * 8))
                        HostCallResult(true, v)
                    }
                    "ToSingle" -> {
                        val b = readBytes(args.getOrNull(0), args.getOrNull(1), 4)
                        val bits = (b[0].toInt() and 0xFF) or
                            ((b[1].toInt() and 0xFF) shl 8) or
                            ((b[2].toInt() and 0xFF) shl 16) or
                            ((b[3].toInt() and 0xFF) shl 24)
                        HostCallResult(true, java.lang.Float.intBitsToFloat(bits).toDouble())
                    }
                    "ToDouble" -> {
                        val b = readBytes(args.getOrNull(0), args.getOrNull(1), 8)
                        var bits = 0L
                        for (i in 0 until 8) bits = bits or ((b[i].toLong() and 0xFFL) shl (i * 8))
                        HostCallResult(true, java.lang.Double.longBitsToDouble(bits))
                    }
                    "DoubleToInt64Bits" -> HostCallResult(true, java.lang.Double.doubleToRawLongBits(asDouble(args.firstOrNull())))
                    "Int64BitsToDouble" -> HostCallResult(true, java.lang.Double.longBitsToDouble(asLong(args.firstOrNull())))
                    "ToString" -> {
                        val arr = unwrapArg(args.getOrNull(0)) as? ManagedArray
                        if (arr == null || arr.length == 0) HostCallResult(true, "")
                        else {
                            val start = if (args.size >= 2) asInt(args[1]).coerceIn(0, arr.length) else 0
                            val len = if (args.size >= 3) asInt(args[2]).coerceIn(0, arr.length - start) else (arr.length - start)
                            val sb = StringBuilder(len * 3)
                            for (i in 0 until len) {
                                if (i > 0) sb.append('-')
                                sb.append(String.format("%02X", asInt(arr.elements[start + i]) and 0xFF))
                            }
                            HostCallResult(true, sb.toString())
                        }
                    }
                    "GetBytes" -> {
                        val v = unwrapArg(args.firstOrNull())
                        val raw = when (v) {
                            is Boolean -> byteArrayOf(if (v) 1 else 0)
                            is Short -> byteArrayOf((v.toInt() and 0xFF).toByte(), ((v.toInt() ushr 8) and 0xFF).toByte())
                            is Char -> byteArrayOf((v.code and 0xFF).toByte(), ((v.code ushr 8) and 0xFF).toByte())
                            is Int -> byteArrayOf(
                                (v and 0xFF).toByte(),
                                ((v ushr 8) and 0xFF).toByte(),
                                ((v ushr 16) and 0xFF).toByte(),
                                ((v ushr 24) and 0xFF).toByte(),
                            )
                            is Long -> ByteArray(8) { i -> ((v ushr (i * 8)) and 0xFFL).toByte() }
                            is Float -> {
                                val bits = java.lang.Float.floatToRawIntBits(v)
                                ByteArray(4) { i -> ((bits ushr (i * 8)) and 0xFF).toByte() }
                            }
                            is Double -> {
                                val bits = java.lang.Double.doubleToRawLongBits(v)
                                ByteArray(8) { i -> ((bits ushr (i * 8)) and 0xFFL).toByte() }
                            }
                            else -> ByteArray(4)
                        }
                        HostCallResult(true, toByteArray(raw))
                    }
                    else -> null
                }
            }
            "System.Random" -> {
                val rObj = unwrapArg(receiver) as? ManagedObject
                val rng = (rObj?.hostState?.get("random") as? java.util.Random)
                    ?: java.util.Random().also { rObj?.hostState?.set("random", it) }
                return when (methodName) {
                    "Next" -> when (args.size) {
                        0 -> HostCallResult(true, rng.nextInt(Int.MAX_VALUE))
                        1 -> {
                            val max = asInt(args[0])
                            HostCallResult(true, if (max <= 0) 0 else rng.nextInt(max))
                        }
                        else -> {
                            val min = asInt(args[0])
                            val max = asInt(args[1])
                            val span = (max.toLong() - min.toLong()).coerceAtLeast(1L)
                            val offset = if (span <= Int.MAX_VALUE) rng.nextInt(span.toInt()) else (rng.nextDouble() * span).toInt()
                            HostCallResult(true, if (max <= min) min else min + offset)
                        }
                    }
                    "NextDouble" -> HostCallResult(true, rng.nextDouble())
                    "NextBytes" -> {
                        val arr = unwrapArg(args.firstOrNull()) as? ManagedArray
                        if (arr != null) {
                            val buf = ByteArray(arr.length)
                            rng.nextBytes(buf)
                            for (i in buf.indices) arr.elements[i] = buf[i].toInt() and 0xFF
                        }
                        HostCallResult(true, null)
                    }
                    else -> null
                }
            }
            "System.Security.Cryptography.HashAlgorithm",
            "System.Security.Cryptography.KeyedHashAlgorithm",
            "System.Security.Cryptography.HMAC",
            "System.Security.Cryptography.HMACSHA1",
            "System.Security.Cryptography.HMACSHA256",
            "System.Security.Cryptography.HMACMD5",
            "System.Security.Cryptography.MD5",
            "System.Security.Cryptography.MD5CryptoServiceProvider",
            "System.Security.Cryptography.SHA1",
            "System.Security.Cryptography.SHA1Managed",
            "System.Security.Cryptography.SHA1CryptoServiceProvider",
            "System.Security.Cryptography.SHA256",
            "System.Security.Cryptography.SHA256Managed",
            "System.Security.Cryptography.SHA256CryptoServiceProvider",
            "System.Security.Cryptography.SHA384",
            "System.Security.Cryptography.SHA384Managed",
            "System.Security.Cryptography.SHA512",
            "System.Security.Cryptography.SHA512Managed" -> {
                val hObj = unwrapArg(receiver) as? ManagedObject
                val algoHint = (hObj?.hostState?.get("hashAlgorithm") as? String)
                    ?: (hObj?.typeFullName ?: baseType).substringAfterLast('.')
                return when (methodName) {
                    "Create" -> {
                        val requested = unwrapArg(args.firstOrNull())?.toString()?.takeIf { it.isNotBlank() } ?: algoHint
                        HostCallResult(true, ManagedObject("System.Security.Cryptography.$requested").apply {
                            hostState["hashAlgorithm"] = requested
                        })
                    }
                    "ComputeHash" -> {
                        val inputBytes: ByteArray = when (val first = unwrapArg(args.firstOrNull())) {
                            is ManagedArray -> {
                                val off = if (args.size >= 3) asInt(args[1]).coerceIn(0, first.length) else 0
                                val cnt = if (args.size >= 3) asInt(args[2]).coerceIn(0, first.length - off) else first.length - off
                                ByteArray(cnt) { i -> (asInt(first.elements[off + i]) and 0xFF).toByte() }
                            }
                            is ManagedObject -> {
                                (first.hostState["streamBytes"] as? ByteArrayOutputStream)?.toByteArray() ?: ByteArray(0)
                            }
                            else -> ByteArray(0)
                        }
                        val upper = algoHint.uppercase()
                        val digestBytes: ByteArray = if (upper.startsWith("HMAC")) {
                            val macName = when {
                                upper.contains("512") -> "HmacSHA512"
                                upper.contains("384") -> "HmacSHA384"
                                upper.contains("256") -> "HmacSHA256"
                                upper.contains("MD5") -> "HmacMD5"
                                else -> "HmacSHA1"
                            }
                            val key = (hObj?.hostState?.get("hmacKey") as? ByteArray) ?: ByteArray(1)
                            runCatching {
                                val mac = javax.crypto.Mac.getInstance(macName)
                                mac.init(javax.crypto.spec.SecretKeySpec(key, macName))
                                mac.doFinal(inputBytes)
                            }.getOrElse { ByteArray(20) }
                        } else {
                            val jcaName = when {
                                upper.contains("512") -> "SHA-512"
                                upper.contains("384") -> "SHA-384"
                                upper.contains("256") -> "SHA-256"
                                upper.contains("MD5") -> "MD5"
                                else -> "SHA-1"
                            }
                            runCatching {
                                java.security.MessageDigest.getInstance(jcaName).digest(inputBytes)
                            }.getOrElse { ByteArray(20) }
                        }
                        val outArr = ManagedArray("System.Byte", digestBytes.size) { 0 }
                        digestBytes.forEachIndexed { idx, b -> outArr.elements[idx] = b.toInt() and 0xFF }
                        hObj?.hostState?.set("lastHash", outArr)
                        HostCallResult(true, outArr)
                    }
                    "get_Hash" -> HostCallResult(true, hObj?.hostState?.get("lastHash") ?: ManagedArray("System.Byte", 0) { 0 })
                    "get_HashSize" -> {
                        val upper = algoHint.uppercase()
                        val bits = when {
                            upper.contains("512") -> 512
                            upper.contains("384") -> 384
                            upper.contains("256") -> 256
                            upper.contains("MD5") -> 128
                            else -> 160
                        }
                        HostCallResult(true, bits)
                    }
                    "set_Key" -> {
                        val keyArr = unwrapArg(args.firstOrNull()) as? ManagedArray
                        if (keyArr != null) {
                            hObj?.hostState?.set("hmacKey", ByteArray(keyArr.length) { i -> (asInt(keyArr.elements[i]) and 0xFF).toByte() })
                        }
                        HostCallResult(true, null)
                    }
                    "Initialize", "Clear", "Dispose" -> HostCallResult(true, null)
                    else -> null
                }
            }
            "System.DateTimeOffset" -> {
                fun makeDto(ms: Long, offsetMs: Long = 0L) = ManagedObject("System.DateTimeOffset").apply {
                    hostState["epochMs"] = ms
                    hostState["offsetMs"] = offsetMs
                }
                val dtoObj = unwrapArg(receiver) as? ManagedObject
                val ms = dtoObj?.hostState?.get("epochMs") as? Long ?: 0L
                val offsetMs = dtoObj?.hostState?.get("offsetMs") as? Long ?: 0L
                return when (methodName) {
                    "get_Now" -> HostCallResult(true, makeDto(System.currentTimeMillis(), 0L))
                    "get_UtcNow" -> HostCallResult(true, makeDto(System.currentTimeMillis(), 0L))
                    "get_MinValue" -> HostCallResult(true, makeDto(-62135596800000L, 0L))
                    "get_MaxValue" -> HostCallResult(true, makeDto(253402300799999L, 0L))
                    "get_DateTime", "get_UtcDateTime", "get_LocalDateTime" -> HostCallResult(true, makeDateTime(ms))
                    "get_Ticks", "get_UtcTicks" -> HostCallResult(true, DOTNET_EPOCH_TICKS + ms * TICKS_PER_MS)
                    "get_Offset" -> HostCallResult(true, makeTimeSpan(offsetMs))
                    "ToUnixTimeMilliseconds" -> HostCallResult(true, ms)
                    "ToUnixTimeSeconds" -> HostCallResult(true, ms / 1000L)
                    "ToUniversalTime", "ToLocalTime" -> HostCallResult(true, makeDto(ms, 0L))
                    "AddMilliseconds" -> HostCallResult(true, makeDto(ms + asDouble(args.firstOrNull()).toLong(), offsetMs))
                    "AddSeconds" -> HostCallResult(true, makeDto(ms + (asDouble(args.firstOrNull()) * 1000.0).toLong(), offsetMs))
                    "AddMinutes" -> HostCallResult(true, makeDto(ms + (asDouble(args.firstOrNull()) * 60_000.0).toLong(), offsetMs))
                    "AddHours" -> HostCallResult(true, makeDto(ms + (asDouble(args.firstOrNull()) * 3_600_000.0).toLong(), offsetMs))
                    "AddDays" -> HostCallResult(true, makeDto(ms + (asDouble(args.firstOrNull()) * 86_400_000.0).toLong(), offsetMs))
                    "op_Subtraction" -> {
                        val a = (unwrapArg(args.getOrNull(0)) as? ManagedObject)?.hostState?.get("epochMs") as? Long ?: 0L
                        val bObj = unwrapArg(args.getOrNull(1)) as? ManagedObject
                        if (bObj?.typeFullName == "System.TimeSpan") {
                            val spanMs = bObj.hostState["totalMs"] as? Long ?: 0L
                            HostCallResult(true, makeDto(a - spanMs, 0L))
                        } else {
                            val b = bObj?.hostState?.get("epochMs") as? Long ?: 0L
                            HostCallResult(true, makeTimeSpan(a - b))
                        }
                    }
                    "op_Equality", "op_Inequality", "op_LessThan", "op_LessThanOrEqual", "op_GreaterThan", "op_GreaterThanOrEqual" -> {
                        val a = (unwrapArg(args.getOrNull(0)) as? ManagedObject)?.hostState?.get("epochMs") as? Long ?: 0L
                        val b = (unwrapArg(args.getOrNull(1)) as? ManagedObject)?.hostState?.get("epochMs") as? Long ?: 0L
                        val res = when (methodName) {
                            "op_Equality" -> a == b
                            "op_Inequality" -> a != b
                            "op_LessThan" -> a < b
                            "op_LessThanOrEqual" -> a <= b
                            "op_GreaterThan" -> a > b
                            else -> a >= b
                        }
                        HostCallResult(true, boolInt(res))
                    }
                    "CompareTo" -> {
                        val other = (unwrapArg(args.firstOrNull()) as? ManagedObject)?.hostState?.get("epochMs") as? Long ?: 0L
                        HostCallResult(true, ms.compareTo(other))
                    }
                    "Equals" -> {
                        val other = (unwrapArg(args.firstOrNull()) as? ManagedObject)?.hostState?.get("epochMs") as? Long
                        HostCallResult(true, boolInt(other != null && ms == other))
                    }
                    "Parse" -> {
                        val text = unwrapArg(args.firstOrNull())?.toString()?.trim().orEmpty()
                        val parsed = runCatching { java.time.OffsetDateTime.parse(text).toInstant().toEpochMilli() }
                            .getOrElse { runCatching { Instant.parse(text).toEpochMilli() }.getOrDefault(0L) }
                        HostCallResult(true, makeDto(parsed, 0L))
                    }
                    "ToString" -> HostCallResult(true, Instant.ofEpochMilli(ms).atOffset(ZoneOffset.UTC).toString())
                    else -> null
                }
            }
            "System.TimeSpan" -> {
                val totalMs = (receiver as? ManagedObject)?.hostState?.get("totalMs") as? Long ?: 0L
                fun timeSpanMs(v: Any?): Long =
                    (unwrapArg(v) as? ManagedObject)?.hostState?.get("totalMs") as? Long ?: asLong(v)
                return when (methodName) {
                    "get_Zero" -> HostCallResult(true, makeTimeSpan(0L))
                    "FromMilliseconds" -> HostCallResult(true, makeTimeSpan(asDouble(args.firstOrNull()).toLong()))
                    "FromSeconds" -> HostCallResult(true, makeTimeSpan((asDouble(args.firstOrNull()) * 1000.0).toLong()))
                    "FromMinutes" -> HostCallResult(true, makeTimeSpan((asDouble(args.firstOrNull()) * 60_000.0).toLong()))
                    "FromHours" -> HostCallResult(true, makeTimeSpan((asDouble(args.firstOrNull()) * 3_600_000.0).toLong()))
                    "FromDays" -> HostCallResult(true, makeTimeSpan((asDouble(args.firstOrNull()) * 86_400_000.0).toLong()))
                    "FromTicks" -> HostCallResult(true, makeTimeSpan(asLong(args.firstOrNull()) / TICKS_PER_MS))
                    "get_Days" -> HostCallResult(true, (totalMs / 86_400_000L).toInt())
                    "get_Hours" -> HostCallResult(true, ((totalMs / 3_600_000L) % 24L).toInt())
                    "get_Minutes" -> HostCallResult(true, ((totalMs / 60_000L) % 60L).toInt())
                    "get_Seconds" -> HostCallResult(true, ((totalMs / 1_000L) % 60L).toInt())
                    "get_Milliseconds" -> HostCallResult(true, (totalMs % 1_000L).toInt())
                    "get_TotalMilliseconds" -> HostCallResult(true, totalMs.toDouble())
                    "get_TotalSeconds" -> HostCallResult(true, totalMs / 1000.0)
                    "get_TotalMinutes" -> HostCallResult(true, totalMs / 60_000.0)
                    "get_TotalHours" -> HostCallResult(true, totalMs / 3_600_000.0)
                    "get_TotalDays" -> HostCallResult(true, totalMs / 86_400_000.0)
                    "get_Ticks" -> HostCallResult(true, totalMs * TICKS_PER_MS)
                    "Negate", "op_UnaryNegation" -> {
                        val ms = if (receiver != null) totalMs else timeSpanMs(args.firstOrNull())
                        HostCallResult(true, makeTimeSpan(-ms))
                    }
                    "Duration" -> HostCallResult(true, makeTimeSpan(kotlin.math.abs(totalMs)))
                    "Add", "op_Addition" -> {
                        val sum = if (args.size >= 2) timeSpanMs(args[0]) + timeSpanMs(args[1]) else totalMs + timeSpanMs(args.firstOrNull())
                        HostCallResult(true, makeTimeSpan(sum))
                    }
                    "Subtract", "op_Subtraction" -> {
                        val diff = if (args.size >= 2) timeSpanMs(args[0]) - timeSpanMs(args[1]) else totalMs - timeSpanMs(args.firstOrNull())
                        HostCallResult(true, makeTimeSpan(diff))
                    }
                    "op_Equality" -> HostCallResult(true, boolInt(timeSpanMs(args.getOrNull(0)) == timeSpanMs(args.getOrNull(1))))
                    "op_Inequality" -> HostCallResult(true, boolInt(timeSpanMs(args.getOrNull(0)) != timeSpanMs(args.getOrNull(1))))
                    "op_LessThan" -> HostCallResult(true, boolInt(timeSpanMs(args.getOrNull(0)) < timeSpanMs(args.getOrNull(1))))
                    "op_LessThanOrEqual" -> HostCallResult(true, boolInt(timeSpanMs(args.getOrNull(0)) <= timeSpanMs(args.getOrNull(1))))
                    "op_GreaterThan" -> HostCallResult(true, boolInt(timeSpanMs(args.getOrNull(0)) > timeSpanMs(args.getOrNull(1))))
                    "op_GreaterThanOrEqual" -> HostCallResult(true, boolInt(timeSpanMs(args.getOrNull(0)) >= timeSpanMs(args.getOrNull(1))))
                    "CompareTo" -> HostCallResult(true, totalMs.compareTo(timeSpanMs(args.firstOrNull())))
                    "Equals" -> {
                        val eq = if (args.size >= 2) timeSpanMs(args[0]) == timeSpanMs(args[1]) else totalMs == timeSpanMs(args.firstOrNull())
                        HostCallResult(true, boolInt(eq))
                    }
                    "ToString" -> HostCallResult(true, "${totalMs}ms")
                    else -> null
                }
            }
            "System.Guid" -> {
                return when (methodName) {
                    "NewGuid" -> HostCallResult(true, ManagedObject("System.Guid").apply { hostState["stringValue"] = UUID.randomUUID().toString() })
                    "Parse" -> HostCallResult(true, ManagedObject("System.Guid").apply { hostState["stringValue"] = args.firstOrNull()?.toString() ?: UUID.randomUUID().toString() })
                    "ToString" -> HostCallResult(true, (receiver as? ManagedObject)?.hostState?.get("stringValue")?.toString() ?: "00000000-0000-0000-0000-000000000000")
                    else -> null
                }
            }
            "System.Text.RegularExpressions.Regex" -> {
                val patternStr = (receiver as? ManagedObject)?.hostState?.get("pattern")?.toString()
                    ?: args.getOrNull(1)?.toString() ?: ""
                val input = args.firstOrNull()?.toString() ?: ""
                return when (methodName) {
                    "IsMatch" -> HostCallResult(true, boolInt(Pattern.compile(patternStr).matcher(input).find()))
                    "Replace" -> {
                        val replacement = if (receiver != null) args.getOrNull(1)?.toString() ?: "" else args.getOrNull(2)?.toString() ?: ""
                        HostCallResult(true, Pattern.compile(patternStr).matcher(input).replaceAll(replacement))
                    }
                    "Match" -> {
                        val m = Pattern.compile(patternStr).matcher(input)
                        val found = m.find()
                        HostCallResult(true, ManagedObject("System.Text.RegularExpressions.Match").apply {
                            hostState["success"] = found
                            hostState["value"] = if (found) m.group() else ""
                            hostState["stringValue"] = if (found) m.group() else ""
                        })
                    }
                    else -> null
                }
            }
            "System.Text.RegularExpressions.Match", "System.Text.RegularExpressions.Group" -> {
                val obj = receiver as? ManagedObject ?: return null
                return when (methodName) {
                    "get_Success" -> HostCallResult(true, boolInt(obj.hostState["success"] == true))
                    "get_Value", "ToString" -> HostCallResult(true, obj.hostState["value"]?.toString() ?: "")
                    else -> null
                }
            }
            "System.Array" -> {
                return when (methodName) {
                    "Copy" -> {
                        val src = args.getOrNull(0) as? ManagedArray
                        val dst = if (args.size == 3) args.getOrNull(1) as? ManagedArray else args.getOrNull(2) as? ManagedArray
                        val srcIdx = if (args.size >= 5) asInt(args[1]) else 0
                        val dstIdx = if (args.size >= 5) asInt(args[3]) else 0
                        val len = asInt(args.lastOrNull())
                        if (src != null && dst != null) {
                            for (i in 0 until len) {
                                if (srcIdx + i in src.elements.indices && dstIdx + i in dst.elements.indices) {
                                    dst.elements[dstIdx + i] = src.elements[srcIdx + i]
                                }
                            }
                        }
                        HostCallResult(true, null)
                    }
                    "Clear" -> {
                        val arr = args.getOrNull(0) as? ManagedArray
                        val index = asInt(args.getOrNull(1))
                        val length = asInt(args.getOrNull(2))
                        if (arr != null) {
                            for (i in index until (index + length).coerceAtMost(arr.length)) {
                                arr.elements[i] = null
                            }
                        }
                        HostCallResult(true, null)
                    }
                    "IndexOf" -> {
                        val arr = args.getOrNull(0) as? ManagedArray
                        val value = args.getOrNull(1)
                        val idx = arr?.elements?.indexOfFirst { it == value } ?: -1
                        HostCallResult(true, idx)
                    }
                    "Reverse" -> {
                        val arr = args.getOrNull(0) as? ManagedArray
                        arr?.elements?.reverse()
                        HostCallResult(true, null)
                    }
                    "get_Length" -> HostCallResult(true, (receiver as? ManagedArray)?.length ?: 0)
                    else -> null
                }
            }
            "System.Collections.Generic.HashSet" -> {
                val obj = receiver as? ManagedObject ?: return null
                @Suppress("UNCHECKED_CAST")
                val set = obj.hostState.getOrPut("set") { LinkedHashSet<Any?>() } as MutableSet<Any?>
                return when (methodName) {
                    "Add" -> HostCallResult(true, boolInt(set.add(args.firstOrNull())))
                    "Remove" -> HostCallResult(true, boolInt(set.remove(args.firstOrNull())))
                    "Contains" -> HostCallResult(true, boolInt(set.contains(args.firstOrNull())))
                    "Clear" -> { set.clear(); HostCallResult(true, null) }
                    "get_Count" -> HostCallResult(true, set.size)
                    "GetEnumerator" -> HostCallResult(true, ManagedEnumerator(set.toList()))
                    else -> null
                }
            }
            "System.Collections.Generic.Queue" -> {
                val obj = receiver as? ManagedObject ?: return null
                @Suppress("UNCHECKED_CAST")
                val q = obj.hostState.getOrPut("queue") { ArrayDeque<Any?>() } as ArrayDeque<Any?>
                return when (methodName) {
                    "Enqueue" -> { q.addLast(args.firstOrNull()); HostCallResult(true, null) }
                    "Dequeue" -> HostCallResult(true, if (q.isEmpty()) null else q.removeFirst())
                    "Peek" -> HostCallResult(true, q.peekFirst())
                    "Clear" -> { q.clear(); HostCallResult(true, null) }
                    "get_Count" -> HostCallResult(true, q.size)
                    "GetEnumerator" -> HostCallResult(true, ManagedEnumerator(q.toList()))
                    else -> null
                }
            }
            "System.Collections.Generic.Stack" -> {
                val obj = receiver as? ManagedObject ?: return null
                @Suppress("UNCHECKED_CAST")
                val st = obj.hostState.getOrPut("stack") { ArrayDeque<Any?>() } as ArrayDeque<Any?>
                return when (methodName) {
                    "Push" -> { st.addLast(args.firstOrNull()); HostCallResult(true, null) }
                    "Pop" -> HostCallResult(true, if (st.isEmpty()) null else st.removeLast())
                    "Peek" -> HostCallResult(true, st.peekLast())
                    "Clear" -> { st.clear(); HostCallResult(true, null) }
                    "get_Count" -> HostCallResult(true, st.size)
                    "GetEnumerator" -> HostCallResult(true, ManagedEnumerator(st.toList().reversed()))
                    else -> null
                }
            }
            "System.Collections.Generic.LinkedList" -> {
                val obj = receiver as? ManagedObject ?: return null
                @Suppress("UNCHECKED_CAST")
                val nodes = obj.hostState.getOrPut("nodes") { ArrayList<ManagedObject>() } as MutableList<ManagedObject>
                fun makeOrAdoptNode(arg: Any?): ManagedObject {
                    val u = unwrapArg(arg)
                    return if (u is ManagedObject && u.typeFullName.startsWith("System.Collections.Generic.LinkedListNode")) {
                        u.apply { hostState["list"] = obj }
                    } else {
                        ManagedObject("System.Collections.Generic.LinkedListNode").apply {
                            hostState["value"] = u
                            hostState["list"] = obj
                        }
                    }
                }
                return when (methodName) {
                    "AddLast" -> {
                        val node = makeOrAdoptNode(args.firstOrNull())
                        nodes.add(node)
                        HostCallResult(true, node)
                    }
                    "AddFirst" -> {
                        val node = makeOrAdoptNode(args.firstOrNull())
                        nodes.add(0, node)
                        HostCallResult(true, node)
                    }
                    "AddAfter" -> {
                        val refNode = unwrapArg(args.getOrNull(0)) as? ManagedObject
                        val node = makeOrAdoptNode(args.getOrNull(1))
                        val idx = nodes.indexOf(refNode)
                        if (idx >= 0) nodes.add(idx + 1, node) else nodes.add(node)
                        HostCallResult(true, node)
                    }
                    "AddBefore" -> {
                        val refNode = unwrapArg(args.getOrNull(0)) as? ManagedObject
                        val node = makeOrAdoptNode(args.getOrNull(1))
                        val idx = nodes.indexOf(refNode)
                        if (idx >= 0) nodes.add(idx, node) else nodes.add(0, node)
                        HostCallResult(true, node)
                    }
                    "Remove" -> {
                        val target = unwrapArg(args.firstOrNull())
                        val removed = if (target is ManagedObject && target.typeFullName.startsWith("System.Collections.Generic.LinkedListNode")) {
                            val ok = nodes.remove(target)
                            if (ok) target.hostState["list"] = null
                            ok
                        } else {
                            val idx = nodes.indexOfFirst { it.hostState["value"] == target }
                            if (idx >= 0) {
                                nodes.removeAt(idx).hostState["list"] = null
                                true
                            } else false
                        }
                        HostCallResult(true, if (returnsValue) boolInt(removed) else null)
                    }
                    "RemoveFirst" -> {
                        if (nodes.isNotEmpty()) nodes.removeAt(0).hostState["list"] = null
                        HostCallResult(true, null)
                    }
                    "RemoveLast" -> {
                        if (nodes.isNotEmpty()) nodes.removeAt(nodes.lastIndex).hostState["list"] = null
                        HostCallResult(true, null)
                    }
                    "Clear" -> {
                        nodes.forEach { it.hostState["list"] = null }
                        nodes.clear()
                        HostCallResult(true, null)
                    }
                    "Contains" -> {
                        val target = unwrapArg(args.firstOrNull())
                        HostCallResult(true, boolInt(nodes.any { it.hostState["value"] == target }))
                    }
                    "Find" -> {
                        val target = unwrapArg(args.firstOrNull())
                        HostCallResult(true, nodes.firstOrNull { it.hostState["value"] == target })
                    }
                    "FindLast" -> {
                        val target = unwrapArg(args.firstOrNull())
                        HostCallResult(true, nodes.lastOrNull { it.hostState["value"] == target })
                    }
                    "get_Count" -> HostCallResult(true, nodes.size)
                    "get_First" -> HostCallResult(true, nodes.firstOrNull())
                    "get_Last" -> HostCallResult(true, nodes.lastOrNull())
                    "GetEnumerator" -> HostCallResult(true, ManagedEnumerator(nodes.map { it.hostState["value"] }))
                    "CopyTo" -> {
                        val arr = unwrapArg(args.getOrNull(0)) as? ManagedArray
                        val start = asInt(args.getOrNull(1))
                        if (arr != null) {
                            nodes.forEachIndexed { idx, n ->
                                val dst = start + idx
                                if (dst in 0 until arr.length) arr.elements[dst] = n.hostState["value"]
                            }
                        }
                        HostCallResult(true, null)
                    }
                    else -> null
                }
            }
            "System.WeakReference" -> {
                val obj = unwrapArg(receiver) as? ManagedObject ?: return null
                return when (methodName) {
                    "get_Target" -> HostCallResult(true, obj.hostState["target"])
                    "set_Target" -> { obj.hostState["target"] = args.firstOrNull(); HostCallResult(true, null) }
                    "get_IsAlive" -> HostCallResult(true, boolInt(obj.hostState["target"] != null))
                    "TryGetTarget" -> {
                        val target = obj.hostState["target"]
                        (args.firstOrNull() as? ManagedSlotRef)?.set(target)
                        HostCallResult(true, boolInt(target != null))
                    }
                    else -> null
                }
            }
            "System.Collections.Generic.LinkedListNode" -> {
                val node = receiver as? ManagedObject ?: return null
                val listObj = node.hostState["list"] as? ManagedObject
                @Suppress("UNCHECKED_CAST")
                val nodes = listObj?.hostState?.get("nodes") as? List<ManagedObject>
                val idx = nodes?.indexOf(node) ?: -1
                return when (methodName) {
                    "get_Value" -> HostCallResult(true, node.hostState["value"])
                    "set_Value" -> { node.hostState["value"] = args.firstOrNull(); HostCallResult(true, null) }
                    "get_List" -> HostCallResult(true, listObj)
                    "get_Next" -> HostCallResult(true, if (nodes != null && idx >= 0 && idx + 1 < nodes.size) nodes[idx + 1] else null)
                    "get_Previous" -> HostCallResult(true, if (nodes != null && idx > 0) nodes[idx - 1] else null)
                    else -> null
                }
            }
        }

        if (isExceptionType(baseType)) {
            val obj = receiver as? ManagedObject
            return when (methodName) {
                "get_Message" -> HostCallResult(true, obj?.hostState?.get("message")?.toString() ?: obj?.hostState?.get("stringValue")?.toString() ?: baseType)
                "get_InnerException" -> HostCallResult(true, obj?.hostState?.get("innerException"))
                "get_StackTrace" -> HostCallResult(true, obj?.hostState?.get("stackTrace")?.toString() ?: "")
                "ToString" -> HostCallResult(true, "$baseType: ${obj?.hostState?.get("message") ?: obj?.hostState?.get("stringValue") ?: ""}")
                else -> if (returnsValue) null else HostCallResult(true, null)
            }
        }
        return null
    }

    // --- 6. Windows Phone Device & System Services -------------------------

    private fun handleWindowsPhoneServices(
        baseType: String,
        methodName: String,
        receiver: Any?,
        args: List<Any?>,
    ): HostCallResult? {
        val bus = hardwareBus ?: VirtualHardwareBus()
        return when (baseType) {
            "Microsoft.Phone.Info.DeviceExtendedProperties" -> {
                fun lookupDeviceProp(key: String): Any? = when (key) {
                    "DeviceUniqueId" -> ManagedArray("System.Byte", 20) { 0 }.apply { for (i in 0 until 20) elements[i] = ((i * 17 + 0x4C) and 0xFF) }
                    "DeviceTotalMemory" -> bus.deviceProfile.totalMemoryBytes
                    "ApplicationCurrentMemoryUsage" -> 32L * 1024L * 1024L
                    "ApplicationPeakMemoryUsage" -> 64L * 1024L * 1024L
                    "ApplicationWorkingSetLimit" -> bus.deviceProfile.appMemoryLimitBytes
                    "DeviceName" -> bus.deviceProfile.deviceName
                    "DeviceManufacturer" -> bus.deviceProfile.manufacturer
                    "DeviceFirmwareVersion" -> "02540.00019.14484.37000"
                    "DeviceHardwareVersion" -> "2.0.0.1"
                    "OriginalMobileOperatorName" -> "000-88"
                    else -> null
                }
                when (methodName) {
                    "GetValue" -> {
                        val key = unwrapArg(args.firstOrNull())?.toString().orEmpty()
                        HostCallResult(true, lookupDeviceProp(key))
                    }
                    "TryGetValue" -> {
                        val key = unwrapArg(args.firstOrNull())?.toString().orEmpty()
                        val found = lookupDeviceProp(key)
                        val outSlot = args.getOrNull(1)
                        if (outSlot is ManagedSlotRef) outSlot.set(found)
                        HostCallResult(true, boolInt(found != null))
                    }
                    else -> null
                }
            }
            "Microsoft.Phone.Info.DeviceStatus" -> when (methodName) {
                "get_DeviceName" -> HostCallResult(true, bus.deviceProfile.deviceName)
                "get_DeviceManufacturer" -> HostCallResult(true, bus.deviceProfile.manufacturer)
                "get_DeviceTotalMemory" -> HostCallResult(true, bus.deviceProfile.totalMemoryBytes)
                "get_ApplicationMemoryUsageLimit" -> HostCallResult(true, bus.deviceProfile.appMemoryLimitBytes)
                "get_ApplicationCurrentMemoryUsage" -> HostCallResult(true, 32L * 1024L * 1024L)
                "get_PowerSource" -> HostCallResult(true, 0) // Battery
                "get_DeviceFirmwareVersion" -> HostCallResult(true, "02040.00021.15235.50000")
                "get_DeviceHardwareVersion" -> HostCallResult(true, "2.0.0.2")
                else -> null
            }
            "Microsoft.Phone.Net.NetworkInformation.DeviceNetworkInformation" -> when (methodName) {
                "add_NetworkAvailabilityChanged", "remove_NetworkAvailabilityChanged" -> HostCallResult(true, null)
                "get_IsNetworkAvailable", "get_IsWiFiEnabled", "get_IsCellularDataEnabled" -> HostCallResult(true, 1)
                "get_IsCellularDataRoamingEnabled" -> HostCallResult(true, 0)
                "get_CellularMobileOperator" -> HostCallResult(true, "LumiaX")
                "ResolveHostNameAsync" -> HostCallResult(true, null)
                else -> null
            }
            "Microsoft.Phone.Net.NetworkInformation.NetworkInterface",
            "System.Net.NetworkInformation.NetworkInterface" -> when (methodName) {
                "GetIsNetworkAvailable" -> HostCallResult(true, boolInt(bus.isNetworkAvailable(capabilitiesProvider())))
                "get_NetworkInterfaceType" -> HostCallResult(true, if (bus.isNetworkAvailable(capabilitiesProvider())) 71 else 0) // Wireless80211
                else -> null
            }
            "Windows.UI.ViewManagement.InputPane" -> when (methodName) {
                "GetForCurrentView" -> HostCallResult(true, ManagedObject("Windows.UI.ViewManagement.InputPane"))
                "get_OccludedRect" -> HostCallResult(true, ManagedObject("Windows.Foundation.Rect").apply {
                    hostState["x"] = 0.0; hostState["y"] = 0.0; hostState["width"] = 0.0; hostState["height"] = 0.0
                })
                "add_Showing", "add_Hiding" -> HostCallResult(true, ManagedObject("System.Runtime.InteropServices.WindowsRuntime.EventRegistrationToken"))
                "remove_Showing", "remove_Hiding" -> HostCallResult(true, null)
                "TryShow", "TryHide" -> HostCallResult(true, 0)
                else -> null
            }
            "Windows.Storage.KnownFolders" -> {
                fun makeFolder(name: String) = ManagedObject("Windows.Storage.StorageFolder").apply {
                    hostState["name"] = name
                    hostState["path"] = "/$name"
                }
                when (methodName) {
                    "get_SavedPictures" -> HostCallResult(true, makeFolder("SavedPictures"))
                    "get_PicturesLibrary" -> HostCallResult(true, makeFolder("Pictures"))
                    "get_VideosLibrary" -> HostCallResult(true, makeFolder("Videos"))
                    "get_MusicLibrary" -> HostCallResult(true, makeFolder("Music"))
                    "get_CameraRoll" -> HostCallResult(true, makeFolder("CameraRoll"))
                    "get_DocumentsLibrary" -> HostCallResult(true, makeFolder("Documents"))
                    "get_RemovableDevices" -> HostCallResult(true, makeFolder("RemovableDevices"))
                    else -> null
                }
            }
            "Windows.ApplicationModel.Store.CurrentApp",
            "Windows.ApplicationModel.Store.CurrentAppSimulator" -> when (methodName) {
                "LoadListingInformationAsync" -> {
                    val listing = ManagedObject("Windows.ApplicationModel.Store.ListingInformation").apply {
                        hostState["name"] = appId
                        hostState["formattedPrice"] = "$0.00"
                    }
                    HostCallResult(true, GuestTaskContinuations.createTask(completed = true, result = listing))
                }
                "get_LicenseInformation" -> HostCallResult(true, ManagedObject("Windows.ApplicationModel.Store.LicenseInformation"))
                else -> null
            }
            "Windows.ApplicationModel.Store.LicenseInformation" -> when (methodName) {
                "get_IsActive" -> HostCallResult(true, 1)
                "get_IsTrial" -> HostCallResult(true, 0)
                "get_ExpirationDate" -> HostCallResult(true, 0L)
                "get_ProductLicenses" ->
                    HostCallResult(true, ManagedObject("System.Collections.Generic.Dictionary<System.String,Windows.ApplicationModel.Store.ProductLicense>"))
                else -> null
            }
            "Windows.ApplicationModel.Store.ProductLicense" -> when (methodName) {
                "get_IsActive" -> HostCallResult(true, 1)
                "get_ProductId" -> HostCallResult(true, "")
                "get_ExpirationDate" -> HostCallResult(true, 0L)
                else -> null
            }
            "Windows.ApplicationModel.Store.ListingInformation" -> when (methodName) {
                "get_ProductListings" -> {
                    val dict = ManagedObject("System.Collections.Generic.Dictionary<System.String,Windows.ApplicationModel.Store.ProductListing>").apply {
                        hostState["dict"] = LinkedHashMap<Any?, Any?>()
                        hostState["map"] = hostState["dict"]
                    }
                    HostCallResult(true, dict)
                }
                "get_Name" -> HostCallResult(true, (unwrapArg(receiver) as? ManagedObject)?.hostState?.get("name")?.toString().orEmpty())
                "get_FormattedPrice" -> HostCallResult(true, (unwrapArg(receiver) as? ManagedObject)?.hostState?.get("formattedPrice")?.toString() ?: "$0.00")
                else -> null
            }
            "System.Net.WebHeaderCollection" -> {
                val obj = unwrapArg(receiver) as? ManagedObject
                @Suppress("UNCHECKED_CAST")
                val map = (obj?.hostState?.getOrPut("map") { LinkedHashMap<Any?, Any?>() } as? MutableMap<Any?, Any?>)
                    ?: LinkedHashMap()
                when (methodName) {
                    "set_Item", "Add" -> {
                        val k = unwrapArg(args.getOrNull(0))?.toString().orEmpty()
                        val v = unwrapArg(args.getOrNull(1))?.toString().orEmpty()
                        if (k.isNotEmpty()) map[k] = v
                        HostCallResult(true, null)
                    }
                    "get_Item" -> {
                        val k = unwrapArg(args.firstOrNull())?.toString().orEmpty()
                        val hit = map.entries.firstOrNull { it.key?.toString().equals(k, ignoreCase = true) }?.value?.toString()
                        HostCallResult(true, hit)
                    }
                    "Remove" -> {
                        val k = unwrapArg(args.firstOrNull())?.toString().orEmpty()
                        map.keys.removeAll { it?.toString().equals(k, ignoreCase = true) }
                        HostCallResult(true, null)
                    }
                    "get_AllKeys" -> {
                        val keys = map.keys.map { it?.toString().orEmpty() }
                        HostCallResult(true, ManagedArray("System.String", keys.size) { null }.also { arr -> keys.forEachIndexed { idx, k -> arr.elements[idx] = k } })
                    }
                    "get_Count" -> HostCallResult(true, map.size)
                    "Clear" -> { map.clear(); HostCallResult(true, null) }
                    else -> null
                }
            }
            "System.Globalization.RegionInfo" -> {
                val obj = unwrapArg(receiver) as? ManagedObject
                val name = obj?.hostState?.get("name")?.toString() ?: "US"
                when (methodName) {
                    "get_CurrentRegion" -> HostCallResult(true, ManagedObject("System.Globalization.RegionInfo").apply { hostState["name"] = "US" })
                    "get_Name", "get_TwoLetterISORegionName" -> HostCallResult(true, name)
                    "get_ThreeLetterISORegionName", "get_ThreeLetterWindowsRegionName" -> HostCallResult(true, if (name == "US") "USA" else name)
                    "get_EnglishName", "get_DisplayName", "get_NativeName" -> HostCallResult(true, if (name == "US") "United States" else name)
                    "get_CurrencySymbol" -> HostCallResult(true, "$")
                    "get_ISOCurrencySymbol" -> HostCallResult(true, "USD")
                    "get_IsMetric" -> HostCallResult(true, 0)
                    "ToString" -> HostCallResult(true, name)
                    else -> null
                }
            }
            "System.Windows.Input.Touch" -> when (methodName) {
                "add_FrameReported", "remove_FrameReported" -> HostCallResult(true, null)
                else -> null
            }
            "Microsoft.Xna.Framework.Audio.SoundEffect" -> when (methodName) {
                "FromStream" -> HostCallResult(true, ManagedObject("Microsoft.Xna.Framework.Audio.SoundEffect").apply {
                    hostState["name"] = "SoundEffect"
                })
                "Play" -> HostCallResult(true, 1)
                "CreateInstance" -> HostCallResult(true, ManagedObject("Microsoft.Xna.Framework.Audio.SoundEffectInstance").apply {
                    hostState["state"] = 2 // Stopped
                    hostState["volume"] = 1.0
                })
                "get_Duration" -> HostCallResult(true, makeTimeSpan(0L))
                "get_Name" -> HostCallResult(true, (unwrapArg(receiver) as? ManagedObject)?.hostState?.get("name")?.toString().orEmpty())
                "set_Name" -> { (unwrapArg(receiver) as? ManagedObject)?.hostState?.set("name", unwrapArg(args.firstOrNull())?.toString().orEmpty()); HostCallResult(true, null) }
                "get_MasterVolume" -> HostCallResult(true, 1.0f)
                "set_MasterVolume" -> HostCallResult(true, null)
                "Dispose" -> HostCallResult(true, null)
                else -> null
            }
            "Microsoft.Xna.Framework.Audio.SoundEffectInstance" -> {
                val obj = unwrapArg(receiver) as? ManagedObject
                when (methodName) {
                    "Play" -> { obj?.hostState?.set("state", 0); HostCallResult(true, null) }
                    "Pause" -> { obj?.hostState?.set("state", 1); HostCallResult(true, null) }
                    "Stop" -> { obj?.hostState?.set("state", 2); HostCallResult(true, null) }
                    "get_State" -> HostCallResult(true, obj?.hostState?.get("state") as? Int ?: 2)
                    "get_Volume" -> HostCallResult(true, (obj?.hostState?.get("volume") as? Number)?.toFloat() ?: 1.0f)
                    "set_Volume" -> { obj?.hostState?.set("volume", asDouble(args.firstOrNull())); HostCallResult(true, null) }
                    "get_Pitch" -> HostCallResult(true, (obj?.hostState?.get("pitch") as? Number)?.toFloat() ?: 0.0f)
                    "set_Pitch" -> { obj?.hostState?.set("pitch", asDouble(args.firstOrNull())); HostCallResult(true, null) }
                    "get_Pan" -> HostCallResult(true, (obj?.hostState?.get("pan") as? Number)?.toFloat() ?: 0.0f)
                    "set_Pan" -> { obj?.hostState?.set("pan", asDouble(args.firstOrNull())); HostCallResult(true, null) }
                    "get_IsLooped" -> HostCallResult(true, boolInt(obj?.hostState?.get("isLooped") == true))
                    "set_IsLooped" -> { obj?.hostState?.set("isLooped", asBool(args.firstOrNull())); HostCallResult(true, null) }
                    "Dispose" -> HostCallResult(true, null)
                    else -> null
                }
            }
            "Windows.ApplicationModel.Package" -> when (methodName) {
                "get_Current" -> HostCallResult(true, ManagedObject("Windows.ApplicationModel.Package"))
                "get_Id" -> HostCallResult(true, ManagedObject("Windows.ApplicationModel.PackageId"))
                "get_InstalledLocation" -> HostCallResult(true, ManagedObject("Windows.Storage.StorageFolder").apply {
                    hostState["name"] = "InstalledLocation"
                    hostState["path"] = "/"
                })
                "get_DisplayName" -> HostCallResult(true, appId)
                else -> null
            }
            "Windows.ApplicationModel.PackageId" -> when (methodName) {
                "get_Version" -> HostCallResult(true, ManagedObject("Windows.ApplicationModel.PackageVersion").apply {
                    fields["Major"] = 1
                    fields["Minor"] = 0
                    fields["Build"] = 0
                    fields["Revision"] = 0
                    hostState["Major"] = 1
                    hostState["Minor"] = 0
                    hostState["Build"] = 0
                    hostState["Revision"] = 0
                })
                "get_Name", "get_FullName", "get_FamilyName" -> HostCallResult(true, appId)
                "get_Publisher", "get_PublisherId" -> HostCallResult(true, "CN=LumiaX")
                "get_Architecture" -> HostCallResult(true, 5) // ProcessorArchitecture.Arm
                else -> null
            }
            "Windows.Storage.ApplicationData" -> {
                fun makeFolder(name: String) = ManagedObject("Windows.Storage.StorageFolder").apply {
                    hostState["name"] = name
                    hostState["path"] = "/$name"
                }
                fun makeContainer(name: String) = ManagedObject("Windows.Storage.ApplicationDataContainer").apply {
                    hostState["name"] = name
                    hostState["values"] = ManagedObject("Windows.Foundation.Collections.PropertySet").apply {
                        hostState["dict"] = LinkedHashMap<Any?, Any?>()
                        hostState["map"] = hostState["dict"]
                    }
                }
                when (methodName) {
                    "get_Current" -> HostCallResult(true, ManagedObject("Windows.Storage.ApplicationData"))
                    "get_LocalFolder" -> HostCallResult(true, makeFolder("Local"))
                    "get_RoamingFolder" -> HostCallResult(true, makeFolder("Roaming"))
                    "get_TemporaryFolder" -> HostCallResult(true, makeFolder("Temp"))
                    "get_LocalSettings" -> HostCallResult(true, makeContainer("LocalSettings"))
                    "get_RoamingSettings" -> HostCallResult(true, makeContainer("RoamingSettings"))
                    else -> null
                }
            }
            "Windows.Storage.ApplicationDataContainer" -> {
                val obj = unwrapArg(receiver) as? ManagedObject
                when (methodName) {
                    "get_Values" -> {
                        val vals = (obj?.hostState?.get("values") as? ManagedObject)
                            ?: ManagedObject("Windows.Foundation.Collections.PropertySet").apply {
                                hostState["dict"] = LinkedHashMap<Any?, Any?>()
                                hostState["map"] = hostState["dict"]
                                obj?.hostState?.set("values", this)
                            }
                        HostCallResult(true, vals)
                    }
                    "get_Containers" -> HostCallResult(true, ManagedObject("System.Collections.Generic.Dictionary").apply {
                        hostState["dict"] = LinkedHashMap<Any?, Any?>()
                        hostState["map"] = hostState["dict"]
                    })
                    "CreateContainer" -> HostCallResult(true, ManagedObject("Windows.Storage.ApplicationDataContainer").apply {
                        hostState["name"] = unwrapArg(args.firstOrNull())?.toString().orEmpty()
                        hostState["values"] = ManagedObject("Windows.Foundation.Collections.PropertySet").apply {
                            hostState["dict"] = LinkedHashMap<Any?, Any?>()
                            hostState["map"] = hostState["dict"]
                        }
                    })
                    else -> null
                }
            }
            "Windows.Storage.StorageFile" -> {
                val obj = unwrapArg(receiver) as? ManagedObject
                when (methodName) {
                    "get_Name", "get_DisplayName" -> HostCallResult(true, obj?.hostState?.get("name")?.toString().orEmpty())
                    "get_Path" -> HostCallResult(true, obj?.hostState?.get("path")?.toString().orEmpty())
                    "get_FileType" -> HostCallResult(true, "." + (obj?.hostState?.get("name")?.toString()?.substringAfterLast('.', "") ?: ""))
                    "OpenStreamForReadAsync", "OpenStreamForWriteAsync", "OpenReadAsync", "OpenAsync" -> {
                        val mem = ManagedObject("System.IO.MemoryStream").apply {
                            hostState["streamBytes"] = ByteArrayOutputStream()
                            hostState["position"] = 0
                        }
                        HostCallResult(true, GuestTaskContinuations.createTask(completed = true, result = mem))
                    }
                    "DeleteAsync" -> HostCallResult(true, GuestTaskContinuations.createTask(completed = true, result = null))
                    else -> null
                }
            }
            "Windows.Networking.Connectivity.NetworkInformation" -> when (methodName) {
                "GetInternetConnectionProfile" -> HostCallResult(true, ManagedObject("Windows.Networking.Connectivity.ConnectionProfile"))
                "GetConnectionProfiles" -> HostCallResult(true, wrapList(listOf(ManagedObject("Windows.Networking.Connectivity.ConnectionProfile"))))
                "add_NetworkStatusChanged" -> HostCallResult(true, ManagedObject("System.Runtime.InteropServices.WindowsRuntime.EventRegistrationToken"))
                "remove_NetworkStatusChanged" -> HostCallResult(true, null)
                else -> null
            }
            "Windows.Networking.Connectivity.ConnectionProfile" -> when (methodName) {
                "GetNetworkConnectivityLevel" -> HostCallResult(true, if (bus.isNetworkAvailable(capabilitiesProvider())) 3 else 0)
                "get_ProfileName" -> HostCallResult(true, "Wi-Fi")
                "GetConnectionCost" -> HostCallResult(true, ManagedObject("Windows.Networking.Connectivity.ConnectionCost"))
                else -> null
            }
            "Windows.Networking.Connectivity.ConnectionCost" -> when (methodName) {
                "get_NetworkCostType" -> HostCallResult(true, 1) // Unrestricted
                "get_Roaming", "get_OverDataLimit", "get_ApproachingDataLimit" -> HostCallResult(true, 0)
                else -> null
            }
            "Windows.UI.ViewManagement.StatusBar" -> when (methodName) {
                "GetForCurrentView" -> HostCallResult(true, ManagedObject("Windows.UI.ViewManagement.StatusBar"))
                "ShowAsync", "HideAsync" -> HostCallResult(true, GuestTaskContinuations.createTask(completed = true, result = null))
                "get_ProgressIndicator" -> HostCallResult(true, ManagedObject("Windows.UI.ViewManagement.StatusBarProgressIndicator"))
                "set_BackgroundColor", "set_ForegroundColor", "set_BackgroundOpacity" -> HostCallResult(true, null)
                "get_OccludedRect" -> HostCallResult(true, ManagedObject("Windows.Foundation.Rect").apply {
                    hostState["x"] = 0.0; hostState["y"] = 0.0; hostState["width"] = 0.0; hostState["height"] = 0.0
                })
                else -> null
            }
            "Windows.UI.ViewManagement.ApplicationView" -> when (methodName) {
                "GetForCurrentView" -> HostCallResult(true, ManagedObject("Windows.UI.ViewManagement.ApplicationView"))
                "get_VisibleBounds" -> HostCallResult(true, ManagedObject("Windows.Foundation.Rect").apply {
                    hostState["x"] = 0.0; hostState["y"] = 0.0; hostState["width"] = 480.0; hostState["height"] = 800.0
                })
                "get_Orientation" -> HostCallResult(true, 1) // Portrait
                "set_DesiredBoundsMode", "set_SuppressSystemOverlays" -> HostCallResult(true, null)
                "SetDesiredBoundsMode" -> HostCallResult(true, 1)
                else -> null
            }
            "Windows.System.Launcher" -> when (methodName) {
                "LaunchUriAsync", "LaunchFileAsync" -> HostCallResult(true, GuestTaskContinuations.createTask(completed = true, result = 1))
                else -> null
            }
            "Windows.System.Display.DisplayRequest" -> when (methodName) {
                "RequestActive", "RequestRelease" -> HostCallResult(true, null)
                else -> null
            }
            "Windows.Devices.Enumeration.DeviceInformation" -> when (methodName) {
                "FindAllAsync" -> HostCallResult(true, GuestTaskContinuations.createTask(completed = true, result = wrapList(emptyList())))
                else -> null
            }
            "Windows.Phone.Management.Deployment.InstallationManager" -> when (methodName) {
                "FindPackagesForCurrentPublisher", "FindPackages" -> HostCallResult(true, wrapList(emptyList()))
                else -> null
            }
            "Windows.Storage.StorageFolder" -> {
                val obj = unwrapArg(receiver) as? ManagedObject
                when (methodName) {
                    "get_Name" -> HostCallResult(true, obj?.hostState?.get("name")?.toString().orEmpty())
                    "get_Path" -> HostCallResult(true, obj?.hostState?.get("path")?.toString().orEmpty())
                    "GetFoldersAsync", "GetFilesAsync", "GetItemsAsync" ->
                        HostCallResult(true, GuestTaskContinuations.createTask(completed = true, result = wrapList(emptyList())))
                    "CreateFolderAsync" -> {
                        val name = unwrapArg(args.firstOrNull())?.toString().orEmpty()
                        val sub = ManagedObject("Windows.Storage.StorageFolder").apply {
                            hostState["name"] = name
                            hostState["path"] = "${obj?.hostState?.get("path") ?: ""}/$name"
                        }
                        HostCallResult(true, GuestTaskContinuations.createTask(completed = true, result = sub))
                    }
                    "CreateFileAsync" -> {
                        val name = unwrapArg(args.firstOrNull())?.toString().orEmpty()
                        val file = ManagedObject("Windows.Storage.StorageFile").apply {
                            hostState["name"] = name
                            hostState["path"] = "${obj?.hostState?.get("path") ?: ""}/$name"
                        }
                        HostCallResult(true, GuestTaskContinuations.createTask(completed = true, result = file))
                    }
                    "GetFolderAsync", "GetFileAsync", "TryGetItemAsync" ->
                        HostCallResult(true, GuestTaskContinuations.createTask(completed = true, result = null))
                    else -> null
                }
            }
            "Microsoft.Phone.Shell.ShellToast" -> {
                val obj = receiver as? ManagedObject ?: return null
                when (methodName) {
                    "set_Title" -> { obj.hostState["title"] = args.firstOrNull()?.toString().orEmpty(); HostCallResult(true) }
                    "get_Title" -> HostCallResult(true, obj.hostState["title"]?.toString().orEmpty())
                    "set_Content" -> { obj.hostState["content"] = args.firstOrNull()?.toString().orEmpty(); HostCallResult(true) }
                    "get_Content" -> HostCallResult(true, obj.hostState["content"]?.toString().orEmpty())
                    "set_NavigationUri" -> { obj.hostState["navigationUri"] = args.firstOrNull(); HostCallResult(true) }
                    "get_NavigationUri" -> HostCallResult(true, obj.hostState["navigationUri"])
                    "Show" -> {
                        val title = obj.hostState["title"]?.toString().orEmpty()
                        val body = obj.hostState["content"]?.toString().orEmpty()
                        virtualOs?.notifications?.postToast(appId, title, body)
                        HostCallResult(true)
                    }
                    else -> null
                }
            }
            "Microsoft.Phone.Scheduler.ScheduledActionService" -> when (methodName) {
                "Find" -> {
                    val name = args.firstOrNull()?.toString().orEmpty()
                    HostCallResult(true, scheduledActions[name])
                }
                "Add", "Replace" -> {
                    val action = unwrapArg(args.firstOrNull()) as? ManagedObject
                    val name = action?.hostState?.get("name")?.toString().orEmpty()
                    if (action != null && name.isNotEmpty()) {
                        action.hostState["isScheduled"] = true
                        scheduledActions[name] = action
                    }
                    HostCallResult(true, null)
                }
                "Remove" -> {
                    val name = args.firstOrNull()?.toString().orEmpty()
                    scheduledActions.remove(name)
                    HostCallResult(true, null)
                }
                else -> null
            }
            "Microsoft.Phone.Scheduler.ScheduledAction",
            "Microsoft.Phone.Scheduler.ScheduledTask",
            "Microsoft.Phone.Scheduler.PeriodicTask",
            "Microsoft.Phone.Scheduler.ResourceIntensiveTask" -> {
                val obj = receiver as? ManagedObject ?: return null
                when (methodName) {
                    "get_Name" -> HostCallResult(true, obj.hostState["name"]?.toString().orEmpty())
                    "get_Description" -> HostCallResult(true, obj.hostState["description"]?.toString().orEmpty())
                    "set_Description" -> { obj.hostState["description"] = args.firstOrNull()?.toString().orEmpty(); HostCallResult(true, null) }
                    "get_ExpirationTime" -> HostCallResult(true, obj.hostState["expirationTime"] ?: makeDateTime(System.currentTimeMillis() + 14L * 86_400_000L))
                    "set_ExpirationTime" -> { obj.hostState["expirationTime"] = args.firstOrNull(); HostCallResult(true, null) }
                    "get_IsEnabled" -> HostCallResult(true, boolInt(obj.hostState["isEnabled"] != false))
                    "get_IsScheduled" -> HostCallResult(true, boolInt(obj.hostState["isScheduled"] != false))
                    "get_LastExitReason" -> HostCallResult(true, 1) // Completed
                    else -> null
                }
            }
            "Microsoft.Phone.BackgroundAgent",
            "Microsoft.Phone.Scheduler.ScheduledTaskAgent" -> when (methodName) {
                "NotifyComplete", "Abort" -> HostCallResult(true, null)
                else -> null
            }
            "Windows.Devices.Geolocation.Geolocator" -> {
                val obj = receiver as? ManagedObject
                val hasLocCap = capabilitiesProvider().any {
                    it.equals("ID_CAP_LOCATION", ignoreCase = true) || it.equals("location", ignoreCase = true)
                }
                when (methodName) {
                    "put_DesiredAccuracy", "set_DesiredAccuracy" -> { obj?.hostState?.set("desiredAccuracy", asInt(args.firstOrNull())); HostCallResult(true, null) }
                    "get_DesiredAccuracy" -> HostCallResult(true, obj?.hostState?.get("desiredAccuracy") as? Int ?: 0)
                    "put_MovementThreshold", "set_MovementThreshold" -> { obj?.hostState?.set("movementThreshold", asDouble(args.firstOrNull())); HostCallResult(true, null) }
                    "get_MovementThreshold" -> HostCallResult(true, obj?.hostState?.get("movementThreshold") as? Double ?: 0.0)
                    "put_ReportInterval", "set_ReportInterval" -> { obj?.hostState?.set("reportInterval", asInt(args.firstOrNull())); HostCallResult(true, null) }
                    "get_ReportInterval" -> HostCallResult(true, obj?.hostState?.get("reportInterval") as? Int ?: 0)
                    "get_LocationStatus" -> HostCallResult(true, if (hasLocCap) 0 /* Ready */ else 3 /* Disabled */)
                    "add_PositionChanged" -> {
                        val del = args.firstOrNull() as? ManagedDelegate
                        if (del != null && obj != null) {
                            obj.hostState["positionChanged"] = del
                        }
                        HostCallResult(true, ManagedObject("System.Runtime.InteropServices.WindowsRuntime.EventRegistrationToken"))
                    }
                    "remove_PositionChanged" -> {
                        obj?.hostState?.remove("positionChanged")
                        HostCallResult(true, null)
                    }
                    "add_StatusChanged" -> {
                        val del = args.firstOrNull() as? ManagedDelegate
                        if (del != null && obj != null) {
                            obj.hostState["statusChanged"] = del
                            val statusVal = if (hasLocCap) 0 /* PositionStatus.Ready */ else 3 /* Disabled */
                            val evt = ManagedObject("Windows.Devices.Geolocation.StatusChangedEventArgs").apply {
                                hostState["status"] = statusVal
                            }
                            dispatcher.beginInvoke { invokeDelegateCallback(del, listOf(obj, evt)) }
                        }
                        HostCallResult(true, ManagedObject("System.Runtime.InteropServices.WindowsRuntime.EventRegistrationToken"))
                    }
                    "remove_StatusChanged" -> {
                        obj?.hostState?.remove("statusChanged")
                        HostCallResult(true, null)
                    }
                    else -> null
                }
            }
            "Windows.Devices.Geolocation.StatusChangedEventArgs" -> when (methodName) {
                "get_Status" -> HostCallResult(true, (receiver as? ManagedObject)?.hostState?.get("status") as? Int ?: 0)
                else -> null
            }
            "Microsoft.Phone.Shell.ShellTileData",
            "Microsoft.Phone.Shell.StandardTileData",
            "Microsoft.Phone.Shell.FlipTileData" -> {
                val obj = unwrapArg(receiver) as? ManagedObject ?: return null
                when (methodName) {
                    "set_Title" -> { obj.hostState["title"] = unwrapArg(args.firstOrNull())?.toString().orEmpty(); HostCallResult(true) }
                    "get_Title" -> HostCallResult(true, obj.hostState["title"]?.toString().orEmpty())
                    "set_Count" -> { obj.hostState["count"] = asInt(args.firstOrNull()); HostCallResult(true) }
                    "get_Count" -> HostCallResult(true, obj.hostState["count"] as? Int ?: 0)
                    "set_BackTitle" -> { obj.hostState["backTitle"] = unwrapArg(args.firstOrNull())?.toString().orEmpty(); HostCallResult(true) }
                    "get_BackTitle" -> HostCallResult(true, obj.hostState["backTitle"]?.toString().orEmpty())
                    "set_BackContent" -> { obj.hostState["backContent"] = unwrapArg(args.firstOrNull())?.toString().orEmpty(); HostCallResult(true) }
                    "get_BackContent" -> HostCallResult(true, obj.hostState["backContent"]?.toString().orEmpty())
                    "set_WideBackContent" -> { obj.hostState["wideBackContent"] = unwrapArg(args.firstOrNull())?.toString().orEmpty(); HostCallResult(true) }
                    "get_WideBackContent" -> HostCallResult(true, obj.hostState["wideBackContent"]?.toString().orEmpty())
                    "set_BackgroundImage" -> { obj.hostState["backgroundImage"] = unwrapArg(args.firstOrNull()); HostCallResult(true) }
                    "get_BackgroundImage" -> HostCallResult(true, obj.hostState["backgroundImage"])
                    "set_BackBackgroundImage" -> { obj.hostState["backBackgroundImage"] = unwrapArg(args.firstOrNull()); HostCallResult(true) }
                    "get_BackBackgroundImage" -> HostCallResult(true, obj.hostState["backBackgroundImage"])
                    "set_SmallBackgroundImage" -> { obj.hostState["smallBackgroundImage"] = unwrapArg(args.firstOrNull()); HostCallResult(true) }
                    "get_SmallBackgroundImage" -> HostCallResult(true, obj.hostState["smallBackgroundImage"])
                    "set_WideBackgroundImage" -> { obj.hostState["wideBackgroundImage"] = unwrapArg(args.firstOrNull()); HostCallResult(true) }
                    "get_WideBackgroundImage" -> HostCallResult(true, obj.hostState["wideBackgroundImage"])
                    "set_WideBackBackgroundImage" -> { obj.hostState["wideBackBackgroundImage"] = unwrapArg(args.firstOrNull()); HostCallResult(true) }
                    "get_WideBackBackgroundImage" -> HostCallResult(true, obj.hostState["wideBackBackgroundImage"])
                    else -> null
                }
            }
            "Microsoft.Phone.Shell.ShellTile" -> when (methodName) {
                "get_ActiveTiles" -> {
                    val primary = ManagedObject("Microsoft.Phone.Shell.ShellTile").apply {
                        hostState["uri"] = "/"
                    }
                    val listObj = ManagedObject("System.Collections.Generic.List<Microsoft.Phone.Shell.ShellTile>").apply {
                        hostState["list"] = mutableListOf<Any?>(primary)
                    }
                    HostCallResult(true, listObj)
                }
                "get_NavigationUri" -> {
                    val uriStr = (unwrapArg(receiver) as? ManagedObject)?.hostState?.get("uri")?.toString() ?: "/"
                    HostCallResult(true, ManagedObject("System.Uri").apply {
                        hostState["uri"] = uriStr
                        hostState["stringValue"] = uriStr
                    })
                }
                "Update" -> {
                    val data = unwrapArg(args.firstOrNull()) as? ManagedObject
                    val title = data?.hostState?.get("title")?.toString().orEmpty()
                    val count = data?.hostState?.get("count") as? Int ?: 0
                    virtualOs?.notifications?.updatePrimaryTile(appId, title, count)
                    HostCallResult(true)
                }
                "Create" -> {
                    val data = unwrapArg(args.getOrNull(1)) as? ManagedObject
                    val title = data?.hostState?.get("title")?.toString().orEmpty()
                    val count = data?.hostState?.get("count") as? Int ?: 0
                    virtualOs?.notifications?.updatePrimaryTile(appId, title, count)
                    HostCallResult(true)
                }
                "Delete" -> HostCallResult(true, null)
                else -> null
            }
            "Microsoft.Phone.Shell.IApplicationBar",
            "Microsoft.Phone.Shell.ApplicationBar" -> {
                val bar = unwrapArg(receiver) as? ManagedObject
                when (methodName) {
                    "get_Buttons" -> {
                        val list = (bar?.hostState?.get("buttons") as? ManagedObject)
                            ?: ManagedObject("System.Collections.Generic.List<System.Object>").apply {
                                hostState["list"] = ArrayList<Any?>()
                                bar?.hostState?.set("buttons", this)
                            }
                        HostCallResult(true, list)
                    }
                    "get_MenuItems" -> {
                        val list = (bar?.hostState?.get("menuItems") as? ManagedObject)
                            ?: ManagedObject("System.Collections.Generic.List<System.Object>").apply {
                                hostState["list"] = ArrayList<Any?>()
                                bar?.hostState?.set("menuItems", this)
                            }
                        HostCallResult(true, list)
                    }
                    "get_IsVisible" -> HostCallResult(true, boolInt(bar?.hostState?.get("isVisible") != false))
                    "set_IsVisible" -> { bar?.hostState?.set("isVisible", asBool(args.firstOrNull())); HostCallResult(true, null) }
                    "get_IsMenuEnabled" -> HostCallResult(true, boolInt(bar?.hostState?.get("isMenuEnabled") != false))
                    "set_IsMenuEnabled" -> { bar?.hostState?.set("isMenuEnabled", asBool(args.firstOrNull())); HostCallResult(true, null) }
                    "get_Opacity" -> HostCallResult(true, (bar?.hostState?.get("opacity") as? Double) ?: 1.0)
                    "set_Opacity" -> { bar?.hostState?.set("opacity", asDouble(args.firstOrNull())); HostCallResult(true, null) }
                    "get_Mode" -> HostCallResult(true, (bar?.hostState?.get("mode") as? Int) ?: 0)
                    "set_Mode" -> { bar?.hostState?.set("mode", asInt(args.firstOrNull())); HostCallResult(true, null) }
                    "get_BackgroundColor" -> HostCallResult(true, bar?.hostState?.get("backgroundColor"))
                    "set_BackgroundColor" -> { bar?.hostState?.set("backgroundColor", args.firstOrNull()); HostCallResult(true, null) }
                    "get_ForegroundColor" -> HostCallResult(true, bar?.hostState?.get("foregroundColor"))
                    "set_ForegroundColor" -> { bar?.hostState?.set("foregroundColor", args.firstOrNull()); HostCallResult(true, null) }
                    "add_StateChanged", "remove_StateChanged" -> HostCallResult(true, null)
                    else -> HostCallResult(true, null)
                }
            }
            "Microsoft.Phone.BackgroundTransfer.BackgroundTransferService" -> when (methodName) {
                "get_Requests" -> HostCallResult(true, ManagedObject("System.Collections.Generic.List<Microsoft.Phone.BackgroundTransfer.BackgroundTransferRequest>").apply {
                    hostState["list"] = ArrayList<Any?>()
                })
                "Add", "Remove" -> HostCallResult(true, null)
                "Find" -> HostCallResult(true, null)
                else -> HostCallResult(true, null)
            }
            "Microsoft.Phone.Shell.PhoneApplicationService" -> when (methodName) {
                "get_Current" -> HostCallResult(true, ManagedObject("Microsoft.Phone.Shell.PhoneApplicationService"))
                "get_State" -> HostCallResult(true, phoneServiceState)
                "add_Launching", "remove_Launching",
                "add_Activated", "remove_Activated",
                "add_Deactivated", "remove_Deactivated",
                "add_Closing", "remove_Closing",
                "set_UserIdleDetectionMode", "set_ApplicationIdleDetectionMode" -> HostCallResult(true, null)
                "get_UserIdleDetectionMode", "get_ApplicationIdleDetectionMode" -> HostCallResult(true, 0)
                else -> null
            }
            "System.ComponentModel.DesignerProperties" -> when (methodName) {
                "get_IsInDesignTool", "GetIsInDesignMode" -> HostCallResult(true, 0)
                else -> null
            }
            "System.Globalization.NumberFormatInfo" -> when (methodName) {
                "get_InvariantInfo", "get_CurrentInfo" -> HostCallResult(true, ManagedObject("System.Globalization.NumberFormatInfo"))
                else -> null
            }
            "Windows.ApplicationModel.DataTransfer.DataTransferManager" -> when (methodName) {
                "GetForCurrentView" -> HostCallResult(true, ManagedObject("Windows.ApplicationModel.DataTransfer.DataTransferManager"))
                "add_DataRequested", "remove_DataRequested" -> HostCallResult(true, null)
                else -> null
            }
            "System.Runtime.InteropServices.WindowsRuntime.WindowsRuntimeMarshal" -> when (methodName) {
                "AddEventHandler", "RemoveEventHandler" -> HostCallResult(true, null)
                else -> null
            }
            "System.Net.HttpUtility" -> when (methodName) {
                "UrlEncode" -> {
                    val raw = args.firstOrNull()?.toString() ?: return HostCallResult(true, null)
                    HostCallResult(true, URLEncoder.encode(raw, StandardCharsets.UTF_8.name()))
                }
                "UrlDecode" -> {
                    val raw = args.firstOrNull()?.toString() ?: return HostCallResult(true, null)
                    HostCallResult(true, URLDecoder.decode(raw, StandardCharsets.UTF_8.name()))
                }
                "HtmlEncode" -> {
                    val raw = args.firstOrNull()?.toString() ?: return HostCallResult(true, null)
                    val encoded = raw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
                    HostCallResult(true, encoded)
                }
                "HtmlDecode" -> {
                    val raw = args.firstOrNull()?.toString() ?: return HostCallResult(true, null)
                    val decoded = raw.replace("&quot;", "\"").replace("&gt;", ">").replace("&lt;", "<").replace("&amp;", "&")
                    HostCallResult(true, decoded)
                }
                else -> null
            }
            "Microsoft.Devices.VibrateController" -> when (methodName) {
                "get_Default" -> HostCallResult(true, ManagedObject("Microsoft.Devices.VibrateController"))
                "Start" -> {
                    val ms = (args.firstOrNull() as? ManagedObject)?.hostState?.get("totalMs") as? Long ?: 200L
                    bus.vibrate(ms)
                    HostCallResult(true, null)
                }
                "Stop" -> { bus.vibrate(0L); HostCallResult(true, null) }
                else -> null
            }
            "Microsoft.Devices.CameraButtons" -> when (methodName) {
                // Hardware shutter button events are optional on a touch-only device.
                "add_ShutterKeyHalfPressed", "remove_ShutterKeyHalfPressed",
                "add_ShutterKeyPressed", "remove_ShutterKeyPressed",
                "add_ShutterKeyReleased", "remove_ShutterKeyReleased" -> HostCallResult(true, null)
                else -> null
            }
            "Microsoft.Devices.CameraVideoBrushExtensions" -> when (methodName) {
                "SetSource" -> HostCallResult(true, null)
                else -> null
            }
            "Windows.Phone.System.SystemProtection" -> when (methodName) {
                "get_ScreenLocked" -> HostCallResult(true, 0)
                else -> null
            }
            "Windows.Phone.Media.Capture.KnownCameraPhotoProperties",
            "Windows.Phone.Media.Capture.KnownCameraGeneralProperties" -> {
                // Property identifiers are Guid keys passed back to the capture device. The
                // actual hardware property store is not modelled, but the identifiers must be
                // stable and typed so callers can cache/compare them safely.
                val scope = if (baseType.contains("General")) "general" else "photo"
                when {
                    methodName.startsWith("get_") -> {
                        val key = methodName.removePrefix("get_")
                        val uuid = UUID.nameUUIDFromBytes(
                            "KnownCameraProperties.$scope.$key".toByteArray(StandardCharsets.UTF_8),
                        )
                        HostCallResult(true, ManagedObject("System.Guid").apply {
                            hostState["stringValue"] = uuid.toString()
                        })
                    }
                    else -> null
                }
            }
            "Windows.Phone.Media.Capture.CameraCapturePropertyRange" -> {
                val range = unwrapArg(receiver) as? ManagedObject
                when (methodName) {
                    "get_Min" -> HostCallResult(true, range?.hostState?.get("min") ?: 0)
                    "get_Max" -> HostCallResult(true, range?.hostState?.get("max") ?: 0)
                    "get_Step" -> HostCallResult(true, range?.hostState?.get("step") ?: 0)
                    "get_Default" -> HostCallResult(true, range?.hostState?.get("default") ?: 0)
                    else -> null
                }
            }
            "Windows.Phone.Media.Capture.PhotoCaptureDevice" -> {
                fun captureSize(w: Double, h: Double) = ManagedObject("Windows.Foundation.Size").apply {
                    hostState["width"] = w
                    hostState["height"] = h
                }
                fun captureRange(min: Any, max: Any) =
                    ManagedObject("Windows.Phone.Media.Capture.CameraCapturePropertyRange").apply {
                        hostState["min"] = min
                        hostState["max"] = max
                        hostState["step"] = 1
                        hostState["default"] = min
                    }
                fun deviceObject() = ManagedObject("Windows.Phone.Media.Capture.PhotoCaptureDevice").apply {
                    hostState["sensorLocation"] = 0
                    hostState["captureResolution"] = captureSize(2592.0, 1944.0)
                    hostState["previewResolution"] = captureSize(640.0, 480.0)
                }
                when (methodName) {
                    "IsFocusSupported", "get_IsFocusSupported" -> HostCallResult(true, 1)
                    "IsFlashSupported", "get_IsFlashSupported" -> HostCallResult(true, 1)
                    "GetAvailableCaptureResolutions" -> HostCallResult(
                        true,
                        ManagedObject("System.Collections.Generic.List<Windows.Foundation.Size>").apply {
                            hostState["list"] = ArrayList<Any?>(
                                listOf(
                                    captureSize(640.0, 480.0),
                                    captureSize(1280.0, 720.0),
                                    captureSize(1920.0, 1080.0),
                                    captureSize(2592.0, 1944.0),
                                    captureSize(3264.0, 2448.0),
                                ),
                            )
                        },
                    )
                    "GetSupportedPropertyRange" -> HostCallResult(true, captureRange(0, 1000))
                    "GetSupportedPropertyValues" -> HostCallResult(
                        true,
                        ManagedObject("System.Collections.Generic.List<System.Object>").apply {
                            hostState["list"] = ArrayList<Any?>(
                                listOf(0, 50, 100, 200, 400, 800, 1600, 3200),
                            )
                        },
                    )
                    "get_CaptureResolution" -> {
                        val obj = unwrapArg(receiver) as? ManagedObject
                        HostCallResult(true, obj?.hostState?.get("captureResolution") ?: captureSize(2592.0, 1944.0))
                    }
                    "set_CaptureResolution" -> {
                        (unwrapArg(receiver) as? ManagedObject)?.hostState?.set("captureResolution", args.firstOrNull())
                        HostCallResult(true, null)
                    }
                    "get_PreviewResolution" -> {
                        val obj = unwrapArg(receiver) as? ManagedObject
                        HostCallResult(true, obj?.hostState?.get("previewResolution") ?: captureSize(640.0, 480.0))
                    }
                    "set_PreviewResolution" -> {
                        (unwrapArg(receiver) as? ManagedObject)?.hostState?.set("previewResolution", args.firstOrNull())
                        HostCallResult(true, null)
                    }
                    "get_SensorLocation" -> HostCallResult(true, 0)
                    "get_AvailableSensorLocations" -> HostCallResult(
                        true,
                        ManagedObject("System.Collections.Generic.List").apply {
                            hostState["list"] = ArrayList<Any?>(listOf(0, 1))
                        },
                    )
                    "OpenAsync" -> HostCallResult(
                        true,
                        GuestTaskContinuations.createTask(
                            "Windows.Foundation.IAsyncOperation<Windows.Phone.Media.Capture.PhotoCaptureDevice>",
                            completed = true,
                            result = deviceObject(),
                        ),
                    )
                    "FocusAsync" -> HostCallResult(
                        true,
                        GuestTaskContinuations.createTask("Windows.Foundation.IAsyncAction", completed = true),
                    )
                    "GetProperty" -> HostCallResult(true, 0)
                    "SetProperty" -> HostCallResult(true, null)
                    "Dispose" -> HostCallResult(true, null)
                    else -> null
                }
            }
            else -> null
        }
    }

    // --- Helpers -----------------------------------------------------------

    private fun makeTypeObject(fullName: String): ManagedObject =
        ManagedObject("System.Type").apply { hostState["stringValue"] = fullName }

    private fun makeDateTime(epochMs: Long): ManagedObject =
        ManagedObject("System.DateTime").apply {
            hostState["epochMs"] = epochMs
            hostState["ticks"] = DOTNET_EPOCH_TICKS + epochMs * TICKS_PER_MS
            hostState["stringValue"] = Instant.ofEpochMilli(epochMs).toString()
        }

    private fun makeTimeSpan(totalMs: Long): ManagedObject =
        ManagedObject("System.TimeSpan").apply {
            hostState["totalMs"] = totalMs
            hostState["stringValue"] = "${totalMs}ms"
        }

    private fun wrapList(values: List<Any?>): ManagedObject =
        ManagedObject("System.Collections.Generic.List").apply {
            hostState["list"] = ArrayList(values)
        }

    private fun extractSequence(source: Any?): List<Any?> = when (val u = if (source is ManagedSlotRef) source.get() else source) {
        null -> emptyList()
        is ManagedArray -> u.elements.toList()
        is ManagedEnumerator -> u.values
        is ManagedObject -> when {
            u.hostState["list"] is List<*> -> (u.hostState["list"] as List<*>).toList()
            u.hostState["set"] is Set<*> -> (u.hostState["set"] as Set<*>).toList()
            u.hostState["queue"] is Collection<*> -> (u.hostState["queue"] as Collection<*>).toList()
            u.hostState["stack"] is Collection<*> -> (u.hostState["stack"] as Collection<*>).toList()
            u.hostState["map"] is Map<*, *> -> (u.hostState["map"] as Map<*, *>).entries.toList()
            else -> emptyList()
        }
        is List<*> -> u
        is String -> u.map { it.code }
        else -> emptyList()
    }

    private fun isTypeDerivedFrom(candidate: String, target: String): Boolean {
        var cur: String? = candidate
        var depth = 0
        while (!cur.isNullOrEmpty() && depth < 12) {
            if (cur == target) return true
            cur = assemblySet.findType(cur)?.second?.baseTypeFullName
            depth++
        }
        return false
    }

    private fun isExceptionType(baseType: String): Boolean =
        baseType == "System.Exception" ||
            (baseType.startsWith("System.") && baseType.endsWith("Exception"))

    private fun serializeJson(value: Any?): String = when (value) {
        null -> "null"
        is String -> "\"${escapeJson(value)}\""
        is Boolean -> if (value) "true" else "false"
        is Number -> value.toString()
        is ManagedArray -> value.elements.joinToString(",", "[", "]") { serializeJson(it) }
        is ManagedObject -> {
            val list = value.hostState["list"] as? List<*>
            if (list != null) {
                list.joinToString(",", "[", "]") { serializeJson(it) }
            } else {
                val map = value.hostState["map"] as? Map<*, *>
                if (map != null) {
                    map.entries.joinToString(",", "{", "}") { (k, v) -> "\"${escapeJson(k.toString())}\":${serializeJson(v)}" }
                } else {
                    value.fields.entries.joinToString(",", "{", "}") { (k, v) -> "\"${escapeJson(k)}\":${serializeJson(v)}" }
                }
            }
        }
        else -> "\"${escapeJson(value.toString())}\""
    }

    private fun deserializeJson(json: String, targetType: String): Any? {
        if (json.isEmpty() || json == "null") return null
        if (json.startsWith("\"") && json.endsWith("\"") && json.length >= 2) {
            return json.substring(1, json.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
        }
        if (json == "true") return 1
        if (json == "false") return 0
        json.toIntOrNull()?.let { return it }
        json.toDoubleOrNull()?.let { return it }
        if (json.startsWith("{") && json.endsWith("}")) {
            val obj = ManagedObject(targetType)
            val body = json.substring(1, json.length - 1).trim()
            if (body.isNotEmpty()) {
                val pairRegex = Regex("\"([^\"]+)\"\\s*:\\s*(\"[^\"]*\"|[^,}]+)")
                for (match in pairRegex.findAll(body)) {
                    val key = match.groupValues[1]
                    val rawVal = match.groupValues[2].trim()
                    obj.fields[key] = deserializeJson(rawVal, "System.Object")
                }
            }
            return obj
        }
        return json
    }

    private fun escapeJson(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r")

    private fun zeroPoint(): ManagedObject = ManagedObject("System.Windows.Point").apply {
        hostState["x"] = 0.0
        hostState["y"] = 0.0
    }

    private fun compareOrderKeys(a: Any?, b: Any?): Int {
        val ua = if (a is ManagedSlotRef) a.get() else a
        val ub = if (b is ManagedSlotRef) b.get() else b
        if (ua == null && ub == null) return 0
        if (ua == null) return -1
        if (ub == null) return 1
        if (ua is Number && ub is Number) return ua.toDouble().compareTo(ub.toDouble())
        val sa = (ua as? ManagedObject)?.hostState?.get("stringValue")?.toString() ?: ua.toString()
        val sb = (ub as? ManagedObject)?.hostState?.get("stringValue")?.toString() ?: ub.toString()
        return sa.compareTo(sb, ignoreCase = true)
    }

    private fun asInt(v: Any?): Int = when (val u = if (v is ManagedSlotRef) v.get() else v) {
        null -> 0
        is Int -> u
        is Number -> u.toInt()
        is Boolean -> if (u) 1 else 0
        else -> u.toString().toIntOrNull() ?: 0
    }

    private fun asLong(v: Any?): Long = when (val u = if (v is ManagedSlotRef) v.get() else v) {
        null -> 0L
        is Long -> u
        is Number -> u.toLong()
        is Boolean -> if (u) 1L else 0L
        else -> u.toString().toLongOrNull() ?: 0L
    }

    private fun asDouble(v: Any?): Double = when (val u = if (v is ManagedSlotRef) v.get() else v) {
        null -> 0.0
        is Number -> u.toDouble()
        else -> u.toString().toDoubleOrNull() ?: 0.0
    }

    private fun asBool(v: Any?): Boolean = when (val u = if (v is ManagedSlotRef) v.get() else v) {
        null -> false
        is Boolean -> u
        is Number -> u.toInt() != 0
        else -> u.toString().equals("true", ignoreCase = true)
    }

    private fun boolInt(value: Boolean): Int = if (value) 1 else 0


    // --- 7. System.Xml.Linq (XDocument / XElement / XAttribute / XName / XNamespace) ---

    private fun handleXmlLinq(
        baseType: String,
        methodName: String,
        receiver: Any?,
        args: List<Any?>,
    ): HostCallResult? {
        return when (baseType) {
            "System.Xml.Linq.XNamespace" -> when (methodName) {
                "Get", "op_Implicit" -> {
                    val ns = args.firstOrNull()?.toString().orEmpty()
                    HostCallResult(true, makeXNamespace(ns))
                }
                "get_None" -> HostCallResult(true, makeXNamespace(""))
                "get_Xml" -> HostCallResult(true, makeXNamespace("http://www.w3.org/XML/1998/namespace"))
                "get_Xmlns" -> HostCallResult(true, makeXNamespace("http://www.w3.org/2000/xmlns/"))
                "get_NamespaceName", "ToString" -> {
                    val obj = receiver as? ManagedObject
                    HostCallResult(true, obj?.hostState?.get("namespaceName")?.toString().orEmpty())
                }
                "GetName", "op_Addition" -> {
                    val nsObj = (if (receiver is ManagedObject) receiver else unwrapArg(args.getOrNull(0)) as? ManagedObject)
                    val local = (if (receiver is ManagedObject) args.getOrNull(0) else args.getOrNull(1))?.toString().orEmpty()
                    val ns = nsObj?.hostState?.get("namespaceName")?.toString().orEmpty()
                    HostCallResult(true, makeXName(ns, local))
                }
                "op_Equality" -> {
                    val a = (unwrapArg(args.getOrNull(0)) as? ManagedObject)?.hostState?.get("namespaceName")?.toString()
                    val b = (unwrapArg(args.getOrNull(1)) as? ManagedObject)?.hostState?.get("namespaceName")?.toString()
                    HostCallResult(true, boolInt(a == b))
                }
                "op_Inequality" -> {
                    val a = (unwrapArg(args.getOrNull(0)) as? ManagedObject)?.hostState?.get("namespaceName")?.toString()
                    val b = (unwrapArg(args.getOrNull(1)) as? ManagedObject)?.hostState?.get("namespaceName")?.toString()
                    HostCallResult(true, boolInt(a != b))
                }
                else -> null
            }
            "System.Xml.Linq.XName" -> when (methodName) {
                "Get", "op_Implicit" -> {
                    if (args.size >= 2) {
                        val local = args[0]?.toString().orEmpty()
                        val ns = args[1]?.toString().orEmpty()
                        HostCallResult(true, makeXName(ns, local))
                    } else {
                        val expanded = args.firstOrNull()?.toString().orEmpty()
                        HostCallResult(true, parseExpandedXName(expanded))
                    }
                }
                "get_LocalName" -> {
                    val obj = receiver as? ManagedObject
                    HostCallResult(true, obj?.hostState?.get("localName")?.toString().orEmpty())
                }
                "get_NamespaceName" -> {
                    val obj = receiver as? ManagedObject
                    HostCallResult(true, obj?.hostState?.get("namespaceName")?.toString().orEmpty())
                }
                "get_Namespace" -> {
                    val obj = receiver as? ManagedObject
                    val ns = obj?.hostState?.get("namespaceName")?.toString().orEmpty()
                    HostCallResult(true, makeXNamespace(ns))
                }
                "op_Equality" -> {
                    val a = extractExpandedXmlName(unwrapArg(args.getOrNull(0)))
                    val b = extractExpandedXmlName(unwrapArg(args.getOrNull(1)))
                    HostCallResult(true, boolInt(a == b))
                }
                "op_Inequality" -> {
                    val a = extractExpandedXmlName(unwrapArg(args.getOrNull(0)))
                    val b = extractExpandedXmlName(unwrapArg(args.getOrNull(1)))
                    HostCallResult(true, boolInt(a != b))
                }
                "ToString" -> {
                    val obj = receiver as? ManagedObject
                    HostCallResult(true, obj?.hostState?.get("stringValue")?.toString().orEmpty())
                }
                else -> null
            }
            "System.Xml.Linq.XDocument" -> when (methodName) {
                "Parse" -> {
                    val xml = args.firstOrNull()?.toString().orEmpty()
                    val doc = parseGuestXml(xml.toByteArray(StandardCharsets.UTF_8), 0)
                    val rootEl = wrapXmlElement(doc)
                    HostCallResult(true, ManagedObject("System.Xml.Linq.XDocument").apply {
                        hostState["root"] = rootEl
                    })
                }
                "Load" -> {
                    if (args.isEmpty() || args.size > 2) return null
                    val input = unwrapArg(args[0]) ?: managedFault("System.ArgumentNullException")
                    if (input is String) {
                        // Inline XML is common in Silverlight resource loading; package
                        // files are served through the virtual OS storage.
                        val trimmed = input.trimStart()
                        val bytes = if (trimmed.startsWith("<")) {
                            input.toByteArray(StandardCharsets.UTF_8)
                        } else {
                            val raw = input.trim()
                            val normalized = raw.replace('\\', '/').let { if (it.startsWith("/")) it else "/$it" }
                            virtualOs?.storage?.readBytes(raw)
                                ?: virtualOs?.storage?.readBytes(normalized)
                                ?: ByteArray(0)
                        }
                        if (bytes.size > MAX_XML_STREAM_BYTES) return null
                        val root: Element? = if (bytes.isEmpty()) null else parseGuestXml(bytes, 0)
                        return HostCallResult(true, ManagedObject("System.Xml.Linq.XDocument").apply {
                            hostState["root"] = root?.let { wrapXmlElement(it) }
                        })
                    }
                    val inputObj = input as? ManagedObject ?: return null
                    if (inputObj.typeFullName == "System.Uri") {
                        val uriText = inputObj.hostState["uri"]?.toString()
                            ?: inputObj.hostState["stringValue"]?.toString().orEmpty()
                        val relative = uriText.substringAfter(":///", uriText).trimStart('/')
                        val bytes = virtualOs?.storage?.readBytes(uriText)
                            ?: virtualOs?.storage?.readBytes("/$relative")
                            ?: ByteArray(0)
                        if (bytes.size > MAX_XML_STREAM_BYTES) return null
                        val root: Element? = if (bytes.isEmpty()) null else parseGuestXml(bytes, 0)
                        return HostCallResult(true, ManagedObject("System.Xml.Linq.XDocument").apply {
                            hostState["root"] = root?.let { wrapXmlElement(it) }
                        })
                    }
                    val stream = (inputObj.hostState["sourceStream"] as? ManagedObject) ?: inputObj
                    val buffer = stream.hostState["streamBytes"] as? ByteArrayOutputStream
                    if (buffer != null) {
                        val position = (stream.hostState["position"] as? Int ?: 0).coerceAtMost(buffer.size())
                        if (position < 0) managedFault("System.ArgumentOutOfRangeException")
                        if (buffer.size() > MAX_XML_STREAM_BYTES) return null
                        val doc = parseGuestXml(buffer.toByteArray(), position)
                        stream.hostState["position"] = buffer.size()
                        HostCallResult(true, ManagedObject("System.Xml.Linq.XDocument").apply {
                            hostState["root"] = wrapXmlElement(doc)
                        })
                    } else {
                        val text = (inputObj.hostState["text"] as? String)
                            ?: (inputObj.hostState["stringValue"] as? String)
                            ?: return null
                        val bytes = text.toByteArray(StandardCharsets.UTF_8)
                        if (bytes.size > MAX_XML_STREAM_BYTES) return null
                        val doc = parseGuestXml(bytes, 0)
                        HostCallResult(true, ManagedObject("System.Xml.Linq.XDocument").apply {
                            hostState["root"] = wrapXmlElement(doc)
                        })
                    }
                }
                "get_Root" -> {
                    val obj = receiver as? ManagedObject
                    HostCallResult(true, obj?.hostState?.get("root"))
                }
                "Element" -> {
                    val rootObj = (receiver as? ManagedObject)?.hostState?.get("root") as? ManagedObject
                    val root = rootObj?.hostState?.get("xmlElement") as? Element
                    val wanted = extractExpandedXmlName(args.firstOrNull())
                    HostCallResult(true, rootObj.takeIf { root != null && wanted != null && matchExpandedXmlName(root, wanted) })
                }
                "Elements", "Descendants" -> {
                    val rootObj = (receiver as? ManagedObject)?.hostState?.get("root") as? ManagedObject
                    if (rootObj == null) HostCallResult(true, if (methodName == "Element") null else ManagedArray("System.Xml.Linq.XElement", 0) { null })
                    else handleXmlLinq("System.Xml.Linq.XElement", methodName, rootObj, args)
                }
                "ToString" -> {
                    val rootEl = ((receiver as? ManagedObject)?.hostState?.get("root") as? ManagedObject)
                        ?.hostState?.get("xmlElement") as? Element
                    HostCallResult(true, if (rootEl != null) serializeXmlElement(rootEl, "") else "")
                }
                else -> null
            }
            "System.Xml.Linq.XContainer", "System.Xml.Linq.XNode" -> {
                if (receiver is ManagedObject &&
                    (receiver.typeFullName == "System.Xml.Linq.XDocument" || receiver.typeFullName == "System.Xml.Linq.XElement")
                ) {
                    handleXmlLinq(receiver.typeFullName, methodName, receiver, args)
                } else if (receiver == null && methodName in setOf("Element", "Elements", "Descendants")) {
                    HostCallResult(true, if (methodName == "Element") null else ManagedArray("System.Xml.Linq.XElement", 0) { null })
                } else null
            }
            "System.Xml.Linq.XElement" -> when (methodName) {
                "Parse" -> {
                    val xml = args.firstOrNull()?.toString().orEmpty()
                    val doc = parseGuestXml(xml.toByteArray(StandardCharsets.UTF_8), 0)
                    HostCallResult(true, wrapXmlElement(doc))
                }
                "Add" -> {
                    val el = (receiver as? ManagedObject)?.hostState?.get("xmlElement") as? Element
                    if (el != null) {
                        for (arg in args) appendXmlContent(el, arg)
                        (receiver as? ManagedObject)?.hostState?.set("stringValue", el.textContent.orEmpty())
                    }
                    HostCallResult(true, null)
                }
                "SetAttributeValue" -> {
                    val el = (receiver as? ManagedObject)?.hostState?.get("xmlElement") as? Element
                    val attrName = extractXmlLocalName(args.getOrNull(0))
                    val attrVal = unwrapArg(args.getOrNull(1))
                    if (el != null && attrName.isNotEmpty()) {
                        if (attrVal == null) el.removeAttribute(attrName)
                        else el.setAttribute(attrName, attrVal.toString())
                    }
                    HostCallResult(true, null)
                }
                "get_Value" -> {
                    val el = (receiver as? ManagedObject)?.hostState?.get("xmlElement") as? Element
                    HostCallResult(true, el?.textContent.orEmpty())
                }
                "set_Value" -> {
                    val el = (receiver as? ManagedObject)?.hostState?.get("xmlElement") as? Element
                    val text = args.firstOrNull()?.toString().orEmpty()
                    if (el != null) {
                        while (el.firstChild != null) el.removeChild(el.firstChild)
                        if (text.isNotEmpty()) el.appendChild(el.ownerDocument.createTextNode(text))
                        (receiver as? ManagedObject)?.hostState?.set("stringValue", text)
                    }
                    HostCallResult(true, null)
                }
                "get_Name" -> {
                    val el = (receiver as? ManagedObject)?.hostState?.get("xmlElement") as? Element
                    val local = el?.localName ?: el?.tagName?.substringAfter(':').orEmpty()
                    val ns = el?.namespaceURI.orEmpty()
                    HostCallResult(true, makeXName(ns, local))
                }
                "Element" -> {
                    val el = (receiver as? ManagedObject)?.hostState?.get("xmlElement") as? Element
                    val wanted = extractExpandedXmlName(args.firstOrNull())
                    val found = wanted?.let { childXmlElements(el).firstOrNull { child -> matchExpandedXmlName(child, wanted) } }
                    HostCallResult(true, found?.let(::wrapXmlElement))
                }
                "Elements" -> {
                    val el = (receiver as? ManagedObject)?.hostState?.get("xmlElement") as? Element
                    val wantedExpanded = if (args.isEmpty() || args[0] == null) null else extractExpandedXmlName(args[0])
                    val matched = childXmlElements(el).filter { child ->
                        when {
                            wantedExpanded == null -> true
                            '{' in wantedExpanded -> matchExpandedXmlName(child, wantedExpanded)
                            else -> matchXmlName(child, wantedExpanded)
                        }
                    }
                    val listObj = ManagedObject("System.Collections.Generic.List<System.Xml.Linq.XElement>").apply {
                        hostState["list"] = matched.map(::wrapXmlElement).toMutableList<Any?>()
                    }
                    HostCallResult(true, listObj)
                }
                "Descendants" -> {
                    val el = (receiver as? ManagedObject)?.hostState?.get("xmlElement") as? Element
                    val wantedExpanded = if (args.isEmpty() || args[0] == null) null else extractExpandedXmlName(args[0])
                    val matched = ArrayList<ManagedObject>()
                    if (el != null) {
                        val nodes = el.getElementsByTagName("*")
                        for (i in 0 until nodes.length) {
                            val child = nodes.item(i) as? Element ?: continue
                            val ok = when {
                                wantedExpanded == null -> true
                                '{' in wantedExpanded -> matchExpandedXmlName(child, wantedExpanded)
                                else -> matchXmlName(child, wantedExpanded)
                            }
                            if (ok) matched += wrapXmlElement(child)
                        }
                    }
                    val listObj = ManagedObject("System.Collections.Generic.List<System.Xml.Linq.XElement>").apply {
                        hostState["list"] = matched.toMutableList<Any?>()
                    }
                    HostCallResult(true, listObj)
                }
                "Attribute" -> {
                    val el = (receiver as? ManagedObject)?.hostState?.get("xmlElement") as? Element
                    val arg0 = unwrapArg(args.firstOrNull())
                    val wantedNs = (arg0 as? ManagedObject)?.hostState?.get("namespaceName")?.toString().orEmpty()
                    val wantedLocal = extractXmlLocalName(arg0)
                    val attrVal = if (el != null && wantedLocal.isNotEmpty()) {
                        findAttributeValue(el, wantedNs, wantedLocal)
                    } else null
                    val attrObj = attrVal?.let {
                        ManagedObject("System.Xml.Linq.XAttribute").apply {
                            hostState["name"] = wantedLocal
                            hostState["namespaceName"] = wantedNs
                            hostState["stringValue"] = it
                        }
                    }
                    HostCallResult(true, attrObj)
                }
                "ToString" -> {
                    val el = (receiver as? ManagedObject)?.hostState?.get("xmlElement") as? Element
                    HostCallResult(true, if (el != null) serializeXmlElement(el, "") else "")
                }
                else -> null
            }
            "System.Xml.Linq.XAttribute" -> when (methodName) {
                "get_Value", "ToString" -> {
                    val obj = receiver as? ManagedObject
                    HostCallResult(true, obj?.hostState?.get("stringValue")?.toString().orEmpty())
                }
                "get_Name" -> {
                    val obj = receiver as? ManagedObject
                    val n = obj?.hostState?.get("name")?.toString().orEmpty()
                    val ns = obj?.hostState?.get("namespaceName")?.toString().orEmpty()
                    HostCallResult(true, makeXName(ns, n))
                }
                else -> null
            }
            else -> null
        }
    }

    // --- 8. WinRT-in-Silverlight Sockets, Streams & Windows.Web.Http -------

    private fun handleWinRtNetworkingAndHttp(
        baseType: String,
        methodName: String,
        receiver: Any?,
        args: List<Any?>,
    ): HostCallResult? {
        when (baseType) {
            "Windows.Networking.HostName" -> {
                val obj = receiver as? ManagedObject ?: return null
                val host = obj.hostState["host"]?.toString().orEmpty()
                return when (methodName) {
                    "get_RawName", "get_CanonicalName", "get_DisplayName", "ToString" -> HostCallResult(true, host)
                    else -> null
                }
            }
            "Windows.Networking.Sockets.StreamSocket" -> {
                val obj = receiver as? ManagedObject ?: return null
                val bridge = streamSocketBridge
                return when (methodName) {
                    "get_Control" -> HostCallResult(
                        true,
                        obj.hostState["control"] ?: ManagedObject("Windows.Networking.Sockets.StreamSocketControl"),
                    )
                    "get_InputStream" -> HostCallResult(
                        true,
                        obj.hostState["inputStream"] ?: ManagedObject("Windows.Storage.Streams.IInputStream"),
                    )
                    "get_OutputStream" -> HostCallResult(
                        true,
                        obj.hostState["outputStream"] ?: ManagedObject("Windows.Storage.Streams.IOutputStream"),
                    )
                    "ConnectAsync" -> {
                        val hostArg = unwrapArg(args.getOrNull(0))
                        val hostStr = (hostArg as? ManagedObject)?.hostState?.get("host")?.toString()
                            ?: hostArg?.toString().orEmpty()
                        val serviceStr = args.getOrNull(1)?.toString().orEmpty()
                        val protection = if (args.size >= 3) asInt(args[2]) else 0
                        val op = bridge?.connectAsync(obj, hostStr, serviceStr, protection)
                            ?: GuestTaskContinuations.createTask("Windows.Foundation.IAsyncAction", completed = false).also {
                                GuestTaskContinuations.fail(it, ManagedObject("System.NotSupportedException"))
                            }
                        HostCallResult(true, op)
                    }
                    "UpgradeToSslAsync" -> {
                        val protection = asInt(args.getOrNull(0))
                        val hostArg = unwrapArg(args.getOrNull(1))
                        val validationHost = (hostArg as? ManagedObject)?.hostState?.get("host")?.toString()
                            ?: hostArg?.toString().orEmpty()
                        val op = bridge?.upgradeToSslAsync(obj, protection, validationHost)
                            ?: GuestTaskContinuations.createTask("Windows.Foundation.IAsyncAction", completed = true)
                        HostCallResult(true, op)
                    }
                    "Dispose", "Close" -> {
                        bridge?.disposeSocket(obj)
                        HostCallResult(true, null)
                    }
                    else -> null
                }
            }
            "Windows.Networking.Sockets.StreamSocketControl" -> {
                val obj = receiver as? ManagedObject ?: return null
                return when (methodName) {
                    "put_KeepAlive", "set_KeepAlive" -> {
                        streamSocketBridge?.setKeepAlive(obj, asBool(args.firstOrNull()))
                        HostCallResult(true, null)
                    }
                    "get_KeepAlive" -> HostCallResult(true, boolInt(streamSocketBridge?.getKeepAlive(obj) == true))
                    "put_NoDelay", "set_NoDelay" -> HostCallResult(true, null)
                    "get_NoDelay" -> HostCallResult(true, 1)
                    else -> null
                }
            }
            "Windows.Storage.Streams.DataReader" -> {
                val obj = receiver as? ManagedObject ?: return null
                val bridge = streamSocketBridge
                return when (methodName) {
                    "put_InputStreamOptions", "set_InputStreamOptions" -> {
                        bridge?.setReaderInputStreamOptions(obj, asInt(args.firstOrNull()))
                        HostCallResult(true, null)
                    }
                    "put_UnicodeEncoding", "set_UnicodeEncoding" -> {
                        bridge?.setReaderUnicodeEncoding(obj, asInt(args.firstOrNull()))
                        HostCallResult(true, null)
                    }
                    "get_UnicodeEncoding" -> HostCallResult(true, bridge?.readerUnicodeEncoding(obj) ?: 0)
                    "put_ByteOrder", "set_ByteOrder", "get_ByteOrder" -> HostCallResult(true, 0)
                    "get_UnconsumedBufferLength" -> HostCallResult(true, bridge?.unconsumedBufferLength(obj) ?: 0)
                    "LoadAsync" -> {
                        val count = asInt(args.firstOrNull())
                        val op = bridge?.loadAsync(obj, count)
                            ?: GuestTaskContinuations.createTask("Windows.Storage.Streams.DataReaderLoadOperation", completed = true, result = 0)
                        HostCallResult(true, op)
                    }
                    "ReadBytes" -> {
                        val arr = unwrapArg(args.firstOrNull()) as? ManagedArray
                        if (arr != null) bridge?.readBytes(obj, arr)
                        HostCallResult(true, null)
                    }
                    "ReadString" -> {
                        val len = asInt(args.firstOrNull())
                        HostCallResult(true, bridge?.readString(obj, len).orEmpty())
                    }
                    "DetachStream" -> HostCallResult(true, bridge?.detachReaderStream(obj))
                    "Dispose" -> {
                        bridge?.disposeReader(obj)
                        HostCallResult(true, null)
                    }
                    else -> null
                }
            }
            "Windows.Storage.Streams.DataWriter" -> {
                val obj = receiver as? ManagedObject ?: return null
                val bridge = streamSocketBridge
                return when (methodName) {
                    "put_UnicodeEncoding", "set_UnicodeEncoding" -> {
                        bridge?.setWriterUnicodeEncoding(obj, asInt(args.firstOrNull()))
                        HostCallResult(true, null)
                    }
                    "get_UnicodeEncoding" -> HostCallResult(true, bridge?.writerUnicodeEncoding(obj) ?: 0)
                    "put_ByteOrder", "set_ByteOrder", "get_ByteOrder" -> HostCallResult(true, 0)
                    "MeasureString" -> HostCallResult(true, bridge?.measureString(obj, args.firstOrNull()?.toString().orEmpty()) ?: 0)
                    "WriteString" -> HostCallResult(true, bridge?.writeString(obj, args.firstOrNull()?.toString().orEmpty()) ?: 0)
                    "WriteBytes" -> {
                        val arr = unwrapArg(args.firstOrNull()) as? ManagedArray
                        if (arr != null) bridge?.writeBytes(obj, arr)
                        HostCallResult(true, null)
                    }
                    "StoreAsync" -> {
                        val op = bridge?.storeAsync(obj)
                            ?: GuestTaskContinuations.createTask("Windows.Storage.Streams.DataWriterStoreOperation", completed = true, result = 0)
                        HostCallResult(true, op)
                    }
                    "FlushAsync" -> HostCallResult(
                        true,
                        GuestTaskContinuations.createTask("Windows.Foundation.IAsyncOperation<System.Boolean>", completed = true, result = 1),
                    )
                    "DetachStream" -> HostCallResult(true, bridge?.detachWriterStream(obj))
                    "Dispose" -> {
                        bridge?.disposeWriter(obj)
                        HostCallResult(true, null)
                    }
                    else -> null
                }
            }
            "System.Net.Http.HttpClient" -> {
                val obj = unwrapArg(receiver) as? ManagedObject ?: return null
                fun resolveHttpUrl(arg: Any?): String {
                    val u = unwrapArg(arg)
                    val raw = (u as? ManagedObject)?.hostState?.get("uri")?.toString()
                        ?: (u as? ManagedObject)?.hostState?.get("stringValue")?.toString()
                        ?: u?.toString().orEmpty()
                    if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) return raw
                    val base = obj.hostState["baseAddress"]?.toString().orEmpty()
                    if (base.isEmpty()) return raw
                    return base.trimEnd('/') + "/" + raw.trimStart('/')
                }
                fun collectClientHeaders(extra: Map<String, String> = emptyMap()): LinkedHashMap<String, String> {
                    val merged = LinkedHashMap<String, String>()
                    ((obj.hostState["defaultHeaders"] as? ManagedObject)?.hostState?.get("headers") as? Map<*, *>)?.forEach { (k, v) ->
                        if (k != null && v != null) merged[k.toString()] = v.toString()
                    }
                    extra.forEach { (k, v) -> merged[k] = v }
                    return merged
                }
                fun dispatchHttpTask(
                    httpMethod: String,
                    url: String,
                    contentObj: ManagedObject? = null,
                    extraHeaders: Map<String, String> = emptyMap(),
                    transform: (NetworkBridge.Response) -> Any?,
                ): ManagedObject {
                    val task = GuestTaskContinuations.createTask("System.Threading.Tasks.Task", completed = false)
                    val bridge = networkBridge
                    if (bridge == null || url.isBlank()) {
                        GuestTaskContinuations.fail(
                            task,
                            ManagedObject("System.Net.Http.HttpRequestException").apply {
                                hostState["message"] = "HTTP request unavailable"
                                hostState["stringValue"] = "HTTP request unavailable"
                            },
                        )
                        return task
                    }
                    val bodyBytes = contentObj?.hostState?.get("bytes") as? ByteArray
                    val bodyString = contentObj?.hostState?.get("stringBody") as? String
                    val contentType = contentObj?.hostState?.get("contentType") as? String
                    bridge.beginHostRequest(
                        NetworkBridge.Request(
                            url = url,
                            method = httpMethod,
                            headers = collectClientHeaders(extraHeaders),
                            body = bodyString,
                            bodyBytes = bodyBytes,
                            contentType = contentType,
                        ),
                    ) { completion ->
                        if (completion.cancelled) {
                            GuestTaskContinuations.cancel(task)
                        } else if (completion.response != null) {
                            GuestTaskContinuations.complete(task, transform(completion.response))
                        } else {
                            GuestTaskContinuations.fail(
                                task,
                                ManagedObject("System.Net.Http.HttpRequestException").apply {
                                    hostState["message"] = completion.error ?: "HTTP request failed"
                                    hostState["stringValue"] = completion.error ?: "HTTP request failed"
                                },
                            )
                        }
                    }
                    return task
                }
                fun buildResponseMessage(resp: NetworkBridge.Response): ManagedObject =
                    ManagedObject("System.Net.Http.HttpResponseMessage").apply {
                        hostState["statusCode"] = resp.statusCode
                        hostState["reasonPhrase"] = resp.statusText
                        hostState["bytes"] = resp.bytes
                        val hdrs = LinkedHashMap<String, String>()
                        resp.headers.forEach { (k, v) -> hdrs[k] = v }
                        hostState["responseHeaders"] = hdrs
                    }
                return when (methodName) {
                    "get_DefaultRequestHeaders" -> {
                        val hdrs = obj.hostState.getOrPut("defaultHeaders") {
                            ManagedObject("System.Net.Http.Headers.HttpRequestHeaders").apply {
                                hostState["headers"] = LinkedHashMap<String, String>()
                            }
                        }
                        HostCallResult(true, hdrs)
                    }
                    "get_BaseAddress" -> {
                        val base = obj.hostState["baseAddress"]?.toString()
                        HostCallResult(true, base?.let { ManagedObject("System.Uri").apply { hostState["uri"] = it; hostState["stringValue"] = it } })
                    }
                    "set_BaseAddress" -> {
                        val u = unwrapArg(args.firstOrNull())
                        obj.hostState["baseAddress"] = (u as? ManagedObject)?.hostState?.get("uri")?.toString()
                            ?: (u as? ManagedObject)?.hostState?.get("stringValue")?.toString()
                            ?: u?.toString()
                        HostCallResult(true, null)
                    }
                    "get_Timeout" -> HostCallResult(true, obj.hostState["timeout"] ?: ManagedObject("System.TimeSpan").apply { hostState["ticks"] = 100_000L * 10_000L })
                    "set_Timeout" -> { obj.hostState["timeout"] = unwrapArg(args.firstOrNull()); HostCallResult(true, null) }
                    "get_MaxResponseContentBufferSize" -> HostCallResult(true, obj.hostState["maxBuffer"] as? Long ?: 2_147_483_647L)
                    "set_MaxResponseContentBufferSize" -> { obj.hostState["maxBuffer"] = asLong(args.firstOrNull()); HostCallResult(true, null) }
                    "GetStringAsync" -> HostCallResult(
                        true,
                        dispatchHttpTask("GET", resolveHttpUrl(args.firstOrNull())) { resp ->
                            String(resp.bytes, StandardCharsets.UTF_8)
                        },
                    )
                    "GetByteArrayAsync" -> HostCallResult(
                        true,
                        dispatchHttpTask("GET", resolveHttpUrl(args.firstOrNull())) { resp ->
                            val arr = ManagedArray("System.Byte", resp.bytes.size) { 0 }
                            resp.bytes.forEachIndexed { idx, b -> arr.elements[idx] = b.toInt() and 0xFF }
                            arr
                        },
                    )
                    "GetStreamAsync" -> HostCallResult(
                        true,
                        dispatchHttpTask("GET", resolveHttpUrl(args.firstOrNull())) { resp ->
                            ManagedObject("System.IO.MemoryStream").apply {
                                val buf = ByteArrayOutputStream(resp.bytes.size)
                                buf.write(resp.bytes)
                                hostState["streamBytes"] = buf
                                hostState["position"] = 0
                            }
                        },
                    )
                    "GetAsync", "DeleteAsync" -> {
                        val httpMethod = methodName.removeSuffix("Async").uppercase()
                        HostCallResult(true, dispatchHttpTask(httpMethod, resolveHttpUrl(args.firstOrNull()), transform = ::buildResponseMessage))
                    }
                    "PostAsync", "PutAsync" -> {
                        val httpMethod = methodName.removeSuffix("Async").uppercase()
                        val contentObj = unwrapArg(args.getOrNull(1)) as? ManagedObject
                        HostCallResult(true, dispatchHttpTask(httpMethod, resolveHttpUrl(args.getOrNull(0)), contentObj, transform = ::buildResponseMessage))
                    }
                    "SendAsync" -> {
                        val reqMsg = unwrapArg(args.firstOrNull()) as? ManagedObject
                        val httpMethod = reqMsg?.hostState?.get("method")?.toString() ?: "GET"
                        val url = resolveHttpUrl(reqMsg?.hostState?.get("url"))
                        val contentObj = reqMsg?.hostState?.get("content") as? ManagedObject
                        val extra = LinkedHashMap<String, String>()
                        ((reqMsg?.hostState?.get("headers") as? ManagedObject)?.hostState?.get("headers") as? Map<*, *>)?.forEach { (k, v) ->
                            if (k != null && v != null) extra[k.toString()] = v.toString()
                        }
                        HostCallResult(true, dispatchHttpTask(httpMethod, url, contentObj, extra, transform = ::buildResponseMessage))
                    }
                    "CancelPendingRequests", "Dispose" -> HostCallResult(true, null)
                    else -> null
                }
            }
            "System.Net.Http.HttpResponseMessage" -> {
                val obj = unwrapArg(receiver) as? ManagedObject ?: return null
                val status = obj.hostState["statusCode"] as? Int ?: 200
                return when (methodName) {
                    "get_StatusCode" -> HostCallResult(true, status)
                    "get_IsSuccessStatusCode" -> HostCallResult(true, boolInt(status in 200..299))
                    "get_ReasonPhrase" -> HostCallResult(true, obj.hostState["reasonPhrase"]?.toString() ?: if (status in 200..299) "OK" else "Error")
                    "get_Content" -> HostCallResult(
                        true,
                        ManagedObject("System.Net.Http.HttpContent").apply {
                            hostState["bytes"] = obj.hostState["bytes"] ?: ByteArray(0)
                        },
                    )
                    "get_Headers" -> {
                        val hdrs = ManagedObject("System.Net.Http.Headers.HttpResponseHeaders").apply {
                            val map = LinkedHashMap<String, String>()
                            (obj.hostState["responseHeaders"] as? Map<*, *>)?.forEach { (k, v) ->
                                if (k != null && v != null) map[k.toString()] = v.toString()
                            }
                            hostState["headers"] = map
                        }
                        HostCallResult(true, hdrs)
                    }
                    "EnsureSuccessStatusCode" -> {
                        if (status !in 200..299) {
                            throw SilverlightExecutionException("HttpRequestException: Response status code does not indicate success: $status")
                        }
                        HostCallResult(true, obj)
                    }
                    "Dispose" -> HostCallResult(true, null)
                    else -> null
                }
            }
            "System.Net.Http.HttpContent",
            "System.Net.Http.StringContent",
            "System.Net.Http.ByteArrayContent",
            "System.Net.Http.StreamContent",
            "System.Net.Http.FormUrlEncodedContent" -> {
                val obj = unwrapArg(receiver) as? ManagedObject ?: return null
                val bytes = obj.hostState["bytes"] as? ByteArray
                    ?: (obj.hostState["stringBody"] as? String)?.toByteArray(StandardCharsets.UTF_8)
                    ?: ByteArray(0)
                return when (methodName) {
                    "ReadAsStringAsync" -> HostCallResult(
                        true,
                        GuestTaskContinuations.createTask(completed = true, result = String(bytes, StandardCharsets.UTF_8)),
                    )
                    "ReadAsByteArrayAsync" -> {
                        val arr = ManagedArray("System.Byte", bytes.size) { 0 }
                        bytes.forEachIndexed { idx, b -> arr.elements[idx] = b.toInt() and 0xFF }
                        HostCallResult(true, GuestTaskContinuations.createTask(completed = true, result = arr))
                    }
                    "ReadAsStreamAsync" -> {
                        val st = ManagedObject("System.IO.MemoryStream").apply {
                            val buf = ByteArrayOutputStream(bytes.size)
                            buf.write(bytes)
                            hostState["streamBytes"] = buf
                            hostState["position"] = 0
                        }
                        HostCallResult(true, GuestTaskContinuations.createTask(completed = true, result = st))
                    }
                    "get_Headers" -> {
                        val hdrs = obj.hostState.getOrPut("contentHeaders") {
                            ManagedObject("System.Net.Http.Headers.HttpContentHeaders").apply {
                                val map = LinkedHashMap<String, String>()
                                (obj.hostState["contentType"] as? String)?.let { map["Content-Type"] = it }
                                hostState["headers"] = map
                            }
                        }
                        HostCallResult(true, hdrs)
                    }
                    "Dispose" -> HostCallResult(true, null)
                    else -> null
                }
            }
            "System.Net.Http.HttpRequestMessage" -> {
                val obj = unwrapArg(receiver) as? ManagedObject ?: return null
                return when (methodName) {
                    "get_Method" -> HostCallResult(true, ManagedObject("System.Net.Http.HttpMethod").apply {
                        val m = obj.hostState["method"]?.toString() ?: "GET"
                        hostState["method"] = m; hostState["stringValue"] = m
                    })
                    "set_Method" -> {
                        val m = unwrapArg(args.firstOrNull())
                        obj.hostState["method"] = (m as? ManagedObject)?.hostState?.get("method")?.toString() ?: m?.toString() ?: "GET"
                        HostCallResult(true, null)
                    }
                    "get_RequestUri" -> HostCallResult(true, ManagedObject("System.Uri").apply {
                        val u = obj.hostState["url"]?.toString().orEmpty()
                        hostState["uri"] = u; hostState["stringValue"] = u
                    })
                    "set_RequestUri" -> {
                        val u = unwrapArg(args.firstOrNull())
                        obj.hostState["url"] = (u as? ManagedObject)?.hostState?.get("uri")?.toString()
                            ?: (u as? ManagedObject)?.hostState?.get("stringValue")?.toString()
                            ?: u?.toString().orEmpty()
                        HostCallResult(true, null)
                    }
                    "get_Content" -> HostCallResult(true, obj.hostState["content"])
                    "set_Content" -> { obj.hostState["content"] = unwrapArg(args.firstOrNull()); HostCallResult(true, null) }
                    "get_Headers" -> {
                        val hdrs = obj.hostState.getOrPut("headers") {
                            ManagedObject("System.Net.Http.Headers.HttpRequestHeaders").apply {
                                hostState["headers"] = LinkedHashMap<String, String>()
                            }
                        }
                        HostCallResult(true, hdrs)
                    }
                    "Dispose" -> HostCallResult(true, null)
                    else -> null
                }
            }
            "System.Net.Http.HttpMethod" -> {
                fun makeMethod(m: String) = ManagedObject("System.Net.Http.HttpMethod").apply {
                    hostState["method"] = m; hostState["stringValue"] = m
                }
                return when (methodName) {
                    "get_Get" -> HostCallResult(true, makeMethod("GET"))
                    "get_Post" -> HostCallResult(true, makeMethod("POST"))
                    "get_Put" -> HostCallResult(true, makeMethod("PUT"))
                    "get_Delete" -> HostCallResult(true, makeMethod("DELETE"))
                    "get_Head" -> HostCallResult(true, makeMethod("HEAD"))
                    "get_Method", "ToString" -> HostCallResult(true, (unwrapArg(receiver) as? ManagedObject)?.hostState?.get("method")?.toString() ?: "GET")
                    else -> null
                }
            }
            "System.Net.Http.Headers.HttpRequestHeaders",
            "System.Net.Http.Headers.HttpResponseHeaders",
            "System.Net.Http.Headers.HttpContentHeaders",
            "System.Net.Http.Headers.HttpHeaders" -> {
                val obj = unwrapArg(receiver) as? ManagedObject ?: return null
                @Suppress("UNCHECKED_CAST")
                val map = obj.hostState.getOrPut("headers") { LinkedHashMap<String, String>() } as MutableMap<String, String>
                return when (methodName) {
                    "Add", "TryAddWithoutValidation" -> {
                        val k = unwrapArg(args.getOrNull(0))?.toString().orEmpty()
                        val v = unwrapArg(args.getOrNull(1))?.toString().orEmpty()
                        if (k.isNotEmpty()) map[k] = v
                        HostCallResult(true, if (methodName.startsWith("Try")) 1 else null)
                    }
                    "Remove" -> {
                        val k = unwrapArg(args.firstOrNull())?.toString().orEmpty()
                        HostCallResult(true, boolInt(map.remove(k) != null))
                    }
                    "Clear" -> { map.clear(); HostCallResult(true, null) }
                    "Contains" -> {
                        val k = unwrapArg(args.firstOrNull())?.toString().orEmpty()
                        HostCallResult(true, boolInt(map.keys.any { it.equals(k, ignoreCase = true) }))
                    }
                    "get_Authorization" -> HostCallResult(true, obj.hostState["authorization"])
                    "set_Authorization" -> {
                        val auth = unwrapArg(args.firstOrNull())
                        obj.hostState["authorization"] = auth
                        val authStr = (auth as? ManagedObject)?.let { a ->
                            val scheme = a.hostState["scheme"]?.toString().orEmpty()
                            val param = a.hostState["parameter"]?.toString().orEmpty()
                            if (scheme.isNotEmpty()) "$scheme $param".trim() else a.hostState["stringValue"]?.toString().orEmpty()
                        } ?: auth?.toString().orEmpty()
                        if (authStr.isNotEmpty()) map["Authorization"] = authStr
                        HostCallResult(true, null)
                    }
                    "get_Accept", "get_UserAgent" -> HostCallResult(true, obj.hostState.getOrPut(methodName) {
                        ManagedObject("System.Net.Http.Headers.HttpHeaderValueCollection").apply {
                            hostState["parentHeaders"] = map
                            hostState["headerKey"] = if (methodName == "get_Accept") "Accept" else "User-Agent"
                        }
                    })
                    else -> null
                }
            }
            "System.Net.Http.Headers.HttpHeaderValueCollection" -> {
                val obj = unwrapArg(receiver) as? ManagedObject ?: return null
                @Suppress("UNCHECKED_CAST")
                val map = obj.hostState["parentHeaders"] as? MutableMap<String, String>
                val key = obj.hostState["headerKey"]?.toString() ?: "Accept"
                return when (methodName) {
                    "Add", "ParseAdd", "TryParseAdd" -> {
                        val v = unwrapArg(args.firstOrNull())?.toString().orEmpty()
                        if (v.isNotEmpty() && map != null) {
                            map[key] = if (map[key].isNullOrEmpty()) v else "${map[key]}, $v"
                        }
                        HostCallResult(true, if (methodName.startsWith("Try")) 1 else null)
                    }
                    "Clear" -> { map?.remove(key); HostCallResult(true, null) }
                    else -> null
                }
            }
            "Windows.Web.Http.HttpClient" -> {
                val obj = receiver as? ManagedObject ?: return null
                return when (methodName) {
                    "get_DefaultRequestHeaders" -> {
                        val hdrs = obj.hostState.getOrPut("defaultHeaders") {
                            ManagedObject("Windows.Web.Http.Headers.HttpRequestHeaderCollection").apply {
                                hostState["headers"] = LinkedHashMap<String, String>()
                            }
                        }
                        HostCallResult(true, hdrs)
                    }
                    "PutAsync", "PostAsync", "GetAsync" -> {
                        val httpMethod = methodName.removeSuffix("Async").uppercase()
                        val uriArg = unwrapArg(args.getOrNull(0))
                        val url = (uriArg as? ManagedObject)?.hostState?.get("uri")?.toString()
                            ?: (uriArg as? ManagedObject)?.hostState?.get("stringValue")?.toString()
                            ?: uriArg?.toString().orEmpty()
                        val contentObj = unwrapArg(args.getOrNull(1)) as? ManagedObject
                        @Suppress("UNCHECKED_CAST")
                        val defaultHeaders = ((obj.hostState["defaultHeaders"] as? ManagedObject)?.hostState?.get("headers") as? Map<String, String>).orEmpty()
                        val contentHeaders = contentObj?.hostState?.get("headers") as? ManagedObject
                        val contentType = (contentHeaders?.hostState?.get("contentType") as? ManagedObject)?.hostState?.get("mediaType")?.toString()
                        val inputStreamObj = contentObj?.hostState?.get("inputStream") as? ManagedObject
                        val bodyBytes = inputStreamObj?.hostState?.get("backingBytes") as? ByteArray
                        val bodyString = contentObj?.hostState?.get("stringBody") as? String
                        val op = GuestTaskContinuations.createTask("Windows.Foundation.IAsyncOperation", completed = false)
                        val bridge = networkBridge
                        if (bridge == null) {
                            GuestTaskContinuations.fail(op, ManagedObject("System.NotSupportedException"))
                        } else {
                            bridge.beginHostRequest(
                                NetworkBridge.Request(
                                    url = url,
                                    method = httpMethod,
                                    headers = LinkedHashMap(defaultHeaders),
                                    body = bodyString,
                                    bodyBytes = bodyBytes,
                                    contentType = contentType,
                                ),
                            ) { completion ->
                                if (completion.cancelled) {
                                    GuestTaskContinuations.cancel(op)
                                } else if (completion.response != null) {
                                    val resp = completion.response
                                    val msg = ManagedObject("Windows.Web.Http.HttpResponseMessage").apply {
                                        hostState["statusCode"] = resp.statusCode
                                        hostState["reasonPhrase"] = resp.statusText
                                        hostState["bytes"] = resp.bytes
                                    }
                                    GuestTaskContinuations.complete(op, msg)
                                } else {
                                    val code = completion.error?.removePrefix("HTTP ")?.trim()?.toIntOrNull()
                                    if (code != null) {
                                        val msg = ManagedObject("Windows.Web.Http.HttpResponseMessage").apply {
                                            hostState["statusCode"] = code
                                            hostState["reasonPhrase"] = completion.error
                                            hostState["bytes"] = ByteArray(0)
                                        }
                                        GuestTaskContinuations.complete(op, msg)
                                    } else {
                                        GuestTaskContinuations.fail(
                                            op,
                                            ManagedObject("System.Net.Http.HttpRequestException").apply {
                                                hostState["message"] = completion.error ?: "HTTP request failed"
                                                hostState["stringValue"] = completion.error ?: "HTTP request failed"
                                            },
                                        )
                                    }
                                }
                            }
                        }
                        HostCallResult(true, op)
                    }
                    "Dispose" -> HostCallResult(true, null)
                    else -> null
                }
            }
            "Windows.Web.Http.Headers.HttpRequestHeaderCollection" -> {
                val obj = receiver as? ManagedObject ?: return null
                @Suppress("UNCHECKED_CAST")
                val map = obj.hostState.getOrPut("headers") { LinkedHashMap<String, String>() } as MutableMap<String, String>
                return when (methodName) {
                    "Append", "TryAppendWithoutValidation" -> {
                        val k = args.getOrNull(0)?.toString().orEmpty()
                        val v = args.getOrNull(1)?.toString().orEmpty()
                        if (k.isNotEmpty()) map[k] = v
                        HostCallResult(true, if (methodName.startsWith("Try")) 1 else null)
                    }
                    "Clear" -> { map.clear(); HostCallResult(true, null) }
                    else -> null
                }
            }
            "Windows.Web.Http.HttpStreamContent",
            "Windows.Web.Http.HttpStringContent",
            "Windows.Web.Http.IHttpContent" -> {
                val obj = receiver as? ManagedObject ?: return null
                return when (methodName) {
                    "get_Headers" -> {
                        val hdrs = obj.hostState.getOrPut("headers") {
                            ManagedObject("Windows.Web.Http.Headers.HttpContentHeaderCollection")
                        }
                        HostCallResult(true, hdrs)
                    }
                    "ReadAsStringAsync" -> {
                        val bytes = obj.hostState["bytes"] as? ByteArray ?: ByteArray(0)
                        HostCallResult(
                            true,
                            GuestTaskContinuations.createTask(
                                completed = true,
                                result = String(bytes, StandardCharsets.UTF_8),
                            ),
                        )
                    }
                    "Dispose" -> HostCallResult(true, null)
                    else -> null
                }
            }
            "Windows.Web.Http.Headers.HttpContentHeaderCollection" -> {
                val obj = receiver as? ManagedObject ?: return null
                return when (methodName) {
                    "put_ContentType", "set_ContentType" -> {
                        obj.hostState["contentType"] = unwrapArg(args.firstOrNull())
                        HostCallResult(true, null)
                    }
                    "get_ContentType" -> HostCallResult(true, obj.hostState["contentType"])
                    else -> null
                }
            }
            "Windows.Web.Http.HttpResponseMessage" -> {
                val obj = receiver as? ManagedObject ?: return null
                val status = obj.hostState["statusCode"] as? Int ?: 200
                return when (methodName) {
                    "get_StatusCode" -> HostCallResult(true, status)
                    "get_IsSuccessStatusCode" -> HostCallResult(true, boolInt(status in 200..299))
                    "get_ReasonPhrase" -> HostCallResult(true, obj.hostState["reasonPhrase"]?.toString().orEmpty())
                    "get_Content" -> HostCallResult(
                        true,
                        ManagedObject("Windows.Web.Http.HttpStringContent").apply {
                            hostState["bytes"] = obj.hostState["bytes"] ?: ByteArray(0)
                        },
                    )
                    "Dispose" -> HostCallResult(true, null)
                    else -> null
                }
            }
        }
        return null
    }

    private fun hasHostProperty(typeName: String, propName: String): Boolean = when (typeName) {
        "System.Windows.Interop.Content" -> propName in setOf("ScaleFactor", "ActualWidth", "ActualHeight", "IsFullScreen")
        "System.Windows.Interop.Settings" -> propName in setOf("MaxFrameRate", "EnableFrameRateCounter", "EnableRedrawRegions")
        "System.Windows.Interop.SilverlightHost" -> propName in setOf("Content", "Settings")
        "System.Windows.Application" -> propName in setOf("Current", "RootVisual", "Host", "Resources")
        "Microsoft.Phone.Info.DeviceStatus" -> propName in setOf(
            "DeviceName",
            "DeviceManufacturer",
            "DeviceTotalMemory",
            "ApplicationCurrentMemoryUsage",
            "ApplicationPeakMemoryUsage",
            "DeviceFirmwareVersion",
            "DeviceHardwareVersion",
        )
        else -> false
    }

    private fun unwrapArg(value: Any?): Any? = if (value is ManagedSlotRef) value.get() else value

    private fun extractTimerMillis(value: Any?): Long {
        val u = unwrapArg(value)
        if (u is ManagedObject && u.typeFullName.startsWith("System.TimeSpan")) {
            return (u.hostState["totalMs"] as? Long) ?: 0L
        }
        return asLong(u)
    }

    private fun collectTasksFromArgs(args: List<Any?>): List<ManagedObject> {
        if (args.isEmpty()) return emptyList()
        if (args.size >= 2 && unwrapArg(args[0]) is ManagedObject && unwrapArg(args[1]) is ManagedObject) {
            return args.mapNotNull { unwrapArg(it) as? ManagedObject }
        }
        return when (val first = unwrapArg(args[0])) {
            is ManagedArray -> first.elements.mapNotNull { unwrapArg(it) as? ManagedObject }
            is ManagedObject -> if (first.hostState.containsKey("list")) {
                extractSequence(first).mapNotNull { unwrapArg(it) as? ManagedObject }
            } else {
                listOf(first)
            }
            else -> emptyList()
        }
    }

    private fun previewDecodeChars(
        decoderObj: ManagedObject,
        charset: Charset,
        byteArr: ManagedArray,
        offset: Int,
        count: Int,
        flush: Boolean,
        mutateState: Boolean,
    ): Pair<String, ByteArray> {
        val prev = (decoderObj.hostState["leftover"] as? ByteArray) ?: ByteArray(0)
        val combined = ByteArray(prev.size + count)
        System.arraycopy(prev, 0, combined, 0, prev.size)
        for (i in 0 until count) {
            combined[prev.size + i] = asInt(byteArr.elements[offset + i]).toByte()
        }
        val dec = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        val inBuf = ByteBuffer.wrap(combined)
        val outBuf = CharBuffer.allocate((combined.size * 2).coerceAtLeast(4))
        dec.decode(inBuf, outBuf, flush)
        if (flush) dec.flush(outBuf)
        val rem = ByteArray(inBuf.remaining())
        inBuf.get(rem)
        if (mutateState) {
            decoderObj.hostState["leftover"] = if (flush) ByteArray(0) else rem
        }
        outBuf.flip()
        return outBuf.toString() to rem
    }

    private fun makeXNamespace(ns: String): ManagedObject =
        ManagedObject("System.Xml.Linq.XNamespace").apply {
            hostState["namespaceName"] = ns
            hostState["stringValue"] = ns
        }

    private fun makeXName(ns: String, localName: String): ManagedObject {
        val expanded = if (ns.isEmpty()) localName else "{$ns}$localName"
        return ManagedObject("System.Xml.Linq.XName").apply {
            hostState["namespaceName"] = ns
            hostState["localName"] = localName
            hostState["stringValue"] = expanded
        }
    }

    private fun parseExpandedXName(expanded: String): ManagedObject {
        if (expanded.startsWith('{') && '}' in expanded) {
            val close = expanded.indexOf('}')
            return makeXName(expanded.substring(1, close), expanded.substring(close + 1))
        }
        return makeXName("", expanded)
    }

    private fun createXmlElementObject(args: List<Any?>): ManagedObject {
        val nameArg = unwrapArg(args.firstOrNull())
        val (ns, local) = extractNsAndLocal(nameArg)
        val safeLocal = local.ifEmpty { "element" }
        val domEl = synchronized(xmlScratchDoc) {
            if (ns.isNotEmpty()) xmlScratchDoc.createElementNS(ns, safeLocal)
            else xmlScratchDoc.createElement(safeLocal)
        }
        for (i in 1 until args.size) {
            appendXmlContent(domEl, args[i])
        }
        return wrapXmlElement(domEl)
    }

    private fun createXmlAttributeObject(args: List<Any?>): ManagedObject {
        val (ns, local) = extractNsAndLocal(unwrapArg(args.getOrNull(0)))
        val valueStr = unwrapArg(args.getOrNull(1))?.toString().orEmpty()
        return ManagedObject("System.Xml.Linq.XAttribute").apply {
            hostState["name"] = local
            hostState["namespaceName"] = ns
            hostState["stringValue"] = valueStr
        }
    }

    private fun extractNsAndLocal(arg: Any?): Pair<String, String> = when (arg) {
        is ManagedObject -> {
            val ns = arg.hostState["namespaceName"]?.toString().orEmpty()
            val local = arg.hostState["localName"]?.toString()
                ?: arg.hostState["stringValue"]?.toString()?.substringAfter('}')
                ?: ""
            ns to local
        }
        is String -> {
            if (arg.startsWith('{') && '}' in arg) {
                val close = arg.indexOf('}')
                arg.substring(1, close) to arg.substring(close + 1)
            } else {
                "" to arg
            }
        }
        else -> "" to ""
    }

    private fun appendXmlContent(target: Element, rawContent: Any?) {
        val content = unwrapArg(rawContent) ?: return
        when (content) {
            is ManagedArray -> content.elements.forEach { appendXmlContent(target, it) }
            is List<*> -> content.forEach { appendXmlContent(target, it) }
            is ManagedObject -> when {
                content.typeFullName == "System.Xml.Linq.XAttribute" -> {
                    val attrLocal = content.hostState["name"]?.toString().orEmpty()
                    val attrNs = content.hostState["namespaceName"]?.toString().orEmpty()
                    val attrVal = content.hostState["stringValue"]?.toString().orEmpty()
                    if (attrLocal.isNotEmpty()) {
                        synchronized(xmlScratchDoc) {
                            if (attrLocal == "xmlns") {
                                target.setAttribute("xmlns", attrVal)
                            } else if (attrNs == "http://www.w3.org/2000/xmlns/") {
                                target.setAttribute("xmlns:$attrLocal", attrVal)
                            } else if (attrNs.isNotEmpty()) {
                                target.setAttributeNS(attrNs, attrLocal, attrVal)
                            } else {
                                target.setAttribute(attrLocal, attrVal)
                            }
                        }
                    }
                }
                content.typeFullName == "System.Xml.Linq.XElement" -> {
                    val childEl = content.hostState["xmlElement"] as? Element ?: return
                    synchronized(xmlScratchDoc) {
                        val imported = target.ownerDocument.importNode(childEl, true)
                        target.appendChild(imported)
                    }
                }
                content.hostState["list"] is List<*> -> {
                    (content.hostState["list"] as List<*>).forEach { appendXmlContent(target, it) }
                }
                else -> {
                    val txt = content.hostState["stringValue"]?.toString() ?: content.toString()
                    synchronized(xmlScratchDoc) {
                        target.appendChild(target.ownerDocument.createTextNode(txt))
                    }
                }
            }
            else -> {
                synchronized(xmlScratchDoc) {
                    target.appendChild(target.ownerDocument.createTextNode(content.toString()))
                }
            }
        }
    }

    private fun findAttributeValue(el: Element, wantedNs: String, wantedLocal: String): String? {
        if (wantedNs.isNotEmpty() && el.hasAttributeNS(wantedNs, wantedLocal)) {
            return el.getAttributeNS(wantedNs, wantedLocal)
        }
        if (wantedNs.isEmpty() && el.hasAttribute(wantedLocal)) {
            return el.getAttribute(wantedLocal)
        }
        val attrs = el.attributes
        for (i in 0 until attrs.length) {
            val a = attrs.item(i)
            val aLocal = a.localName ?: a.nodeName.substringAfter(':')
            val aNs = a.namespaceURI.orEmpty()
            if (aLocal == wantedLocal && (wantedNs.isEmpty() || aNs == wantedNs)) {
                return a.nodeValue
            }
        }
        return null
    }

    private fun serializeXmlElement(el: Element, inheritedDefaultNs: String): String {
        val sb = StringBuilder()
        appendXmlElementString(el, inheritedDefaultNs, sb)
        return sb.toString()
    }

    private fun appendXmlElementString(el: Element, inheritedDefaultNs: String, out: StringBuilder) {
        val prefix = el.prefix?.takeIf { it.isNotEmpty() }
        val local = el.localName ?: el.tagName.substringAfter(':')
        val tagName = if (prefix != null) "$prefix:$local" else local
        val ns = el.namespaceURI.orEmpty()
        out.append('<').append(tagName)

        var nextDefaultNs = inheritedDefaultNs
        val hasExplicitXmlns = el.hasAttribute("xmlns")
        if (prefix == null && ns != inheritedDefaultNs && !hasExplicitXmlns) {
            out.append(" xmlns=\"").append(escapeXmlAttr(ns)).append('"')
            nextDefaultNs = ns
        } else if (hasExplicitXmlns) {
            nextDefaultNs = el.getAttribute("xmlns")
        }

        val attrs = el.attributes
        for (i in 0 until attrs.length) {
            val a = attrs.item(i)
            val aName = a.nodeName
            if (aName == "xmlns" && !hasExplicitXmlns) continue
            out.append(' ').append(aName).append("=\"").append(escapeXmlAttr(a.nodeValue.orEmpty())).append('"')
        }

        val children = el.childNodes
        if (children.length == 0) {
            out.append("/>")
            return
        }
        out.append('>')
        for (i in 0 until children.length) {
            val child = children.item(i)
            when (child.nodeType) {
                org.w3c.dom.Node.ELEMENT_NODE -> appendXmlElementString(child as Element, nextDefaultNs, out)
                org.w3c.dom.Node.TEXT_NODE, org.w3c.dom.Node.CDATA_SECTION_NODE ->
                    out.append(escapeXmlText(child.nodeValue.orEmpty()))
            }
        }
        out.append("</").append(tagName).append('>')
    }

    private fun escapeXmlAttr(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun escapeXmlText(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun parseGuestXml(bytes: ByteArray, offset: Int): Element = try {
        XamlXml.newSecureBuilder().parse(ByteArrayInputStream(bytes, offset, bytes.size - offset)).documentElement
            ?: managedFault("System.Xml.XmlException")
    } catch (_: org.xml.sax.SAXException) {
        managedFault("System.Xml.XmlException")
    } catch (_: java.io.IOException) {
        managedFault("System.Xml.XmlException")
    }

    private fun extractExpandedXmlName(arg: Any?): String? = when (arg) {
        is String -> arg
        is ManagedObject -> if (arg.typeFullName == "System.Xml.Linq.XName") arg.hostState["stringValue"] as? String else null
        else -> null
    }

    private fun matchExpandedXmlName(el: Element, name: String): Boolean {
        val local = el.localName ?: el.tagName.substringAfter(':')
        val ns = el.namespaceURI.orEmpty()
        return name == if (ns.isEmpty()) local else "{$ns}$local"
    }

    private fun wrapXmlElement(el: Element): ManagedObject =
        ManagedObject("System.Xml.Linq.XElement").apply {
            hostState["xmlElement"] = el
            hostState["stringValue"] = el.textContent.orEmpty()
        }

    private fun childXmlElements(parent: Element?): List<Element> {
        if (parent == null) return emptyList()
        val out = ArrayList<Element>()
        var node = parent.firstChild
        while (node != null) {
            if (node is Element) out += node
            node = node.nextSibling
        }
        return out
    }

    private fun extractXmlLocalName(arg: Any?): String = when (arg) {
        null -> ""
        is ManagedObject -> arg.hostState["localName"]?.toString()
            ?: arg.hostState["stringValue"]?.toString()?.substringAfter('}')
            ?: ""
        else -> arg.toString().substringAfter('}')
    }

    private fun matchXmlName(el: Element, wanted: String): Boolean {
        if (wanted.isEmpty()) return true
        val local = el.localName ?: el.tagName.substringAfter(':')
        return local.equals(wanted, ignoreCase = false)
    }

    companion object {
        private const val MAX_XML_STREAM_BYTES = 1024 * 1024
        private const val DOTNET_EPOCH_TICKS = 621_355_968_000_000_000L
        private const val TICKS_PER_MS = 10_000L
    }
}

private const val MAX_WAIT_PUMP_DEPTH = 6
private const val WAIT_PUMP_BUDGET = 64
private const val MAX_IDLE_BLOCK_MS = 1500L
private const val MAX_THREAD_RESTARTS = 200

/**
 * Thrown by a blocking wait inside a cooperative guest thread. Deliberately not a
 * [SilverlightExecutionException], so guest catch/finally clauses can't swallow it.
 */
internal class GuestThreadParkedException(val handle: ManagedObject) :
    RuntimeException("Guest thread parked on wait handle", null, false, false)
