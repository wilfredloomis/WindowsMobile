package org.lumiax.compat

import org.lumiax.packages.WpPackageInfo
import org.lumiax.runtime.CompatibilityDiagnostic
import org.lumiax.runtime.DiagnosticCategory

// Do not print arbitrary diagnostic data or package-provided type/argument strings here.
private val enumGapLabels = setOf("(Type, String)", "(Type, String, Boolean)").flatMap { overload ->
    setOf(
        "enum type metadata unavailable", "ambiguous enum type metadata", "unsupported enum backing type",
        "type token could not be resolved",
        "type references an unavailable framework assembly",
        "type references an unloaded assembly",
    )
        .map { reason -> "Enum.Parse $overload: $reason" }
}.toSet() + "Enum.Parse other signature: unsupported overload"

enum class LabCheckStatus(val label: String) {
    PASS("PASS"),
    PARTIAL("PARTIAL"),
    WARNING("WARNING"),
    FAIL("FAIL"),
    SKIPPED("SKIPPED"),
}

/**
 * Isolated runtime execution probe result supplied to [CompatibilityLab] by a
 * runtime harness (e.g., SilverlightAppSession or a headless test runner).
 */
data class RuntimeProbeResult(
    val loadedAssemblyCount: Int = 0,
    val cilExecuted: Boolean = false,
    val xamlRendered: Boolean = false,
    val networking: LabCheckStatus = LabCheckStatus.SKIPPED,
    val crashed: Boolean = false,
    val crashMessage: String? = null,
    val diagnostics: List<CompatibilityDiagnostic> = emptyList(),
    val failedAssemblyChecks: Int = 0,
    val skippedNonManagedImages: Int = 0,
    val skippedSatelliteImages: Int = 0,
    val skippedUnclassifiedImages: Int = 0,
    /** Explicit XAML parse result (separated from visual rendering). Defaults to [xamlRendered] for legacy callers. */
    val xamlParsed: Boolean? = null,
    /** Number of visible rendered XAML nodes observed in the visual tree (null if not measured by probe). */
    val visibleVisualNodeCount: Int? = null,
    /** Observed interactive control exercise status (buttons, text input, lists, browser, etc.). */
    val controlFunctionality: LabCheckStatus = LabCheckStatus.SKIPPED,
    /** Whether native PE modules were actually loaded during the probe. */
    val nativeModuleLoading: LabCheckStatus = LabCheckStatus.SKIPPED,
    /** Whether native ARM/Thumb/NEON instructions actually executed during the probe. */
    val nativeInstructionExecution: LabCheckStatus = LabCheckStatus.SKIPPED,
    /** Whether a complete multi-step user application workflow was explicitly verified (startup alone is never sufficient). */
    val completeApplicationWorkflow: LabCheckStatus = LabCheckStatus.SKIPPED,
)

fun interface CompatibilityRuntimeProbe {
    fun runIsolated(packageInfo: WpPackageInfo): RuntimeProbeResult
}

/** Observed result, separate from the package analyzer’s static eligibility. */
enum class LabOverall { NOT_PROBED, PASSED_PROBE, PARTIAL, FAILED }

