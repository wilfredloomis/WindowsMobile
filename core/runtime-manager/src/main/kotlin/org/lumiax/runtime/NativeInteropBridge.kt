package org.lumiax.runtime

/**
 * Unified managed-to-native and OS service interop contract shared across
 * Silverlight, WinRT, and native ARM runtimes.
 *
 * Allows managed code (P/Invoke, COM/WinRT projections, or host bridges) to
 * invoke registered native DLL exports or virtual OS services through one
 * consistent dispatch surface, automatically recording structured compatibility
 * diagnostics whenever a dependency or service is unavailable.
 */
data class NativeInteropCall(
    val libraryName: String,
    val entryPoint: String,
    val arguments: List<Any?> = emptyList(),
)

data class NativeInteropResult(
    val handled: Boolean,
    val returnValue: Any? = null,
    val error: String? = null,
)

fun interface NativeInteropHandler {
    fun invoke(call: NativeInteropCall): NativeInteropResult
}

class NativeInteropBridge(
    private val diagnostics: CompatibilityDiagnosticsCollector = CompatibilityDiagnosticsCollector(),
) {
    private val libraryHandlers = LinkedHashMap<String, MutableMap<String, NativeInteropHandler>>()
    private val serviceHandlers = LinkedHashMap<String, NativeInteropHandler>()

    @Synchronized
    fun registerNativeExport(libraryName: String, entryPoint: String, handler: NativeInteropHandler) {
        val normLib = normalizeLib(libraryName)
        libraryHandlers.getOrPut(normLib) { LinkedHashMap() }[entryPoint] = handler
    }

    @Synchronized
    fun registerOsService(serviceName: String, handler: NativeInteropHandler) {
        serviceHandlers[serviceName.lowercase()] = handler
    }

    fun invokeNative(call: NativeInteropCall): NativeInteropResult {
        val normLib = normalizeLib(call.libraryName)
        val handler = synchronized(this) {
            val exports = libraryHandlers[normLib]
            exports?.get(call.entryPoint)
                ?: exports?.entries?.firstOrNull { it.key.equals(call.entryPoint, ignoreCase = true) }?.value
        }
        if (handler != null) {
            return handler.invoke(call)
        }
        val symbol = "${call.libraryName}!${call.entryPoint}"
        diagnostics.record(
            category = DiagnosticCategory.MISSING_NATIVE_DEPENDENCY,
            symbol = symbol,
            detail = "No native interop handler registered for P/Invoke call",
            severity = DiagnosticSeverity.WARNING,
        )
        return NativeInteropResult(handled = false, error = "Unresolved native export: $symbol")
    }

    fun invokeOsService(serviceName: String, operation: String, arguments: List<Any?> = emptyList()): NativeInteropResult {
        val handler = synchronized(this) { serviceHandlers[serviceName.lowercase()] }
        if (handler != null) {
            return handler.invoke(NativeInteropCall(serviceName, operation, arguments))
        }
        val symbol = "$serviceName::$operation"
        diagnostics.record(
            category = DiagnosticCategory.UNSUPPORTED_OS_SERVICE,
            symbol = symbol,
            detail = "Windows Phone OS service is not registered in the host environment",
            severity = DiagnosticSeverity.WARNING,
        )
        return NativeInteropResult(handled = false, error = "Unsupported OS service: $symbol")
    }

    private fun normalizeLib(raw: String): String =
        raw.substringAfterLast('\\').substringAfterLast('/').removeSuffix(".dll").removeSuffix(".DLL").lowercase()
}
