package org.lumiax.runtimes.winrt.async

import org.lumiax.runtimes.winrt.abi.BaseWinRtObject
import org.lumiax.runtimes.winrt.abi.WinRtException
import org.lumiax.runtimes.winrt.abi.WinRtGuid
import org.lumiax.runtimes.winrt.abi.WinRtHResult
import org.lumiax.runtimes.winrt.projection.WinRtParameterizedType
import java.util.PriorityQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** WinRT `Windows.Foundation.AsyncStatus` enumeration. */
enum class AsyncStatus(val abiValue: Int) {
    STARTED(0),
    COMPLETED(1),
    CANCELED(2),
    ERROR(3),
}

/** WinRT `Windows.Foundation.IAsyncInfo` contract. */
interface WinRtAsyncInfo {
    val id: Int
    val status: AsyncStatus
    val errorCode: Int
    fun cancel()
    fun close()
}

/**
 * Genuine state-machine implementation of `Windows.Foundation.IAsyncAction`.
 * Supports deferred completion, cancellation, error propagation, and single-shot
 * completion handler delivery (either immediately if already terminal or on transition).
 */
class WinRtAsyncAction : BaseWinRtObject("Windows.Foundation.IAsyncAction"), WinRtAsyncInfo {
    private val lock = Any()
    override val id: Int = nextId.getAndIncrement()

    @Volatile
    private var _status: AsyncStatus = AsyncStatus.STARTED
    @Volatile
    private var _errorCode: Int = WinRtHResult.S_OK
    private var _completedHandler: ((WinRtAsyncAction, AsyncStatus) -> Unit)? = null
    private var _closed = false

    init {
        registerInterface(IID_IASYNC_INFO, this)
        registerInterface(IID_IASYNC_ACTION, this)
    }

    override val status: AsyncStatus get() = _status
    override val errorCode: Int get() = _errorCode

    fun onCompleted(handler: (WinRtAsyncAction, AsyncStatus) -> Unit): WinRtAsyncAction {
        val immediateStatus: AsyncStatus? = synchronized(lock) {
            if (_completedHandler != null) {
                throw WinRtException(WinRtHResult.E_ILLEGAL_DELEGATE_ASSIGNMENT, "Completed handler already assigned")
            }
            _completedHandler = handler
            if (_status != AsyncStatus.STARTED) _status else null
        }
        if (immediateStatus != null) {
            handler(this, immediateStatus)
        }
        return this
    }

    fun complete(): Boolean = transitionTo(AsyncStatus.COMPLETED, WinRtHResult.S_OK)

    fun fail(hresult: Int): Boolean {
        val hr = if (WinRtHResult.failed(hresult)) hresult else WinRtHResult.E_FAIL
        return transitionTo(AsyncStatus.ERROR, hr)
    }

    fun fail(error: Throwable): Boolean = fail(WinRtHResult.fromThrowable(error))

    override fun cancel() {
        transitionTo(AsyncStatus.CANCELED, WinRtHResult.E_ABORT)
    }

    override fun close() {
        synchronized(lock) {
            _closed = true
            _completedHandler = null
        }
    }

    fun getResults() {
        when (_status) {
            AsyncStatus.COMPLETED -> return
            AsyncStatus.CANCELED -> throw WinRtException(WinRtHResult.E_ABORT, "Async action was canceled")
            AsyncStatus.ERROR -> throw WinRtException(_errorCode)
            AsyncStatus.STARTED -> throw WinRtException(WinRtHResult.E_ILLEGAL_METHOD_CALL, "Async action has not completed")
        }
    }

    private fun transitionTo(target: AsyncStatus, hr: Int): Boolean {
        val handler: ((WinRtAsyncAction, AsyncStatus) -> Unit)? = synchronized(lock) {
            if (_status != AsyncStatus.STARTED || _closed) return false
            _status = target
            _errorCode = hr
            _completedHandler
        }
        handler?.invoke(this, target)
        return true
    }

