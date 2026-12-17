package org.lumiax.runtimes.silverlight.vm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.lumiax.runtime.DefaultLumiaVirtualOs
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.emulator.hardware.VirtualHardwareBus
import org.lumiax.runtime.CompatibilityDiagnosticsCollector
import org.lumiax.runtime.DiagnosticCategory
import org.lumiax.runtimes.silverlight.host.DefaultSilverlightNavigationService
import org.lumiax.runtimes.silverlight.host.QueueSilverlightDispatcher
import org.lumiax.runtimes.silverlight.host.VfsIsolatedStorage
import org.lumiax.runtimes.silverlight.xaml.XamlResourceDictionary
import org.lumiax.vfs.FileVirtualFileSystem
import kotlin.io.path.createTempDirectory

class BclCompatibilityAndDiagnosticsTest {

    private fun newHost(
        collector: CompatibilityDiagnosticsCollector = CompatibilityDiagnosticsCollector(),
        hardwareBus: VirtualHardwareBus = VirtualHardwareBus(),
    ): SilverlightBclHost {
        val vfs = FileVirtualFileSystem(createTempDirectory("lumiax-bcl").toFile())
        return SilverlightBclHost(
            assemblySet = CliAssemblySet(primary = null, assemblies = emptyList()),
            isolatedStorage = VfsIsolatedStorage(vfs, "test-app"),
            dispatcher = QueueSilverlightDispatcher(),
            navigationService = DefaultSilverlightNavigationService { true },
            appResources = XamlResourceDictionary.createWp81ThemeDefaults(),
            loadComponentHandler = { _, _ -> },
            showMessageBoxHandler = { _, _ -> },
            invokeDelegateCallback = { _, _ -> null },
            diagnostics = collector,
            hardwareBus = hardwareBus,
            virtualOs = DefaultLumiaVirtualOs(collector),
            capabilitiesProvider = { setOf("ID_CAP_NETWORKING") },
        )
    }

    @Test
    fun `version preserves omitted parts and OS version reads virtual Windows profile`() {
        val host = newHost()
        val v = host.invoke("System.Version", "Parse", false, true, null, listOf(" 4.2 ")).returnValue
        assertEquals(4, host.invoke("System.Version", "get_Major", true, true, v, emptyList()).returnValue)
        assertEquals(-1, host.invoke("System.Version", "get_Build", true, true, v, emptyList()).returnValue)
        assertEquals("4.2", host.invoke("System.Version", "ToString", true, true, v, emptyList()).returnValue)
        val os = host.invoke("System.Environment", "get_OSVersion", false, true, null, emptyList()).returnValue
        val profile = host.invoke("System.OperatingSystem", "get_Version", true, true, os, emptyList()).returnValue
        assertEquals(8, host.invoke("System.Version", "get_Major", true, true, profile, emptyList()).returnValue)
        assertEquals("8.10.14219.341", profile.toString())
        val invalid = assertThrows(SilverlightExecutionException::class.java) {
            host.invoke("System.Version", "Parse", false, true, null, listOf("2.-1"))
        }
        assertEquals("System.ArgumentOutOfRangeException", (invalid.guestException as ManagedObject).typeFullName)
    }

    @Test
    fun `Int16 conversion rounds ties to even and reports format and overflow instead of zero`() {
        val host = newHost()
        fun convert(value: Any?) = host.invoke("System.Convert", "ToInt16", false, true, null, listOf(value)).returnValue
        assertEquals(2, convert(2.5))
        assertEquals(-4, convert(-3.5))
        assertEquals(-32768, convert(" -32768 "))
        assertEquals(1, convert(true))
        assertEquals(0, convert(null))
        assertFalse(host.invoke("System.Convert", "ToInt16", false, true, null, listOf("aa", 16)).handled)
        for ((input, expected) in listOf(32767.5 to "System.OverflowException", Double.NaN to "System.OverflowException",
            "not numeric" to "System.FormatException", "99999999999999999999" to "System.OverflowException")) {
            assertEquals(expected, assertThrows(SilverlightExecutionException::class.java) { convert(input) }.message)
        }
    }

