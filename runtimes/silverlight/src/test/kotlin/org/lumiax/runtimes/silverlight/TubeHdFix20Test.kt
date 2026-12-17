package org.lumiax.runtimes.silverlight

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind
import org.lumiax.runtimes.silverlight.clr.CliTypeTag
import org.lumiax.runtimes.silverlight.host.DefaultSilverlightNavigationService
import org.lumiax.runtimes.silverlight.host.QueueSilverlightDispatcher
import org.lumiax.runtimes.silverlight.host.VfsIsolatedStorage
import org.lumiax.runtimes.silverlight.vm.CliAssemblySet
import org.lumiax.runtimes.silverlight.vm.GenericCallContext
import org.lumiax.runtimes.silverlight.vm.ManagedObject
import org.lumiax.runtimes.silverlight.vm.ManagedSlotRef
import org.lumiax.runtimes.silverlight.vm.SilverlightBclHost
import org.lumiax.runtimes.silverlight.xaml.ShapeGeometry
import org.lumiax.runtimes.silverlight.xaml.XamlParser
import org.lumiax.runtimes.silverlight.xaml.XamlResourceDictionary

/** Regression tests for the Tube HD (Telerik + Expression Blend shapes) findings. */
class TubeHdFix20Test {
    @get:Rule val folder = TemporaryFolder()

    private val xaml = """
        <phone:PhoneApplicationPage
            xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
            xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml"
            xmlns:phone="clr-namespace:Microsoft.Phone.Controls;assembly=Microsoft.Phone"
            xmlns:telerik="clr-namespace:Telerik.Windows.Controls;assembly=Telerik.Windows.Controls.Primitives"
            xmlns:busy="clr-namespace:Telerik.Windows.Controls.BusyIndicator;assembly=Telerik.Windows.Controls.Primitives"
            xmlns:ei="clr-namespace:Microsoft.Expression.Shapes;assembly=Microsoft.Expression.Drawing">
          <Grid x:Name="LayoutRoot">
            <TextBlock Text="Hot Videos"/>
            <ei:BlockArrow Orientation="Right" ArrowheadAngle="60" Width="40" Height="20" Fill="#FFFFFFFF"/>
            <ei:RegularPolygon PointCount="5" InnerRadius="0.5" Width="30" Height="30" Fill="#FFFF0000" Stroke="#FF000000" StrokeThickness="2"/>
            <telerik:RadModalWindow x:Name="Dialog" IsOpen="False"><TextBlock Text="Hidden"/></telerik:RadModalWindow>
            <busy:BusyIndicatorAnimation x:Name="Spinner" IsRunning="False"/>
          </Grid>
        </phone:PhoneApplicationPage>
    """.trimIndent()

    private fun flatten(n: org.lumiax.runtimes.silverlight.xaml.XamlNode): List<org.lumiax.runtimes.silverlight.xaml.XamlNode> =
        listOf(n) + n.children.flatMap { flatten(it) }

    @Test
    fun `blend shapes and Telerik overlays are not reported as unsupported XAML`() {
        val unsupported = mutableListOf<String>()
        XamlParser.parsePage(xaml, onUnsupportedElement = { tag, _ -> unsupported += tag })
        assertFalse("unexpected unsupported elements: $unsupported", unsupported.any {
            it in setOf("BlockArrow", "RegularPolygon", "RadModalWindow", "BusyIndicatorAnimation")
        })
    }

    @Test
    fun `shape parameters are kept and closed overlays stay hidden`() {
        val root = XamlParser.parsePage(xaml)
        val all = flatten(root)
        val arrow = all.first { it.tag == "BlockArrow" }
        assertEquals("Right", arrow.shapeProps["Orientation"])
        assertEquals("60", arrow.shapeProps["ArrowheadAngle"])
        assertEquals("60", arrow.toSnapshot().shapeProps["ArrowheadAngle"])
        val poly = all.first { it.tag == "RegularPolygon" }
        assertEquals("5", poly.shapeProps["PointCount"])
        assertEquals("0.5", poly.shapeProps["InnerRadius"])
        assertFalse(all.first { it.tag == "RadModalWindow" }.visible)
        assertFalse(all.first { it.tag == "BusyIndicatorAnimation" }.visible)
    }

    @Test
    fun `an unrelated unknown element is still reported`() {
        val unsupported = mutableListOf<String>()
        XamlParser.parsePage(
            """<Grid xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
                    xmlns:v="clr-namespace:Vendor.Controls"><v:Mystery/></Grid>""",
            onUnsupportedElement = { tag, _ -> unsupported += tag },
        )
        assertEquals(listOf("Mystery"), unsupported)
    }