    companion object {
        val IID_IASYNC_INFO: WinRtGuid = WinRtGuid.parse("00000036-0000-0000-c000-000000000046")
        val IID_IASYNC_ACTION: WinRtGuid = WinRtGuid.parse("5a648006-843a-4da9-865b-9d26e5dfad7b")
        private val nextId = AtomicInteger(1)

        fun completed(): WinRtAsyncAction = WinRtAsyncAction().apply { complete() }
        fun failed(hr: Int): WinRtAsyncAction = WinRtAsyncAction().apply { fail(hr) }
    }
}

/**
 * Genuine state-machine implementation of `Windows.Foundation.IAsyncOperation<TResult>`
 * and `IAsyncOperationWithProgress<TResult, TProgress>`.
 */
class WinRtAsyncOperationImpl<TResult, TProgress>(
    resultTypeSignature: String = "Object",
) : BaseWinRtObject("Windows.Foundation.IAsyncOperation`1<$resultTypeSignature>"), WinRtAsyncInfo {
    private val lock = Any()
    override val id: Int = nextId.getAndIncrement()

    @Volatile
    private var _status: AsyncStatus = AsyncStatus.STARTED
    @Volatile
    private var _errorCode: Int = WinRtHResult.S_OK
    private var _result: TResult? = null
    private var _completedHandler: ((WinRtAsyncOperationImpl<TResult, TProgress>, AsyncStatus) -> Unit)? = null
    private var _progressHandler: ((WinRtAsyncOperationImpl<TResult, TProgress>, TProgress) -> Unit)? = null
    private var _closed = false

    init {
        registerInterface(WinRtAsyncAction.IID_IASYNC_INFO, this)
        registerInterface(WinRtParameterizedType.iAsyncOperation(resultTypeSignature).piid, this)
    }

    override val status: AsyncStatus get() = _status
    override val errorCode: Int get() = _errorCode

    fun onProgress(handler: (WinRtAsyncOperationImpl<TResult, TProgress>, TProgress) -> Unit): WinRtAsyncOperationImpl<TResult, TProgress> {
        synchronized(lock) { _progressHandler = handler }
        return this
    }

    fun reportProgress(progress: TProgress) {
        val handler = synchronized(lock) {
            if (_status != AsyncStatus.STARTED || _closed) null else _progressHandler
        }
        handler?.invoke(this, progress)
    }

    fun onCompleted(handler: (WinRtAsyncOperationImpl<TResult, TProgress>, AsyncStatus) -> Unit): WinRtAsyncOperationImpl<TResult, TProgress> {
        val immediate: AsyncStatus? = synchronized(lock) {
            if (_completedHandler != null) {
                throw WinRtException(WinRtHResult.E_ILLEGAL_DELEGATE_ASSIGNMENT, "Completed handler already assigned")
            }
            _completedHandler = handler
            if (_status != AsyncStatus.STARTED) _status else null
        }
        if (immediate != null) {
            handler(this, immediate)
        }
        return this
    }

    fun complete(value: TResult): Boolean {
        val handler = synchronized(lock) {
            if (_status != AsyncStatus.STARTED || _closed) return false
            _result = value
            _status = AsyncStatus.COMPLETED
            _errorCode = WinRtHResult.S_OK
            _completedHandler
        }
        handler?.invoke(this, AsyncStatus.COMPLETED)
        return true
    }

    fun fail(hresult: Int): Boolean {
        val hr = if (WinRtHResult.failed(hresult)) hresult else WinRtHResult.E_FAIL
        val handler = synchronized(lock) {
            if (_status != AsyncStatus.STARTED || _closed) return false
            _status = AsyncStatus.ERROR
            _errorCode = hr
            _completedHandler
        }
        handler?.invoke(this, AsyncStatus.ERROR)
        return true
    }

    override fun cancel() {
        val handler = synchronized(lock) {
            if (_status != AsyncStatus.STARTED || _closed) return
            _status = AsyncStatus.CANCELED
            _errorCode = WinRtHResult.E_ABORT
            _completedHandler
        }
        handler?.invoke(this, AsyncStatus.CANCELED)
    }

    override fun close() {
        synchronized(lock) {
            _closed = true
            _completedHandler = null
            _progressHandler = null
        }
    }

    fun getResults(): TResult {
        when (_status) {
            AsyncStatus.COMPLETED -> {
                @Suppress("UNCHECKED_CAST")
                return _result as TResult
            }
            AsyncStatus.CANCELED -> throw WinRtException(WinRtHResult.E_ABORT, "Async operation was canceled")
            AsyncStatus.ERROR -> throw WinRtException(_errorCode)
            AsyncStatus.STARTED -> throw WinRtException(WinRtHResult.E_ILLEGAL_METHOD_CALL, "Async operation has not completed")
        }
    }

    companion object {
        private val nextId = AtomicInteger(1000)

        fun <T> completed(value: T, resultTypeSignature: String = "Object"): WinRtAsyncOperationImpl<T, Int> =
            WinRtAsyncOperationImpl<T, Int>(resultTypeSignature).apply { complete(value) }

        fun <T> failed(hresult: Int, resultTypeSignature: String = "Object"): WinRtAsyncOperationImpl<T, Int> =
            WinRtAsyncOperationImpl<T, Int>(resultTypeSignature).apply { fail(hresult) }
    }
}

