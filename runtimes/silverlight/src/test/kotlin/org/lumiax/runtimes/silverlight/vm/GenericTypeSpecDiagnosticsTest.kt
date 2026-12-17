package org.lumiax.runtimes.silverlight.vm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.lumiax.runtimes.silverlight.TestCilAssemblyEmitter
import org.lumiax.runtimes.silverlight.clr.CliAssemblyLoader
import org.lumiax.runtimes.silverlight.host.DefaultSilverlightNavigationService
import org.lumiax.runtimes.silverlight.host.QueueSilverlightDispatcher
import org.lumiax.runtimes.silverlight.host.VfsIsolatedStorage
import org.lumiax.runtimes.silverlight.xaml.XamlResourceDictionary
import org.lumiax.vfs.FileVirtualFileSystem

/**
 * Bounded MISSING_METHOD diagnostics for members on closed guest generic types
 * (MemberRef -> TypeSpec -> generic definition). Resolution semantics are unchanged
 * from the existing resolver; when a call through a constructed generic still fails,
 * the diagnostic names the exact stage (unloaded owner assembly, missing definition,
 * signature match) instead of a bare "unresolved" failure. All assemblies are
 * first-party fixtures; no third-party guest code runs.
 */
class GenericTypeSpecDiagnosticsTest {
    @get:Rule val folder = TemporaryFolder()

    private fun newVm(
        set: CliAssemblySet,
        diagnostics: org.lumiax.runtime.CompatibilityDiagnosticsCollector,
    ): CilVirtualMachine {
        val vm = CilVirtualMachine(set, diagnostics = diagnostics)
        vm.bclHost = SilverlightBclHost(
            assemblySet = set,
            isolatedStorage = VfsIsolatedStorage(FileVirtualFileSystem(folder.newFolder()), "test"),
            dispatcher = QueueSilverlightDispatcher(),
            navigationService = DefaultSilverlightNavigationService { true },
            appResources = XamlResourceDictionary(),
            loadComponentHandler = { _, _ -> },
            showMessageBoxHandler = { _, _ -> },
            invokeDelegateCallback = { _, _ -> null },
        )
        return vm
    }

    @Test
    fun `member the existing resolver accepts still executes with no diagnostics`() {
        val lib = CliAssemblyLoader.load(TestCilAssemblyEmitter.emitGenericServiceLibraryDll())
        val consumer = CliAssemblyLoader.load(TestCilAssemblyEmitter.emitGenericServiceConsumerDll())
        // Loader metadata for the diagnostic stage reporting.
        assertEquals("Toolkit.Service`1", consumer.memberRefs[0].genericOwner?.fullName)
        assertEquals("ToolkitLib", consumer.memberRefs[0].genericOwner?.assemblyName)
        val diagnostics = org.lumiax.runtime.CompatibilityDiagnosticsCollector()
        val vm = newVm(CliAssemblySet(consumer, listOf(consumer, lib)), diagnostics)
        // Unchanged behavior: the existing resolver still dispatches this call.
        assertEquals(42, vm.invokeStaticMethod("Consumer.Harness", "RunCreate", emptyList()))
        assertTrue(diagnostics.snapshot().isEmpty())
    }

    @Test
    fun `missing member on a closed generic reports the exact signature match stage`() {
        val lib = CliAssemblyLoader.load(TestCilAssemblyEmitter.emitGenericServiceLibraryDll())
        val consumer = CliAssemblyLoader.load(TestCilAssemblyEmitter.emitGenericServiceConsumerDll())
        val diagnostics = org.lumiax.runtime.CompatibilityDiagnosticsCollector()
        val vm = newVm(CliAssemblySet(consumer, listOf(consumer, lib)), diagnostics)
        assertThrows(SilverlightExecutionException::class.java) {
            vm.invokeStaticMethod("Consumer.Harness", "RunMissing", emptyList())
        }
        assertEquals(
            "Generic static call on Toolkit.Service`1: no exact signature match among 0 same-name candidate(s)",
            diagnostics.snapshot().single().detail,
        )
    }

    @Test
    fun `generic member with an unloaded owner assembly reports the missing assembly stage`() {
        val consumer = CliAssemblyLoader.load(TestCilAssemblyEmitter.emitGenericServiceConsumerDll())
        val diagnostics = org.lumiax.runtime.CompatibilityDiagnosticsCollector()
        val vm = newVm(CliAssemblySet(consumer, listOf(consumer)), diagnostics)
        assertThrows(SilverlightExecutionException::class.java) {
            vm.invokeStaticMethod("Consumer.Harness", "RunCreate", emptyList())
        }
        assertEquals(
            "Generic static call on Toolkit.Service`1: assembly 'ToolkitLib' is not loaded",
            diagnostics.snapshot().single().detail,
        )
    }
}
