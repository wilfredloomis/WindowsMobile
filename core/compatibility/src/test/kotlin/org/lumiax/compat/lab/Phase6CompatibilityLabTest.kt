package org.lumiax.compat.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.runtimes.winrt.abi.WinRtHResult
import org.lumiax.vfs.FileVirtualFileSystem
import java.nio.file.Files
import java.io.ByteArrayOutputStream

class Phase6CompatibilityLabTest {

    @Test
    fun analyzesManagedAssembliesPInvokeTransitiveGraphMissingExportsAndRuntimeClasses() {
        val fixture = Wp81RegressionFixtures.silverlightWithNativeHelperFixture(includeNeonAndMissingExport = true)
        val lab = DeepCompatibilityLab(lumiaXVersion = "0.6.5-dev")
        val report = lab.analyze(fixture.info, fixture.files)

        // 1. Managed assembly + P/Invoke extraction
        assertEquals(1, report.managedAssemblies.size)
        val asm = report.managedAssemblies.first()
        assertEquals("Wp81MediaClient", asm.assemblyName)
        assertTrue(asm.assemblyReferences.contains("MissingHelperLib"))
        assertEquals(2, asm.pinvokeImports.size)

        // 2. Native ARM module extraction
        assertEquals(1, report.nativeModules.size)
        assertEquals("CodecNative.dll", report.nativeModules.first().fileName)

        // 3. Unified transitive dependency graph (managed -> P/Invoke -> native -> API-set + missing)
        val graph = report.dependencyGraph
        assertTrue(graph.nodes.containsKey("Wp81MediaClient"))
        assertTrue(graph.nodes.containsKey("codecnative"))
        assertTrue(graph.missingNodes.contains("MissingHelperLib"))
        assertTrue(graph.missingNodes.contains("missingtransitive"))
        assertEquals("kernel32.dll", graph.apiSetMappings["api-ms-win-core-processthreads-l1-1-1.dll"])
        assertTrue(graph.edges.any { it.from == "Wp81MediaClient" && it.to == "codecnative" && it.kind == DependencyEdgeKind.PINVOKE })
        assertTrue(graph.edges.any { it.from == "codecnative" && it.to == "missingtransitive" && it.kind == DependencyEdgeKind.NATIVE_IMPORT })

        // 4. Missing exports: bundled missing P/Invoke + unimplemented Win32 API + missing transitive DLL
        val missingLabels = report.missingExports.map { it.label }
        assertTrue("Expected missing bundled export", missingLabels.contains("codecnative!MissingExportFn"))
        assertTrue("Expected missing host export", missingLabels.contains("kernel32!UnimplementedWin32SyncApi"))
        assertTrue("Expected missing transitive export", missingLabels.contains("missingtransitive!InitCodecCore"))
        // Implemented host export (GetCurrentThreadId) and present bundled export (DecodeFrame) must NOT be flagged
        assertFalse(missingLabels.contains("kernel32!GetCurrentThreadId"))
        assertFalse(missingLabels.contains("codecnative!DecodeFrame"))

        // 5. Missing WinRT runtime classes
        val missingClasses = report.missingRuntimeClasses.map { it.className }
        assertTrue(missingClasses.contains("Windows.Media.Transcoding.MediaTranscoder"))
        assertFalse("Foundation struct should not be flagged as missing runtime class", missingClasses.contains("Windows.Foundation.Point"))
        assertFalse("Registered WinRT class should not be flagged", missingClasses.contains("Windows.Storage.ApplicationData"))

        // 6. Unsupported ARM CPU instructions detected (NEON SIMD + Thumb-16 UDF)
        assertEquals(2, report.totalUnsupportedArmInstructions)
        val categories = report.armInstructionScans.flatMap { it.unsupportedInstructions }.map { it.category }
        assertTrue(categories.any { it.contains("NEON") })
        assertTrue(categories.any { it.contains("UDF") })

        // 7. Formatted text and JSON structured reports
        val text = report.format()
        assertTrue(text.contains("=== Deep Compatibility Analysis ==="))
        assertTrue(text.contains("Missing Native Exports:"))
        assertTrue(text.contains("Unsupported ARM CPU Instructions:"))
        val json = report.toJson()
        assertTrue(json.contains("\"missingExports\":["))
        assertTrue(json.contains("\"unsupportedArmInstructions\":["))
        assertTrue(json.contains("\"missingRuntimeClasses\":["))
    }

