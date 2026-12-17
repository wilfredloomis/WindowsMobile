package org.lumiax.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeInteropAndDiagnosticsTest {

    @Test
    fun `invoking registered native export dispatches case-insensitively without diagnostics`() {
        val collector = CompatibilityDiagnosticsCollector()
        val bridge = NativeInteropBridge(collector)

        bridge.registerNativeExport("kernelbase.dll", "GetTickCount") {
            NativeInteropResult(handled = true, returnValue = 12345L)
        }

        val result = bridge.invokeNative(NativeInteropCall("KERNELBASE.DLL", "gettickcount"))
        assertTrue(result.handled)
        assertEquals(12345L, result.returnValue)
        assertTrue(collector.snapshot().isEmpty())
    }

    @Test
    fun `missing native export and OS service record structured diagnostics`() {
        val collector = CompatibilityDiagnosticsCollector()
        val bridge = NativeInteropBridge(collector)

        val nativeResult = bridge.invokeNative(NativeInteropCall("custom_audio.dll", "InitMixer"))
        assertFalse(nativeResult.handled)

        val serviceResult = bridge.invokeOsService("Windows.Devices.Sensors", "GetAccelerometer")
        assertFalse(serviceResult.handled)

        val counts = collector.countByCategory()
        assertEquals(1, counts[DiagnosticCategory.MISSING_NATIVE_DEPENDENCY])
        assertEquals(1, counts[DiagnosticCategory.UNSUPPORTED_OS_SERVICE])

        val formatted = collector.toFormattedLines()
        assertTrue(formatted.any { it.contains("custom_audio.dll!InitMixer") })
        assertTrue(formatted.any { it.contains("Windows.Devices.Sensors::GetAccelerometer") })
    }

    @Test
    fun `registered OS service handles request cleanly`() {
        val collector = CompatibilityDiagnosticsCollector()
        val bridge = NativeInteropBridge(collector)

        bridge.registerOsService("LumiaShell.Notifications") { call ->
            NativeInteropResult(handled = true, returnValue = "posted:${call.entryPoint}")
        }

        val res = bridge.invokeOsService("LumiaShell.Notifications", "ShowToast", listOf("Hello"))
        assertTrue(res.handled)
        assertEquals("posted:ShowToast", res.returnValue)
        assertTrue(collector.snapshot().isEmpty())
    }

    @Test
    fun `collector deduplicates identical category symbol and location`() {
        val collector = CompatibilityDiagnosticsCollector()
        assertTrue(
            collector.record(
                category = DiagnosticCategory.MISSING_METHOD,
                symbol = "System.Net.Http.HttpClient::GetAsync",
                detail = "Not implemented",
                location = "MainPage.xaml.cs",
            ),
        )
        assertFalse(
            collector.record(
                category = DiagnosticCategory.MISSING_METHOD,
                symbol = "System.Net.Http.HttpClient::GetAsync",
                detail = "Duplicate",
                location = "MainPage.xaml.cs",
            ),
        )
        assertEquals(1, collector.snapshot().size)
    }
}
