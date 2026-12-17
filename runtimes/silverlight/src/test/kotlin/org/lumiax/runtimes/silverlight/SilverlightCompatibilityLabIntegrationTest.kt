package org.lumiax.runtimes.silverlight

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.compat.CompatibilityLab
import org.lumiax.compat.CompatibilityLevel
import org.lumiax.compat.LabCheckStatus
import org.lumiax.emulator.cpu.CpuArchitecture
import org.lumiax.packages.AppIdentity
import org.lumiax.packages.FrameworkRequirement
import org.lumiax.packages.FrameworkType
import org.lumiax.packages.PackageDependencies
import org.lumiax.packages.PackageFormat
import org.lumiax.packages.WpPackageInfo
import org.lumiax.runtime.DiagnosticCategory
import org.lumiax.vfs.FileVirtualFileSystem
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets

/**
 * End-to-end Compatibility Lab integration tests exercising realistic
 * Silverlight page fixtures (standard controls + unsupported custom controls)
 * inside an isolated [FileVirtualFileSystem].
 */
class SilverlightCompatibilityLabIntegrationTest {
    @get:Rule val folder = TemporaryFolder()

    private fun packageInfo(title: String, entryPoint: String = "MainPage.xaml"): WpPackageInfo =
        WpPackageInfo(
            format = PackageFormat.XAP,
            fileName = "$title.xap",
            identity = AppIdentity(
                productId = "{aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee}",
                title = title,
                publisher = "LumiaX Fixtures",
                publisherId = null,
                version = "1.0.0.0",
            ),
            framework = FrameworkRequirement(FrameworkType.SILVERLIGHT, "8.1"),
            architecture = CpuArchitecture.ANY_CPU,
            dependencies = PackageDependencies(referencedAssemblies = listOf("mscorlib", "System.Windows", "Microsoft.Phone")),
            capabilities = listOf("ID_CAP_NETWORKING"),
            screenResolutions = emptyList(),
            entryPoint = entryPoint,
            iconPath = null,
            nativeBinaries = emptyList(),
            childPackages = emptyList(),
            fileCount = 3,
            problems = emptyList(),
            isWindowsPhonePackage = true,
        )

    @Test
    fun `compatibility lab runs standard Silverlight fixture cleanly end to end`() {
        val vfs = FileVirtualFileSystem(folder.newFolder())
        val root = "/apps/calc"
        vfs.mkdirs(root)
        vfs.write(
            "$root/MainPage.xaml",
            """
            <phone:PhoneApplicationPage
                xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
                xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml"
                xmlns:phone="clr-namespace:Microsoft.Phone.Controls;assembly=Microsoft.Phone">
                <StackPanel>
                    <TextBlock x:Name="TitleText" Text="Lumia Calculator" />
                    <Button x:Name="ActionBtn" Content="Compute" />
                </StackPanel>
            </phone:PhoneApplicationPage>
            """.trimIndent().toByteArray(StandardCharsets.UTF_8),
        )

        val lab = CompatibilityLab(lumiaXVersion = "0.5")
        val trace = org.lumiax.runtime.RuntimeTrace()
        val probe = SilverlightCompatibilityProbe(vfs, root, trace = trace)
        val report = lab.evaluate(packageInfo("LumiaCalc"), probe)

        assertEquals(LabCheckStatus.PASS, report.packageAnalysis)
        assertEquals(LabCheckStatus.PASS, report.xamlRendering)
        assertEquals(LabCheckStatus.SKIPPED, report.cilExecution)
        assertEquals(LabCheckStatus.SKIPPED, report.networking)
        val stages = trace.snapshot().events.map { it.stage.name }
        assertEquals(listOf("START", "XAML_PARSE", "XAML_TREE", "START", "CLOSE"), stages)
        assertEquals(CompatibilityLevel.EXPERIMENTAL, report.staticReport.level)
        assertFalse(report.crashed)
        assertTrue(report.format().contains("Application: LumiaCalc"))
    }

    @Test
    fun `mixed assembly results report partial without mistaking optional companions for failures`() {
        val vfs = FileVirtualFileSystem(folder.newFolder())
        val root = "/apps/mixed"
        vfs.mkdirs(root)
        val xaml = """<StackPanel xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation" />"""
        vfs.write("$root/MainPage.xaml", xaml.toByteArray())
        vfs.write("$root/LumiaXCounter.dll", TestCilAssemblyEmitter.emitLumiaXCounterDll(1, xaml))
        vfs.write("$root/Companion.resources.dll", "satellite fixture".toByteArray())
        vfs.write("$root/OptionalNative.dll", "non-managed fixture marker".toByteArray())
        vfs.write("$root/Unknown.dll", "unclassified fixture".toByteArray())
        vfs.write("$root/AppManifest.xaml", """
            <Deployment EntryPointAssembly="LumiaXCounter"><Deployment.Parts>
              <AssemblyPart Source="LumiaXCounter.dll"/>
              <AssemblyPart Source="MissingPrivateName.dll"/>
            </Deployment.Parts></Deployment>
        """.trimIndent().toByteArray())
        val optional = org.lumiax.packages.binary.NativeBinaryInfo("OptionalNative.dll",
            org.lumiax.packages.binary.PeMachine.ARM, false, false, false, true)
        val trace = org.lumiax.runtime.RuntimeTrace(capacity = 24)
        val report = CompatibilityLab().evaluate(packageInfo("Counter").copy(nativeBinaries = listOf(optional)),
            SilverlightCompatibilityProbe(vfs, root, trace = trace))
        assertEquals(LabCheckStatus.PARTIAL, report.assemblyLoading)
        assertEquals(LabCheckStatus.WARNING, report.nativeDependencies)
        assertTrue(report.format().contains("1 loaded, 1 failed; skipped 1 non-managed PE, 1 satellite, 1 unclassified"))
        repeat(100) { trace.record(org.lumiax.runtime.TraceStage.METHOD_ENTER, org.lumiax.runtime.TraceOutcome.BEGIN) }
        val snapshot = trace.snapshot()
        assertEquals("REQUIRED_FILE_MISSING", snapshot.firstFailures.first().reason.name)
        assertFalse(snapshot.export().contains("MissingPrivateName"))
    }

