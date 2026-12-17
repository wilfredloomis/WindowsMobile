package org.lumiax.runtimes.silverlight

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.lumiax.emulator.cpu.CpuArchitecture
import org.lumiax.packages.AppIdentity
import org.lumiax.packages.FrameworkRequirement
import org.lumiax.packages.FrameworkType
import org.lumiax.packages.PackageDependencies
import org.lumiax.packages.PackageFormat
import org.lumiax.packages.WpPackageInfo
import org.lumiax.runtimes.silverlight.host.QueueSilverlightDispatcher
import org.lumiax.runtimes.silverlight.host.WebBrowserBridge
import org.lumiax.runtimes.silverlight.xaml.GridTrackLength
import org.lumiax.runtimes.silverlight.xaml.XamlNode
import org.lumiax.runtimes.silverlight.xaml.XamlNodeSnapshot
import org.lumiax.runtimes.silverlight.xaml.XamlParser
import org.lumiax.vfs.FileVirtualFileSystem
import java.nio.charset.StandardCharsets

/**
 * Automated tests for LumiaX 0.6.5-dev fix18:
 * - Phase 2: XAML layout (Grid star rows, Canvas.ZIndex, ScrollViewer, TranslateTransform),
 *   missing Silverlight controls, ControlTemplate + TemplateBinding + ContentPresenter,
 *   VisualStateManager visual states, and unsupported property diagnostics.
 * - Phase 3: WebBrowser XAML Source parsing fix and WebBrowserBridge API contract
 *   (navigation history, NavigateToString/SaveToString, InvokeScript, Navigating cancel,
 *   Navigated, LoadCompleted, NavigationFailed, ScriptNotify).
 * - Phase 6: Complete multi-page Silverlight application fixture with navigation, buttons,
 *   text input, lists, and WebBrowser interactions.
 */
class SilverlightBrowserAndXamlFix18Test {

    @get:Rule
    val folder = TemporaryFolder()

    private fun findByName(node: XamlNode, name: String): XamlNode? {
        if (node.name == name) return node
        for (c in node.children) findByName(c, name)?.let { return it }
        return null
    }

    private fun findSnapByName(node: XamlNodeSnapshot, name: String): XamlNodeSnapshot? {
        if (node.name == name) return node
        for (c in node.children) findSnapByName(c, name)?.let { return it }
        return null
    }

    private fun samplePackage(title: String = "MiniBrowser", entryPoint: String = "MainPage.xaml") = WpPackageInfo(
        format = PackageFormat.XAP,
        fileName = "$title.xap",
        identity = AppIdentity("{11111111-2222-3333-4444-555555555555}", title, "LumiaX Tests", null, "1.0.0.0"),
        framework = FrameworkRequirement(FrameworkType.SILVERLIGHT, "8.1"),
        architecture = CpuArchitecture.ANY_CPU,
        dependencies = PackageDependencies(referencedAssemblies = listOf("mscorlib", "System.Windows", "Microsoft.Phone")),
        capabilities = listOf("ID_CAP_NETWORKING"),
        screenResolutions = emptyList(),
        entryPoint = entryPoint,
        iconPath = null,
        nativeBinaries = emptyList(),
        childPackages = emptyList(),
        fileCount = 4,
        problems = emptyList(),
        isWindowsPhonePackage = true,
    )

    @Test
    fun `XamlParser parses WebBrowser Source into navigateUri instead of imageSource and captures events`() {
        val xaml = """
            <phone:PhoneApplicationPage
                xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
                xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml"
                xmlns:phone="clr-namespace:Microsoft.Phone.Controls;assembly=Microsoft.Phone">
                <Grid>
                    <Grid.RowDefinitions>
                        <RowDefinition Height="Auto" />
                        <RowDefinition Height="*" />
                    </Grid.RowDefinitions>
                    <phone:WebBrowser x:Name="MainWeb"
                        Grid.Row="1"
                        Source="https://example.org/mobile"
                        IsScriptEnabled="True"
                        Navigating="MainWeb_Navigating"
                        Navigated="MainWeb_Navigated"
                        LoadCompleted="MainWeb_LoadCompleted"
                        NavigationFailed="MainWeb_NavigationFailed"
                        ScriptNotify="MainWeb_ScriptNotify" />
                </Grid>
            </phone:PhoneApplicationPage>
        """.trimIndent()

        val root = XamlParser.parsePage(xaml)
        val grid = root.children.first()
        assertEquals(2, grid.rowDefinitions.size)
        assertTrue(grid.rowDefinitions[0] is GridTrackLength.Auto)
        assertTrue(grid.rowDefinitions[1] is GridTrackLength.Star)

        val browser = findByName(root, "MainWeb")
        assertNotNull(browser)
        assertEquals("https://example.org/mobile", browser!!.navigateUri)
        assertNull("WebBrowser Source must not be misrouted to imageSource", browser.imageSource)
        assertTrue(browser.isScriptEnabled)
        assertEquals("MainWeb_Navigating", browser.navigatingHandlerName)
        assertEquals("MainWeb_Navigated", browser.navigatedHandlerName)
        assertEquals("MainWeb_LoadCompleted", browser.loadCompletedHandlerName)
        assertEquals("MainWeb_NavigationFailed", browser.navigationFailedHandlerName)
        assertEquals("MainWeb_ScriptNotify", browser.scriptNotifyHandlerName)
    }

