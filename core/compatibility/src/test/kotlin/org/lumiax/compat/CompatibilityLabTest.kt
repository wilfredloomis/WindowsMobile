package org.lumiax.compat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.emulator.cpu.CpuArchitecture
import org.lumiax.packages.AppIdentity
import org.lumiax.packages.FrameworkRequirement
import org.lumiax.packages.FrameworkType
import org.lumiax.packages.PackageDependencies
import org.lumiax.packages.PackageFormat
import org.lumiax.packages.WpPackageInfo
import org.lumiax.packages.binary.NativeBinaryInfo
import org.lumiax.packages.binary.PeMachine
import org.lumiax.runtime.CompatibilityDiagnostic
import org.lumiax.runtime.DiagnosticCategory
import org.lumiax.runtime.DiagnosticSeverity

class CompatibilityLabTest {

    private fun sampleSilverlightPackage(withNativeBinary: Boolean = false): WpPackageInfo =
        WpPackageInfo(
            format = PackageFormat.XAP,
            fileName = "Example.xap",
            identity = AppIdentity(
                productId = "{11111111-2222-3333-4444-555555555555}",
                title = "Example.xap",
                publisher = "Contoso",
                publisherId = null,
                version = "1.0.0.0",
            ),
            framework = FrameworkRequirement(FrameworkType.SILVERLIGHT, "8.1"),
            architecture = CpuArchitecture.ARM,
            dependencies = PackageDependencies(referencedAssemblies = listOf("mscorlib", "System.Windows")),
            capabilities = listOf("ID_CAP_NETWORKING"),
            screenResolutions = emptyList(),
            entryPoint = "MainPage.xaml",
            iconPath = null,
            nativeBinaries = if (withNativeBinary) {
                listOf(NativeBinaryInfo("helper.dll", PeMachine.ARM, isManaged = false, ilOnly = false, requires32Bit = false, isDll = true))
            } else {
                emptyList()
            },
            childPackages = emptyList(),
            fileCount = 4,
            problems = emptyList(),
            isWindowsPhonePackage = true,
        )

    @Test
    fun `report labels only an observed enum signature and omits arbitrary diagnostic detail`() {
        val safeDetail = "Enum.Parse (Type, String): enum type metadata unavailable"
        val report = CompatibilityLab().evaluate(sampleSilverlightPackage()) {
            RuntimeProbeResult(loadedAssemblyCount = 1, cilExecuted = true, xamlRendered = true,
                diagnostics = listOf(safeDetail, "Guest.Sensitive.Type: private argument").map { detail ->
                    CompatibilityDiagnostic(DiagnosticCategory.MISSING_METHOD, DiagnosticSeverity.ERROR,
                        "System.Enum::Parse", detail)
                })
        }.format()
        assertTrue("Observed Enum.Parse gaps (startup or probe interaction):" in report)
        assertTrue(safeDetail in report)
        assertFalse("private argument" in report)
        val unprobed = CompatibilityLab().evaluate(sampleSilverlightPackage()).format()
        assertFalse("Observed Enum.Parse gaps" in unprobed)
    }

