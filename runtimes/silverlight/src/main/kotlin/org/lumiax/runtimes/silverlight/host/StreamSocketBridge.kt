package org.lumiax.runtimes.silverlight.host

import org.lumiax.runtime.RuntimeTrace
import org.lumiax.runtime.TraceOutcome
import org.lumiax.runtime.TraceStage
import org.lumiax.runtimes.silverlight.vm.ManagedArray
import org.lumiax.runtimes.silverlight.vm.ManagedObject
import org.lumiax.runtimes.silverlight.vm.SilverlightExecutionException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Shared continuation & completion coordinator for guest `System.Threading.Tasks.Task`
 * and WinRT-in-Silverlight `IAsyncAction` / `IAsyncOperation<T>` state machines.
 */
object GuestTaskContinuations {
    private data class RegisteredContinuation(
        val dispatcher: SilverlightDispatcher,
        val onQueued: (() -> Unit)?,
        val action: () -> Unit,
    )

    private val delayTimer: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "LumiaX-TaskDelay").apply { isDaemon = true }
        }
    }

    fun createTask(
        typeName: String = "System.Threading.Tasks.Task",
        completed: Boolean = false,
        result: Any? = null,
    ): ManagedObject = ManagedObject(typeName).apply {
        hostState["completed"] = completed
        if (result != null || completed) {
            hostState["result"] = result
        }
    }

    fun isCompleted(task: ManagedObject?): Boolean {
        if (task == null) return true
        return synchronized(task) { task.hostState["completed"] != false }
    }

    fun addContinuation(
        task: ManagedObject,
        dispatcher: SilverlightDispatcher,
        onQueued: (() -> Unit)? = null,
        action: () -> Unit,
    ) {
        val immediate = synchronized(task) {
            if (task.hostState["completed"] != false) {
                true
            } else {
                @Suppress("UNCHECKED_CAST")
                val list = task.hostState.getOrPut("continuations") {
                    ArrayList<RegisteredContinuation>()
                } as MutableList<RegisteredContinuation>
                list += RegisteredContinuation(dispatcher, onQueued, action)
                false
            }
        }
        if (immediate) {
            dispatcher.beginInvoke(action)
            onQueued?.invoke()
        }
    }

    fun complete(task: ManagedObject, result: Any? = null) {
        val pending = synchronized(task) {
            if (task.hostState["completed"] == true) return
            task.hostState["result"] = result
            task.hostState["completed"] = true
            drainContinuationsLocked(task)
        }
        fireContinuations(pending)
    }

    fun fail(task: ManagedObject, exception: Any) {
        val pending = synchronized(task) {
            if (task.hostState["completed"] == true) return
            task.hostState["exception"] = exception
            task.hostState["completed"] = true
            drainContinuationsLocked(task)
        }
        fireContinuations(pending)
    }

    fun cancel(task: ManagedObject) {
        val pending = synchronized(task) {
            if (task.hostState["completed"] == true) return
            task.hostState["cancelled"] = true
            task.hostState["completed"] = true
            drainContinuationsLocked(task)
        }
        fireContinuations(pending)
    }

    fun getResultOrThrow(task: ManagedObject?): Any? {
        if (task == null) return null
        val (ex, cancelled, res) = synchronized(task) {
            Triple(task.hostState["exception"], task.hostState["cancelled"] == true, task.hostState["result"])
        }
        if (ex != null) {
            val msg = (ex as? ManagedObject)?.hostState?.get("message")?.toString()
                ?: (ex as? ManagedObject)?.hostState?.get("stringValue")?.toString()
                ?: ex.toString()
            throw SilverlightExecutionException(msg, guestException = ex)
        }
        if (cancelled) {
            val cancelObj = ManagedObject("System.OperationCanceledException").apply {
                hostState["message"] = "The operation was canceled."
                hostState["stringValue"] = "The operation was canceled."
            }
            throw SilverlightExecutionException("System.OperationCanceledException", guestException = cancelObj)
        }
        return res
    }

    fun registerCancellationCallback(ctsSource: ManagedObject?, callback: () -> Unit) {
        if (ctsSource == null) return
        val alreadyCancelled = synchronized(ctsSource) {
            if (ctsSource.hostState["cancelled"] == true) {
                true
            } else {
                @Suppress("UNCHECKED_CAST")
                val list = ctsSource.hostState.getOrPut("cancelCallbacks") {
                    ArrayList<() -> Unit>()
                } as MutableList<() -> Unit>
                list += callback
                false
            }
        }
        if (alreadyCancelled) callback()
    }

    fun triggerCancellationSource(ctsSource: ManagedObject?) {
        if (ctsSource == null) return
        val callbacks = synchronized(ctsSource) {
            ctsSource.hostState["cancelled"] = true
            @Suppress("UNCHECKED_CAST")
            val list = (ctsSource.hostState.remove("cancelCallbacks") as? List<() -> Unit>).orEmpty()
            list
        }
        for (cb in callbacks) {
            runCatching { cb() }
        }
    }

    fun scheduleDelayTask(
        delayMs: Long,
        cancellationToken: ManagedObject?,
        onCompleted: (() -> Unit)? = null,
    ): ManagedObject {
        val cts = cancellationToken?.hostState?.get("source") as? ManagedObject
        if (cts?.hostState?.get("cancelled") == true) {
            return createTask(completed = false).also { cancel(it) }
        }
        if (delayMs <= 0L) {
            return createTask(completed = true, result = null)
        }
        val task = createTask(completed = false)
        val callbackFired = AtomicBoolean(false)
        fun fireOnCompletedOnce() {
            if (callbackFired.compareAndSet(false, true)) onCompleted?.invoke()
        }
        val future = delayTimer.schedule({
            complete(task, null)
            fireOnCompletedOnce()
        }, delayMs.coerceAtMost(MAX_DELAY_MS), TimeUnit.MILLISECONDS)
        if (cts != null) {
            registerCancellationCallback(cts) {
                // If the timer already fired, cancel() is false and complete()/callback have
                // already run. Only the winner of the timer/cancellation race invokes
                // onCompleted, so guest continuations are not resumed twice.
                if (future.cancel(false)) {
                    cancel(task)
                    fireOnCompletedOnce()
                }
            }
        }
        return task
    }

    private fun drainContinuationsLocked(task: ManagedObject): List<RegisteredContinuation> {
        @Suppress("UNCHECKED_CAST")
        return (task.hostState.remove("continuations") as? List<RegisteredContinuation>).orEmpty()
    }

    private fun fireContinuations(continuations: List<RegisteredContinuation>) {
        for (cont in continuations) {
            cont.dispatcher.beginInvoke(cont.action)
            cont.onQueued?.invoke()
        }
    }

    private const val MAX_DELAY_MS = 300_000L
}

