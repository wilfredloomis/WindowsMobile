package org.lumiax.runtimes.silverlight.host

import org.lumiax.runtime.RuntimeTrace
import org.lumiax.runtime.TraceStage
import org.lumiax.runtime.TraceOutcome
import org.lumiax.runtimes.silverlight.vm.ManagedArray
import org.lumiax.runtimes.silverlight.vm.ManagedDelegate
import org.lumiax.runtimes.silverlight.vm.ManagedObject
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 7 networking bridge for Windows Phone Silverlight's `WebClient` and
 * `System.Net.Http.HttpClient` APIs.
 *
 * All traffic goes through [transport] (HTTP(S) by default), is bounded by a
 * response-size limit, and is silently refused unless the package declared an
 * appropriate networking capability. Responses are delivered to the guest as
 * `DownloadStringCompleted`/`DownloadDataCompleted`/`UploadStringCompleted`
 * events posted through the Silverlight dispatcher.
 */
class NetworkBridge(
    private val dispatcher: SilverlightDispatcher,
    private val networkingAllowed: () -> Boolean = { true },
    private val onDiagnosticNote: (String) -> Unit = {},
    private val transport: NetworkTransport = JvmNetworkTransport(),
    private val onCompletionQueued: () -> Unit = {},
    private val trace: RuntimeTrace? = null,
) : AutoCloseable {
    data class Request(
        val url: String,
        val method: String = "GET",
        val headers: Map<String, String> = emptyMap(),
        val body: String? = null,
        val bodyBytes: ByteArray? = null,
        val contentType: String? = null,
        val userState: Any? = null,
    )

    data class Response(
        val statusCode: Int,
        val statusText: String,
        val bytes: ByteArray,
        val headers: Map<String, String>,
    )

    fun interface NetworkTransport {
        /** Build an inert request handle; no network I/O on the dispatcher thread. */
        fun prepare(request: Request): TransportCall
    }

    interface TransportCall {
        fun execute(): Response
        /** Nonblocking, thread-safe, and safe before execute starts. */
        fun cancel()
    }

    data class Completion(
        val operationId: Int,
        val request: Request,
        val response: Response?,
        val error: String?,
        val cancelled: Boolean = false,
    )

    private class Operation(val request: Request, val callback: ((Completion) -> Unit)?, val call: TransportCall) {
        lateinit var task: FutureTask<Unit>
    }

    private val lock = Any()
    private val operations = LinkedHashMap<Int, Operation>()
    private val pendingCompletions = ArrayDeque<Completion>()
    private val nextId = AtomicInteger(1)
    private var closed = false
    private val workers = ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, ArrayBlockingQueue(14)) { task ->
        Thread(task, "LumiaX network").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

    val isNetworkingAllowed: Boolean get() = networkingAllowed()
    val pendingRequestCount: Int get() = synchronized(lock) { operations.size }

    fun beginRequest(request: Request, onCompleted: ManagedDelegate?): Int = beginHostRequest(request,
        onCompleted?.let { delegate -> { completion -> dispatchCompletion(completion, delegate) } },
    )

    internal fun beginHostRequest(request: Request, onCompleted: ((Completion) -> Unit)?): Int {
        if (synchronized(lock) { closed }) return 0
        trace?.record(TraceStage.REQUEST, TraceOutcome.BEGIN)
        if (!networkingAllowed()) {
            trace?.record(TraceStage.REQUEST, TraceOutcome.DENIED)
            onDiagnosticNote("Network request blocked: ID_CAP_NETWORKING is not declared")
            enqueue(Completion(0, request, null, "Network access denied: ID_CAP_NETWORKING is not declared."), onCompleted)
            return 0
        }
        val call = try {
            transport.prepare(request)
        } catch (e: Exception) {
            enqueue(Completion(0, request, null, "Invalid network request: ${e.javaClass.simpleName}"), onCompleted)
            return 0
        }
        val id = nextId.getAndIncrement()
        val operation = Operation(request, onCompleted, call)
        operation.task = FutureTask {
            val completion = try {
                val response = call.execute()
                if (response.statusCode in 200..299) Completion(id, request, response, null)
                else Completion(id, request, response, "HTTP ${response.statusCode}")
            } catch (e: Exception) {
                Completion(id, request, null, "Network request failed: ${e.javaClass.simpleName}")
            }
            enqueue(completion, onCompleted, operation)
        }
        val accepted = synchronized(lock) {
            if (closed || operations.size >= MAX_PENDING) false else {
                operations[id] = operation
                try {
                    workers.execute(operation.task)
                    true
                } catch (_: RejectedExecutionException) {
                    operations.remove(id)
                    false
                }
            }
        }
        if (!accepted) {
            call.cancel()
            enqueue(Completion(0, request, null, "Network queue is full."), onCompleted)
            return 0
        }
        return id
    }

    fun cancelAsync(id: Int): Boolean {
        val operation = synchronized(lock) { operations.remove(id) } ?: return false
        stop(operation)
        trace?.record(TraceStage.REQUEST, TraceOutcome.CANCELLED)
        enqueue(Completion(id, operation.request, null, null, cancelled = true), operation.callback)
        return true
    }

    private fun stop(operation: Operation) {
        operation.call.cancel()
        operation.task.cancel(true)
        workers.remove(operation.task)
    }

    override fun close() {
        val active = synchronized(lock) {
            if (closed) return
            closed = true
            pendingCompletions.clear()
            operations.values.toList().also { operations.clear() }
        }
        active.forEach(::stop)
        workers.shutdownNow()
    }

    private fun enqueue(completion: Completion, callback: ((Completion) -> Unit)?, operation: Operation? = null) {
        val queued = synchronized(lock) {
            if (closed || (operation != null && operations[completion.operationId] !== operation)) return
            trace?.record(TraceStage.RESPONSE, when {
                completion.cancelled -> TraceOutcome.CANCELLED
                completion.error != null || (completion.response?.statusCode ?: 0) !in 200..299 -> TraceOutcome.FAILED
                else -> TraceOutcome.OK
            })
            // Cap retained response bodies even if a host never polls the completion queue.
            if (callback == null) {
                if (operation != null) operations.remove(completion.operationId)
                if (pendingCompletions.size == MAX_PENDING) pendingCompletions.removeFirst()
                pendingCompletions.addLast(completion)
                false
            } else {
                dispatcher.beginInvoke {
                    val deliver = synchronized(lock) {
                        !closed && (operation == null || operations.remove(completion.operationId, operation))
                    }
                    if (deliver) {
                        try {
                            callback(completion)
                            trace?.record(TraceStage.CALLBACK, TraceOutcome.OK)
                        } catch (e: Exception) {
                            trace?.record(TraceStage.CALLBACK, TraceOutcome.FAILED)
                            throw e
                        }
                    }
                }
                true
            }
        }
        if (queued) onCompletionQueued()
    }

    /** Consumes the next completion for hosts without a guest callback. */
    fun pollCompletion(): Completion? = synchronized(lock) { pendingCompletions.pollFirst() }

    private fun dispatchCompletion(completion: Completion, callback: ManagedDelegate) {
        val args = listOf(
            ManagedObject("System.Object").apply {
                hostState["networkCompletion"] = completion
            },
            buildCompletedEventArgs(completion),
        )
        // The VM is supplied by the session's delegate callback; callers bridge it via onDispatchCompletion.
        onDispatchCompletion?.invoke(callback, args)
    }

    /** Set by the session so completions re-enter the sandboxed CIL VM. */
    var onDispatchCompletion: ((ManagedDelegate, List<Any?>) -> Unit)? = null

    fun buildCompletedEventArgs(
        completion: Completion,
        event: String = "DownloadStringCompleted",
    ): ManagedObject = ManagedObject("System.Net.${event}EventArgs").apply {
            hostState["error"] = completion.error
            hostState["cancelled"] = completion.cancelled
            hostState["result"] = completion.response?.let { response ->
                if (event == "DownloadDataCompleted") ManagedArray("System.Byte", response.bytes.size) { 0 }.also { array ->
                    response.bytes.forEachIndexed { i, byte -> array.elements[i] = byte.toInt() and 255 }
                } else String(response.bytes, StandardCharsets.UTF_8)
            }
            hostState["response"] = completion.response
            hostState["userState"] = completion.request.userState
        }

    fun createWebClientObject(): ManagedObject = ManagedObject("System.Net.WebClient").apply {
        hostState["headers"] = LinkedHashMap<String, String>()
    }

    fun createHttpClientObject(): ManagedObject =
        ManagedObject("System.Net.Http.HttpClient")

    companion object {
        private const val MAX_PENDING = 16
        const val DEFAULT_MAX_RESPONSE_BYTES = 2 * 1024 * 1024

        fun capabilityGranted(capabilities: List<String>): Boolean =
            capabilities.any { it.equals("ID_CAP_NETWORKING", ignoreCase = true) } ||
                capabilities.any {
                    it.equals("internetClient", ignoreCase = true) ||
                        it.equals("internetClientServer", ignoreCase = true)
                }
    }
}