    @Test
    fun `XamlParser expands ControlTemplate with TemplateBinding and applies VisualStateManager states`() {
        val unsupportedProps = mutableListOf<Pair<String, String>>()
        val unsupportedTags = mutableListOf<String>()
        val xaml = """
            <phone:PhoneApplicationPage
                xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
                xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml"
                xmlns:phone="clr-namespace:Microsoft.Phone.Controls;assembly=Microsoft.Phone">
                <phone:PhoneApplicationPage.Resources>
                    <Style x:Key="PillButtonStyle" TargetType="Button">
                        <Setter Property="Template">
                            <Setter.Value>
                                <ControlTemplate TargetType="Button">
                                    <Border x:Name="TemplateBorder" Background="{TemplateBinding Background}">
                                        <ContentPresenter />
                                    </Border>
                                </ControlTemplate>
                            </Setter.Value>
                        </Setter>
                    </Style>
                </phone:PhoneApplicationPage.Resources>
                <Grid x:Name="LayoutRoot">
                    <VisualStateManager.VisualStateGroups>
                        <VisualStateGroup x:Name="CommonStates">
                            <VisualState x:Name="HiddenOverlay">
                                <Storyboard>
                                    <ObjectAnimationUsingKeyFrames Storyboard.TargetName="OverlayPanel" Storyboard.TargetProperty="Visibility">
                                        <DiscreteObjectKeyFrame KeyTime="0" Value="Collapsed" />
                                    </ObjectAnimationUsingKeyFrames>
                                    <DoubleAnimation Storyboard.TargetName="OverlayPanel" Storyboard.TargetProperty="Opacity" To="0.0" />
                                </Storyboard>
                            </VisualState>
                            <VisualState x:Name="VisibleOverlay">
                                <Storyboard>
                                    <ObjectAnimationUsingKeyFrames Storyboard.TargetName="OverlayPanel" Storyboard.TargetProperty="Visibility">
                                        <DiscreteObjectKeyFrame KeyTime="0" Value="Visible" />
                                    </ObjectAnimationUsingKeyFrames>
                                    <DoubleAnimation Storyboard.TargetName="OverlayPanel" Storyboard.TargetProperty="Opacity" To="1.0" />
                                </Storyboard>
                            </VisualState>
                        </VisualStateGroup>
                    </VisualStateManager.VisualStateGroups>
                    <Button x:Name="GoBtn" Style="{StaticResource PillButtonStyle}" Background="#FF0078D7" Content="Go" UnknownCustomAttr="42" />
                    <Border x:Name="OverlayPanel" Canvas.ZIndex="10" MinHeight="48" MaxHeight="200">
                        <Border.RenderTransform>
                            <TranslateTransform X="12" Y="24" />
                        </Border.RenderTransform>
                        <StackPanel>
                            <Popup x:Name="MenuPopup" IsOpen="True">
                                <TextBlock Text="Popup Content" />
                            </Popup>
                            <Separator />
                            <DatePicker />
                            <TimePicker />
                        </StackPanel>
                    </Border>
                </Grid>
            </phone:PhoneApplicationPage>
        """.trimIndent()

        val root = XamlParser.parsePage(
            xaml = xaml,
            onUnsupportedElement = { tag, _ -> unsupportedTags += tag },
            onUnsupportedProperty = { tag, attr -> unsupportedProps += tag to attr },
        )

        // Newly added standard controls must not be flagged as unsupported elements.
        assertTrue("Expected zero unsupported standard tags, got: $unsupportedTags", unsupportedTags.isEmpty())
        // Unsupported property diagnostic must capture UnknownCustomAttr on Button.
        assertTrue(unsupportedProps.any { it.first == "Button" && it.second == "UnknownCustomAttr" })

        // ControlTemplate + TemplateBinding + ContentPresenter expansion.
        val goBtn = findByName(root, "GoBtn")!!
        val tmplBorder = findByName(goBtn, "TemplateBorder")
        assertNotNull("ControlTemplate Border should be instantiated inside GoBtn", tmplBorder)
        assertEquals(0xFF0078D7L, tmplBorder!!.background?.argb)

        // Layout constraints, ZIndex, and TranslateTransform.
        val overlay = findByName(root, "OverlayPanel")!!
        assertEquals(10, overlay.canvasZIndex)
        assertEquals(48f, overlay.minHeight)
        assertEquals(200f, overlay.maxHeight)
        assertEquals(12f, overlay.translateX)
        assertEquals(24f, overlay.translateY)

        // VisualStateManager state transitions.
        val layoutRoot = findByName(root, "LayoutRoot")!!
        assertTrue(layoutRoot.applyVisualState("HiddenOverlay"))
        assertFalse(overlay.visible)
        assertEquals(0f, overlay.opacity, 0.001f)
        assertTrue(layoutRoot.applyVisualState("VisibleOverlay"))
        assertTrue(overlay.visible)
        assertEquals(1f, overlay.opacity, 0.001f)
    }

