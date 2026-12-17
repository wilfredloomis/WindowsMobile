package org.lumiax.runtimes.silverlight

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind
import org.lumiax.runtimes.silverlight.clr.CliTypeTag
import org.lumiax.runtimes.silverlight.host.DefaultSilverlightNavigationService
import org.lumiax.runtimes.silverlight.host.GuestTaskContinuations
import org.lumiax.runtimes.silverlight.host.QueueSilverlightDispatcher
import org.lumiax.runtimes.silverlight.host.StreamSocketBridge
import org.lumiax.runtimes.silverlight.host.VfsIsolatedStorage
import org.lumiax.runtimes.silverlight.vm.CliAssemblySet
import org.lumiax.runtimes.silverlight.vm.ManagedArray
import org.lumiax.runtimes.silverlight.vm.ManagedDelegate
import org.lumiax.runtimes.silverlight.vm.ManagedObject
import org.lumiax.runtimes.silverlight.vm.ManagedSlotRef
import org.lumiax.runtimes.silverlight.vm.SilverlightBclHost
import org.lumiax.runtimes.silverlight.vm.SilverlightExecutionException
import org.lumiax.runtimes.silverlight.xaml.XamlClrResource
import org.lumiax.runtimes.silverlight.xaml.XamlColor
import org.lumiax.runtimes.silverlight.xaml.XamlParser
import org.lumiax.runtimes.silverlight.xaml.XamlResourceDictionary
import org.lumiax.vfs.FileVirtualFileSystem
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class Silverlight065FeaturesTest {
    @get:Rule val folder = TemporaryFolder()

    private fun newHost(
        dispatcher: QueueSilverlightDispatcher = QueueSilverlightDispatcher(),
        storage: VfsIsolatedStorage = VfsIsolatedStorage(FileVirtualFileSystem(folder.newFolder()), "test-065"),
        nav: DefaultSilverlightNavigationService = DefaultSilverlightNavigationService { true },
        socketBridge: StreamSocketBridge? = null,
        invokeDelegate: (ManagedDelegate, List<Any?>) -> Any? = { _, _ -> null },
        invokeMethod: ((ManagedObject, String, List<Any?>) -> Any?)? = null,
    ): SilverlightBclHost = SilverlightBclHost(
        assemblySet = CliAssemblySet(primary = null, assemblies = emptyList()),
        isolatedStorage = storage,
        dispatcher = dispatcher,
        navigationService = nav,
        appResources = XamlResourceDictionary.createWp81ThemeDefaults(),
        loadComponentHandler = { _, _ -> },
        showMessageBoxHandler = { _, _ -> },
        invokeDelegateCallback = invokeDelegate,
        invokeGuestMethodCallback = invokeMethod,
        streamSocketBridge = socketBridge,
    )

    @Test
    fun `async TaskCompletionSource WhenAny Delay and fault propagation behave accurately`() {
        val dispatcher = QueueSilverlightDispatcher()
        val resumedStates = ArrayList<String>()
        val host = newHost(
            dispatcher = dispatcher,
            invokeMethod = { sm, method, _ ->
                resumedStates += "${sm.typeFullName}::$method"
                null
            },
        )

        val tcs = host.constructObject("System.Threading.Tasks.TaskCompletionSource`1<System.String>", emptyList()) as ManagedObject
        val pendingTask = host.invoke("System.Threading.Tasks.TaskCompletionSource", "get_Task", true, true, tcs, emptyList()).returnValue as ManagedObject
        assertEquals(0, host.invoke("System.Threading.Tasks.Task", "get_IsCompleted", true, true, pendingTask, emptyList()).returnValue)

        // AwaitUnsafeOnCompleted must NOT fire MoveNext while pendingTask is still incomplete.
        val awaiter = host.invoke("System.Threading.Tasks.Task", "GetAwaiter", true, true, pendingTask, emptyList()).returnValue as ManagedObject
        val builder = host.invoke("System.Runtime.CompilerServices.AsyncTaskMethodBuilder", "Create", false, true, null, emptyList()).returnValue as ManagedObject
        val sm = ManagedObject("ConnectStateMachine")
        host.invoke("System.Runtime.CompilerServices.AsyncTaskMethodBuilder", "AwaitUnsafeOnCompleted", true, false, builder, listOf(awaiter, sm))
        dispatcher.drain()
        assertTrue("State machine resumed prematurely before task completion", resumedStates.isEmpty())

        // Race pendingTask against a 5-second Task.Delay: Task.Delay must NOT win immediately.
        val delayTask = host.invoke("System.Threading.Tasks.Task", "Delay", false, true, null, listOf(5000)).returnValue as ManagedObject
        assertEquals(0, host.invoke("System.Threading.Tasks.Task", "get_IsCompleted", true, true, delayTask, emptyList()).returnValue)
        val whenAnyTask = host.invoke("System.Threading.Tasks.Task", "WhenAny", false, true, null, listOf(pendingTask, delayTask)).returnValue as ManagedObject
        assertEquals(0, host.invoke("System.Threading.Tasks.Task", "get_IsCompleted", true, true, whenAnyTask, emptyList()).returnValue)

        // Completing TCS wakes both the state machine continuation and Task.WhenAny!
        host.invoke("System.Threading.Tasks.TaskCompletionSource", "TrySetResult", true, true, tcs, listOf("roster-ok"))
        dispatcher.drain()
        assertEquals(listOf("ConnectStateMachine::MoveNext"), resumedStates)
        assertEquals("roster-ok", host.invoke("System.Runtime.CompilerServices.TaskAwaiter", "GetResult", true, true, awaiter, emptyList()).returnValue)
        assertSame(pendingTask, host.invoke("System.Threading.Tasks.Task", "get_Result", true, true, whenAnyTask, emptyList()).returnValue)

        // Faulted tasks rethrow their guest exception in TaskAwaiter.GetResult.
        val faultTcs = host.constructObject("System.Threading.Tasks.TaskCompletionSource`1<System.Int32>", emptyList()) as ManagedObject
        val faultTask = host.invoke("System.Threading.Tasks.TaskCompletionSource", "get_Task", true, true, faultTcs, emptyList()).returnValue as ManagedObject
        val guestEx = host.constructObject("System.InvalidOperationException", listOf("Auth failed")) as ManagedObject
        host.invoke("System.Threading.Tasks.TaskCompletionSource", "TrySetException", true, true, faultTcs, listOf(guestEx))
        val faultAwaiter = host.invoke("System.Threading.Tasks.Task", "GetAwaiter", true, true, faultTask, emptyList()).returnValue
        val thrown = assertThrows(SilverlightExecutionException::class.java) {
            host.invoke("System.Runtime.CompilerServices.TaskAwaiter", "GetResult", true, true, faultAwaiter, emptyList())
        }
        assertSame(guestEx, thrown.guestException)
    }

    @Test
    fun `StreamSocket DataWriter DataReader and UTF8 Decoder exchange TCP stream chunks and enforce capability gate`() {
        val dispatcher = QueueSilverlightDispatcher()
        val latch = CountDownLatch(2)
        val socketBridge = StreamSocketBridge(
            dispatcher = dispatcher,
            networkingAllowed = { true },
            onAsyncWorkQueued = { latch.countDown() },
        )
        val host = newHost(dispatcher = dispatcher, socketBridge = socketBridge)

        ServerSocket(0).use { server ->
            val port = server.localPort
            val serverThread = Thread {
                server.accept().use { client ->
                    val buf = ByteArray(256)
                    val n = client.getInputStream().read(buf)
                    val received = String(buf, 0, n.coerceAtLeast(0), StandardCharsets.UTF_8)
                    if ("<stream:stream" in received) {
                        client.getOutputStream().write("<stream:features><mechanisms/></stream:features>".toByteArray(StandardCharsets.UTF_8))
                        client.getOutputStream().flush()
                    }
                }
            }.apply { isDaemon = true; start() }

            val hostName = host.constructObject("Windows.Networking.HostName", listOf("127.0.0.1")) as ManagedObject
            val socket = host.constructObject("Windows.Networking.Sockets.StreamSocket", emptyList()) as ManagedObject
            val connectOp = host.invoke("Windows.Networking.Sockets.StreamSocket", "ConnectAsync", true, true, socket, listOf(hostName, port.toString())).returnValue as ManagedObject
            waitUntilTaskDone(connectOp, dispatcher)
            GuestTaskContinuations.getResultOrThrow(connectOp)

            val outStream = host.invoke("Windows.Networking.Sockets.StreamSocket", "get_OutputStream", true, true, socket, emptyList()).returnValue as ManagedObject
            val writer = host.constructObject("Windows.Storage.Streams.DataWriter", listOf(outStream)) as ManagedObject
            host.invoke("Windows.Storage.Streams.DataWriter", "WriteString", true, true, writer, listOf("<stream:stream to='lumiax.local'>"))
            val storeOp = host.invoke("Windows.Storage.Streams.DataWriter", "StoreAsync", true, true, writer, emptyList()).returnValue as ManagedObject
            waitUntilTaskDone(storeOp, dispatcher)

            val inStream = host.invoke("Windows.Networking.Sockets.StreamSocket", "get_InputStream", true, true, socket, emptyList()).returnValue as ManagedObject
            val reader = host.constructObject("Windows.Storage.Streams.DataReader", listOf(inStream)) as ManagedObject
            host.invoke("Windows.Storage.Streams.DataReader", "put_InputStreamOptions", true, false, reader, listOf(1 /* Partial */))
            val loadOp = host.invoke("Windows.Storage.Streams.DataReader", "LoadAsync", true, true, reader, listOf(1024)).returnValue as ManagedObject
            waitUntilTaskDone(loadOp, dispatcher)
            val loadedLen = GuestTaskContinuations.getResultOrThrow(loadOp) as Int
            assertTrue(loadedLen > 0)

            val byteArr = ManagedArray("System.Byte", loadedLen) { 0 }
            host.invoke("Windows.Storage.Streams.DataReader", "ReadBytes", true, false, reader, listOf(byteArr))

            val utf8 = host.invoke("System.Text.Encoding", "get_UTF8", false, true, null, emptyList()).returnValue as ManagedObject
            val decoder = host.invoke("System.Text.Encoding", "GetDecoder", true, true, utf8, emptyList()).returnValue as ManagedObject
            val charCount = host.invoke("System.Text.Decoder", "GetCharCount", true, true, decoder, listOf(byteArr, 0, loadedLen)).returnValue as Int
            val charArr = ManagedArray("System.Char", charCount) { 0 }
            host.invoke("System.Text.Decoder", "GetChars", true, true, decoder, listOf(byteArr, 0, loadedLen, charArr, 0))
            val decoded = host.constructObject("System.String", listOf(charArr, 0, charCount)) as String
            assertEquals("<stream:features><mechanisms/></stream:features>", decoded)

            serverThread.join(2000)
        }
        socketBridge.close()

        // Verify capability denial when ID_CAP_NETWORKING is absent
        val deniedBridge = StreamSocketBridge(dispatcher = dispatcher, networkingAllowed = { false })
        val deniedSocket = deniedBridge.createStreamSocket()
        val deniedOp = deniedBridge.connectAsync(deniedSocket, "127.0.0.1", "5222", 0)
        assertTrue(GuestTaskContinuations.isCompleted(deniedOp))
        assertThrows(SilverlightExecutionException::class.java) {
            GuestTaskContinuations.getResultOrThrow(deniedOp)
        }
        deniedBridge.close()
    }

    @Test
    fun `XmlLinq constructs namespaced XMPP stanzas and String char overloads Base64 and Uri helpers work`() {
        val host = newHost()

        // XNamespace + XName + XElement + XAttribute + ToString
        val clientNs = host.invoke("System.Xml.Linq.XNamespace", "op_Implicit", false, true, null, listOf("jabber:client")).returnValue as ManagedObject
        val rosterNs = host.invoke("System.Xml.Linq.XNamespace", "op_Implicit", false, true, null, listOf("jabber:iq:roster")).returnValue as ManagedObject
        val iqName = host.invoke("System.Xml.Linq.XNamespace", "op_Addition", false, true, null, listOf(clientNs, "iq")).returnValue as ManagedObject
        val queryName = host.invoke("System.Xml.Linq.XNamespace", "op_Addition", false, true, null, listOf(rosterNs, "query")).returnValue as ManagedObject

        val typeAttr = host.constructObject("System.Xml.Linq.XAttribute", listOf("type", "get")) as ManagedObject
        val idAttr = host.constructObject("System.Xml.Linq.XAttribute", listOf("id", "iq1")) as ManagedObject
        val queryEl = host.constructObject("System.Xml.Linq.XElement", listOf(queryName)) as ManagedObject
        val iqEl = host.constructObject("System.Xml.Linq.XElement", listOf(iqName, typeAttr, idAttr)) as ManagedObject
        host.invoke("System.Xml.Linq.XContainer", "Add", true, false, iqEl, listOf(queryEl))

        val xmlText = host.invoke("System.Xml.Linq.XNode", "ToString", true, true, iqEl, listOf(1)).returnValue as String
        assertTrue(
            "Unexpected stanza XML: $xmlText",
            xmlText.contains("<iq xmlns=\"jabber:client\"") &&
                xmlText.contains("type=\"get\"") &&
                xmlText.contains("id=\"iq1\"") &&
                xmlText.contains("<query xmlns=\"jabber:iq:roster\"/>"),
        )

        val reparsed = host.invoke("System.Xml.Linq.XElement", "Parse", false, true, null, listOf(xmlText)).returnValue as ManagedObject
        val parsedName = host.invoke("System.Xml.Linq.XElement", "get_Name", true, true, reparsed, emptyList()).returnValue
        assertEquals(1, host.invoke("System.Xml.Linq.XName", "op_Equality", false, true, null, listOf(parsedName, iqName)).returnValue)
        assertNotNull(host.invoke("System.Xml.Linq.XContainer", "Element", true, true, reparsed, listOf(queryName)).returnValue)

        // String.IndexOf(char '@'), 5-arg CompareOrdinal, StringBuilder.Remove, Convert.ToBase64String, Uri.EscapeDataString & TryCreate
        val charSig = listOf(CliTypeTag(CliPrimitiveKind.CHAR, "System.Char"))
        assertEquals(5, host.invoke("System.String", "IndexOf", true, true, "alice@lumiax.local", listOf('@'.code), charSig).returnValue)
        assertEquals(
            0,
            host.invoke(
                "System.String",
                "CompareOrdinal",
                false,
                true,
                null,
                listOf("<?xml version='1.0'?><stream:stream>", 21, "<stream:stream", 0, 14),
            ).returnValue,
        )
        assertEquals("UCComUI.toolkit.MUILayerService`1", org.lumiax.runtimes.silverlight.clr.CliAssembly.stripTrailingGenericArgs("UCComUI.toolkit.MUILayerService`1<b.y.Item>"))
        assertEquals(null, org.lumiax.runtimes.silverlight.clr.CliAssembly.stripTrailingGenericArgs("JabberWP.Pages.LoginPage+<Connect_Click>d__2"))

        val sb = host.constructObject("System.Text.StringBuilder", listOf("<iq/>trailing")) as ManagedObject
        host.invoke("System.Text.StringBuilder", "Remove", true, true, sb, listOf(0, 5))
        assertEquals("trailing", host.invoke("System.Text.StringBuilder", "ToString", true, true, sb, emptyList()).returnValue)

        val utf8 = host.invoke("System.Text.Encoding", "get_UTF8", false, true, null, emptyList()).returnValue
        val saslBytes = host.invoke("System.Text.Encoding", "GetBytes", true, true, utf8, listOf("\u0000alice\u0000secret")).returnValue
        val b64 = host.invoke("System.Convert", "ToBase64String", false, true, null, listOf(saslBytes)).returnValue as String
        assertEquals("AGFsaWNlAHNlY3JldA==", b64)

        assertEquals("alice%40lumiax.local", host.invoke("System.Uri", "EscapeDataString", false, true, null, listOf("alice@lumiax.local")).returnValue)
        var outUri: Any? = null
        val slot = object : ManagedSlotRef {
            override val slotTypeName: String = "System.Uri"
            override fun get(): Any? = outUri
            override fun set(value: Any?) { outUri = value }
        }
        assertEquals(1, host.invoke("System.Uri", "TryCreate", false, true, null, listOf("https://lumiax.local/upload/1.png", 1, slot)).returnValue)
        assertNotNull(outUri)

        // Case-insensitive Dictionary + KeyValuePair enumeration
        val ignCmp = host.invoke("System.StringComparer", "get_OrdinalIgnoreCase", false, true, null, emptyList()).returnValue
        val dict = host.constructObject("System.Collections.Generic.Dictionary`2<System.String,System.String>", listOf(ignCmp)) as ManagedObject
        host.invoke("System.Collections.Generic.Dictionary", "set_Item", true, false, dict, listOf("Alice@LumiaX.local", "online"))
        assertEquals("online", host.invoke("System.Collections.Generic.Dictionary", "get_Item", true, true, dict, listOf("alice@lumiax.local")).returnValue)
        val enumerator = host.invoke("System.Collections.Generic.Dictionary", "GetEnumerator", true, true, dict, emptyList()).returnValue
        assertEquals(1, host.invoke("System.Collections.IEnumerator", "MoveNext", true, true, enumerator, emptyList()).returnValue)
        val kv = host.invoke("System.Collections.IEnumerator", "get_Current", true, true, enumerator, emptyList()).returnValue as ManagedObject
        assertEquals("Alice@LumiaX.local", host.invoke("System.Collections.Generic.KeyValuePair", "get_Key", true, true, kv, emptyList()).returnValue)
        assertEquals("online", host.invoke("System.Collections.Generic.KeyValuePair", "get_Value", true, true, kv, emptyList()).returnValue)
    }

    @Test
    fun `System Data Linq DataContext Table Expression and Queryable persist entities across sessions`() {
        val vfs = FileVirtualFileSystem(folder.newFolder())
        val storage = VfsIsolatedStorage(vfs, "linq-app")
        val host = newHost(storage = storage)

        val dc = host.constructObject("System.Data.Linq.DataContext", listOf("Data Source=isostore:/Videos.sdf")) as ManagedObject
        assertEquals(0, host.invoke("System.Data.Linq.DataContext", "DatabaseExists", true, true, dc, emptyList()).returnValue)
        host.invoke("System.Data.Linq.DataContext", "CreateDatabase", true, false, dc, emptyList())
        assertEquals(1, host.invoke("System.Data.Linq.DataContext", "DatabaseExists", true, true, dc, emptyList()).returnValue)

        val updater = host.invoke("Microsoft.Phone.Data.Linq.Extensions", "CreateDatabaseSchemaUpdater", false, true, null, listOf(dc)).returnValue as ManagedObject
        host.invoke("Microsoft.Phone.Data.Linq.DatabaseSchemaUpdater", "set_DatabaseSchemaVersion", true, false, updater, listOf(3))
        host.invoke("Microsoft.Phone.Data.Linq.DatabaseSchemaUpdater", "Execute", true, false, updater, emptyList())

        val entityType = ManagedObject("System.Type").apply { hostState["stringValue"] = "Contoso.VideoRow" }
        val table = host.invoke("System.Data.Linq.DataContext", "GetTable", true, true, dc, listOf(entityType)).returnValue as ManagedObject
        val row1 = ManagedObject("Contoso.VideoRow").apply { fields["Title"] = "Lumia 1020"; fields["Views"] = 120 }
        val row2 = ManagedObject("Contoso.VideoRow").apply { fields["Title"] = "Lumia 1520"; fields["Views"] = 450 }
        host.invoke("System.Data.Linq.Table", "InsertOnSubmit", true, false, table, listOf(row1))
        host.invoke("System.Data.Linq.Table", "InsertOnSubmit", true, false, table, listOf(row2))
        host.invoke("System.Data.Linq.DataContext", "SubmitChanges", true, false, dc, emptyList())

        // Re-open DataContext in a fresh instance and query with Expression + Queryable!
        val dc2 = host.constructObject("System.Data.Linq.DataContext", listOf("Data Source=isostore:/Videos.sdf")) as ManagedObject
        val updater2 = host.invoke("Microsoft.Phone.Data.Linq.Extensions", "CreateDatabaseSchemaUpdater", false, true, null, listOf(dc2)).returnValue as ManagedObject
        assertEquals(3, host.invoke("Microsoft.Phone.Data.Linq.DatabaseSchemaUpdater", "get_DatabaseSchemaVersion", true, true, updater2, emptyList()).returnValue)

        val table2 = host.invoke("System.Data.Linq.DataContext", "GetTable", true, true, dc2, listOf(entityType)).returnValue as ManagedObject
        val param = host.invoke("System.Linq.Expressions.Expression", "Parameter", false, true, null, listOf(entityType, "v")).returnValue
        val viewsProp = host.invoke("System.Linq.Expressions.Expression", "Property", false, true, null, listOf(param, "Views")).returnValue
        val viewsLambda = host.invoke("System.Linq.Expressions.Expression", "Lambda", false, true, null, listOf(viewsProp, ManagedArray("System.Object", 1) { param })).returnValue
        val ordered = host.invoke("System.Linq.Queryable", "OrderByDescending", false, true, null, listOf(table2, viewsLambda)).returnValue
        val top = host.invoke("System.Linq.Queryable", "FirstOrDefault", false, true, null, listOf(ordered)).returnValue as ManagedObject
        assertEquals("Lumia 1520", top.fields["Title"])
    }

    @Test
    fun `XamlParser ItemTemplate CLR converters ObservableCollection live refresh and RemoveBackEntry work`() {
        val nav = DefaultSilverlightNavigationService { true }
        nav.navigate("Pages/LoginPage.xaml")
        nav.navigate("Pages/ContactsPage.xaml")
        assertTrue(nav.canGoBack)

        val host = newHost(
            nav = nav,
            invokeMethod = { target, method, args ->
                if (target.typeFullName == "TestNs.BoolVisConverter" && method == "Convert") {
                    if (args.firstOrNull() == true || args.firstOrNull() == 1) 0 else 1
                } else null
            },
        )
        host.invoke("System.Windows.Navigation.NavigationService", "RemoveBackEntry", true, true, ManagedObject("System.Windows.Navigation.NavigationService"), emptyList())
        assertFalse(nav.canGoBack)

        val appXaml = """
            <Application xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
                         xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml"
                         xmlns:conv="clr-namespace:TestNs">
                <Application.Resources>
                    <conv:BoolVisConverter x:Key="BoolToVis"/>
                </Application.Resources>
            </Application>
        """.trimIndent()
        val (_, appDict) = XamlParser.parseApplicationResources(appXaml)
        val clrRes = appDict["BoolToVis"] as XamlClrResource
        assertEquals("TestNs.BoolVisConverter", clrRes.clrTypeFullName)
        host.registerGuestValueConverter("BoolToVis", ManagedObject(clrRes.clrTypeFullName))

        val pageXaml = """
            <Page xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
                  xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml">
                <ListBox x:Name="ContactsList" SelectionChanged="OnSelect">
                    <ListBox.ItemTemplate>
                        <DataTemplate>
                            <Grid Hold="OnHold">
                                <TextBlock Text="{Binding Title}" Visibility="{Binding Visible, Converter={StaticResource BoolToVis}}"/>
                            </Grid>
                        </DataTemplate>
                    </ListBox.ItemTemplate>
                </ListBox>
            </Page>
        """.trimIndent()
        val page = XamlParser.parsePage(pageXaml, appDict)
        val listBox = page.findByName("ContactsList")!!
        assertNotNull("ListBox.ItemTemplate must populate itemTemplate", listBox.itemTemplate)
        assertEquals(-1, listBox.selectedIndex)

        val obs = host.constructObject("System.Collections.ObjectModel.ObservableCollection`1<System.Object>", emptyList()) as ManagedObject
        val item1 = ManagedObject("Contact").apply { fields["Title"] = "Alice"; fields["Visible"] = 1 }
        host.invoke("System.Collections.ObjectModel.ObservableCollection", "Add", true, false, obs, listOf(item1))
        val listBoxObj = host.wrapVisualNode(listBox)
        host.invoke("System.Windows.Controls.ItemsControl", "set_ItemsSource", true, false, listBoxObj, listOf(obs))
        assertEquals(1, listBox.children.size)
        assertEquals("Alice", listBox.children[0].children[0].text)
        assertTrue(listBox.children[0].toSnapshot().hasHoldHandler)

        // Mutating ObservableCollection dynamically expands new items into the bound ListBox!
        val item2 = ManagedObject("Contact").apply { fields["Title"] = "Bob"; fields["Visible"] = 0 }
        host.invoke("System.Collections.ObjectModel.ObservableCollection", "Add", true, false, obs, listOf(item2))
        assertEquals(2, listBox.children.size)
        assertFalse("BoolToVis returning 1 (Visibility.Collapsed) must hide TextBlock", listBox.children[1].children[0].visible)

        // Selecting index 0 resolves SelectedItem from ItemsSource!
        listBox.selectedIndex = 0
        assertSame(item1, host.invoke("System.Windows.Controls.Primitives.Selector", "get_SelectedItem", true, true, listBoxObj, emptyList()).returnValue)
    }

    @Test
    fun `SolidColorBrush Color TimeSpan Thread EventWaitHandle Timer and Dictionary null-receiver behave without stubbing`() {
        val dispatcher = QueueSilverlightDispatcher()
        val notes = ArrayList<String>()
        val invokedDelegates = ArrayList<String>()
        val host = SilverlightBclHost(
            assemblySet = CliAssemblySet(primary = null, assemblies = emptyList()),
            isolatedStorage = VfsIsolatedStorage(FileVirtualFileSystem(folder.newFolder()), "test-uc-bcl"),
            dispatcher = dispatcher,
            navigationService = DefaultSilverlightNavigationService { true },
            appResources = XamlResourceDictionary.createWp81ThemeDefaults(),
            loadComponentHandler = { _, _ -> },
            showMessageBoxHandler = { _, _ -> },
            invokeDelegateCallback = { del, args ->
                invokedDelegates += "${del.target}:${args.joinToString(",")}"
                null
            },
            onDiagnosticNote = { notes += it },
        )

        // 1. SolidColorBrush get_Color / set_Color + Color op_Inequality / channels
        val black = host.invoke("System.Windows.Media.Colors", "get_Black", false, true, null, emptyList()).returnValue as XamlColor
        val white = host.invoke("System.Windows.Media.Colors", "get_White", false, true, null, emptyList()).returnValue as XamlColor
        val brush = host.constructObject("System.Windows.Media.SolidColorBrush", listOf(black)) as ManagedObject
        assertEquals(black, host.invoke("System.Windows.Media.SolidColorBrush", "get_Color", true, true, brush, emptyList()).returnValue)
        host.invoke("System.Windows.Media.SolidColorBrush", "set_Color", true, false, brush, listOf(white))
        assertEquals(white, host.invoke("System.Windows.Media.SolidColorBrush", "get_Color", true, true, brush, emptyList()).returnValue)
        assertEquals(1, host.invoke("System.Windows.Media.Color", "op_Inequality", false, true, null, listOf(black, white)).returnValue)
        assertEquals(0, host.invoke("System.Windows.Media.Color", "op_Inequality", false, true, null, listOf(white, white)).returnValue)
        assertEquals(255, host.invoke("System.Windows.Media.Color", "get_A", true, true, white, emptyList()).returnValue)
        assertEquals(255, host.invoke("System.Windows.Media.Color", "get_R", true, true, white, emptyList()).returnValue)
        // Direct XamlColor receiver (e.g. from ResourceDictionary["PhoneBackgroundBrush"])
        assertEquals(black, host.invoke("System.Windows.Media.SolidColorBrush", "get_Color", true, true, black, emptyList()).returnValue)

        // 2. TimeSpan get_Days + components
        val span = host.constructObject("System.TimeSpan", listOf(3, 4, 5, 6, 7)) as ManagedObject
        assertEquals(3, host.invoke("System.TimeSpan", "get_Days", true, true, span, emptyList()).returnValue)
        assertEquals(4, host.invoke("System.TimeSpan", "get_Hours", true, true, span, emptyList()).returnValue)
        assertEquals(5, host.invoke("System.TimeSpan", "get_Minutes", true, true, span, emptyList()).returnValue)
        assertEquals(6, host.invoke("System.TimeSpan", "get_Seconds", true, true, span, emptyList()).returnValue)
        assertEquals(7, host.invoke("System.TimeSpan", "get_Milliseconds", true, true, span, emptyList()).returnValue)

        // 3. Thread set_IsBackground / get_ThreadState / Start
        val threadDel = ManagedDelegate(target = "worker", pointer = null)
        val thread = host.constructObject("System.Threading.Thread", listOf(threadDel)) as ManagedObject
        assertEquals(8, host.invoke("System.Threading.Thread", "get_ThreadState", true, true, thread, emptyList()).returnValue)
        host.invoke("System.Threading.Thread", "set_IsBackground", true, false, thread, listOf(1))
        assertEquals(1, host.invoke("System.Threading.Thread", "get_IsBackground", true, true, thread, emptyList()).returnValue)
        host.invoke("System.Threading.Thread", "Start", true, false, thread, emptyList())
        assertEquals(4, host.invoke("System.Threading.Thread", "get_ThreadState", true, true, thread, emptyList()).returnValue)
        dispatcher.drain()
        assertEquals(16, host.invoke("System.Threading.Thread", "get_ThreadState", true, true, thread, emptyList()).returnValue)
        assertTrue(invokedDelegates.any { it.startsWith("worker:") })

        // 4. EventWaitHandle Set / Reset / WaitOne
        val evt = host.constructObject("System.Threading.AutoResetEvent", listOf(0)) as ManagedObject
        assertEquals(0, host.invoke("System.Threading.EventWaitHandle", "WaitOne", true, true, evt, listOf(0)).returnValue)
        assertEquals(1, host.invoke("System.Threading.EventWaitHandle", "Set", true, true, evt, emptyList()).returnValue)
        assertEquals(1, host.invoke("System.Threading.EventWaitHandle", "WaitOne", true, true, evt, listOf(0)).returnValue)
        assertEquals(0, host.invoke("System.Threading.EventWaitHandle", "WaitOne", true, true, evt, listOf(0)).returnValue)

        // 5. Timer Change / Dispose
        val timerDel = ManagedDelegate(target = "tick", pointer = null)
        val timer = host.constructObject("System.Threading.Timer", listOf(timerDel, "ctx", -1, -1)) as ManagedObject
        assertEquals(1, host.invoke("System.Threading.Timer", "Change", true, true, timer, listOf(0, -1)).returnValue)
        dispatcher.drain()
        assertTrue(invokedDelegates.any { it == "tick:ctx" })
        host.invoke("System.Threading.Timer", "Dispose", true, false, timer, emptyList())
        assertEquals(0, host.invoke("System.Threading.Timer", "Change", true, true, timer, listOf(0, -1)).returnValue)

        // 6. Dictionary get_Keys on null receiver must NOT fall through to Unimplemented API stubbed
        val nullKeys = host.invoke("System.Collections.Generic.Dictionary", "get_Keys", true, true, null, emptyList())
        assertTrue(nullKeys.handled)
        assertTrue(nullKeys.returnValue is ManagedObject)

        assertTrue("Expected zero stubbed API notes, got: $notes", notes.none { it.contains("Unimplemented API stubbed") })
    }

    @Test
    fun `StringComparer PresentationFrameworkCollection GridLength Canvas Grid and DeviceNetworkInformation work without stubbing`() {
        val notes = ArrayList<String>()
        val host = SilverlightBclHost(
            assemblySet = CliAssemblySet(primary = null, assemblies = emptyList()),
            isolatedStorage = VfsIsolatedStorage(FileVirtualFileSystem(folder.newFolder()), "test-uc-ui"),
            dispatcher = QueueSilverlightDispatcher(),
            navigationService = DefaultSilverlightNavigationService { true },
            appResources = XamlResourceDictionary.createWp81ThemeDefaults(),
            loadComponentHandler = { _, _ -> },
            showMessageBoxHandler = { _, _ -> },
            invokeDelegateCallback = { _, _ -> null },
            onDiagnosticNote = { notes += it },
        )

        // 1. StringComparer.Compare / Equals / GetHashCode
        val ci = host.invoke("System.StringComparer", "get_OrdinalIgnoreCase", false, true, null, emptyList()).returnValue as ManagedObject
        assertEquals(0, host.invoke("System.StringComparer", "Compare", true, true, ci, listOf("UC", "uc")).returnValue)
        assertEquals(1, host.invoke("System.StringComparer", "Equals", true, true, ci, listOf("UC", "uc")).returnValue)

        // 2. PresentationFrameworkCollection::Add on UIElementCollection actually appends to ownerNode.children
        val grid = host.constructObject("System.Windows.Controls.Grid", emptyList()) as ManagedObject
        val textBlock = host.constructObject("System.Windows.Controls.TextBlock", emptyList()) as ManagedObject
        val children = host.invoke("System.Windows.Controls.Panel", "get_Children", true, true, grid, emptyList()).returnValue as ManagedObject
        host.invoke("System.Windows.PresentationFrameworkCollection", "Add", true, false, children, listOf(textBlock))
        assertEquals(1, grid.visualNode!!.children.size)

        // 3. GridLength.Auto + Canvas.SetZIndex + Grid.SetColumnSpan
        val autoLen = host.invoke("System.Windows.GridLength", "get_Auto", false, true, null, emptyList()).returnValue as ManagedObject
        assertEquals(1, host.invoke("System.Windows.GridLength", "get_IsAuto", true, true, autoLen, emptyList()).returnValue)
        host.invoke("System.Windows.Controls.Canvas", "SetZIndex", false, false, null, listOf(textBlock, 5))
        assertEquals(5, host.invoke("System.Windows.Controls.Canvas", "GetZIndex", false, true, null, listOf(textBlock)).returnValue)
        host.invoke("System.Windows.Controls.Grid", "SetColumnSpan", false, false, null, listOf(textBlock, 2))
        assertEquals(2, textBlock.visualNode!!.gridColumnSpan)

        // 4. DeviceNetworkInformation.add_NetworkAvailabilityChanged
        host.invoke("Microsoft.Phone.Net.NetworkInformation.DeviceNetworkInformation", "add_NetworkAvailabilityChanged", false, false, null, listOf(null))
        assertEquals(1, host.invoke("Microsoft.Phone.Net.NetworkInformation.DeviceNetworkInformation", "get_IsNetworkAvailable", false, true, null, emptyList()).returnValue)

        assertTrue("Expected zero stubbed API notes, got: $notes", notes.none { it.contains("Unimplemented API stubbed") })
    }

    @Test
    fun `programmatic Canvas UserControl and ContentControl set_Content attach visual subtrees`() {
        val host = newHost()
        val rootGrid = host.constructObject("System.Windows.Controls.Grid", emptyList()) as ManagedObject
        val canvas = host.constructObject("System.Windows.Controls.Canvas", emptyList()) as ManagedObject
        assertNotNull("Canvas must have a visualNode", canvas.visualNode)

        // Guest UserControl subclass calling base UserControl::.ctor() and setting Content = innerText
        val customUc = ManagedObject("GuestApp.CustomChromeControl")
        host.invoke("System.Windows.Controls.UserControl", ".ctor", true, false, customUc, emptyList())
        assertNotNull("Guest UserControl subclass must get a visualNode from base .ctor", customUc.visualNode)
        val label = host.constructObject("System.Windows.Controls.TextBlock", emptyList()) as ManagedObject
        host.invoke("System.Windows.Controls.TextBlock", "set_Text", true, false, label, listOf("UC Home"))
        host.invoke("System.Windows.Controls.UserControl", "set_Content", true, false, customUc, listOf(label))
        assertEquals(1, customUc.visualNode!!.children.size)
        assertEquals("UC Home", customUc.visualNode!!.children[0].text)
        assertSame(label, host.invoke("System.Windows.Controls.UserControl", "get_Content", true, true, customUc, emptyList()).returnValue)

        // Adding Canvas and custom UserControl to rootGrid.Children attaches both to the visual tree
        val children = host.invoke("System.Windows.Controls.Panel", "get_Children", true, true, rootGrid, emptyList()).returnValue as ManagedObject
        host.invoke("System.Windows.PresentationFrameworkCollection", "Add", true, false, children, listOf(canvas))
        host.invoke("System.Windows.PresentationFrameworkCollection", "Add", true, false, children, listOf(customUc))
        assertEquals(2, rootGrid.visualNode!!.children.size)
    }

    @Test
    fun `reflection GetProperty GetGetMethod Invoke resolves host ScaleFactor property`() {
        val host = newHost()
        val app = host.invoke("System.Windows.Application", "get_Current", false, true, null, emptyList()).returnValue as ManagedObject
        val slHost = host.invoke("System.Windows.Application", "get_Host", true, true, app, emptyList()).returnValue as ManagedObject
        val content = host.invoke("System.Windows.Interop.SilverlightHost", "get_Content", true, true, slHost, emptyList()).returnValue as ManagedObject
        // Simulate CilVirtualMachine callvirt passing effectiveType = receiver.typeFullName
        val contentType = host.invoke("System.Windows.Interop.Content", "GetType", true, true, content, emptyList()).returnValue as ManagedObject
        val prop = host.invoke("System.Type", "GetProperty", true, true, contentType, listOf("ScaleFactor")).returnValue as ManagedObject
        val getter = host.invoke("System.Reflection.PropertyInfo", "GetGetMethod", true, true, prop, emptyList()).returnValue as ManagedObject
        val value = host.invoke("System.Reflection.MethodBase", "Invoke", true, true, getter, listOf(content, null)).returnValue
        assertEquals(100, value)
    }

    private fun waitUntilTaskDone(task: ManagedObject, dispatcher: QueueSilverlightDispatcher) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (!GuestTaskContinuations.isCompleted(task) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
            dispatcher.drain()
        }
        dispatcher.drain()
        assertTrue("Async task timed out", GuestTaskContinuations.isCompleted(task))
    }
}