data class CompatibilityLabReport(
    val lumiaXVersion: String,
    val applicationName: String,
    val packageId: String,
    val packageAnalysis: LabCheckStatus,
    val assemblyLoading: LabCheckStatus,
    val cilExecution: LabCheckStatus,
    val bclCompatibility: LabCheckStatus,
    val xamlRendering: LabCheckStatus,
    val networking: LabCheckStatus,
    val nativeDependencies: LabCheckStatus,
    val overall: LabOverall,
    val crashed: Boolean,
    val crashMessage: String?,
    val missingItems: List<String>,
    val diagnostics: List<CompatibilityDiagnostic>,
    val staticReport: CompatibilityReport,
    val assemblySummary: String? = null,
    // Separated 12-stage honest compatibility fields (Phase 5):
    val xamlParsing: LabCheckStatus = xamlRendering,
    val controlFunctionality: LabCheckStatus = LabCheckStatus.SKIPPED,
    val nativeModuleLoading: LabCheckStatus = LabCheckStatus.SKIPPED,
    val nativeInstructionExecution: LabCheckStatus = LabCheckStatus.SKIPPED,
    val completeApplicationWorkflow: LabCheckStatus = LabCheckStatus.SKIPPED,
) {
    /** Explicit alias for [packageAnalysis] matching the 12-stage compatibility taxonomy. */
    val packageInspection: LabCheckStatus get() = packageAnalysis

    /** Explicit alias for [nativeDependencies] (static dependency resolution, distinct from loading/execution). */
    val nativeDependencyResolution: LabCheckStatus get() = nativeDependencies

    fun format(): String = buildString {
        appendLine("LumiaX Compatibility Lab ($lumiaXVersion)")
        appendLine()
        appendLine("Application: $applicationName")
        appendLine()
        appendLine("Package Inspection:           ${packageInspection.label}")
        appendLine("Assembly Loading:             ${assemblyLoading.label}")
        appendLine("CIL Execution:                ${cilExecution.label}")
        appendLine("BCL Compatibility:            ${bclCompatibility.label}")
        appendLine("XAML Parsing:                 ${xamlParsing.label}")
        appendLine("XAML Rendering:               ${xamlRendering.label}")
        appendLine("Control Functionality:        ${controlFunctionality.label}")
        appendLine("Networking:                   ${networking.label}")
        appendLine("Native Dependency Resolution: ${nativeDependencyResolution.label}")
        appendLine("Native Module Loading:        ${nativeModuleLoading.label}")
        appendLine("Native Instruction Execution: ${nativeInstructionExecution.label}")
        appendLine("Complete Application Workflow:${" "}${completeApplicationWorkflow.label}")
        appendLine()
        appendLine("Static eligibility: ${staticReport.level.name}")
        appendLine("Overall (probe): ${overall.name}")
        if (completeApplicationWorkflow != LabCheckStatus.PASS) {
            appendLine("Note: Startup or probe pass does not imply complete application compatibility.")
        }
        assemblySummary?.let { appendLine(it) }
        if (crashed && !crashMessage.isNullOrBlank()) {
            appendLine("Crash: $crashMessage")
        }
        val enumGaps = diagnostics.asSequence()
            .filter { it.category == DiagnosticCategory.MISSING_METHOD && it.symbol == "System.Enum::Parse" }
            .map { it.detail }.filter { it in enumGapLabels }.distinct().take(7).toList()
        if (enumGaps.isNotEmpty()) {
            appendLine()
            appendLine("Observed Enum.Parse gaps (startup or probe interaction):")
            for (gap in enumGaps) appendLine("- $gap")
        }
        if (missingItems.isNotEmpty()) {
            appendLine()
            appendLine("Missing (observed calls/checks and static findings):")
            for (item in missingItems) {
                appendLine("- $item")
            }
        }
        val detailed = diagnostics.filter {
            it.category == DiagnosticCategory.UNSUPPORTED_XAML_ELEMENT ||
                it.symbol.startsWith("static-initializer@") || it.symbol.startsWith("guest-budget@") ||
                it.symbol.startsWith("DllMain:") || it.symbol.startsWith("guest-exception@")
        }.take(30)
        if (detailed.isNotEmpty()) {
            appendLine()
            appendLine("Diagnostic details:")
            for (d in detailed) {
                appendLine("- ${d.symbol}: ${d.detail.take(300)}")
            }
        }
    }.trimEnd()

    /** Machine-readable JSON summary for CI archiving and cross-version diffing. */
    fun toJson(): String {
        fun esc(s: String): String = buildString(s.length + 8) {
            append('"')
            for (ch in s) {
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (ch.code < 32) append("\\u").append(ch.code.toString(16).padStart(4, '0')) else append(ch)
                }
            }
            append('"')
        }
        val missingJson = missingItems.joinToString(",") { esc(it) }
        return buildString {
            append("{")
            append("\"lumiaXVersion\":").append(esc(lumiaXVersion)).append(",")
            append("\"applicationName\":").append(esc(applicationName)).append(",")
            append("\"packageId\":").append(esc(packageId)).append(",")
            append("\"overall\":").append(esc(overall.name)).append(",")
            append("\"staticLevel\":").append(esc(staticReport.level.name)).append(",")
            append("\"crashed\":").append(crashed).append(",")
            append("\"checks\":{")
            append("\"packageInspection\":").append(esc(packageInspection.label)).append(",")
            append("\"packageAnalysis\":").append(esc(packageAnalysis.label)).append(",")
            append("\"assemblyLoading\":").append(esc(assemblyLoading.label)).append(",")
            append("\"cilExecution\":").append(esc(cilExecution.label)).append(",")
            append("\"bclCompatibility\":").append(esc(bclCompatibility.label)).append(",")
            append("\"xamlParsing\":").append(esc(xamlParsing.label)).append(",")
            append("\"xamlRendering\":").append(esc(xamlRendering.label)).append(",")
            append("\"controlFunctionality\":").append(esc(controlFunctionality.label)).append(",")
            append("\"networking\":").append(esc(networking.label)).append(",")
            append("\"nativeDependencyResolution\":").append(esc(nativeDependencyResolution.label)).append(",")
            append("\"nativeDependencies\":").append(esc(nativeDependencies.label)).append(",")
            append("\"nativeModuleLoading\":").append(esc(nativeModuleLoading.label)).append(",")
            append("\"nativeInstructionExecution\":").append(esc(nativeInstructionExecution.label)).append(",")
            append("\"completeApplicationWorkflow\":").append(esc(completeApplicationWorkflow.label))
            append("},")
            append("\"missingItems\":[").append(missingJson).append("]")
            append("}")
        }
    }
}

