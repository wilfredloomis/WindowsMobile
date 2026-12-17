package org.lumiax.runtimes.silverlight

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
import org.lumiax.runtimes.silverlight.vm.ManagedArray
import org.lumiax.runtimes.silverlight.vm.ManagedObject
import org.lumiax.vfs.FileVirtualFileSystem
import kotlin.io.path.createTempDirectory

class Phase7XamlBindingTest {
    private fun info(capabilities: List<String> = emptyList()) = WpPackageInfo(
        format = PackageFormat.XAP,
        fileName = "BindingApp.xap",
        identity = AppIdentity("{binding}", "Binding App", "LumiaX", null, "1.0"),
        framework = FrameworkRequirement(FrameworkType.SILVERLIGHT, "8.1"),
        architecture = CpuArchitecture.ANY_CPU,
        dependencies = PackageDependencies(),
        capabilities = capabilities,
        screenResolutions = emptyList(),
        entryPoint = "MainPage.xaml",
        iconPath = null,
        nativeBinaries = emptyList(),
        childPackages = emptyList(),
        fileCount = 2,
        problems = emptyList(),
        isWindowsPhonePackage = true,
    )

    @Test
    fun `items control expands DataTemplate with bound properties for each item`() {
        val vfs = FileVirtualFileSystem(createTempDirectory("lumiax-phase7-binding").toFile())
        vfs.write(
            "packages/binding/files/MainPage.xaml",
            """
            <phone:PhoneApplicationPage xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
                                        xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml"
                                        xmlns:phone="clr-namespace:Microsoft.Phone.Controls;assembly=Microsoft.Phone">
              <phone:PhoneApplicationPage.Resources>
                <DataTemplate x:Key="PersonTemplate">
                  <StackPanel>
                    <TextBlock Text="{Binding Name}" />
                  </StackPanel>
                </DataTemplate>
              </phone:PhoneApplicationPage.Resources>
              <ListBox x:Name="PeopleList" ItemTemplate="{StaticResource PersonTemplate}" />
            </phone:PhoneApplicationPage>
            """.trimIndent().toByteArray(),
        )

        val session = SilverlightRuntime.launch(info(), vfs, "packages/binding/files")
        val root = session.snapshot().rootNode!!
        val list = findByName(root, "PeopleList")!!
        assertTrue(list.itemTemplate != null)

        // Programmatically set ItemsSource through the host bridge (as a guest setter would).
        val items = ManagedArray("Person", 2) { null }
        items.elements[0] = ManagedObject("Person").apply { fields["Name"] = "Alice" }
        items.elements[1] = ManagedObject("Person").apply { fields["Name"] = "Bob" }
        val host = session.bclHostForTest

        // Verify template rendering logic itself produced bound values.
        val templateNode = org.lumiax.runtimes.silverlight.xaml.XamlNode(tag = "ListBox").apply {
            itemTemplate = list.itemTemplate
        }
        host.applyItemsSource(templateNode, items)
        val rendered = templateNode.children.map { it.children.firstOrNull()?.text }
        assertEquals(listOf("Alice", "Bob"), rendered)
        session.close()
    }

    @Test
    fun `networking capability is recorded in session diagnostics when missing`() {
        val vfs = FileVirtualFileSystem(createTempDirectory("lumiax-phase7-net").toFile())
        vfs.write(
            "packages/net/files/MainPage.xaml",
            """
            <phone:PhoneApplicationPage xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
                                        xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml"
                                        xmlns:phone="clr-namespace:Microsoft.Phone.Controls;assembly=Microsoft.Phone">
              <TextBlock Text="No network" />
            </phone:PhoneApplicationPage>
            """.trimIndent().toByteArray(),
        )
        val session = SilverlightRuntime.launch(info(), vfs, "packages/net/files")
        assertEquals(false, session.networkBridge.isNetworkingAllowed)
        session.close()

        val allowedSession = SilverlightRuntime.launch(info(listOf("ID_CAP_NETWORKING")), vfs, "packages/net/files")
        assertEquals(true, allowedSession.networkBridge.isNetworkingAllowed)
        allowedSession.close()
    }

    private fun findByName(node: org.lumiax.runtimes.silverlight.xaml.XamlNodeSnapshot?, name: String): org.lumiax.runtimes.silverlight.xaml.XamlNodeSnapshot? {
        if (node == null) return null
        if (node.name == name) return node
        for (c in node.children) findByName(c, name)?.let { return it }
        return null
    }
}
