package org.lumiax.runtimes.silverlight.xaml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class XamlShapeParsingTest {

    @Test
    fun `parses Rectangle Ellipse and Line Fill Stroke and StrokeThickness attributes`() {
        val xaml = """
            <PhoneApplicationPage xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation">
                <StackPanel>
                    <Rectangle Width="120" Height="40" Fill="#FF1BA1E2" Stroke="#FFFFFFFF" StrokeThickness="2" />
                    <Ellipse Width="32" Height="32">
                        <Ellipse.Fill>
                            <SolidColorBrush Color="#FFE51400" />
                        </Ellipse.Fill>
                        <Ellipse.Stroke>
                            <SolidColorBrush Color="#FF000000" />
                        </Ellipse.Stroke>
                    </Ellipse>
                    <Line Width="100" Height="2" Fill="#FF339933" />
                </StackPanel>
            </PhoneApplicationPage>
        """.trimIndent()

        val root = XamlParser.parsePage(xaml)
        val stack = root.children.first()
        assertEquals(3, stack.children.size)

        val rect = stack.children[0]
        assertEquals("Rectangle", rect.tag)
        assertNotNull(rect.background)
        assertEquals(0xFF1BA1E2L, rect.background?.argb)
        assertEquals(0xFFFFFFFFL, rect.borderBrush?.argb)
        assertEquals(2f, rect.borderThickness.left, 0.01f)

        val ellipse = stack.children[1]
        assertEquals("Ellipse", ellipse.tag)
        assertEquals(0xFFE51400L, ellipse.background?.argb)
        assertEquals(0xFF000000L, ellipse.borderBrush?.argb)

        val line = stack.children[2]
        assertEquals("Line", line.tag)
        assertEquals(0xFF339933L, line.background?.argb)
    }

    @Test
    fun `parses Canvas Left and Top attached layout properties into snapshot`() {
        val xaml = """
            <PhoneApplicationPage xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation">
                <Canvas Width="300" Height="200">
                    <Rectangle Width="40" Height="40" Fill="#FF1BA1E2" Canvas.Left="24" Canvas.Top="16" />
                </Canvas>
            </PhoneApplicationPage>
        """.trimIndent()

        val snap = XamlParser.parsePage(xaml).toSnapshot()
        val rect = snap.children.first().children.first()
        assertEquals(24f, rect.canvasLeft)
        assertEquals(16f, rect.canvasTop)
    }
}
