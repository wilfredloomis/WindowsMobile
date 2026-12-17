package org.lumiax.runtimes.silverlight.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.runtimes.silverlight.vm.ManagedArray
import org.lumiax.runtimes.silverlight.vm.ManagedObject
import org.lumiax.runtimes.silverlight.xaml.XamlParser

class BindingEngineTest {
    private val engine = BindingEngine()

    private fun viewModel(): ManagedObject = ManagedObject("MainViewModel").apply {
        fields["Title"] = "Hello WP8"
        fields["Count"] = 3
        fields["Enabled"] = 1
        fields["Nested"] = ManagedObject("Nested").apply { fields["Name"] = "Lumia" }
        fields["Items"] = ManagedArray("System.String", 2) { null }.apply {
            elements[0] = "one"
            elements[1] = "two"
        }
    }

    @Test
    fun `parses binding path mode converter string format and element name`() {
        val desc = engine.parse(
            "{Binding Path=Title, Mode=TwoWay, StringFormat='Hello {0}', Converter={StaticResource Upper}, ConverterParameter=x}",
        )!!
        assertEquals("Title", desc.path)
        assertEquals("TwoWay", desc.mode)
        assertEquals("Hello {0}", desc.stringFormat)
        assertEquals("Upper", desc.converter.converterKey)
        assertEquals("x", desc.converter.parameter)
        assertTrue(desc.isOneWay.not())
    }

    @Test
    fun `resolves nested paths indexed arrays and converters`() {
        val vm = viewModel()
        assertEquals("Hello WP8", engine.resolve(engine.parse("{Binding Title}")!!, vm))
        assertEquals("Lumia", engine.resolve(engine.parse("{Binding Nested.Name}")!!, vm))
        assertEquals("one", engine.resolve(engine.parse("{Binding Items[0]}")!!, vm))
        engine.registerConverter("Upper", BindingEngine.ValueConverter { value, _ -> value.toString().uppercase() })
        assertEquals(
            "HELLO WP8",
            engine.resolve(engine.parse("{Binding Title, Converter={StaticResource Upper}}")!!, vm),
        )
        assertEquals(
            "Count=3",
            engine.resolve(engine.parse("{Binding Count, StringFormat='Count={0}'}")!!, vm),
        )
    }

    @Test
    fun `two-way binding writes values back to guest object`() {
        val vm = viewModel()
        val binding = engine.parse("{Binding Title, Mode=TwoWay}")!!
        engine.updateSource(binding, vm, "Updated")
        assertEquals("Updated", vm.fields["Title"])
    }

    @Test
    fun `element name binding resolves from named scope`() {
        val named = mapOf("TheBox" to ManagedObject("TextBox").apply { fields["Text"] = "typed" })
        assertEquals("typed", engine.resolve(engine.parse("{Binding ElementName=TheBox, Path=Text}")!!, null, named))
    }

    @Test
    fun `markup extension binding attribute is parsed by XamlParser`() {
        val binding = XamlParser.parseBinding("{Binding Title, StringFormat='Item: {0}'}", "Text")!!
        assertEquals("Title", binding.path)
        assertEquals("Item: {0}", binding.stringFormat)
        assertEquals("Text", binding.targetProperty)
        assertNull(XamlParser.parseBinding("{StaticResource Brush}"))
    }
}
