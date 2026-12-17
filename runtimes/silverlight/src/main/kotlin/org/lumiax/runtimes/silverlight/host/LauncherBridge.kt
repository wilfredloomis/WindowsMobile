package org.lumiax.runtimes.silverlight.host

import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Phase 7 bridge for Windows Phone `Microsoft.Phone.Tasks` launchers and
 * choosers. Guest calls are converted into a [SilverlightHostRequest] that the
 * app layer can surface through Android intents; chooser results are delivered
 * back to the guest through a `Completed` delegate and the dispatcher.
 */
class LauncherBridge(
    private val dispatcher: SilverlightDispatcher,
    private val onDiagnosticNote: (String) -> Unit = {},
) {
    data class HostRequest(
        val kind: String,
        val values: Map<String, String> = emptyMap(),
    )

    data class ChooserResult(
        val taskName: String,
        val values: Map<String, String> = emptyMap(),
        val cancelled: Boolean = false,
    )

    private val chooserCallbacks = LinkedHashMap<String, ((ChooserResult) -> Unit)?>()
    private val pendingRequests = ArrayDeque<HostRequest>()

    /** Called by the app layer when a guest launcher/chooser is invoked. */
    var onHostRequest: ((HostRequest) -> Unit)? = null

    val pendingRequestCount: Int get() = pendingRequests.size

    fun pollRequest(): HostRequest? = synchronized(pendingRequests) {
        if (pendingRequests.isEmpty()) null else pendingRequests.removeFirst()
    }

    /** Invoked from the BCL host for a `Microsoft.Phone.Tasks.*Task.Show()` call. */
    fun show(
        taskName: String,
        properties: Map<String, Any?>,
        completedCallback: ((ChooserResult) -> Unit)? = null,
    ) {
        val simpleName = taskName.substringAfterLast('.')
        val values = LinkedHashMap<String, String>()
        for ((key, value) in properties) {
            if (value == null) continue
            values[key] = when (value) {
                is ByteArray -> Base64.getEncoder().encodeToString(value)
                is String -> value
                else -> value.toString()
            }
        }
        val request = HostRequest(simpleName, values)
        if (completedCallback != null) chooserCallbacks[simpleName] = completedCallback
        pendingRequests.addLast(request)
        onHostRequest?.invoke(request)
        onDiagnosticNote("Launcher requested: $simpleName")
    }

    /** Feeds a chooser result (e.g. a picked photo URI) back into the guest. */
    fun deliverResult(result: ChooserResult) {
        val callback = synchronized(chooserCallbacks) { chooserCallbacks.remove(result.taskName) }
        if (callback == null) {
            onDiagnosticNote("No callback registered for chooser ${result.taskName}")
            return
        }
        dispatcher.beginInvoke { callback(result) }
    }

    fun cancelPending(taskName: String): Boolean =
        synchronized(chooserCallbacks) { chooserCallbacks.remove(taskName) != null }

    fun clear() {
        synchronized(chooserCallbacks) { chooserCallbacks.clear() }
        synchronized(pendingRequests) { pendingRequests.clear() }
    }

    companion object {
        fun encodeImage(bytes: ByteArray): String =
            Base64.getEncoder().encodeToString(bytes)

        fun decodeImage(encoded: String): ByteArray =
            Base64.getDecoder().decode(encoded.toByteArray(StandardCharsets.US_ASCII))
    }
}
