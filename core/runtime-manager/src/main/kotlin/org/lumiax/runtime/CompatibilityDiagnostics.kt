package org.lumiax.runtime

/**
 * Classification of runtime and static compatibility gaps detected while
 * inspecting or executing a Windows Phone package.
 */
enum class DiagnosticCategory(val displayName: String) {
    MISSING_ASSEMBLY("Missing assembly"),
    MISSING_TYPE("Missing type"),
    MISSING_METHOD("Missing method"),
    UNSUPPORTED_IL_INSTRUCTION("Unsupported IL instruction"),
    UNSUPPORTED_XAML_ELEMENT("Unsupported XAML element"),
    MISSING_NATIVE_DEPENDENCY("Missing native dependency"),
    UNSUPPORTED_OS_SERVICE("Unsupported OS service"),
    RUNTIME_ERROR("Runtime error"),
}

enum class DiagnosticSeverity {
    INFO,
    WARNING,
    ERROR,
}

/**
 * One structured compatibility diagnostic captured automatically by a runtime
 * (CIL VM, BCL host, XAML parser, native loader, or WinRT layer).
 */
data class CompatibilityDiagnostic(
    val category: DiagnosticCategory,
    val severity: DiagnosticSeverity,
    val symbol: String,
    val detail: String,
    val location: String? = null,
) {
    fun format(): String {
        val loc = if (!location.isNullOrBlank()) " [$location]" else ""
        return "[${category.displayName}] $symbol: $detail$loc"
    }
}

/**
 * Thread-safe, bounded, deduplicated collector for structured compatibility
 * diagnostics generated during an application session.
 */
class CompatibilityDiagnosticsCollector(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val onRecorded: ((CompatibilityDiagnostic) -> Unit)? = null,
) {
    private val entries = LinkedHashMap<String, CompatibilityDiagnostic>()

    @Synchronized
    fun record(
        category: DiagnosticCategory,
        symbol: String,
        detail: String,
        severity: DiagnosticSeverity = DiagnosticSeverity.WARNING,
        location: String? = null,
    ): Boolean {
        if (entries.size >= maxEntries) return false
        val key = "${category.name}|$symbol|${location.orEmpty()}"
        if (entries.containsKey(key)) return false
        val item = CompatibilityDiagnostic(
            category = category,
            severity = severity,
            symbol = symbol,
            detail = detail,
            location = location,
        )
        entries[key] = item
        onRecorded?.invoke(item)
        return true
    }

    @Synchronized
    fun snapshot(): List<CompatibilityDiagnostic> = entries.values.toList()

    @Synchronized
    fun countByCategory(): Map<DiagnosticCategory, Int> {
        val counts = LinkedHashMap<DiagnosticCategory, Int>()
        for (entry in entries.values) {
            counts[entry.category] = (counts[entry.category] ?: 0) + 1
        }
        return counts
    }

    @Synchronized
    fun toFormattedLines(): List<String> = entries.values.map { it.format() }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 128
    }
}
