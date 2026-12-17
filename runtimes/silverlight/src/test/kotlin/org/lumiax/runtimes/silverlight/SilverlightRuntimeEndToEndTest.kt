package org.lumiax.runtimes.silverlight

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.emulator.cpu.CpuArchitecture
import org.lumiax.packages.AppIdentity
import org.lumiax.packages.FrameworkRequirement
import org.lumiax.packages.FrameworkType
import org.lumiax.packages.PackageDependencies
import org.lumiax.packages.PackageFormat
import org.lumiax.packages.WpPackageInfo
import org.lumiax.runtimes.silverlight.host.ApplicationLifecycleState
import org.lumiax.runtimes.silverlight.host.DefaultSilverlightLifecycle
import org.lumiax.runtimes.silverlight.host.DefaultSilverlightNavigationService
import org.lumiax.runtimes.silverlight.host.QueueSilverlightDispatcher
import org.lumiax.runtimes.silverlight.host.VfsIsolatedStorage
import org.lumiax.runtimes.silverlight.il.FirstPartyInt32Assembly
import org.lumiax.runtimes.silverlight.xaml.XamlNodeSnapshot
import org.lumiax.runtimes.silverlight.xaml.XamlParser
import org.lumiax.vfs.FileVirtualFileSystem
import kotlin.io.path.createTempDirectory

class SilverlightRuntimeEndToEndTest {

    private val counterMainPageXaml = """
        <phone:PhoneApplicationPage
            x:Class="LumiaXCounter.MainPage"
            xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
            xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml"
            xmlns:phone="clr-namespace:Microsoft.Phone.Controls;assembly=Microsoft.Phone">
            <StackPanel Margin="24,32,24,0" VerticalAlignment="Top">
                <TextBlock Text="LumiaX Counter" FontSize="30" TextWrapping="Wrap" />
                <TextBlock x:Name="CountText" Text="0" FontSize="72" Margin="0,12,0,12" />
                <Button Content="Add" Click="AddButton_Click" />
            </StackPanel>
        </phone:PhoneApplicationPage>
    """.trimIndent()

    private val counterAppManifestXaml = """
        <Deployment xmlns="http://schemas.microsoft.com/client/2007/deployment"
                    xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml"
                    EntryPointAssembly="LumiaXCounter"
                    EntryPointType="LumiaXCounter.App"
                    RuntimeVersion="6.7.50308.0">
          <Deployment.Parts>
            <AssemblyPart x:Name="LumiaXCounter" Source="LumiaXCounter.dll" />
          </Deployment.Parts>
        </Deployment>
    """.trimIndent()

    private fun sampleInfo(productId: String = "{counter-id}", entryPoint: String = "MainPage.xaml") = WpPackageInfo(
        format = PackageFormat.XAP,
        fileName = "LumiaXCounter.xap",
        identity = AppIdentity(productId, "LumiaX Counter", "LumiaX", null, "1.0.0.0"),
        framework = FrameworkRequirement(FrameworkType.SILVERLIGHT, "8.1"),
        architecture = CpuArchitecture.ANY_CPU,
        dependencies = PackageDependencies(assemblies = listOf("LumiaXCounter.dll")),
        capabilities = emptyList(),
        screenResolutions = emptyList(),
        entryPoint = entryPoint,
        iconPath = null,
        nativeBinaries = emptyList(),
        childPackages = emptyList(),
        fileCount = 3,
        problems = emptyList(),
        isWindowsPhonePackage = true,
    )

    private fun findByName(node: XamlNodeSnapshot?, name: String): XamlNodeSnapshot? {
        if (node == null) return null
        if (node.name == name) return node
        for (c in node.children) {
            findByName(c, name)?.let { return it }
        }
        return null
    }

    private fun findByTagAndText(node: XamlNodeSnapshot?, tag: String, text: String): XamlNodeSnapshot? {
        if (node == null) return null
        if (node.tag == tag && node.text == text) return node
        for (c in node.children) {
            findByTagAndText(c, tag, text)?.let { return it }
        }
        return null
    }