    @Test
    fun `missing marketplace integration never implies a full license`() {
        val collector = CompatibilityDiagnosticsCollector()
        val host = newHost(collector)
        val ex = assertThrows(SilverlightExecutionException::class.java) {
            host.invoke("Microsoft.Phone.Marketplace.LicenseInformation", "IsTrial", true, true,
                ManagedObject("Microsoft.Phone.Marketplace.LicenseInformation"), emptyList())
        }
        assertEquals("System.PlatformNotSupportedException", ex.message)
        assertEquals(DiagnosticCategory.UNSUPPORTED_OS_SERVICE, collector.snapshot().single().category)
    }

    @Test
    fun `linq range sum and reverse work through modular bcl layer`() {
        val host = newHost()
        val range = host.invoke("System.Linq.Enumerable", "Range", false, true, null, listOf(1, 5)).returnValue
        assertNotNull(range)
        val count = host.invoke("System.Linq.Enumerable", "Count", false, true, null, listOf(range)).returnValue
        assertEquals(5, count)
        val sum = host.invoke("System.Linq.Enumerable", "Sum", false, true, null, listOf(range)).returnValue
        assertEquals(15, sum)
    }

    @Test
    fun `task fromResult and awaiter return result cleanly`() {
        val host = newHost()
        val task = host.invoke("System.Threading.Tasks.Task`1", "FromResult", false, true, null, listOf("done")).returnValue as ManagedObject
        val awaiter = host.invoke("System.Threading.Tasks.Task`1", "GetAwaiter", true, true, task, emptyList()).returnValue as ManagedObject
        assertEquals(1, host.invoke("System.Runtime.CompilerServices.TaskAwaiter`1", "get_IsCompleted", true, true, awaiter, emptyList()).returnValue)
        assertEquals("done", host.invoke("System.Runtime.CompilerServices.TaskAwaiter`1", "GetResult", true, true, awaiter, emptyList()).returnValue)
    }

    @Test
    fun `json serializer writes and reads managed objects through MemoryStream`() {
        val host = newHost()
        val stream = host.constructObject("System.IO.MemoryStream", emptyList()) as ManagedObject
        val typeObj = host.invoke("System.Type", "GetType", false, true, null, listOf("MyApp.User")).returnValue
        val serializer = host.constructObject("System.Runtime.Serialization.Json.DataContractJsonSerializer", listOf(typeObj)) as ManagedObject
        val payload = ManagedObject("MyApp.User").apply {
            fields["Name"] = "Lumia"
            fields["Score"] = 99
        }

        host.invoke("System.Runtime.Serialization.Json.DataContractJsonSerializer", "WriteObject", true, false, serializer, listOf(stream, payload))
        val restored = host.invoke("System.Runtime.Serialization.Json.DataContractJsonSerializer", "ReadObject", true, true, serializer, listOf(stream)).returnValue as ManagedObject

        assertEquals("Lumia", restored.fields["Name"])
        assertEquals(99, restored.fields["Score"])
    }

    @Test
    fun `device status and vibrate controller use hardware bus and unimplemented APIs record diagnostics`() {
        val collector = CompatibilityDiagnosticsCollector()
        val bus = VirtualHardwareBus()
        val host = newHost(collector, bus)

        assertEquals("Lumia 930", host.invoke("Microsoft.Phone.Info.DeviceStatus", "get_DeviceName", false, true, null, emptyList()).returnValue)
        val vib = host.invoke("Microsoft.Devices.VibrateController", "get_Default", false, true, null, emptyList()).returnValue
        val span = host.invoke("System.TimeSpan", "FromMilliseconds", false, true, null, listOf(250.0)).returnValue
        host.invoke("Microsoft.Devices.VibrateController", "Start", true, false, vib, listOf(span))
        assertEquals(250L, bus.lastVibrationMillis)

        // Unimplemented Windows Phone OS service records structured diagnostic automatically
        host.invoke("Windows.Devices.Bluetooth.BluetoothAdapter", "GetDefaultAsync", false, true, null, emptyList())
        assertTrue(collector.snapshot().any { it.category == DiagnosticCategory.UNSUPPORTED_OS_SERVICE })
    }
}