data class CompatibilityLabDiff(
    val applicationName: String,
    val baselineVersion: String,
    val currentVersion: String,
    val resolvedMissingItems: List<String>,
    val newlyMissingItems: List<String>,
    val statusChanges: Map<String, Pair<LabCheckStatus, LabCheckStatus>>,
    val improved: Boolean,
    val regressed: Boolean,
) {
    fun format(): String = buildString {
        appendLine("LumiaX Compatibility Lab Diff: $applicationName ($baselineVersion -> $currentVersion)")
        if (statusChanges.isEmpty() && resolvedMissingItems.isEmpty() && newlyMissingItems.isEmpty()) {
            appendLine("No compatibility changes detected.")
            return@buildString
        }
        for ((area, change) in statusChanges) {
            appendLine("  $area: ${change.first.label} -> ${change.second.label}")
        }
        if (resolvedMissingItems.isNotEmpty()) {
            appendLine("Resolved (${resolvedMissingItems.size}):")
            resolvedMissingItems.forEach { appendLine("  + $it") }
        }
        if (newlyMissingItems.isNotEmpty()) {
            appendLine("New gaps (${newlyMissingItems.size}):")
            newlyMissingItems.forEach { appendLine("  - $it") }
        }
    }.trimEnd()
}

/**
 * Automated compatibility test harness ("LumiaX Compatibility Lab") that
 * inspects a Windows Phone package, runs it in an isolated probe when
 * runnable, aggregates structured diagnostics & crashes, produces a formatted
 * 12-stage report, and compares results across LumiaX versions.
 */
