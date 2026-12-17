package org.lumiax.runtimes.silverlight.vm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.emulator.cpu.CpuArchitecture
import org.lumiax.packages.AppIdentity
import org.lumiax.packages.FrameworkRequirement
import org.lumiax.packages.FrameworkType
import org.lumiax.packages.PackageDependencies
import org.lumiax.packages.PackageFormat
import org.lumiax.packages.WpPackageInfo
import org.lumiax.runtime.DefaultLumiaVirtualOs
import org.lumiax.runtimes.silverlight.SilverlightAppSession
import org.lumiax.runtimes.silverlight.host.ApplicationLifecycleState
import org.lumiax.runtimes.silverlight.host.DefaultSilverlightNavigationService
import org.lumiax.runtimes.silverlight.host.QueueSilverlightDispatcher
import org.lumiax.runtimes.silverlight.host.VfsIsolatedStorage
import org.lumiax.runtimes.silverlight.xaml.XamlResourceDictionary
import org.lumiax.vfs.FileVirtualFileSystem
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets

class ShellToastTileAndLifecycleTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun `ShellToast ShellTile PhoneApplicationService and HttpUtility work via LumiaVirtualOs`() {
        val os = DefaultLumiaVirtualOs()
        val host = SilverlightBclHost(
            assemblySet = CliAssemblySet(primary = null, assemblies = emptyList()),
            isolatedStorage = VfsIsolatedStorage(FileVirtualFileSystem(folder.newFolder()), "shell-test"),
            dispatcher = QueueSilverlightDispatcher(),
            navigationService = DefaultSilverlightNavigationService { true },
            appResources = XamlResourceDictionary(),
            loadComponentHandler = { _, _ -> },
            showMessageBoxHandler = { _, _ -> },
            invokeDelegateCallback = { _, _ -> null },
            virtualOs = os,
            appId = "app.weather",
        )

        // ShellToast -> LumiaVirtualOs.notifications
        val toast = ManagedObject("Microsoft.Phone.Shell.ShellToast")
        host.invoke("Microsoft.Phone.Shell.ShellToast", "set_Title", true, false, toast, listOf("Weather Alert"))
        host.invoke("Microsoft.Phone.Shell.ShellToast", "set_Content", true, false, toast, listOf("Rain at 15:00"))
        assertTrue(host.invoke("Microsoft.Phone.Shell.ShellToast", "Show", true, false, toast, emptyList()).handled)
        assertEquals(1, os.postedToasts().size)
        assertEquals("Weather Alert", os.postedToasts().first().second)

        // ShellTile.Update -> LumiaVirtualOs.notifications.updatePrimaryTile
        val tileData = ManagedObject("Microsoft.Phone.Shell.StandardTileData")
        host.invoke("Microsoft.Phone.Shell.StandardTileData", "set_Title", true, false, tileData, listOf("22°C"))
        host.invoke("Microsoft.Phone.Shell.StandardTileData", "set_Count", true, false, tileData, listOf(3))
        val tilesList = host.invoke("Microsoft.Phone.Shell.ShellTile", "get_ActiveTiles", false, true, null, emptyList()).returnValue as ManagedObject
        @Suppress("UNCHECKED_CAST")
        val primaryTile = (tilesList.hostState["list"] as List<ManagedObject>).first()
        host.invoke("Microsoft.Phone.Shell.ShellTile", "Update", true, false, primaryTile, listOf(tileData))
        assertEquals("22°C" to 3, os.tileState("app.weather"))

        // HttpUtility encode/decode
        val encoded = host.invoke("System.Net.HttpUtility", "UrlEncode", false, true, null, listOf("a b&c=1")).returnValue as String
        assertEquals("a b&c=1", host.invoke("System.Net.HttpUtility", "UrlDecode", false, true, null, listOf(encoded)).returnValue)
        val html = host.invoke("System.Net.HttpUtility", "HtmlEncode", false, true, null, listOf("<b>hi</b>")).returnValue as String
        assertEquals("&lt;b&gt;hi&lt;/b&gt;", html)
        assertEquals("<b>hi</b>", host.invoke("System.Net.HttpUtility", "HtmlDecode", false, true, null, listOf(html)).returnValue)
    }

    @Test
    fun `session suspendToBackground and resumeFromBackground transition lifecycle cleanly`() {
        val vfs = FileVirtualFileSystem(folder.newFolder())
        val root = "/apps/lifecycle"
        vfs.mkdirs(root)
        vfs.write(
            "$root/MainPage.xaml",
            """
            <phone:PhoneApplicationPage
                xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
                xmlns:phone="clr-namespace:Microsoft.Phone.Controls;assembly=Microsoft.Phone">
                <TextBlock Text="Lifecycle Demo" />
            </phone:PhoneApplicationPage>
            """.trimIndent().toByteArray(StandardCharsets.UTF_8),
        )
        val info = WpPackageInfo(
            format = PackageFormat.XAP,
            fileName = "Lifecycle.xap",
            identity = AppIdentity("{1234}", "Lifecycle", "LumiaX", null, "1.0"),
            framework = FrameworkRequirement(FrameworkType.SILVERLIGHT, "8.1"),
            architecture = CpuArchitecture.ANY_CPU,
            dependencies = PackageDependencies(),
            capabilities = emptyList(),
            screenResolutions = emptyList(),
            entryPoint = "MainPage.xaml",
            iconPath = null,
            nativeBinaries = emptyList(),
            childPackages = emptyList(),
            fileCount = 1,
            problems = emptyList(),
            isWindowsPhonePackage = true,
        )

        val session = SilverlightAppSession.launch(info, vfs, root)
        assertEquals(ApplicationLifecycleState.RUNNING, session.lifecycle.state)

        session.suspendToBackground()
        assertEquals(ApplicationLifecycleState.DEACTIVATED, session.lifecycle.state)

        session.resumeFromBackground(isApplicationInstancePreserved = true)
        assertEquals(ApplicationLifecycleState.RUNNING, session.lifecycle.state)

        session.close()
        assertEquals(ApplicationLifecycleState.CLOSED, session.lifecycle.state)
    }
}
