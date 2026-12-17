package org.lumiax.compat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.compat.lab.ArmInstructionScanner
import org.lumiax.compat.lab.DeepCompatibilityLab
import org.lumiax.compat.lab.Wp81RegressionFixtures
import org.lumiax.packages.AppIdentity
import org.lumiax.emulator.cpu.CpuArchitecture
import org.lumiax.packages.FrameworkRequirement
import org.lumiax.packages.FrameworkType
import org.lumiax.packages.binary.NativeBinaryInfo
import org.lumiax.packages.PackageDependencies
import org.lumiax.packages.PackageFormat
import org.lumiax.packages.binary.PeMachine
import org.lumiax.packages.WpPackageInfo
import org.lumiax.runtime.CompatibilityDiagnostic
import org.lumiax.runtime.DiagnosticCategory
import org.lumiax.runtime.DiagnosticSeverity
import java.io.ByteArrayOutputStream

class HonestCompatibilityAndScannerTest {

    private fun samplePackage(nativeBinaries: List<NativeBinaryInfo> = emptyList()) = WpPackageInfo(
        format = PackageFormat.XAP,
        fileName = "BrowserSample.xap",
        identity = AppIdentity("browser-sample", "Browser Sample", "Contoso", null, "1.0.0.0"),
        framework = FrameworkRequirement(FrameworkType.SILVERLIGHT, "8.1"),
        architecture = CpuArchitecture.ARM,
        dependencies = PackageDependencies(referencedAssemblies = listOf("mscorlib", "Microsoft.Phone")),
        capabilities = listOf("ID_CAP_NETWORKING"),
        screenResolutions = emptyList(),
        entryPoint = "MainPage.xaml",
        iconPath = null,
        nativeBinaries = nativeBinaries,
        childPackages = emptyList(),
        fileCount = 4,
        problems = emptyList(),
        isWindowsPhonePackage = true,
    )

    @Test
    fun `12-stage report separates XAML parsing from blank rendering and never marks workflow PASS from startup alone`() {
        val lab = CompatibilityLab(lumiaXVersion = "0.6.5-dev fix18")

        // Case 1: Startup parses XAML, but visual tree has 0 visible nodes (blank interface).
        val blankReport = lab.evaluate(samplePackage()) {
            RuntimeProbeResult(
                loadedAssemblyCount = 2,
                cilExecuted = true,
                xamlParsed = true,
                xamlRendered = true,
                visibleVisualNodeCount = 0,
                controlFunctionality = LabCheckStatus.SKIPPED,
                networking = LabCheckStatus.PASS,
                completeApplicationWorkflow = LabCheckStatus.SKIPPED,
            )
        }
        assertEquals(LabCheckStatus.PASS, blankReport.packageInspection)
        assertEquals(LabCheckStatus.PASS, blankReport.xamlParsing)
        assertEquals(LabCheckStatus.FAIL, blankReport.xamlRendering)
        assertEquals(LabCheckStatus.SKIPPED, blankReport.completeApplicationWorkflow)
        assertEquals(LabOverall.FAILED, blankReport.overall)

        // Case 2: Startup renders cleanly, but workflow was NOT verified.
        val startupOnly = lab.evaluate(samplePackage()) {
            RuntimeProbeResult(
                loadedAssemblyCount = 2,
                cilExecuted = true,
                xamlParsed = true,
                xamlRendered = true,
                visibleVisualNodeCount = 12,
                controlFunctionality = LabCheckStatus.PASS,
                networking = LabCheckStatus.PASS,
                completeApplicationWorkflow = LabCheckStatus.SKIPPED,
            )
        }
        assertEquals(LabCheckStatus.PASS, startupOnly.xamlParsing)
        assertEquals(LabCheckStatus.PASS, startupOnly.xamlRendering)
        assertEquals(LabCheckStatus.PASS, startupOnly.controlFunctionality)
        assertEquals(LabCheckStatus.SKIPPED, startupOnly.completeApplicationWorkflow)
        val text = startupOnly.format()
        assertTrue(text.contains("Package Inspection:"))
        assertTrue(text.contains("XAML Parsing:"))
        assertTrue(text.contains("XAML Rendering:"))
        assertTrue(text.contains("Control Functionality:"))
        assertTrue(text.contains("Native Dependency Resolution:"))
        assertTrue(text.contains("Native Module Loading:"))
        assertTrue(text.contains("Native Instruction Execution:"))
        assertTrue(text.contains("Complete Application Workflow:"))
        assertTrue(text.contains("Startup or probe pass does not imply complete application compatibility."))

        val json = startupOnly.toJson()
        assertTrue(json.contains("\"xamlParsing\":\"PASS\""))
        assertTrue(json.contains("\"controlFunctionality\":\"PASS\""))
        assertTrue(json.contains("\"nativeDependencyResolution\":\"PASS\""))
        assertTrue(json.contains("\"nativeModuleLoading\":\"SKIPPED\""))
        assertTrue(json.contains("\"nativeInstructionExecution\":\"SKIPPED\""))
        assertTrue(json.contains("\"completeApplicationWorkflow\":\"SKIPPED\""))
    }