    @Test
    fun `an explicitly declared missing entry assembly with no managed success fails the assembly check`() {
        val vfs = FileVirtualFileSystem(folder.newFolder())
        vfs.mkdirs("/app")
        vfs.write("/app/AppManifest.xaml", """<Deployment EntryPointAssembly="Unavailable"/>""".toByteArray())
        vfs.write("/app/MainPage.xaml", """<StackPanel xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"/>""".toByteArray())
        val trace = org.lumiax.runtime.RuntimeTrace()
        val report = CompatibilityLab().evaluate(packageInfo("Fixture"), SilverlightCompatibilityProbe(vfs, "/app", trace = trace))
        assertEquals(LabCheckStatus.FAIL, report.assemblyLoading)
        assertEquals(LabCheckStatus.PASS, report.xamlRendering)
        assertEquals("ENTRY_ASSEMBLY_MISSING", trace.snapshot().firstFailures.first().reason.name)
    }

    @Test
    fun `compatibility lab detects unsupported XAML control in third-party app fixture`() {
        val vfs = FileVirtualFileSystem(folder.newFolder())
        val root = "/apps/ad_app"
        vfs.mkdirs(root)
        vfs.write(
            "$root/MainPage.xaml",
            """
            <phone:PhoneApplicationPage
                xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
                xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml"
                xmlns:phone="clr-namespace:Microsoft.Phone.Controls;assembly=Microsoft.Phone"
                xmlns:ads="clr-namespace:Microsoft.Advertising.Mobile.UI;assembly=Microsoft.Advertising.Mobile.UI">
                <StackPanel>
                    <TextBlock Text="News Reader" />
                    <ads:AdControl ApplicationId="demo" AdUnitId="unit1" />
                </StackPanel>
            </phone:PhoneApplicationPage>
            """.trimIndent().toByteArray(StandardCharsets.UTF_8),
        )

        val lab = CompatibilityLab(lumiaXVersion = "0.5")
        val probe = SilverlightCompatibilityProbe(vfs, root)
        val report = lab.evaluate(packageInfo("NewsReader"), probe)

        assertEquals(LabCheckStatus.PARTIAL, report.xamlRendering)
        assertTrue(report.diagnostics.any { it.category == DiagnosticCategory.UNSUPPORTED_XAML_ELEMENT && it.symbol == "AdControl" })
        assertTrue(report.missingItems.contains("AdControl"))
    }

    @Test
    fun `real Silverlight packages in sample folder pass assembly loading and render startup XAML`() {
        val sampleDir = java.io.File(System.getProperty("lumiax.sampleDir") ?: "../../tests/samples/real")
        val packages = sampleDir.listFiles { file ->
            org.lumiax.packages.PackageFormat.fromFileName(file.name) != null
        }.orEmpty().sortedBy { it.name }
        org.junit.Assume.assumeTrue("No real packages found in ${sampleDir.absolutePath}", packages.isNotEmpty())

        val inspector = org.lumiax.packages.PackageInspector(org.lumiax.packages.binary.JvmPeBinaryAnalyzer)
        var probedSilverlightCount = 0
        for (file in packages) {
            val inspected = file.inputStream().use { inspector.inspect(it, file.name) }
            assertTrue("${file.name} failed inspection: $inspected", inspected is org.lumiax.packages.InspectionResult.Success)
            val info = (inspected as org.lumiax.packages.InspectionResult.Success).inspected.info
            if (!SilverlightRuntime.canPackageRun(info)) continue
            probedSilverlightCount++

            val vfs = FileVirtualFileSystem(folder.newFolder())
            file.inputStream().use { org.lumiax.apps.PackageExtractor(vfs).extract(it, "/extracted") }
            val trace = org.lumiax.runtime.RuntimeTrace(capacity = 256)
            val report = CompatibilityLab().evaluate(info, SilverlightCompatibilityProbe(vfs, "/extracted", trace = trace))
            assertFalse("${file.name} crashed during Compatibility Lab probe: ${report.crashMessage}", report.crashed)
            assertEquals("${file.name} assembly loading status", LabCheckStatus.PASS, report.assemblyLoading)
            assertTrue(
                "${file.name} XAML rendering failed: ${report.xamlRendering}",
                report.xamlRendering == LabCheckStatus.PASS || report.xamlRendering == LabCheckStatus.PARTIAL,
            )
        }
        org.junit.Assume.assumeTrue("No runnable Silverlight packages in ${sampleDir.absolutePath}", probedSilverlightCount > 0)
    }
}
