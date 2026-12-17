package org.lumiax.shell.lumia

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.vfs.FileVirtualFileSystem
import kotlin.io.path.createTempDirectory

class WindowsPhoneSystemEnvironmentTest {

    @Test
    fun `system environment provides default virtual registry notifications live tiles and storage roots`() {
        val vfs = FileVirtualFileSystem(createTempDirectory("lumiax-shell").toFile())
        val env = WindowsPhoneSystemEnvironment(vfs = vfs)

        assertEquals("NOKIA", env.registry.getString("HKLM\\SYSTEM\\Platform\\DeviceTargetingInfo", "PhoneManufacturer"))
        assertEquals("Lumia 930", env.deviceProfile.deviceName)

        env.postToast("app.counter", "Counter", "Reached 10")
        assertEquals(1, env.recentNotifications().size)

        env.updateLiveTile(LiveTileState(appId = "app.counter", title = "Counter", count = 10))
        assertEquals(10, env.getLiveTile("app.counter")?.count)

        val roots = env.ensureAppStorageRoots("{1234-5678}")
        assertTrue(vfs.isDirectory(roots.localFolder))
        assertTrue(vfs.isDirectory(roots.roamingFolder))
        assertTrue(vfs.isDirectory(roots.tempFolder))
    }
}