    @Test
    fun `WebBrowserBridge implements Silverlight navigation history, script invocation, and cancellable events`() {
        val node = XamlNode(id = 10, tag = "WebBrowser", name = "Browser")
        val events = mutableListOf<String>()
        var cancelNext = false

        val dispatcher = QueueSilverlightDispatcher()
        val bridge = WebBrowserBridge(dispatcher)
        bridge.onDispatchEvent = { _, eventName, _, uri, detail, _ ->
            events += if (eventName == "ScriptNotify") "$eventName:$detail" else "$eventName:${uri ?: detail ?: ""}"
            eventName == "Navigating" && cancelNext
        }

        // Initial navigation
        assertTrue(bridge.navigate(node, "https://one.test/"))
        assertEquals("https://one.test/", node.navigateUri)
        assertFalse(bridge.canGoBack(node))
        assertFalse(bridge.canGoForward(node))

        // Second navigation pushes history
        assertTrue(bridge.navigate(node, "https://two.test/"))
        assertEquals("https://two.test/", node.navigateUri)
        assertTrue(bridge.canGoBack(node))
        assertFalse(bridge.canGoForward(node))

        // GoBack & GoForward
        assertTrue(bridge.goBack(node))
        assertEquals("https://one.test/", node.navigateUri)
        assertFalse(bridge.canGoBack(node))
        assertTrue(bridge.canGoForward(node))

        assertTrue(bridge.goForward(node))
        assertEquals("https://two.test/", node.navigateUri)

        // Cancellable Navigating event
        cancelNext = true
        assertFalse(bridge.navigate(node, "https://blocked.test/"))
        assertEquals("https://two.test/", node.navigateUri)
        cancelNext = false

        // NavigateToString + SaveToString
        bridge.navigateToString(node, "<html><body><h1>Hello LumiaX</h1></body></html>")
        assertTrue(bridge.saveToString(node).contains("Hello LumiaX"))

        // InvokeScript respects IsScriptEnabled
        node.isScriptEnabled = false
        assertEquals("", bridge.invokeScript(node, "eval", listOf("1+1")))
        node.isScriptEnabled = true
        bridge.invokeScript(node, "myFn", listOf("hello"))
        assertTrue(node.browserPendingCommand?.startsWith("eval:") == true)

        // Host callbacks forward to events
        bridge.notifyHostNavigated(node, "https://two.test/", hostCanGoBack = true, hostCanGoForward = false)
        bridge.notifyHostLoadCompleted(node, "https://two.test/")
        bridge.notifyHostScriptNotify(node, "action=bookmark")
        bridge.notifyHostNavigationFailed(node, "https://bad.test/", "ERR_NAME_NOT_RESOLVED")

        dispatcher.drain()
        assertTrue(events.contains("Navigating:https://one.test/"))
        assertTrue(events.contains("Navigating:https://blocked.test/"))
        assertTrue(events.contains("Navigated:https://two.test/"))
        assertTrue(events.contains("LoadCompleted:https://two.test/"))
        assertTrue(events.contains("ScriptNotify:action=bookmark"))
        assertTrue(events.contains("NavigationFailed:https://bad.test/"))
    }

