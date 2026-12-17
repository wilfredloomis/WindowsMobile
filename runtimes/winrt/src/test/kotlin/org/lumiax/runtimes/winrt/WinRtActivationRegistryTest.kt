package org.lumiax.runtimes.winrt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.runtime.DefaultLumiaVirtualOs
import org.lumiax.runtime.DiagnosticCategory

class WinRtActivationRegistryTest {

    @Test
    fun `activates core WP 8_1 WinRT classes backed by LumiaVirtualOs`() {
        val os = DefaultLumiaVirtualOs()
        val registry = WinRtActivationRegistry(os)

        val appData = registry.activateOrNull("Windows.Storage.ApplicationData", listOf("demo-app")) as WinRtProjectedObject
        assertEquals("/appdata/demo-app", appData.properties["LocalFolder"])
        appData.invoke("SetSetting", listOf("theme", "dark"))
        assertEquals("dark", appData.invoke("GetSetting", listOf("theme")))

        val deviceInfo = registry.activateOrNull("Windows.Security.ExchangeActiveSyncProvisioning.EasClientDeviceInformation") as WinRtProjectedObject
        assertEquals("Nokia", deviceInfo.properties["SystemManufacturer"])

        val toastMgr = registry.activateOrNull("Windows.UI.Notifications.ToastNotificationManager") as WinRtProjectedObject
        assertEquals(true, toastMgr.invoke("Show", listOf("demo-app", "Hello", "From WinRT")))
        assertEquals(1, os.postedToasts().size)
    }

    @Test
    fun `unimplemented WinRT class records UNSUPPORTED_OS_SERVICE diagnostic`() {
        val os = DefaultLumiaVirtualOs()
        val registry = WinRtActivationRegistry(os)

        assertNull(registry.activateOrNull("Windows.Media.Capture.MediaCapture"))
        val diags = os.diagnostics.snapshot()
        assertEquals(1, diags.size)
        assertEquals(DiagnosticCategory.UNSUPPORTED_OS_SERVICE, diags.first().category)
        assertTrue(diags.first().symbol.contains("MediaCapture"))
        assertNotNull(registry.activateOrNull("Windows.UI.Popups.MessageDialog", listOf("Hi", "Title")))
    }

    @Test
    fun `storage folder and file async operations read write and delete via LumiaVirtualOs`() {
        val os = DefaultLumiaVirtualOs()
        val registry = WinRtActivationRegistry(os)

        val appData = registry.activateOrNull("Windows.Storage.ApplicationData", listOf("notes-app")) as WinRtProjectedObject
        val localFolder = appData.invoke("GetLocalFolder") as WinRtProjectedObject
        assertEquals("/appdata/notes-app", localFolder.properties["Path"])

        @Suppress("UNCHECKED_CAST")
        val createOp = localFolder.invoke("CreateFileAsync", listOf("hello.txt")) as WinRtAsyncOperation<WinRtProjectedObject>
        assertEquals(WinRtAsyncOperation.Status.COMPLETED, createOp.status)
        val file = createOp.getResults()
        assertEquals("/appdata/notes-app/hello.txt", file.properties["Path"])

        val fileIo = registry.activateOrNull("Windows.Storage.FileIO") as WinRtProjectedObject
        @Suppress("UNCHECKED_CAST")
        val writeOp = fileIo.invoke("WriteTextAsync", listOf(file, "LumiaX WinRT")) as WinRtAsyncOperation<Boolean>
        assertTrue(writeOp.getResults())

        @Suppress("UNCHECKED_CAST")
        val readOp = fileIo.invoke("ReadTextAsync", listOf(file)) as WinRtAsyncOperation<String>
        assertEquals("LumiaX WinRT", readOp.getResults())

        @Suppress("UNCHECKED_CAST")
        val deleteOp = file.invoke("DeleteAsync") as WinRtAsyncOperation<Boolean>
        assertTrue(deleteOp.getResults())
    }

    @Test
    fun `DataWriter and DataReader round-trip binary and UTF-8 payloads`() {
        val registry = WinRtActivationRegistry()
        val writer = registry.activateOrNull("Windows.Storage.Streams.DataWriter") as WinRtProjectedObject
        writer.invoke("WriteInt32", listOf(-42))
        writer.invoke("WriteUInt32", listOf(0xCAFEBABEL))
        val strLen = writer.invoke("WriteString", listOf("LumiaX")) as Int
        assertEquals(6, strLen)
        val buffer = writer.invoke("DetachBuffer") as ByteArray
        assertEquals(14, buffer.size)

        val reader = registry.activateOrNull("Windows.Storage.Streams.DataReader", listOf(buffer)) as WinRtProjectedObject
        assertEquals(14, reader.invoke("UnconsumedBufferLength"))
        assertEquals(-42, reader.invoke("ReadInt32"))
        assertEquals(0xCAFEBABEL, reader.invoke("ReadUInt32"))
        assertEquals("LumiaX", reader.invoke("ReadString", listOf(6)))
        assertEquals(0, reader.invoke("UnconsumedBufferLength"))
    }
}