    @Test
    fun `RadModalWindow with IsOpen true is visible`() {
        val open = XamlParser.parsePage(xaml.replace("""IsOpen="False"""", """IsOpen="True""""))
        assertTrue(flatten(open).first { it.tag == "RadModalWindow" }.visible)
    }

    @Test
    fun `regular polygon and star geometry`() {
        val pentagon = ShapeGeometry.regularPolygon(100f, 100f, 5, 1f)
        assertEquals(5, pentagon.size)
        val star = ShapeGeometry.regularPolygon(100f, 100f, 5, 0.5f)
        assertEquals(10, star.size)
        for (pts in listOf(pentagon, star)) {
            assertEquals(0f, pts.minOf { it.x }, 0.01f); assertEquals(100f, pts.maxOf { it.x }, 0.01f)
            assertEquals(0f, pts.minOf { it.y }, 0.01f); assertEquals(100f, pts.maxOf { it.y }, 0.01f)
        }
        assertEquals(3, ShapeGeometry.regularPolygon(10f, 10f, 1, 1f).size) // clamped to a triangle
    }

    @Test
    fun `block arrow points the requested way`() {
        val right = ShapeGeometry.blockArrow(40f, 20f, "Right", 90f)
        val left = ShapeGeometry.blockArrow(40f, 20f, "Left", 90f)
        assertEquals(7, right.size)
        assertEquals(40f, right.maxOf { it.x }, 0.01f) // tip on the right edge
        assertEquals(0f, left.minOf { it.x }, 0.01f)   // tip on the left edge
        assertEquals(10f, right.first { it.x == 40f }.y, 0.01f)
        val up = ShapeGeometry.blockArrow(20f, 40f, "Up", 90f)
        assertEquals(0f, up.minOf { it.y }, 0.01f)
        assertTrue(right.all { it.x in 0f..40f && it.y in 0f..20f })
    }

    @Test
    fun `TryGetValue on a missing key yields default of value type, not null`() {
        val host = SilverlightBclHost(
            assemblySet = CliAssemblySet(primary = null, assemblies = emptyList()),
            isolatedStorage = VfsIsolatedStorage(org.lumiax.vfs.FileVirtualFileSystem(folder.newFolder()), "fix20"),
            dispatcher = QueueSilverlightDispatcher(),
            navigationService = DefaultSilverlightNavigationService { true },
            appResources = XamlResourceDictionary.createWp81ThemeDefaults(),
            loadComponentHandler = { _, _ -> },
            showMessageBoxHandler = { _, _ -> },
            invokeDelegateCallback = { _, _ -> null },
            invokeGuestMethodCallback = null,
        )
        var stored: Any? = "untouched"
        val slot = object : ManagedSlotRef {
            override val slotTypeName: String? = null
            override fun get(): Any? = stored
            override fun set(value: Any?) { stored = value }
        }
        val settings = host.invoke("System.IO.IsolatedStorage.IsolatedStorageSettings", "get_ApplicationSettings", false, true, null, emptyList()).returnValue
        GenericCallContext.typeArguments = listOf(CliTypeTag(CliPrimitiveKind.VALUE_TYPE, "Telerik.Windows.Controls.ApplicationUsageData"))
        try {
            val found = host.invoke("System.IO.IsolatedStorage.IsolatedStorageSettings", "TryGetValue", true, true, settings, listOf("missing", slot)).returnValue
            assertEquals(0, found)
        } finally {
            GenericCallContext.typeArguments = null
        }
        val value = stored as? ManagedObject
        assertNotNull("struct default must be a zeroed value, not null", value)
        assertEquals("Telerik.Windows.Controls.ApplicationUsageData", value!!.typeFullName)
    }

    @Test
    fun `ScrollBar and Telerik modal window properties are accepted`() {
        val unsupported = mutableListOf<String>()
        XamlParser.parsePage(
            """<Grid xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
                    xmlns:t="clr-namespace:Telerik.Windows.Controls;assembly=Telerik.Windows.Controls.Primitives">
                 <ScrollBar/>
                 <t:RadModalWindow IsClosedOnBackButton="False" IsClosedOnOutsideTap="True"/>
               </Grid>""",
            onUnsupportedElement = { tag, _ -> unsupported += tag },
            onUnsupportedProperty = { tag, prop -> unsupported += "$tag.$prop" },
        )
        assertEquals(emptyList<String>(), unsupported)
    }

    @Test
    fun `Activator CreateInstance of T uses the generic argument`() {
        val host = SilverlightBclHost(
            assemblySet = CliAssemblySet(primary = null, assemblies = emptyList()),
            isolatedStorage = VfsIsolatedStorage(org.lumiax.vfs.FileVirtualFileSystem(folder.newFolder()), "fix20b"),
            dispatcher = QueueSilverlightDispatcher(),
            navigationService = DefaultSilverlightNavigationService { true },
            appResources = XamlResourceDictionary.createWp81ThemeDefaults(),
            loadComponentHandler = { _, _ -> },
            showMessageBoxHandler = { _, _ -> },
            invokeDelegateCallback = { _, _ -> null },
            invokeGuestMethodCallback = null,
        )
        GenericCallContext.typeArguments = listOf(CliTypeTag(CliPrimitiveKind.OBJECT, "Telerik.Windows.Controls.ApplicationUsageData"))
        val created = try {
            host.invoke("System.Activator", "CreateInstance", false, true, null, emptyList()).returnValue
        } finally {
            GenericCallContext.typeArguments = null
        }
        assertEquals("Telerik.Windows.Controls.ApplicationUsageData", (created as ManagedObject).typeFullName)
    }
}
