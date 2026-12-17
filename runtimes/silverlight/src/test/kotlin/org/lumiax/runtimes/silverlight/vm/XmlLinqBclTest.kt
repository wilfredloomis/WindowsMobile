package org.lumiax.runtimes.silverlight.vm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.runtimes.silverlight.host.DefaultSilverlightNavigationService
import org.lumiax.runtimes.silverlight.host.QueueSilverlightDispatcher
import org.lumiax.runtimes.silverlight.host.VfsIsolatedStorage
import org.lumiax.runtimes.silverlight.xaml.XamlResourceDictionary
import org.lumiax.vfs.FileVirtualFileSystem
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class XmlLinqBclTest {
    @get:Rule val folder = TemporaryFolder()

    private fun newHost(): SilverlightBclHost = SilverlightBclHost(
        assemblySet = CliAssemblySet(primary = null, assemblies = emptyList()),
        isolatedStorage = VfsIsolatedStorage(FileVirtualFileSystem(folder.newFolder()), "xml-test"),
        dispatcher = QueueSilverlightDispatcher(),
        navigationService = DefaultSilverlightNavigationService { true },
        appResources = XamlResourceDictionary(),
        loadComponentHandler = { _, _ -> },
        showMessageBoxHandler = { _, _ -> },
        invokeDelegateCallback = { _, _ -> null },
    )

    @Test
    fun `parses XML document with XDocument XElement XAttribute and Descendants`() {
        val host = newHost()
        val rss = """
            <feed version="2.0">
                <title>Lumia News</title>
                <items>
                    <item id="1">First Story</item>
                    <item id="2">Second Story</item>
                </items>
            </feed>
        """.trimIndent()

        val docRes = host.invoke("System.Xml.Linq.XDocument", "Parse", false, true, null, listOf(rss))
        assertTrue(docRes.handled)
        val doc = docRes.returnValue as ManagedObject

        val root = host.invoke("System.Xml.Linq.XDocument", "get_Root", true, true, doc, emptyList()).returnValue as ManagedObject
        val verAttr = host.invoke("System.Xml.Linq.XElement", "Attribute", true, true, root, listOf("version")).returnValue as ManagedObject
        assertEquals("2.0", host.invoke("System.Xml.Linq.XAttribute", "get_Value", true, true, verAttr, emptyList()).returnValue)

        val titleEl = host.invoke("System.Xml.Linq.XElement", "Element", true, true, root, listOf("title")).returnValue as ManagedObject
        assertEquals("Lumia News", host.invoke("System.Xml.Linq.XElement", "get_Value", true, true, titleEl, emptyList()).returnValue)

        val itemName = host.invoke("System.Xml.Linq.XName", "op_Implicit", false, true, null, listOf("item")).returnValue
        val itemsList = host.invoke("System.Xml.Linq.XElement", "Descendants", true, true, root, listOf(itemName)).returnValue as ManagedObject
        @Suppress("UNCHECKED_CAST")
        val items = itemsList.hostState["list"] as List<ManagedObject>
        assertEquals(2, items.size)
        assertEquals("Second Story", host.invoke("System.Xml.Linq.XElement", "get_Value", true, true, items[1], emptyList()).returnValue)
        assertNotNull(host.invoke("System.Xml.Linq.XElement", "Attribute", true, true, items[0], listOf("id")).returnValue)
    }
    @Test
    fun `loads bounded guest memory stream and resolves immediate namespaced elements through XContainer`() {
        val host = newHost()
        val raw = "prefix<root xmlns='urn:fixture'><child>value</child></root>".toByteArray()
        val arr = ManagedArray("System.Byte", raw.size) { 0 }
        raw.forEachIndexed { index, byte -> arr.elements[index] = byte.toInt() and 255 }
        val stream = host.constructObject("System.IO.MemoryStream", listOf(arr))
        host.invoke("System.IO.MemoryStream", "set_Position", true, false, stream, listOf(6))
        val doc = host.invoke("System.Xml.Linq.XDocument", "Load", false, true, null, listOf(stream)).returnValue
        assertNotNull(doc)
        fun child(receiver: Any?, name: String) = host.invoke("System.Xml.Linq.XContainer", "Element", true, true, receiver, listOf(name)).returnValue
        val root = child(doc, "{urn:fixture}root")
        assertNotNull(root)
        assertNull(child(doc, "{urn:fixture}child"))
        assertNull(child(root, "child"))
        val child = child(root, "{urn:fixture}child")
        assertEquals("value", host.invoke("System.Xml.Linq.XElement", "get_Value", true, true, child, emptyList()).returnValue)
        assertEquals(raw.size.toLong(), host.invoke("System.IO.MemoryStream", "get_Position", true, true, stream, emptyList()).returnValue)
    }

    @Test
    fun `XML Load never opens URI or path strings and malformed guest XML is a typed fault`() {
        val host = newHost()
        val source = host.invoke("System.Xml.Linq.XDocument", "Load", false, true, null, listOf("local.xml"))
        assertNull(source.returnValue)
        val stream = host.constructObject("System.IO.MemoryStream", listOf("<open>".toByteArray()))
        val error = assertThrows(SilverlightExecutionException::class.java) {
            host.invoke("System.Xml.Linq.XDocument", "Load", false, true, null, listOf(stream))
        }
        assertEquals("System.Xml.XmlException", error.message)
    }
}