    @Test
    fun `completeApplicationWorkflow downgrades to PARTIAL if any underlying stage is degraded`() {
        val lab = CompatibilityLab(lumiaXVersion = "0.6.5-dev fix18")
        val report = lab.evaluate(samplePackage()) {
            RuntimeProbeResult(
                loadedAssemblyCount = 1,
                cilExecuted = true,
                xamlParsed = true,
                xamlRendered = true,
                visibleVisualNodeCount = 5,
                controlFunctionality = LabCheckStatus.PASS,
                completeApplicationWorkflow = LabCheckStatus.PASS,
                diagnostics = listOf(
                    CompatibilityDiagnostic(
                        category = DiagnosticCategory.MISSING_METHOD,
                        symbol = "Microsoft.Phone.Controls.WebBrowser::SomeUnimplementedApi",
                        detail = "missing",
                        severity = DiagnosticSeverity.WARNING,
                    ),
                ),
            )
        }
        assertEquals(LabCheckStatus.PARTIAL, report.bclCompatibility)
        assertEquals(LabCheckStatus.PARTIAL, report.completeApplicationWorkflow)
        assertEquals(LabOverall.PARTIAL, report.overall)
    }

    @Test
    fun `DeepCompatibilityLab distinguishes native dependency resolution from actual native execution`() {
        val fixture = Wp81RegressionFixtures.silverlightWithNativeHelperFixture(includeNeonAndMissingExport = false)
        val deepLab = DeepCompatibilityLab(lumiaXVersion = "0.6.5-dev fix18")
        val deepReport = deepLab.analyze(fixture.info, fixture.files) {
            RuntimeProbeResult(
                loadedAssemblyCount = 1,
                cilExecuted = true,
                xamlParsed = true,
                xamlRendered = true,
                visibleVisualNodeCount = 4,
            )
        }
        // Native module exists in package, but no AppxManifest InProcessServer was activated (0 native classes executed).
        assertTrue(deepReport.nativeModules.isNotEmpty())
        assertTrue(deepReport.activatedNativeClasses.isEmpty())
        assertEquals(LabCheckStatus.SKIPPED, deepReport.baseReport.nativeModuleLoading)
        assertNotEquals(LabCheckStatus.PASS, deepReport.baseReport.nativeInstructionExecution)
        assertNotEquals(LabOverall.PASSED_PROBE, deepReport.baseReport.overall)
    }

    @Test
    fun `ArmInstructionScanner recognizes newly implemented NEON instructions while flagging unsupported ops`() {
        val buf = ByteArrayOutputStream()
        fun u16(v: Int) {
            buf.write(v and 0xFF)
            buf.write((v ushr 8) and 0xFF)
        }
        // Supported NEON in Thumb-2:
        // VLD1.8 {d0}, [r0] -> 0xF920 0x070F
        u16(0xF920); u16(0x070F)
        // VADD.I32 d0, d1, d2 -> 0xEF21 0x0802
        u16(0xEF21); u16(0x0802)
        // VREV64.32 d0, d1 -> 0xFFB8 0x0001
        u16(0xFFB8); u16(0x0001)
        // VEXT.8 d0, d1, d2, #4 -> 0xEFB1 0x0402
        u16(0xEFB1); u16(0x0402)
        // Genuinely unsupported:
        // SMC #0 -> 0xF7F0 0x8000
        u16(0xF7F0); u16(0x8000)
        // BKPT #0 -> 0xBE00
        u16(0xBE00)

        val scan = ArmInstructionScanner.scanRawThumbBuffer("NeonTest.dll", ".text", 0x1000, buf.toByteArray())
        assertEquals(6, scan.totalInstructionsScanned)
        assertEquals(4, scan.supportedCount)
        assertEquals(2, scan.unsupportedCount)
        assertFalse(scan.unsupportedInstructions.any { it.category.contains("NEON") })
        assertTrue(scan.unsupportedInstructions.any { it.category.contains("SMC") })
        assertTrue(scan.unsupportedInstructions.any { it.category.contains("BKPT") })
    }
}