/** HTTP(S) transport with a real call cancellation handle and bounded reads. */
class JvmNetworkTransport(
    private val maxResponseBytes: Int = NetworkBridge.DEFAULT_MAX_RESPONSE_BYTES,
    private val client: OkHttpClient = defaultClient,
) : NetworkBridge.NetworkTransport {
    override fun prepare(request: NetworkBridge.Request): NetworkBridge.TransportCall {
        val method = request.method.uppercase(Locale.ROOT)
        val builder = okhttp3.Request.Builder().url(request.url.trim())
        request.headers.forEach { (key, value) -> builder.header(key, value) }
        val mediaType = request.contentType?.toMediaTypeOrNull()
        val body = when {
            request.bodyBytes != null -> request.bodyBytes.toRequestBody(mediaType)
            request.body != null -> request.body.toRequestBody(mediaType)
            method == "POST" || method == "PUT" -> ByteArray(0).toRequestBody(mediaType)
            else -> null
        }
        val call = client.newCall(builder.method(method, body).build())
        return object : NetworkBridge.TransportCall {
            override fun cancel() = call.cancel()
            override fun execute(): NetworkBridge.Response = readResponse(call)
        }
    }

    private fun readResponse(call: Call): NetworkBridge.Response = call.execute().use { response ->
        val bytes = ByteArrayOutputStream()
        response.body?.byteStream()?.use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                check(read <= maxResponseBytes - bytes.size()) { "Network response exceeds the byte limit" }
                bytes.write(buffer, 0, read)
            }
        }
        NetworkBridge.Response(response.code, response.message, bytes.toByteArray(),
            response.headers.toMultimap().mapValues { it.value.joinToString(", ") })
    }

    private companion object {
        val defaultClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .followSslRedirects(false)
            .build()
    }
}