    @Test
    fun `complete Silverlight browser app exercises navigation, buttons, text input, lists, and WebBrowser`() {
        val vfs = FileVirtualFileSystem(folder.newFolder())
        val root = "/apps/minibrowser"
        vfs.mkdirs(root)

        vfs.write(
            "$root/MainPage.xaml",
            """
            <phone:PhoneApplicationPage
                xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
                xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml"
                xmlns:phone="clr-namespace:Microsoft.Phone.Controls;assembly=Microsoft.Phone">
                <Grid x:Name="LayoutRoot">
                    <Grid.RowDefinitions>
                        <RowDefinition Height="Auto" />
                        <RowDefinition Height="Auto" />
                        <RowDefinition Height="*" />
                    </Grid.RowDefinitions>
                    <StackPanel Grid.Row="0" Orientation="Horizontal">
                        <TextBox x:Name="AddressBox" Text="https://lumiax.test/start" />
                        <Button x:Name="GoButton" Content="Go" />
                        <HyperlinkButton x:Name="BookmarksLink" Content="Bookmarks" NavigateUri="/BookmarksPage.xaml" />
                    </StackPanel>
                    <ListBox x:Name="QuickLinks" Grid.Row="1">
                        <ListBoxItem Content="https://lumiax.test/docs" />
                        <ListBoxItem Content="https://lumiax.test/news" />
                    </ListBox>
                    <phone:WebBrowser x:Name="BrowserView" Grid.Row="2" Source="https://lumiax.test/start" IsScriptEnabled="True" />
                </Grid>
            </phone:PhoneApplicationPage>
            """.trimIndent().toByteArray(StandardCharsets.UTF_8),
        )

        vfs.write(
            "$root/BookmarksPage.xaml",
            """
            <phone:PhoneApplicationPage
                xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
                xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml"
                xmlns:phone="clr-namespace:Microsoft.Phone.Controls;assembly=Microsoft.Phone">
                <StackPanel>
                    <TextBlock x:Name="BookmarksTitle" Text="Saved Bookmarks" />
                    <ListBox x:Name="SavedList">
                        <ListBoxItem Content="LumiaX Home" />
                        <ListBoxItem Content="Silverlight Docs" />
                    </ListBox>
                </StackPanel>
            </phone:PhoneApplicationPage>
            """.trimIndent().toByteArray(StandardCharsets.UTF_8),
        )

        val session = SilverlightAppSession.launch(
            packageInfo = samplePackage("MiniBrowser"),
            vfs = vfs,
            extractedRoot = root,
        )
        try {
            var snap = session.snapshot()
            val rootNode = snap.rootNode
            assertNotNull(rootNode)

            // 1. Verify initial WebBrowser state
            val browserSnap = findSnapByName(rootNode!!, "BrowserView")
            assertNotNull(browserSnap)
            assertEquals("https://lumiax.test/start", browserSnap!!.navigateUri)
            assertTrue(browserSnap.isScriptEnabled)

            // 2. Text input interaction
            val addressBox = findSnapByName(rootNode, "AddressBox")!!
            session.changeText(addressBox.id, "https://lumiax.test/search")
            snap = session.snapshot()
            assertEquals("https://lumiax.test/search", findSnapByName(snap.rootNode!!, "AddressBox")!!.text)

            // 3. Button tap interaction
            val goBtn = findSnapByName(snap.rootNode!!, "GoButton")!!
            session.tap(goBtn.id)

            // 4. ListBox selection interaction
            val quickLinks = findSnapByName(snap.rootNode!!, "QuickLinks")!!
            assertEquals(2, quickLinks.children.size)
            session.selectIndex(quickLinks.id, 1)
            snap = session.snapshot()
            assertEquals(1, findSnapByName(snap.rootNode!!, "QuickLinks")!!.selectedIndex)

            // 5. WebBrowser host callbacks update session state cleanly
            val browserId = browserSnap.id
            assertFalse(session.onWebBrowserNavigating(browserId, "https://lumiax.test/news"))
            session.onWebBrowserNavigated(browserId, "https://lumiax.test/news", canGoBack = true, canGoForward = false)
            session.onWebBrowserLoadCompleted(browserId, "https://lumiax.test/news")
            session.onWebBrowserScriptNotify(browserId, "ready")
            snap = session.snapshot()
            assertEquals("https://lumiax.test/news", findSnapByName(snap.rootNode!!, "BrowserView")!!.navigateUri)
            assertTrue(findSnapByName(snap.rootNode!!, "BrowserView")!!.browserCanGoBack)

            // 6. Multi-page navigation via HyperlinkButton -> BookmarksPage.xaml -> Back
            val bookmarksLink = findSnapByName(snap.rootNode!!, "BookmarksLink")!!
            session.tap(bookmarksLink.id)
            snap = session.snapshot()
            assertTrue(snap.currentPageUri.endsWith("BookmarksPage.xaml"))
            assertEquals("Saved Bookmarks", findSnapByName(snap.rootNode!!, "BookmarksTitle")!!.text)

            assertTrue(session.pressBack())
            snap = session.snapshot()
            assertTrue(snap.currentPageUri.endsWith("MainPage.xaml"))
        } finally {
            session.close()
        }
    }
}