    @Test
    fun `lumiax counter plus1 and plus4 variants execute real guest CIL and update XAML page`() {
        val vfs = FileVirtualFileSystem(createTempDirectory("lumiax-sl-e2e").toFile())

        // 1. Build +1 variant DLL (with XAML embedded in LumiaXCounter.g.resources!)
        val plus1Dll = TestCilAssemblyEmitter.emitLumiaXCounterDll(increment = 1, mainPageXaml = counterMainPageXaml)
        assertEquals(1, FirstPartyInt32Assembly.execute(plus1Dll, "LumiaXCounter", "Counter", "Next", 0))
        assertEquals(2, FirstPartyInt32Assembly.execute(plus1Dll, "LumiaXCounter", "Counter", "Next", 1))

        vfs.write("packages/plus1/files/AppManifest.xaml", counterAppManifestXaml.toByteArray())
        vfs.write("packages/plus1/files/LumiaXCounter.dll", plus1Dll)

        val sessionPlus1 = SilverlightRuntime.launch(sampleInfo("{plus1}"), vfs, "packages/plus1/files")
        assertEquals(ApplicationLifecycleState.RUNNING, sessionPlus1.snapshot().lifecycleState)
        assertEquals("0", findByName(sessionPlus1.snapshot().rootNode, "CountText")?.text)

        val addButton1 = findByTagAndText(sessionPlus1.snapshot().rootNode, "Button", "Add")
        assertNotNull(addButton1)
        sessionPlus1.tap(addButton1!!.id)
        assertEquals("1", findByName(sessionPlus1.snapshot().rootNode, "CountText")?.text)
        sessionPlus1.tap(addButton1.id)
        assertEquals("2", findByName(sessionPlus1.snapshot().rootNode, "CountText")?.text)
        sessionPlus1.close()

        // 2. Replace ONLY the guest DLL with the +4 control variant; same host runtime produces 0 -> 4 -> 8!
        val plus4Dll = TestCilAssemblyEmitter.emitLumiaXCounterDll(increment = 4, mainPageXaml = counterMainPageXaml)
        assertEquals(4, FirstPartyInt32Assembly.execute(plus4Dll, "LumiaXCounter", "Counter", "Next", 0))

        vfs.write("packages/plus4/files/AppManifest.xaml", counterAppManifestXaml.toByteArray())
        vfs.write("packages/plus4/files/LumiaXCounter.dll", plus4Dll)

        val sessionPlus4 = SilverlightRuntime.launch(sampleInfo("{plus4}"), vfs, "packages/plus4/files")
        assertEquals("0", findByName(sessionPlus4.snapshot().rootNode, "CountText")?.text)

        val addButton4 = findByTagAndText(sessionPlus4.snapshot().rootNode, "Button", "Add")!!
        sessionPlus4.tap(addButton4.id)
        assertEquals("4", findByName(sessionPlus4.snapshot().rootNode, "CountText")?.text)
        sessionPlus4.tap(addButton4.id)
        assertEquals("8", findByName(sessionPlus4.snapshot().rootNode, "CountText")?.text)
        sessionPlus4.close()
    }

    @Test
    fun `failed initial page construction does not present fallback markup as running`() {
        val vfs = FileVirtualFileSystem(createTempDirectory("lumiax-sl-failed-page").toFile())
        val root = "packages/failing/files"
        vfs.write("$root/AppManifest.xaml", counterAppManifestXaml.toByteArray())
        vfs.write("$root/LumiaXCounter.dll", TestCilAssemblyEmitter.emitLumiaXCounterDll(1, counterMainPageXaml, true))
        val session = SilverlightRuntime.launch(sampleInfo("{failing}"), vfs, root)
        try {
            val snapshot = session.snapshot()
            assertEquals(ApplicationLifecycleState.FAULTED, snapshot.lifecycleState)
            assertEquals(true, snapshot.pageConstructionFailed)
            assertEquals(null, snapshot.rootNode)
            assertEquals(true, snapshot.structuredDiagnostics.any { it.symbol == "Page constructor" })
        } finally {
            session.close()
        }
    }