/**
 * Windows Phone Silverlight 8.1 `Windows.Networking.Sockets.StreamSocket`,
 * `Windows.Storage.Streams.DataReader`, and `Windows.Storage.Streams.DataWriter`
 * host bridge supporting TCP connections, full-duplex streaming reads/writes,
 * and in-place STARTTLS (`UpgradeToSslAsync`) for protocols such as XMPP.
 */
class StreamSocketBridge(
    private val dispatcher: SilverlightDispatcher,
    private val networkingAllowed: () -> Boolean = { true },
    private val onDiagnosticNote: (String) -> Unit = {},
    private val transport: SocketTransport = JvmSocketTransport(),
    private val onAsyncWorkQueued: () -> Unit = {},
    private val trace: RuntimeTrace? = null,
) : AutoCloseable {

    interface SocketChannel : Closeable {
        val inputStream: InputStream
        val outputStream: OutputStream
        fun setKeepAlive(enabled: Boolean) {}
        fun upgradeToTls(validationHost: String)
    }

    fun interface SocketTransport {
        fun connect(host: String, port: Int, keepAlive: Boolean, tlsOnConnect: Boolean): SocketChannel
    }

    private class SocketSession(val id: Int) : Closeable {
        val readExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
            Thread(r, "LumiaX-SocketRead-$id").apply { isDaemon = true }
        }
        val writeExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
            Thread(r, "LumiaX-SocketWrite-$id").apply { isDaemon = true }
        }
        @Volatile var keepAlive: Boolean = false
        @Volatile var channel: SocketChannel? = null
        val closed = AtomicBoolean(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { channel?.close() }
            channel = null
            readExecutor.shutdownNow()
            writeExecutor.shutdownNow()
        }
    }

    private class ReaderState(val inputObj: ManagedObject) {
        val buffer = ArrayDeque<Byte>()
        @Volatile var partial: Boolean = false
        @Volatile var detached: Boolean = false
        /** Windows.Storage.Streams.UnicodeEncoding: 0 = UTF-8, 1 = UTF-16LE, 2 = UTF-16BE. */
        @Volatile var unicodeEncoding: Int = 0
    }

    private class WriterState(val outputObj: ManagedObject) {
        val staged = ByteArrayOutputStream()
        @Volatile var detached: Boolean = false
        /** Windows.Storage.Streams.UnicodeEncoding: 0 = UTF-8, 1 = UTF-16LE, 2 = UTF-16BE. */
        @Volatile var unicodeEncoding: Int = 0
    }

    private val nextId = AtomicInteger(1)
    private val sockets = ConcurrentHashMap<Int, SocketSession>()
    private val socketsLock = Any()
    private val closed = AtomicBoolean(false)

    fun notifyAsyncWorkQueued() = onAsyncWorkQueued()

    fun createStreamSocket(): ManagedObject {
        val id = nextId.getAndIncrement()
        // Create the executors only when the session can actually be registered. A socket
        // rejected by the open-socket cap must not leak two unattached executor threads.
        synchronized(socketsLock) {
            if (!closed.get() && sockets.size < MAX_OPEN_SOCKETS) {
                sockets[id] = SocketSession(id)
            }
        }
        val socketObj = ManagedObject("Windows.Networking.Sockets.StreamSocket")
        val controlObj = ManagedObject("Windows.Networking.Sockets.StreamSocketControl").apply {
            hostState["socketSessionId"] = id
        }
        val inputObj = ManagedObject("Windows.Storage.Streams.IInputStream").apply {
            hostState["socketSessionId"] = id
        }
        val outputObj = ManagedObject("Windows.Storage.Streams.IOutputStream").apply {
            hostState["socketSessionId"] = id
        }
        socketObj.hostState["socketSessionId"] = id
        socketObj.hostState["control"] = controlObj
        socketObj.hostState["inputStream"] = inputObj
        socketObj.hostState["outputStream"] = outputObj
        return socketObj
    }

    fun setKeepAlive(controlObj: ManagedObject, enabled: Boolean) {
        val id = controlObj.hostState["socketSessionId"] as? Int ?: return
        val session = sockets[id] ?: return
        session.keepAlive = enabled
        runCatching { session.channel?.setKeepAlive(enabled) }
    }

    fun getKeepAlive(controlObj: ManagedObject): Boolean {
        val id = controlObj.hostState["socketSessionId"] as? Int ?: return false
        return sockets[id]?.keepAlive == true
    }

    fun connectAsync(
        socketObj: ManagedObject,
        host: String,
        serviceOrPort: String,
        protectionLevel: Int,
    ): ManagedObject {
        val op = GuestTaskContinuations.createTask("Windows.Foundation.IAsyncAction", completed = false)
        trace?.record(TraceStage.REQUEST, TraceOutcome.BEGIN)
        if (closed.get()) {
            GuestTaskContinuations.fail(op, makeException("System.ObjectDisposedException", "StreamSocket bridge is closed."))
            return op
        }
        if (!networkingAllowed()) {
            trace?.record(TraceStage.REQUEST, TraceOutcome.DENIED)
            onDiagnosticNote("StreamSocket blocked: ID_CAP_NETWORKING is not declared")
            GuestTaskContinuations.fail(
                op,
                makeException("System.UnauthorizedAccessException", "Network access denied: ID_CAP_NETWORKING is not declared."),
            )
            return op
        }
        val id = socketObj.hostState["socketSessionId"] as? Int
        val session = id?.let { sockets[it] }
        if (session == null || session.closed.get()) {
            GuestTaskContinuations.fail(
                op,
                makeException("System.InvalidOperationException", "StreamSocket limit exceeded or socket already disposed."),
            )
            return op
        }
        val trimmedHost = host.trim()
        val port = serviceOrPort.trim().toIntOrNull()
        if (trimmedHost.isEmpty() || port == null || port !in 1..65535) {
            GuestTaskContinuations.fail(
                op,
                makeException("System.ArgumentException", "Invalid host or TCP port."),
            )
            return op
        }
        val tlsOnConnect = protectionLevel != 0 // 0 == SocketProtectionLevel.PlainSocket
        session.writeExecutor.execute {
            try {
                val connected = transport.connect(trimmedHost, port, session.keepAlive, tlsOnConnect)
                if (session.closed.get()) {
                    runCatching { connected.close() }
                    GuestTaskContinuations.cancel(op)
                } else {
                    session.channel = connected
                    trace?.record(TraceStage.RESPONSE, TraceOutcome.OK)
                    GuestTaskContinuations.complete(op, null)
                }
            } catch (e: Exception) {
                trace?.record(TraceStage.RESPONSE, TraceOutcome.FAILED)
                GuestTaskContinuations.fail(
                    op,
                    makeException("System.IO.IOException", e.message ?: e.javaClass.simpleName),
                )
            }
        }
        return op
    }

    fun upgradeToSslAsync(
        socketObj: ManagedObject,
        protectionLevel: Int,
        validationHost: String,
    ): ManagedObject {
        val op = GuestTaskContinuations.createTask("Windows.Foundation.IAsyncAction", completed = false)
        val id = socketObj.hostState["socketSessionId"] as? Int
        val session = id?.let { sockets[it] }
        if (session == null || session.closed.get()) {
            GuestTaskContinuations.fail(op, makeException("System.ObjectDisposedException", "StreamSocket is closed."))
            return op
        }
        if (protectionLevel == 0) {
            GuestTaskContinuations.complete(op, null)
            return op
        }
        session.writeExecutor.execute {
            try {
                val ch = session.channel
                    ?: throw IllegalStateException("StreamSocket is not connected.")
                ch.upgradeToTls(validationHost.trim())
                GuestTaskContinuations.complete(op, null)
            } catch (e: Exception) {
                GuestTaskContinuations.fail(
                    op,
                    makeException("System.Security.Authentication.AuthenticationException", e.message ?: e.javaClass.simpleName),
                )
            }
        }
        return op
    }

    fun disposeSocket(socketObj: ManagedObject) {
        val id = socketObj.hostState["socketSessionId"] as? Int ?: return
        synchronized(socketsLock) { sockets.remove(id) }?.close()
    }

    // --- DataReader --------------------------------------------------------

    fun createDataReader(inputObj: ManagedObject): ManagedObject =
        ManagedObject("Windows.Storage.Streams.DataReader").apply {
            hostState["readerState"] = ReaderState(inputObj)
        }

    fun setReaderInputStreamOptions(readerObj: ManagedObject, options: Int) {
        val state = readerObj.hostState["readerState"] as? ReaderState ?: return
        state.partial = (options and 1) != 0 // InputStreamOptions.Partial == 1
    }

    fun setReaderUnicodeEncoding(readerObj: ManagedObject, encoding: Int) {
        val state = readerObj.hostState["readerState"] as? ReaderState ?: return
        state.unicodeEncoding = encoding.coerceIn(0, 2)
    }

    fun readerUnicodeEncoding(readerObj: ManagedObject): Int =
        (readerObj.hostState["readerState"] as? ReaderState)?.unicodeEncoding ?: 0

    fun unconsumedBufferLength(readerObj: ManagedObject): Int {
        val state = readerObj.hostState["readerState"] as? ReaderState ?: return 0
        return synchronized(state.buffer) { state.buffer.size }
    }

    fun loadAsync(readerObj: ManagedObject, requestedCount: Int): ManagedObject {
        val op = GuestTaskContinuations.createTask("Windows.Storage.Streams.DataReaderLoadOperation", completed = false)
        val state = readerObj.hostState["readerState"] as? ReaderState
        if (state == null || state.detached) {
            GuestTaskContinuations.complete(op, 0)
            return op
        }
        val cap = requestedCount.coerceIn(0, MAX_READ_CHUNK_BYTES)
        if (cap == 0) {
            GuestTaskContinuations.complete(op, 0)
            return op
        }

        // In-memory stream wrapped via WindowsRuntimeStreamExtensions.AsInputStream
        val memoryStream = state.inputObj.hostState["backingByteStream"] as? InputStream
        if (memoryStream != null) {
            val chunk = ByteArray(cap)
            val n = runCatching { memoryStream.read(chunk, 0, cap) }.getOrDefault(-1)
            val added = if (n > 0) {
                synchronized(state.buffer) {
                    for (i in 0 until n) state.buffer.addLast(chunk[i])
                }
                n
            } else {
                0
            }
            GuestTaskContinuations.complete(op, added)
            return op
        }

        val sessionId = state.inputObj.hostState["socketSessionId"] as? Int
        val session = sessionId?.let { sockets[it] }
        if (session == null || session.closed.get()) {
            GuestTaskContinuations.complete(op, 0)
            return op
        }
        session.readExecutor.execute {
            try {
                val ch = session.channel
                if (ch == null || session.closed.get()) {
                    GuestTaskContinuations.complete(op, 0)
                    return@execute
                }
                val input = ch.inputStream
                val temp = ByteArray(cap)
                var total = 0
                if (state.partial) {
                    val n = input.read(temp, 0, cap)
                    if (n > 0) total = n
                } else {
                    while (total < cap) {
                        val n = input.read(temp, total, cap - total)
                        if (n <= 0) break
                        total += n
                    }
                }
                if (total > 0) {
                    synchronized(state.buffer) {
                        if (state.buffer.size + total > MAX_READER_BUFFER_BYTES) {
                            throw IllegalStateException("DataReader buffer limit exceeded")
                        }
                        for (i in 0 until total) state.buffer.addLast(temp[i])
                    }
                }
                GuestTaskContinuations.complete(op, total)
            } catch (e: Exception) {
                if (session.closed.get()) {
                    GuestTaskContinuations.complete(op, 0)
                } else {
                    GuestTaskContinuations.fail(
                        op,
                        makeException("System.IO.IOException", e.message ?: e.javaClass.simpleName),
                    )
                }
            }
        }
        return op
    }

    fun readBytes(readerObj: ManagedObject, target: ManagedArray) {
        val state = readerObj.hostState["readerState"] as? ReaderState ?: return
        synchronized(state.buffer) {
            for (i in 0 until target.length) {
                val b = if (state.buffer.isEmpty()) 0 else (state.buffer.removeFirst().toInt() and 0xff)
                target.elements[i] = b
            }
        }
    }

    fun readString(readerObj: ManagedObject, codeUnitCount: Int): String {
        val state = readerObj.hostState["readerState"] as? ReaderState ?: return ""
        val count = codeUnitCount.coerceAtLeast(0)
        val encoding = state.unicodeEncoding
        val bytes = synchronized(state.buffer) {
            // WinRT counts "code units" in the reader's UnicodeEncoding: one byte for UTF-8,
            // two bytes for UTF-16LE/BE. Do not treat every count as a UTF-8 byte count.
            val requestedBytes = if (encoding == 0) {
                count.toLong()
            } else {
                count.toLong() * 2L
            }.coerceAtMost(state.buffer.size.toLong()).toInt()
            ByteArray(requestedBytes) { state.buffer.removeFirst() }
        }
        return when (encoding) {
            1 -> String(bytes, StandardCharsets.UTF_16LE)
            2 -> String(bytes, StandardCharsets.UTF_16BE)
            else -> String(bytes, StandardCharsets.UTF_8)
        }
    }

    fun detachReaderStream(readerObj: ManagedObject): ManagedObject? {
        val state = readerObj.hostState["readerState"] as? ReaderState ?: return null
        state.detached = true
        return state.inputObj
    }

    fun disposeReader(readerObj: ManagedObject) {
        val state = readerObj.hostState["readerState"] as? ReaderState ?: return
        synchronized(state.buffer) { state.buffer.clear() }
        state.detached = true
        // A DataReader may share its input endpoint with a DataWriter (and with the owning
        // StreamSocket). Disposing one wrapper must not close the other endpoint; the
        // StreamSocket's own Dispose owns the session lifetime.
    }

    // --- DataWriter --------------------------------------------------------

    fun createDataWriter(outputObj: ManagedObject): ManagedObject =
        ManagedObject("Windows.Storage.Streams.DataWriter").apply {
            hostState["writerState"] = WriterState(outputObj)
        }

    fun setWriterUnicodeEncoding(writerObj: ManagedObject, encoding: Int) {
        val state = writerObj.hostState["writerState"] as? WriterState ?: return
        state.unicodeEncoding = encoding.coerceIn(0, 2)
    }

    fun writerUnicodeEncoding(writerObj: ManagedObject): Int =
        (writerObj.hostState["writerState"] as? WriterState)?.unicodeEncoding ?: 0

    fun measureString(writerObj: ManagedObject, value: String): Int {
        val state = writerObj.hostState["writerState"] as? WriterState ?: return 0
        return if (state.unicodeEncoding == 0) {
            value.toByteArray(StandardCharsets.UTF_8).size
        } else {
            value.length
        }
    }

    fun writeString(writerObj: ManagedObject, value: String): Int {
        val state = writerObj.hostState["writerState"] as? WriterState ?: return 0
        val encoding = state.unicodeEncoding
        val bytes = when (encoding) {
            1 -> value.toByteArray(StandardCharsets.UTF_16LE)
            2 -> value.toByteArray(StandardCharsets.UTF_16BE)
            else -> value.toByteArray(StandardCharsets.UTF_8)
        }
        synchronized(state.staged) {
            state.staged.write(bytes)
        }
        // WriteString/MeasureString report code units, not bytes: UTF-8 uses one byte per
        // unit while UTF-16 uses one 16-bit unit (including surrogate pairs).
        return if (encoding == 0) bytes.size else value.length
    }

    fun writeBytes(writerObj: ManagedObject, array: ManagedArray) {
        val state = writerObj.hostState["writerState"] as? WriterState ?: return
        val bytes = ByteArray(array.length) { idx -> ((array.elements[idx] as? Number)?.toInt() ?: 0).toByte() }
        synchronized(state.staged) {
            state.staged.write(bytes)
        }
    }

    fun storeAsync(writerObj: ManagedObject): ManagedObject {
        val op = GuestTaskContinuations.createTask("Windows.Storage.Streams.DataWriterStoreOperation", completed = false)
        val state = writerObj.hostState["writerState"] as? WriterState
        if (state == null || state.detached) {
            GuestTaskContinuations.complete(op, 0)
            return op
        }
        val payload = synchronized(state.staged) {
            val b = state.staged.toByteArray()
            state.staged.reset()
            b
        }
        val memoryOut = state.outputObj.hostState["backingOutputStream"] as? OutputStream
        if (memoryOut != null) {
            runCatching {
                memoryOut.write(payload)
                memoryOut.flush()
            }
            GuestTaskContinuations.complete(op, payload.size)
            return op
        }
        val sessionId = state.outputObj.hostState["socketSessionId"] as? Int
        val session = sessionId?.let { sockets[it] }
        if (session == null || session.closed.get()) {
            GuestTaskContinuations.fail(op, makeException("System.ObjectDisposedException", "StreamSocket is closed."))
            return op
        }
        session.writeExecutor.execute {
            try {
                val ch = session.channel
                    ?: throw IllegalStateException("StreamSocket is not connected.")
                if (payload.isNotEmpty()) {
                    ch.outputStream.write(payload)
                }
                ch.outputStream.flush()
                GuestTaskContinuations.complete(op, payload.size)
            } catch (e: Exception) {
                GuestTaskContinuations.fail(
                    op,
                    makeException("System.IO.IOException", e.message ?: e.javaClass.simpleName),
                )
            }
        }
        return op
    }

    fun detachWriterStream(writerObj: ManagedObject): ManagedObject? {
        val state = writerObj.hostState["writerState"] as? WriterState ?: return null
        state.detached = true
        return state.outputObj
    }

    fun disposeWriter(writerObj: ManagedObject) {
        val state = writerObj.hostState["writerState"] as? WriterState ?: return
        synchronized(state.staged) { state.staged.reset() }
        state.detached = true
        // See disposeReader(): DataWriter and DataReader can share one StreamSocket session,
        // so closing it here would tear down the peer endpoint.
    }

    /** Wraps a managed `MemoryStream` / byte buffer as a WinRT `IInputStream`. */
    fun wrapBytesAsInputStream(bytes: ByteArray): ManagedObject =
        ManagedObject("Windows.Storage.Streams.IInputStream").apply {
            hostState["backingBytes"] = bytes
            hostState["backingByteStream"] = ByteArrayInputStream(bytes)
        }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val active = synchronized(socketsLock) {
            val all = sockets.values.toList()
            sockets.clear()
            all
        }
        for (s in active) s.close()
    }

    private fun makeException(typeName: String, message: String): ManagedObject =
        ManagedObject(typeName).apply {
            hostState["message"] = message
            hostState["stringValue"] = message
        }

    companion object {
        const val MAX_OPEN_SOCKETS = 8
        const val MAX_READ_CHUNK_BYTES = 256 * 1024
        const val MAX_READER_BUFFER_BYTES = 2 * 1024 * 1024
    }
}