/** WinRT `Windows.UI.Core.CoreDispatcherPriority`. */
enum class CoreDispatcherPriority(val abiValue: Int) {
    IDLE(-2),
    LOW(-1),
    NORMAL(0),
    HIGH(1),
}

/**
 * Genuine `Windows.UI.Core.CoreDispatcher` implementation with priority-ordered
 * event delivery (`HIGH` > `NORMAL` > `LOW` > `IDLE`, FIFO within the same priority),
 * thread-access verification, and `WinRtAsyncAction` scheduling.
 */
class WinRtCoreDispatcher(
    private val uiThreadId: Long = Thread.currentThread().id,
) : BaseWinRtObject("Windows.UI.Core.CoreDispatcher") {

    private data class QueuedWork(
        val priority: CoreDispatcherPriority,
        val sequence: Long,
        val action: WinRtAsyncAction,
        val callback: () -> Unit,
    ) : Comparable<QueuedWork> {
        override fun compareTo(other: QueuedWork): Int {
            val pCmp = other.priority.abiValue.compareTo(priority.abiValue)
            return if (pCmp != 0) pCmp else sequence.compareTo(other.sequence)
        }
    }

    private val lock = Any()
    private val seq = AtomicLong(0L)
    private val queue = PriorityQueue<QueuedWork>()

    val hasThreadAccess: Boolean
        get() = Thread.currentThread().id == uiThreadId

    val pendingCount: Int
        get() = synchronized(lock) { queue.size }

    fun shouldYield(minPriority: CoreDispatcherPriority = CoreDispatcherPriority.NORMAL): Boolean =
        synchronized(lock) {
            val head = queue.peek() ?: return false
            head.priority.abiValue >= minPriority.abiValue
        }

    /** Queues [callback] at [priority] and returns an `IAsyncAction` tracking its completion. */
    fun runAsync(
        priority: CoreDispatcherPriority = CoreDispatcherPriority.NORMAL,
        callback: () -> Unit,
    ): WinRtAsyncAction {
        val action = WinRtAsyncAction()
        synchronized(lock) {
            queue.add(QueuedWork(priority, seq.getAndIncrement(), action, callback))
        }
        return action
    }

    /** Executes one highest-priority pending item; returns true if work was processed. */
    fun processOne(): Boolean {
        val item = synchronized(lock) { queue.poll() } ?: return false
        if (item.action.status == AsyncStatus.CANCELED) return true
        try {
            item.callback()
            item.action.complete()
        } catch (t: Throwable) {
            item.action.fail(t)
        }
        return true
    }

    /** Drains queued events up to [maxItems] and returns how many items were executed. */
    fun processEvents(maxItems: Int = 1024): Int {
        var count = 0
        while (count < maxItems && processOne()) {
            count++
        }
        return count
    }
}