    @Test
    fun `multi-page navigation, Pivot tabs, query strings, and back stack work end-to-end`() {
        val vfs = FileVirtualFileSystem(createTempDirectory("lumiax-sl-nav").toFile())
        vfs.write(
            "packages/nav/files/MainPage.xaml",
            """
            <phone:PhoneApplicationPage xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
                                        xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml"
                                        xmlns:phone="clr-namespace:Microsoft.Phone.Controls;assembly=Microsoft.Phone">
              <phone:Pivot x:Name="RootPivot" Title="ALLTUBE">
                <phone:PivotItem Header="trending">
                  <StackPanel>
                    <HyperlinkButton Content="Watch Video" NavigateUri="/PlayerPage.xaml?id=vid42" />
                  </StackPanel>
                </phone:PivotItem>
                <phone:PivotItem Header="favorites">
                  <TextBlock Text="Saved items" />
                </phone:PivotItem>
              </phone:Pivot>
            </phone:PhoneApplicationPage>
            """.trimIndent().toByteArray(),
        )
        vfs.write(
            "packages/nav/files/PlayerPage.xaml",
            """
            <phone:PhoneApplicationPage xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
                                        xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml"
                                        xmlns:phone="clr-namespace:Microsoft.Phone.Controls;assembly=Microsoft.Phone">
              <StackPanel>
                <TextBlock x:Name="PlayerHeader" Text="Now Playing" />
              </StackPanel>
            </phone:PhoneApplicationPage>
            """.trimIndent().toByteArray(),
        )

        val session = SilverlightRuntime.launch(sampleInfo("{nav}"), vfs, "packages/nav/files")
        val pivot = findByName(session.snapshot().rootNode, "RootPivot")!!
        assertEquals("ALLTUBE", pivot.title)
        assertEquals(0, pivot.selectedIndex)

        session.selectIndex(pivot.id, 1)
        assertEquals(1, findByName(session.snapshot().rootNode, "RootPivot")?.selectedIndex)
        session.selectIndex(pivot.id, 0)

        val link = findByTagAndText(session.snapshot().rootNode, "HyperlinkButton", "Watch Video")!!
        session.tap(link.id)
        assertEquals("/PlayerPage.xaml?id=vid42", session.snapshot().currentPageUri)
        assertTrue(session.snapshot().canGoBack)
        assertEquals("vid42", session.navigationService.current?.queryString?.get("id"))
        assertEquals("Now Playing", findByName(session.snapshot().rootNode, "PlayerHeader")?.text)

        assertTrue(session.pressBack())
        assertEquals("/MainPage.xaml", session.snapshot().currentPageUri)
        assertFalse(session.pressBack())
    }