    @Test
    fun analyzesWinMdAndRecordsNativeComponentActivationFailures() {
        val fixture = Wp81RegressionFixtures.winRtInProcessServerFixture()
        val lab = DeepCompatibilityLab(lumiaXVersion = "0.6.5-dev")
        val report = lab.analyze(fixture.info, fixture.files)

        // WinMD parsed cleanly
        assertEquals(1, report.winMdModules.size)
        assertEquals("Contoso.Native", report.winMdModules.first().assemblyName)
        assertTrue(report.winMdModules.first().runtimeClasses.contains("Contoso.Native.FailingComponent"))

        // All 3 InProcessServer declarations parsed from AppxManifest.xml
        assertEquals(3, report.inProcessServers.size)
        assertEquals(0, report.activatedNativeClasses.size)
        assertEquals(3, report.activationFailures.size)

        val byClass = report.activationFailures.associateBy { it.className }
        // 1. Missing DLL
        assertEquals(
            NativeActivationFailureStage.MISSING_DLL,
            byClass["Contoso.Native.MissingDllComponent"]?.stage,
        )
        // 2. Present DLL without DllGetActivationFactory
        assertEquals(
            NativeActivationFailureStage.MISSING_FACTORY_EXPORT,
            byClass["Contoso.Native.NoFactoryComponent"]?.stage,
        )
        // 3. Present DLL whose ARM Thumb-2 DllGetActivationFactory returns CLASS_E_CLASSNOTAVAILABLE
        val factoryFail = byClass["Contoso.Native.FailingComponent"]
        assertEquals(NativeActivationFailureStage.FACTORY_FAILED, factoryFail?.stage)
        assertEquals(WinRtHResult.CLASS_E_CLASSNOTAVAILABLE, factoryFail?.hresult)

        val formatted = report.format()
        assertTrue(formatted.contains("Native Component Activation Failures:"))
        assertTrue(formatted.contains("Contoso.Native.FailingComponent"))
        assertTrue(report.toJson().contains("\"activationFailures\":["))
    }

    @Test
    fun armInstructionScannerDistinguishesSupportedVfpAndThumb2FromUnsupportedNeonAndPrivilegedOps() {
        val buf = ByteArrayOutputStream()
        fun u16(v: Int) {
            buf.write(v and 0xFF)
            buf.write((v ushr 8) and 0xFF)
        }
        // Supported: PUSH {r4, lr}, VADD.F32 (cp10: 0xEE30 0x0A01), CP15 TPIDRURO (0xEE1D 0x0F70), POP {r4, pc}
        u16(0xB510)
        u16(0xEE30); u16(0x0A01) // VFPv3 cp10 -> supported
        u16(0xEE1D); u16(0x0F70) // MRC p15, 0, r0, c13, c0, 3 (TLS) -> supported
        // Unsupported: SMC (0xF7F0 0x8000), NEON VLD1 (0xF920 0x070F), BKPT (0xBE00), unmodeled CP14 (0xEE10 0x0E10)
        u16(0xF7F0); u16(0x8000)
        u16(0xF920); u16(0x070F)
        u16(0xBE00)
        u16(0xEE10); u16(0x0E10)
        u16(0xBD10)

        val scan = ArmInstructionScanner.scanRawThumbBuffer("Sample.dll", ".text", 0x1000, buf.toByteArray())
        assertEquals(8, scan.totalInstructionsScanned)
        assertEquals(4, scan.supportedCount)
        assertEquals(4, scan.unsupportedCount)
        val cats = scan.unsupportedInstructions.map { it.category }
        assertTrue(cats.any { it.contains("SMC") })
        assertTrue(cats.any { it.contains("NEON") })
        assertTrue(cats.any { it.contains("BKPT") })
        assertTrue(cats.any { it.contains("CP14") })
    }

    @Test
    fun crossVersionDiffAndVfsAnalysisDetectImprovementsCleanly() {
        val baselineFix = Wp81RegressionFixtures.silverlightWithNativeHelperFixture(includeNeonAndMissingExport = true)
        val improvedFix = Wp81RegressionFixtures.silverlightWithNativeHelperFixture(includeNeonAndMissingExport = false)

        val vfs = FileVirtualFileSystem(Files.createTempDirectory("lumiax-phase6-test").toFile())
        for ((path, bytes) in improvedFix.files) {
            vfs.write("/pkg/$path", bytes)
        }

        val baseline = DeepCompatibilityLab("0.6.4").analyze(baselineFix.info, baselineFix.files)
        val current = DeepCompatibilityLab("0.6.5-dev").analyzeFromVfs(improvedFix.info, vfs, "/pkg")

        val diff = DeepCompatibilityLab.diff(baseline, current)
        assertTrue(diff.improved)
        assertFalse(diff.regressed)
        assertEquals(-2, diff.unsupportedArmInstructionDelta)
        assertTrue(diff.resolvedMissingExports.contains("codecnative!MissingExportFn"))
        assertTrue(diff.resolvedMissingExports.contains("kernel32!UnimplementedWin32SyncApi"))
    }
}