    @Test
    fun `compatibility lab formats structured report with missing APIs and native warnings`() {
        val lab = CompatibilityLab(lumiaXVersion = "0.5")
        val pkg = sampleSilverlightPackage(withNativeBinary = true)

        val report = lab.evaluate(pkg) {
            RuntimeProbeResult(
                loadedAssemblyCount = 2,
                cilExecuted = true,
                xamlRendered = true,
                networking = LabCheckStatus.PASS,
                diagnostics = listOf(
                    CompatibilityDiagnostic(
                        category = DiagnosticCategory.MISSING_TYPE,
                        severity = DiagnosticSeverity.WARNING,
                        symbol = "System.SomeNamespace.SomeClass",
                        detail = "Type not found",
                    ),
                    CompatibilityDiagnostic(
                        category = DiagnosticCategory.UNSUPPORTED_OS_SERVICE,
                        severity = DiagnosticSeverity.WARNING,
                        symbol = "Microsoft.Phone.SomeService",
                        detail = "Service not registered",
                    ),
                ),
            )
        }

        assertEquals(LabCheckStatus.PASS, report.packageAnalysis)
        assertEquals(LabCheckStatus.PASS, report.assemblyLoading)
        assertEquals(LabCheckStatus.PASS, report.cilExecution)
        assertEquals(LabCheckStatus.PARTIAL, report.bclCompatibility)
        assertEquals(LabCheckStatus.PASS, report.xamlRendering)
        assertEquals(LabCheckStatus.WARNING, report.nativeDependencies)
        assertEquals(CompatibilityLevel.EXPERIMENTAL, report.staticReport.level)

        val formatted = report.format()
        assertTrue(formatted.contains("LumiaX Compatibility Lab (0.5)"))
        assertTrue(formatted.contains("Application: Example.xap"))
        assertTrue(formatted.contains("BCL Compatibility:") && formatted.contains("PARTIAL"))
        assertTrue(formatted.contains("Native Dependency Resolution:") && formatted.contains("WARNING"))
        assertTrue(formatted.contains("- System.SomeNamespace.SomeClass"))
        assertTrue(formatted.contains("- Microsoft.Phone.SomeService"))
        val json = report.toJson()
        assertTrue(json.contains("\"lumiaXVersion\":\"0.5\""))
        assertTrue(json.contains("\"bclCompatibility\":\"PARTIAL\""))
        assertTrue(json.contains("\"System.SomeNamespace.SomeClass\""))
    }

    @Test
    fun `compatibility lab compares versions and detects resolved gaps`() {
        val pkg = sampleSilverlightPackage()
        val v04 = CompatibilityLab("0.4").evaluate(pkg) {
            RuntimeProbeResult(
                loadedAssemblyCount = 1,
                cilExecuted = true,
                xamlRendered = true,
                diagnostics = listOf(
                    CompatibilityDiagnostic(
                        category = DiagnosticCategory.MISSING_METHOD,
                        severity = DiagnosticSeverity.ERROR,
                        symbol = "System.Convert::ToInt32",
                        detail = "Not implemented",
                    ),
                ),
            )
        }
        val v05 = CompatibilityLab("0.5").evaluate(pkg) {
            RuntimeProbeResult(
                loadedAssemblyCount = 1,
                cilExecuted = true,
                xamlRendered = true,
                diagnostics = emptyList(),
            )
        }

        val diff = CompatibilityLab.compare(v04, v05)
        assertTrue(diff.improved)
        assertFalse(diff.regressed)
        assertEquals(listOf("System.Convert::ToInt32"), diff.resolvedMissingItems)
        assertEquals(LabCheckStatus.PARTIAL to LabCheckStatus.PASS, diff.statusChanges["BCL Compatibility"])
        assertTrue(diff.format().contains("0.4 -> 0.5"))
    }
    @Test
    fun `observed failure does not become static launch eligibility or a networking pass`() {
        val packageInfo = sampleSilverlightPackage()
        val lab = CompatibilityLab()
        assertEquals(LabOverall.NOT_PROBED, lab.evaluate(packageInfo).overall)
        val observed = RuntimeProbeResult(loadedAssemblyCount = 1, cilExecuted = true, xamlRendered = true)
        val untested = lab.evaluate(packageInfo) { observed }
        assertEquals(LabCheckStatus.SKIPPED, untested.networking)
        assertEquals(LabOverall.PASSED_PROBE, untested.overall)
        assertEquals(LabOverall.PARTIAL, lab.evaluate(packageInfo) { observed.copy(networking = LabCheckStatus.PARTIAL) }.overall)
        assertEquals(LabOverall.FAILED, lab.evaluate(packageInfo) { observed.copy(networking = LabCheckStatus.FAIL) }.overall)
        val crash = lab.evaluate(packageInfo) { throw IllegalStateException("fixture stopped") }
        assertEquals(LabOverall.FAILED, crash.overall)
        assertEquals(CompatibilityLevel.EXPERIMENTAL, crash.staticReport.level)
    }

}