class CompatibilityLab(
    private val lumiaXVersion: String = "0.6.5-dev fix18",
    private val analyzer: CompatibilityAnalyzer = CompatibilityAnalyzer(),
) {
    fun evaluate(
        packageInfo: WpPackageInfo,
        probe: CompatibilityRuntimeProbe? = null,
    ): CompatibilityLabReport {
        val staticReport = analyzer.evaluate(packageInfo)
        val packageAnalysis = when {
            !packageInfo.isWindowsPhonePackage -> LabCheckStatus.FAIL
            packageInfo.problems.isNotEmpty() -> LabCheckStatus.WARNING
            else -> LabCheckStatus.PASS
        }

        val nativeBinaryCount = packageInfo.nativeBinaries.count {
            !it.isManaged && !it.isResourceOnly && !it.path.endsWith(".resources.dll", ignoreCase = true)
        }

        val probeResult = if (staticReport.canRun && probe != null) {
            try {
                probe.runIsolated(packageInfo)
            } catch (t: Throwable) {
                RuntimeProbeResult(
                    crashed = true,
                    crashMessage = t.message ?: t::class.java.simpleName,
                )
            }
        } else {
            null
        }

        val diagnostics = probeResult?.diagnostics.orEmpty()
        val hasMissingAsm = diagnostics.any { it.category == DiagnosticCategory.MISSING_ASSEMBLY }
        val hasMissingBcl = diagnostics.any {
            it.category == DiagnosticCategory.MISSING_TYPE ||
                it.category == DiagnosticCategory.MISSING_METHOD ||
                it.category == DiagnosticCategory.UNSUPPORTED_OS_SERVICE
        }
        val hasUnsupportedIl = diagnostics.any { it.category == DiagnosticCategory.UNSUPPORTED_IL_INSTRUCTION }
        val hasUnsupportedXamlElement = diagnostics.any {
            it.category == DiagnosticCategory.UNSUPPORTED_XAML_ELEMENT &&
                !it.symbol.contains(".")
        }
        val hasUnsupportedXamlProperty = diagnostics.any {
            it.category == DiagnosticCategory.UNSUPPORTED_XAML_ELEMENT &&
                it.symbol.contains(".")
        }
        val hasMissingNative = nativeBinaryCount > 0 ||
            diagnostics.any { it.category == DiagnosticCategory.MISSING_NATIVE_DEPENDENCY }

        val assemblyLoading = when {
            probeResult == null -> LabCheckStatus.SKIPPED
            probeResult.failedAssemblyChecks > 0 || hasMissingAsm ->
                if (probeResult.loadedAssemblyCount > 0) LabCheckStatus.PARTIAL else LabCheckStatus.FAIL
            probeResult.skippedUnclassifiedImages > 0 -> LabCheckStatus.WARNING
            probeResult.loadedAssemblyCount > 0 -> LabCheckStatus.PASS
            else -> LabCheckStatus.SKIPPED
        }

        val cilExecution = when {
            probeResult == null -> LabCheckStatus.SKIPPED
            probeResult.crashed -> LabCheckStatus.FAIL
            hasUnsupportedIl -> LabCheckStatus.PARTIAL
            probeResult.cilExecuted -> LabCheckStatus.PASS
            else -> LabCheckStatus.SKIPPED
        }

        val bclCompatibility = when {
            probeResult == null && staticReport.unimplementedAreas.isNotEmpty() -> LabCheckStatus.PARTIAL
            probeResult == null -> LabCheckStatus.SKIPPED
            hasMissingBcl -> LabCheckStatus.PARTIAL
            else -> LabCheckStatus.PASS
        }

        val parsedFlag = probeResult?.xamlParsed ?: probeResult?.xamlRendered ?: false
        val xamlParsing = when {
            probeResult == null -> LabCheckStatus.SKIPPED
            !parsedFlag -> LabCheckStatus.FAIL
            hasUnsupportedXamlElement -> LabCheckStatus.PARTIAL
            else -> LabCheckStatus.PASS
        }

        val xamlRendering = when {
            probeResult == null -> LabCheckStatus.SKIPPED
            !probeResult.xamlRendered -> LabCheckStatus.FAIL
            probeResult.visibleVisualNodeCount != null && probeResult.visibleVisualNodeCount == 0 -> LabCheckStatus.FAIL
            hasUnsupportedXamlElement || hasUnsupportedXamlProperty -> LabCheckStatus.PARTIAL
            else -> LabCheckStatus.PASS
        }

        val controlFunctionality = when {
            probeResult == null -> LabCheckStatus.SKIPPED
            probeResult.crashed -> LabCheckStatus.FAIL
            else -> probeResult.controlFunctionality
        }

        val networking = probeResult?.networking ?: LabCheckStatus.SKIPPED

        val nativeDependencies = when {
            hasMissingNative -> LabCheckStatus.WARNING
            else -> LabCheckStatus.PASS
        }

        val nativeModuleLoading = when {
            nativeBinaryCount == 0 && probeResult?.nativeModuleLoading == LabCheckStatus.SKIPPED -> LabCheckStatus.SKIPPED
            probeResult != null && probeResult.nativeModuleLoading != LabCheckStatus.SKIPPED -> probeResult.nativeModuleLoading
            nativeBinaryCount > 0 -> LabCheckStatus.SKIPPED
            else -> LabCheckStatus.SKIPPED
        }

        val nativeInstructionExecution = when {
            nativeBinaryCount == 0 && probeResult?.nativeInstructionExecution == LabCheckStatus.SKIPPED -> LabCheckStatus.SKIPPED
            probeResult != null && probeResult.nativeInstructionExecution != LabCheckStatus.SKIPPED -> probeResult.nativeInstructionExecution
            nativeBinaryCount > 0 -> LabCheckStatus.SKIPPED
            else -> LabCheckStatus.SKIPPED
        }

        // Complete application workflow is NEVER marked PASS from startup alone; it requires an explicit
        // end-to-end workflow probe result AND no failures/gaps in the underlying stages.
        val completeApplicationWorkflow = when {
            probeResult == null -> LabCheckStatus.SKIPPED
            probeResult.crashed -> LabCheckStatus.FAIL
            probeResult.completeApplicationWorkflow == LabCheckStatus.PASS -> {
                val anyStageDegraded = listOf(
                    assemblyLoading, cilExecution, bclCompatibility,
                    xamlParsing, xamlRendering, controlFunctionality,
                ).any { it == LabCheckStatus.FAIL || it == LabCheckStatus.PARTIAL }
                if (anyStageDegraded) LabCheckStatus.PARTIAL else LabCheckStatus.PASS
            }
            else -> probeResult.completeApplicationWorkflow
        }

        val checks = listOf(
            packageAnalysis, assemblyLoading, cilExecution, bclCompatibility,
            xamlParsing, xamlRendering, controlFunctionality, networking,
            nativeDependencies, nativeModuleLoading, nativeInstructionExecution,
            completeApplicationWorkflow,
        )
        val overall = when {
            packageAnalysis == LabCheckStatus.FAIL || probeResult?.crashed == true || LabCheckStatus.FAIL in checks -> LabOverall.FAILED
            probeResult == null -> LabOverall.NOT_PROBED
            checks.any { it == LabCheckStatus.PARTIAL || it == LabCheckStatus.WARNING } || !probeResult.cilExecuted -> LabOverall.PARTIAL
            else -> LabOverall.PASSED_PROBE
        }

        val missingItems = LinkedHashSet<String>()
        for (diag in diagnostics) {
            if (diag.category != DiagnosticCategory.RUNTIME_ERROR) {
                missingItems += diag.symbol
            }
        }
        for (area in staticReport.unimplementedAreas) {
            missingItems += area
        }
        if (nativeBinaryCount > 0 &&
            (probeResult == null || probeResult.skippedNonManagedImages > 0) &&
            diagnostics.none { it.category == DiagnosticCategory.MISSING_NATIVE_DEPENDENCY }
        ) {
            missingItems += "Unsupported native dependency ($nativeBinaryCount native image(s))"
        }

        return CompatibilityLabReport(
            lumiaXVersion = lumiaXVersion,
            applicationName = packageInfo.identity.title.ifBlank { packageInfo.identity.productId },
            packageId = packageInfo.identity.productId,
            packageAnalysis = packageAnalysis,
            assemblyLoading = assemblyLoading,
            cilExecution = cilExecution,
            bclCompatibility = bclCompatibility,
            xamlRendering = xamlRendering,
            networking = networking,
            nativeDependencies = nativeDependencies,
            overall = overall,
            crashed = probeResult?.crashed == true,
            crashMessage = probeResult?.crashMessage,
            missingItems = missingItems.toList(),
            diagnostics = diagnostics,
            staticReport = staticReport,
            assemblySummary = probeResult?.let {
                "Assembly checks: ${it.loadedAssemblyCount} loaded, ${it.failedAssemblyChecks} failed; " +
                    "skipped ${it.skippedNonManagedImages} non-managed PE, ${it.skippedSatelliteImages} satellite, " +
                    "${it.skippedUnclassifiedImages} unclassified."
            },
            xamlParsing = xamlParsing,
            controlFunctionality = controlFunctionality,
            nativeModuleLoading = nativeModuleLoading,
            nativeInstructionExecution = nativeInstructionExecution,
            completeApplicationWorkflow = completeApplicationWorkflow,
        )
    }

    companion object {
        fun compare(baseline: CompatibilityLabReport, current: CompatibilityLabReport): CompatibilityLabDiff {
            val baseSet = baseline.missingItems.toSet()
            val currSet = current.missingItems.toSet()
            val resolved = (baseSet - currSet).toList()
            val newlyMissing = (currSet - baseSet).toList()

            val changes = LinkedHashMap<String, Pair<LabCheckStatus, LabCheckStatus>>()
            fun check(name: String, a: LabCheckStatus, b: LabCheckStatus) {
                if (a != b) changes[name] = a to b
            }
            check("Package Inspection", baseline.packageInspection, current.packageInspection)
            check("Assembly Loading", baseline.assemblyLoading, current.assemblyLoading)
            check("CIL Execution", baseline.cilExecution, current.cilExecution)
            check("BCL Compatibility", baseline.bclCompatibility, current.bclCompatibility)
            check("XAML Parsing", baseline.xamlParsing, current.xamlParsing)
            check("XAML Rendering", baseline.xamlRendering, current.xamlRendering)
            check("Control Functionality", baseline.controlFunctionality, current.controlFunctionality)
            check("Networking", baseline.networking, current.networking)
            check("Native Dependency Resolution", baseline.nativeDependencyResolution, current.nativeDependencyResolution)
            check("Native Module Loading", baseline.nativeModuleLoading, current.nativeModuleLoading)
            check("Native Instruction Execution", baseline.nativeInstructionExecution, current.nativeInstructionExecution)
            check("Complete Application Workflow", baseline.completeApplicationWorkflow, current.completeApplicationWorkflow)

            fun rank(s: LabCheckStatus): Int = when (s) {
                LabCheckStatus.PASS -> 4
                LabCheckStatus.PARTIAL -> 3
                LabCheckStatus.WARNING -> 2
                LabCheckStatus.SKIPPED -> 1
                LabCheckStatus.FAIL -> 0
            }

            val anyImproved = resolved.isNotEmpty() ||
                (baseline.crashed && !current.crashed) ||
                changes.values.any { (a, b) -> a != LabCheckStatus.SKIPPED && b != LabCheckStatus.SKIPPED && rank(b) > rank(a) }
            val anyRegressed = newlyMissing.isNotEmpty() ||
                (!baseline.crashed && current.crashed) ||
                changes.values.any { (a, b) -> a != LabCheckStatus.SKIPPED && b != LabCheckStatus.SKIPPED && rank(b) < rank(a) }

            return CompatibilityLabDiff(
                applicationName = current.applicationName,
                baselineVersion = baseline.lumiaXVersion,
                currentVersion = current.lumiaXVersion,
                resolvedMissingItems = resolved,
                newlyMissingItems = newlyMissing,
                statusChanges = changes,
                improved = anyImproved && !anyRegressed,
                regressed = anyRegressed,
            )
        }
    }
}
