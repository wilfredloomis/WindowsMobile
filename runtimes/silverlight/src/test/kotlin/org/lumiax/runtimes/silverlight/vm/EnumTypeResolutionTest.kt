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
 * End-to-end enum `Type` resolution through emitted PE/CLI fixtures: TypeRef resolution
 * scopes, nested enum metadata in a second loaded assembly, and bounded diagnostics for
 * framework and unloaded-assembly enum references. Both DLLs are first-party fixtures;
 * no third-party guest code runs.
 */
class EnumTypeResolutionTest {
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
    fun `static member ref resolves a closed guest generic type to its definition`() {
        val fixture = CliAssemblyLoader.load(TestCilAssemblyEmitter.emitGenericMemberFixture())
        assertEquals("Fixture.Factory`1<System.Int32>", fixture.memberRefs.single().declaringTypeFullName)
        val diagnostics = org.lumiax.runtime.CompatibilityDiagnosticsCollector()
        val vm = newVm(CliAssemblySet(fixture, listOf(fixture)), diagnostics)
        assertEquals(42, vm.invokeStaticMethod("Fixture.Harness", "Run", emptyList()))
        assertTrue(diagnostics.snapshot().isEmpty())
    }

    @Test
    fun `nested enum in a referenced guest assembly resolves through its TypeRef scope`() {
        val lib = CliAssemblyLoader.load(TestCilAssemblyEmitter.emitEnumLibraryDll())
        val consumer = CliAssemblyLoader.load(TestCilAssemblyEmitter.emitEnumConsumerDll())
        // The loader composes nested TypeRef names with '+' and tracks the referenced assembly.
        assertEquals("EnumLib.Outer+NestedFlags", consumer.typeRefs[2].fullName)
        assertEquals("EnumLib", consumer.typeRefs[2].scopeAssemblyName)
        assertEquals(listOf("mscorlib", "EnumLib", "MissingLib"), consumer.assemblyRefs.map { it.name })
        assertTrue(lib.typesByFullName.containsKey("EnumLib.Outer+NestedFlags"))

        val diagnostics = org.lumiax.runtime.CompatibilityDiagnosticsCollector()
        val set = CliAssemblySet(primary = consumer, assemblies = listOf(consumer, lib))
        val vm = newVm(set, diagnostics)
        assertEquals(3, vm.invokeStaticMethod("EnumConsumer.Harness", "RunNested", listOf("Read, Write")))
        assertEquals(2, vm.invokeStaticMethod("EnumConsumer.Harness", "RunNested", listOf("Write")))
        assertEquals(3, vm.invokeStaticMethod("EnumConsumer.Harness", "RunNested", listOf("3")))
        assertTrue(diagnostics.snapshot().isEmpty())
    }

    @Test
    fun `enum from an unemulated framework assembly reports a bounded framework gap`() {
        val lib = CliAssemblyLoader.load(TestCilAssemblyEmitter.emitEnumLibraryDll())
        val consumer = CliAssemblyLoader.load(TestCilAssemblyEmitter.emitEnumConsumerDll())
        val diagnostics = org.lumiax.runtime.CompatibilityDiagnosticsCollector()
        val set = CliAssemblySet(primary = consumer, assemblies = listOf(consumer, lib))
        val vm = newVm(set, diagnostics)
        assertThrows(SilverlightExecutionException::class.java) {
            vm.invokeStaticMethod("EnumConsumer.Harness", "RunFramework", listOf("Red"))
        }
        assertEquals(
            "Enum.Parse (Type, String): type references an unavailable framework assembly",
            diagnostics.snapshot().single().detail,
        )
        // Fixed labels only: no guest type, assembly or input strings leak into diagnostics.
        assertTrue(diagnostics.toFormattedLines().none { "ConsoleColor" in it || "mscorlib" in it || "Red" in it })
    }

    @Test
    fun `enum from an unloaded referenced assembly reports a bounded missing-assembly gap`() {
        val lib = CliAssemblyLoader.load(TestCilAssemblyEmitter.emitEnumLibraryDll())
        val consumer = CliAssemblyLoader.load(TestCilAssemblyEmitter.emitEnumConsumerDll())
        val diagnostics = org.lumiax.runtime.CompatibilityDiagnosticsCollector()
        val set = CliAssemblySet(primary = consumer, assemblies = listOf(consumer, lib))
        val vm = newVm(set, diagnostics)
        assertThrows(SilverlightExecutionException::class.java) {
            vm.invokeStaticMethod("EnumConsumer.Harness", "RunMissing", listOf("Anything"))
        }
        assertEquals(
            "Enum.Parse (Type, String): type references an unloaded assembly",
            diagnostics.snapshot().single().detail,
        )
        assertTrue(diagnostics.toFormattedLines().none { "Widget" in it || "MissingLib" in it || "Anything" in it })
    }

    @Test
    fun `documented Silverlight framework FlowDirection enum parses cleanly while wrong assembly scope is rejected`() {
        val set = CliAssemblySet(primary = null, assemblies = emptyList())
        val flowType = ManagedObject("System.Type").apply {
            hostState["stringValue"] = "System.Windows.FlowDirection"
            hostState["typeScopeAssembly"] = "System.Windows"
        }
        val sig = listOf(
            org.lumiax.runtimes.silverlight.clr.CliTypeTag(org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind.OBJECT, "System.Type"),
            org.lumiax.runtimes.silverlight.clr.CliTypeTag(org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind.STRING, "System.String"),
        )
        val ltr = parseGuestEnum(set, listOf(flowType, "LeftToRight"), sig)
        assertTrue(ltr.handled)
        val ltrBox = (ltr.returnValue as ManagedObject).hostState["guestEnum"] as GuestEnumBox
        assertEquals(0, ltrBox.value)

        val rtl = parseGuestEnum(set, listOf(flowType, "RightToLeft"), sig)
        assertTrue(rtl.handled)
        val rtlBox = (rtl.returnValue as ManagedObject).hostState["guestEnum"] as GuestEnumBox
        assertEquals(1, rtlBox.value)

        val wrongScope = ManagedObject("System.Type").apply {
            hostState["stringValue"] = "System.Windows.FlowDirection"
            hostState["typeScopeAssembly"] = "mscorlib"
        }
        val wrongResult = parseGuestEnum(set, listOf(wrongScope, "LeftToRight"), sig)
        assertEquals(false, wrongResult.handled)
        assertEquals(
            "Enum.Parse (Type, String): type references an unavailable framework assembly",
            wrongResult.missingCallDetail,
        )
    }
}