/** Real TCP + STARTTLS transport backed by `java.net.Socket` and `SSLSocketFactory`. */
class JvmSocketTransport(
    private val connectTimeoutMs: Int = 10_000,
    private val sslSocketFactoryProvider: () -> SSLSocketFactory = { SSLSocketFactory.getDefault() as SSLSocketFactory },
    private val verifyHostname: Boolean = true,
) : StreamSocketBridge.SocketTransport {

    override fun connect(
        host: String,
        port: Int,
        keepAlive: Boolean,
        tlsOnConnect: Boolean,
    ): StreamSocketBridge.SocketChannel {
        val raw = Socket()
        raw.keepAlive = keepAlive
        raw.tcpNoDelay = true
        raw.connect(InetSocketAddress(host, port), connectTimeoutMs)
        val channel = JvmSocketChannel(raw, sslSocketFactoryProvider, verifyHostname, host)
        if (tlsOnConnect) {
            try {
                channel.upgradeToTls(host)
            } catch (e: Exception) {
                runCatching { channel.close() }
                throw e
            }
        }
        return channel
    }

    private class JvmSocketChannel(
        @Volatile private var activeSocket: Socket,
        private val sslFactoryProvider: () -> SSLSocketFactory,
        private val verifyHostname: Boolean,
        private val connectedHost: String,
    ) : StreamSocketBridge.SocketChannel {
        @Volatile override var inputStream: InputStream = activeSocket.getInputStream()
            private set
        @Volatile override var outputStream: OutputStream = activeSocket.getOutputStream()
            private set

        override fun setKeepAlive(enabled: Boolean) {
            runCatching { activeSocket.keepAlive = enabled }
        }

        override fun upgradeToTls(validationHost: String) {
            val base = activeSocket
            // Reverse DNS is attacker-influenced and must never stand in for the requested host.
            // Prefer the caller's validation host, then the host originally connected to, and
            // fail closed for verification when neither is usable.
            val targetHost = validationHost.trim().ifBlank { connectedHost.trim() }
            if (verifyHostname && targetHost.isBlank()) {
                throw IllegalStateException("TLS hostname verification requires a non-empty validation host")
            }
            val ssl = sslFactoryProvider().createSocket(base, targetHost, base.port, true) as SSLSocket
            if (verifyHostname) {
                val params: SSLParameters = ssl.sslParameters
                params.endpointIdentificationAlgorithm = "HTTPS"
                ssl.sslParameters = params
            }
            ssl.startHandshake()
            activeSocket = ssl
            inputStream = ssl.inputStream
            outputStream = ssl.outputStream
        }

        override fun close() {
            runCatching { activeSocket.close() }
        }
    }
}
