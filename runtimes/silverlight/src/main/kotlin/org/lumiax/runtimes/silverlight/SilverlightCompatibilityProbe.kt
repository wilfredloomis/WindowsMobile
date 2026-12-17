package org.lumiax.runtimes.silverlight

import org.lumiax.compat.CompatibilityRuntimeProbe
import org.lumiax.compat.LabCheckStatus
import org.lumiax.compat.RuntimeProbeResult
import org.lumiax.runtimes.silverlight.host.NetworkBridge
import org.lumiax.packages.WpPackageInfo
import org.lumiax.runtime.DiagnosticCategory
import org.lumiax.runtime.RuntimeTrace
import org.lumiax.runtimes.silverlight.host.ApplicationLifecycleState
import org.lumiax.runtimes.silverlight.xaml.XamlNodeSnapshot
import org.lumiax.vfs.VirtualFileSystem

/**
 * Isolated Silverlight execution probe for [org.lumiax.compat.CompatibilityLab].
 *
 * Launches a Windows Phone Silverlight package in a sandboxed [VirtualFileSystem],
 * separates XAML parsing from visible XAML rendering, verifies optional first-button
 * control interaction, and reports honest stage statuses without claiming complete
 * application workflow compatibility from startup alone.
 */
class SilverlightCompatibilityProbe(
    private val vfs: VirtualFileSystem,
    private val extractedRoot: String,
    private val exercisePrimaryButton: Boolean = true,
    private val trace: RuntimeTrace? = null,
) : CompatibilityRuntimeProbe {

    override fun runIsolated(packageInfo: WpPackageInfo): RuntimeProbeResult {
        var session: SilverlightAppSession? = null
        return try {
            session = SilverlightAppSession.launch(
                packageInfo = packageInfo,
                vfs = vfs,
                extractedRoot = extractedRoot,
                trace = trace,
            )
            var snap = session.snapshot()
            val xamlParsed = snap.rootNode != null
            val visibleCount = snap.rootNode?.let { countVisibleNodes(it) } ?: 0
            var controlStatus = LabCheckStatus.SKIPPED
            if (exercisePrimaryButton && snap.rootNode != null) {
                val firstButtonId = findFirstButtonId(snap.rootNode!!)
                if (firstButtonId != null) {
                    val diagsBefore = snap.structuredDiagnostics.size
                    session.tap(firstButtonId)
                    snap = session.snapshot()
                    val newDiags = snap.structuredDiagnostics.drop(diagsBefore)
                    val tapFaulted = snap.lifecycleState == ApplicationLifecycleState.FAULTED
                    val tapMissingApi = newDiags.any {
                        it.category == DiagnosticCategory.MISSING_METHOD ||
                            it.category == DiagnosticCategory.MISSING_TYPE ||
                            it.category == DiagnosticCategory.UNSUPPORTED_OS_SERVICE
                    }
                    controlStatus = when {
                        tapFaulted -> LabCheckStatus.FAIL
                        tapMissingApi -> LabCheckStatus.PARTIAL
                        else -> LabCheckStatus.PASS
                    }
                }
            }
            val faulted = snap.lifecycleState == ApplicationLifecycleState.FAULTED
            val networkingStatus = when {
                !NetworkBridge.capabilityGranted(packageInfo.capabilities) -> LabCheckStatus.SKIPPED
                session.networkBridge.isNetworkingAllowed -> LabCheckStatus.PASS
                else -> LabCheckStatus.WARNING
            }
            RuntimeProbeResult(
                loadedAssemblyCount = session.assemblyLoading.loaded,
                failedAssemblyChecks = session.assemblyLoading.failed,
                skippedNonManagedImages = session.assemblyLoading.nativeSkipped,
                skippedSatelliteImages = session.assemblyLoading.resourcesSkipped,
                skippedUnclassifiedImages = session.assemblyLoading.unclassifiedSkipped,
                cilExecuted = session.ranGuestInstructions(),
                xamlParsed = xamlParsed,
                xamlRendered = xamlParsed && visibleCount > 0,
                visibleVisualNodeCount = visibleCount,
                controlFunctionality = controlStatus,
                networking = networkingStatus,
                // A startup + single-button probe is NEVER a complete application workflow.
                completeApplicationWorkflow = if (faulted) LabCheckStatus.FAIL else LabCheckStatus.SKIPPED,
                crashed = faulted,
                crashMessage = if (faulted) snap.diagnostics.firstOrNull() else null,
                diagnostics = snap.structuredDiagnostics,
            )
        } catch (t: Throwable) {
            RuntimeProbeResult(
                crashed = true,
                crashMessage = t.message ?: t::class.java.simpleName,
                diagnostics = session?.diagnosticsCollector?.snapshot().orEmpty(),
            )
        } finally {
            runCatching { session?.close() }
        }
    }

    private fun countVisibleNodes(node: XamlNodeSnapshot): Int {
        if (!node.visible || node.opacity <= 0.001f) {
            return 0
        }
        return 1 + node.children.sumOf { countVisibleNodes(it) }
    }

    private fun findFirstButtonId(node: XamlNodeSnapshot): Int? {
        if (node.tag == "Button" || node.tag == "HyperlinkButton") return node.id
        for (child in node.children) {
            findFirstButtonId(child)?.let { return it }
        }
        return null
    }
}
