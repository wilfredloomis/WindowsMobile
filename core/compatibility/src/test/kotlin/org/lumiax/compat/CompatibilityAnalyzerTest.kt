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

class CompatibilityAnalyzerTest {
    private val analyzer = CompatibilityAnalyzer()

    private fun info(
        type: FrameworkType,
        architecture: CpuArchitecture = CpuArchitecture.ANY_CPU,
        capabilities: List<String> = emptyList(),
        entryPoint: String? = null,
        nativeBinaries: List<NativeBinaryInfo> = emptyList(),
        referencedAssemblies: List<String> = emptyList(),
        isWindowsPhone: Boolean = true,
    ) = WpPackageInfo(
        format = PackageFormat.APPX,
        fileName = "App.appx",
        identity = AppIdentity("id", "App", "Publisher", null, "1.0"),
        framework = FrameworkRequirement(type, "8.1"),
        architecture = architecture,
        dependencies = PackageDependencies(referencedAssemblies = referencedAssemblies),
        capabilities = capabilities,
        screenResolutions = emptyList(),
        entryPoint = entryPoint,
        iconPath = null,
        nativeBinaries = nativeBinaries,
        childPackages = emptyList(),
        fileCount = 1,
        problems = emptyList(),
        isWindowsPhonePackage = isWindowsPhone,
    )

    @Test
    fun `pure managed silverlight application with entry point is runnable in experimental host`() {
        val report = analyzer.evaluate(
            info(
                type = FrameworkType.SILVERLIGHT,
                entryPoint = "MainPage.xaml",
                capabilities = listOf("ID_CAP_NETWORKING", "ID_CAP_LOCATION"),
                referencedAssemblies = listOf("Microsoft.Phone", "System.Windows", "mscorlib"),
            ),
        )

        assertEquals(CompatibilityLevel.EXPERIMENTAL, report.level)
        assertTrue(report.canRun)
        assertTrue(report.unimplementedAreas.isEmpty())
        assertTrue(report.requirements.any { it.contains("Network, GPS") })
        assertTrue(report.requirements.any { it.contains("Referenced assemblies: Microsoft.Phone") })
    }

    @Test
    fun `silverlight application with bundled native binaries launches with stubbed native calls`() {
        val armDll = NativeBinaryInfo("Native/Codec.dll", PeMachine.ARM, isManaged = false, ilOnly = false, requires32Bit = false, isDll = true)
        val report = analyzer.evaluate(
            info(
                type = FrameworkType.SILVERLIGHT,
                architecture = CpuArchitecture.ARM,
                entryPoint = "MainPage.xaml",
                nativeBinaries = listOf(armDll),
            ),
        )

        assertEquals(CompatibilityLevel.EXPERIMENTAL, report.level)
        assertTrue(report.canRun)
        assertTrue(report.requirements.any { it.contains("not executed") })
    }

    @Test
    fun `silverlight application without an entry point cannot run`() {
        val report = analyzer.evaluate(info(FrameworkType.SILVERLIGHT, entryPoint = null))

        assertEquals(CompatibilityLevel.PLANNED, report.level)
        assertFalse(report.canRun)
    }

    @Test
    fun `silverlight app with XNA media helper reference stays runnable`() {
        val report = analyzer.evaluate(
            info(
                type = FrameworkType.SILVERLIGHT,
                entryPoint = "MainPage.xaml",
                referencedAssemblies = listOf("Microsoft.Xna.Framework", "Microsoft.Xna.Framework.Media"),
            ),
        )

        assertEquals(CompatibilityLevel.EXPERIMENTAL, report.level)
        assertTrue(report.canRun)
        assertTrue(report.requirements.any { it.contains("XNA helper") })
    }

    @Test
    fun `silverlight app requiring XNA game assemblies stays unsupported`() {
        val report = analyzer.evaluate(
            info(
                type = FrameworkType.SILVERLIGHT,
                entryPoint = "MainPage.xaml",
                referencedAssemblies = listOf("Microsoft.Xna.Framework.Game"),
            ),
        )

        assertEquals(CompatibilityLevel.UNSUPPORTED, report.level)
        assertFalse(report.canRun)
    }

    @Test
    fun `winrt application lists its phase 8 areas`() {
        val report = analyzer.evaluate(info(FrameworkType.WINRT))

        assertEquals(CompatibilityLevel.PLANNED, report.level)
        assertFalse(report.canRun)
        assertEquals(7, report.unimplementedAreas.size)
        assertTrue(report.requirements.first().contains("Phase 8"))
    }

    @Test
    fun `xna application is not supported`() {
        val report = analyzer.evaluate(info(FrameworkType.XNA))

        assertEquals(CompatibilityLevel.UNSUPPORTED, report.level)
        assertFalse(report.canRun)
    }

    @Test
    fun `x86 package is not supported because only ARM is emulated`() {
        val report = analyzer.evaluate(info(FrameworkType.NATIVE, architecture = CpuArchitecture.X86))

        assertEquals(CompatibilityLevel.UNSUPPORTED, report.level)
        assertTrue(report.summary.contains("x86"))
    }

    @Test
    fun `package that is not for Windows Phone is rejected`() {
        val report = analyzer.evaluate(info(FrameworkType.WINRT, isWindowsPhone = false))

        assertEquals(CompatibilityLevel.UNSUPPORTED, report.level)
        assertTrue(report.summary.contains("does not target Windows Phone"))
    }
}
