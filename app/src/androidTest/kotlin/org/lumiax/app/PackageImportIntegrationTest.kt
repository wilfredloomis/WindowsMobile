package org.lumiax.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.lumiax.apps.InstallResult
import org.lumiax.nativebridge.NativePeAnalyzer
import org.lumiax.packages.InspectionResult
import org.lumiax.packages.PackageInspector
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * On-device integration test: a sample XAP goes through the real inspector
 * (Kotlin plus the native PE engine), the repository and the virtual filesystem.
 */
@RunWith(AndroidJUnit4::class)
class PackageImportIntegrationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container = AppContainer(context.cacheDir)

    @Test
    fun sampleXapIsInspectedInstalledAndUninstalled() {
        val zip = ByteArrayOutputStream()
        ZipOutputStream(zip).use { output ->
            output.putNextEntry(ZipEntry("WMAppManifest.xml"))
            output.write(
                """
                <Deployment xmlns="http://schemas.microsoft.com/windowsphone/2009/deployment" AppPlatformVersion="8.0" RuntimeType="Silverlight">
                  <App xmlns="" ProductID="{11111111-2222-3333-4444-555555555555}" Title="Contoso App" Version="1.2.0.0"
                       Genre="apps.normal" Publisher="Contoso Ltd" PublisherID="{aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee}"/>
                </Deployment>
                """.trimIndent().toByteArray(),
            )
            output.closeEntry()
            output.putNextEntry(ZipEntry("Native/Contoso.Native.dll"))
            output.write(image(machine = 0x01c0))
            output.closeEntry()
        }
        val xap = zip.toByteArray()

        val inspection = container.inspector.inspect(ByteArrayInputStream(xap), "Contoso.xap")

        val success = inspection as InspectionResult.Success
        assertEquals("Contoso App", success.inspected.info.identity.title)
        if (NativePeAnalyzer().isAvailable) {
            assertEquals("ARM (32-bit)", success.inspected.info.architecture.displayName)
        }

        val install = container.applications.install(ByteArrayInputStream(xap), "Contoso.xap")

        val installed = install as InstallResult.Success
        assertEquals(false, installed.report.canRun)
        assertEquals(listOf("Contoso App"), container.applications.getAll().map { it.title })

        container.applications.uninstall(installed.application.productId)

        assertTrue(container.applications.getAll().isEmpty())
    }

    private fun image(machine: Int): ByteArray {
        val buffer = ByteBuffer.allocate(0x600).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(0, 'M'.code.toByte())
        buffer.put(1, 'Z'.code.toByte())
        buffer.putInt(0x3c, 0x40)
        buffer.putInt(0x40, 0x00004550)
        buffer.putShort(0x44, machine.toShort())
        buffer.putShort(0x46, 1)
        buffer.putShort(0x54, 0xe0)
        buffer.putShort(0x56, 0x2100)
        buffer.putShort(0x58, 0x10b)
        buffer.putInt(0x58 + 92, 16)
        buffer.put(0x138, ".text".toByteArray(Charsets.US_ASCII))
        buffer.putInt(0x138 + 8, 0x1000)
        buffer.putInt(0x138 + 12, 0x1000)
        buffer.putInt(0x138 + 16, 0x200)
        buffer.putInt(0x138 + 20, 0x400)
        return buffer.array()
    }
}