    @Test
    fun `hosting contracts lifecycle, dispatcher, navigation and IsolatedStorage persist cleanly`() {
        val vfs = FileVirtualFileSystem(createTempDirectory("lumiax-sl-host").toFile())

        // Lifecycle
        val lifecycle = DefaultSilverlightLifecycle()
        assertEquals(ApplicationLifecycleState.CREATED, lifecycle.state)
        lifecycle.onLaunching()
        assertEquals(ApplicationLifecycleState.RUNNING, lifecycle.state)
        lifecycle.onDeactivated()
        assertEquals(ApplicationLifecycleState.DEACTIVATED, lifecycle.state)
        lifecycle.onActivated()
        assertEquals(ApplicationLifecycleState.RUNNING, lifecycle.state)
        lifecycle.onClosing()
        assertEquals(ApplicationLifecycleState.CLOSED, lifecycle.state)

        // Dispatcher
        val dispatcher = QueueSilverlightDispatcher()
        assertTrue(dispatcher.checkAccess())
        val order = ArrayList<Int>()
        dispatcher.beginInvoke {
            order += 1
            dispatcher.beginInvoke { order += 3 }
        }
        dispatcher.beginInvoke { order += 2 }
        assertEquals(3, dispatcher.drain())
        assertEquals(listOf(1, 2, 3), order)

        // Navigation URI parsing (including /Assembly;component/ prefix)
        val nav = DefaultSilverlightNavigationService()
        assertTrue(nav.navigate("/LumiaXCounter;component/Pages/Details.xaml?item=Lumia+930&count=5"))
        assertEquals("Pages/Details.xaml", nav.current?.pagePath)
        assertEquals("Lumia 930", nav.current?.queryString?.get("item"))
        assertEquals("5", nav.current?.queryString?.get("count"))

        // IsolatedStorage round-trip across instances
        val store1 = VfsIsolatedStorage(vfs, "{11111111-2222-3333}")
        store1.setSetting("highScore", 9001)
        store1.setSetting("darkTheme", true)
        store1.setSetting("username", "LumiaUser")
        store1.saveSettings()
        store1.writeFile("notes/todo.txt", "Ship Phase 6".toByteArray())

        val store2 = VfsIsolatedStorage(vfs, "{11111111-2222-3333}")
        assertEquals(9001, store2.getSetting("highScore"))
        assertEquals(true, store2.getSetting("darkTheme"))
        assertEquals("LumiaUser", store2.getSetting("username"))
        assertTrue(store2.fileExists("notes/todo.txt"))
        assertEquals("Ship Phase 6", String(store2.readFile("notes/todo.txt")))

        // XAML App.xaml StaticResource & ApplicationBar parsing
        val (_, dict) = XamlParser.parseApplicationResources(
            """
            <Application xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
                         xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml">
              <Application.Resources>
                <SolidColorBrush x:Key="BrandBrush" Color="#FF1BA1E2" />
              </Application.Resources>
            </Application>
            """.trimIndent(),
        )
        val page = XamlParser.parsePage(
            """
            <phone:PhoneApplicationPage xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
                                        xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml"
                                        xmlns:phone="clr-namespace:Microsoft.Phone.Controls;assembly=Microsoft.Phone"
                                        xmlns:shell="clr-namespace:Microsoft.Phone.Shell;assembly=Microsoft.Phone">
              <Grid>
                <TextBlock x:Name="Heading" Text="Styled" Foreground="{StaticResource BrandBrush}" />
              </Grid>
              <phone:PhoneApplicationPage.ApplicationBar>
                <shell:ApplicationBar>
                  <shell:ApplicationBarIconButton Text="refresh" Click="OnRefresh" />
                  <shell:ApplicationBar.MenuItems>
                    <shell:ApplicationBarMenuItem Text="settings" Click="OnSettings" />
                  </shell:ApplicationBar.MenuItems>
                </shell:ApplicationBar>
              </phone:PhoneApplicationPage.ApplicationBar>
            </phone:PhoneApplicationPage>
            """.trimIndent(),
            appResources = dict,
        )
        assertEquals(0xFF1BA1E2L, page.findByName("Heading")?.foreground?.argb)
        assertEquals(2, page.appBarActions.size)
        assertEquals("refresh", page.appBarActions[0].text)
        assertTrue(page.appBarActions[1].isMenuItem)
    }

    @Test
    fun `localized resource bindings on Pivot headers and buttons survive page binding evaluation`() {
        val dict = org.lumiax.runtimes.silverlight.xaml.XamlResourceDictionary.createWp81ThemeDefaults(
            mapOf(
                "channeltitle" to "channel",
                "recenttitle" to "recent",
                "action_cancel" to "Cancel",
            ),
        )
        val page = XamlParser.parsePage(
            """
            <phone:PhoneApplicationPage xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
                                        xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml"
                                        xmlns:phone="clr-namespace:Microsoft.Phone.Controls;assembly=Microsoft.Phone">
              <phone:Pivot x:Name="mainPivot">
                <phone:PivotItem x:Name="pvtChannel" Header="{Binding Path=LocalizedResources.ChannelTitle, Source={StaticResource LocalizedStrings}}">
                  <Button x:Name="btnCancel" Content="{Binding Path=LocalizedResources.action_cancel, Source={StaticResource LocalizedStrings}}" />
                </phone:PivotItem>
                <phone:PivotItem x:Name="pvtRecent" Header="{Binding Path=LocalizedResources.RecentTitle, Source={StaticResource LocalizedStrings}}" />
              </phone:Pivot>
            </phone:PhoneApplicationPage>
            """.trimIndent(),
            appResources = dict,
        )
        assertEquals("channel", page.findByName("pvtChannel")?.header)
        assertEquals("recent", page.findByName("pvtRecent")?.header)
        assertEquals("Cancel", page.findByName("btnCancel")?.text)
        assertTrue(page.findByName("pvtChannel")!!.bindings.isEmpty())
    }
}
