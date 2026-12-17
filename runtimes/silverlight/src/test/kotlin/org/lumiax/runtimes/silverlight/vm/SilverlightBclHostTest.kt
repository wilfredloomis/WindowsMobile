package org.lumiax.runtimes.silverlight.vm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.runtimes.silverlight.host.DefaultSilverlightNavigationService
import org.lumiax.runtimes.silverlight.host.QueueSilverlightDispatcher
import org.lumiax.runtimes.silverlight.host.VfsIsolatedStorage
import org.lumiax.runtimes.silverlight.xaml.XamlResourceDictionary
import org.lumiax.vfs.FileVirtualFileSystem
import kotlin.io.path.createTempDirectory

class SilverlightBclHostTest {
    private fun host(): SilverlightBclHost {
        val vfs = FileVirtualFileSystem(createTempDirectory("lumiax-bcl").toFile())
        return SilverlightBclHost(
            assemblySet = CliAssemblySet(null, emptyList()),
            isolatedStorage = VfsIsolatedStorage(vfs, "bcl-test"),
            dispatcher = QueueSilverlightDispatcher(),
            navigationService = DefaultSilverlightNavigationService(),
            appResources = XamlResourceDictionary(),
            loadComponentHandler = { _, _ -> Unit },
            showMessageBoxHandler = { _, _ -> Unit },
            invokeDelegateCallback = { _, _ -> null },
        )
    }

    @Test
    fun `generic arity suffixes are normalized so List of T APIs work`() {
        val list = ManagedObject("System.Collections.Generic.List`1<System.String>").apply {
            hostState["list"] = mutableListOf("alpha", "beta")
        }
        val result = host().invoke(
            declaringType = "System.Collections.Generic.List`1",
            methodName = "get_Item",
            hasThis = true,
            returnsValue = true,
            receiver = list,
            args = listOf(1),
        )
        assertTrue(result.handled)
        assertEquals("beta", result.returnValue)
    }

    @Test
    fun `enumerator supports foreach style MoveNext and Current`() {
        val bcl = host()
        val list = ManagedObject("System.Collections.Generic.List`1<System.String>").apply {
            hostState["list"] = mutableListOf("alpha", "beta")
        }
        val cursor = bcl.invoke(
            declaringType = "System.Collections.Generic.List`1",
            methodName = "GetEnumerator",
            hasThis = true,
            returnsValue = true,
            receiver = list,
            args = emptyList(),
        ).returnValue
        assertTrue(cursor is ManagedEnumerator)

        fun call(name: String, returnsValue: Boolean = true): Any? = bcl.invoke(
            declaringType = "System.Collections.IEnumerator",
            methodName = name,
            hasThis = true,
            returnsValue = returnsValue,
            receiver = cursor,
            args = emptyList(),
        ).returnValue

        assertEquals(1, call("MoveNext"))
        assertEquals("alpha", call("get_Current"))
        assertEquals(1, call("MoveNext"))
        assertEquals("beta", call("get_Current"))
        assertEquals(0, call("MoveNext"))
    }

    @Test
    fun `dispose and debugger attached are handled quietly`() {
        val bcl = host()
        val dispose = bcl.invoke("System.IDisposable", "Dispose", true, false, ManagedObject("X"), emptyList())
        assertTrue(dispose.handled)
        val attached = bcl.invoke("System.Diagnostics.Debugger", "get_IsAttached", false, true, null, emptyList())
        assertTrue(attached.handled)
        assertEquals(0, attached.returnValue)
    }

    @Test
    fun `StringBuilder Append with System Char signature appends characters instead of integer codes`() {
        val bcl = host()
        val sb = bcl.constructObject("System.Text.StringBuilder", emptyList()) as ManagedObject
        val charSig = listOf(
            org.lumiax.runtimes.silverlight.clr.CliTypeTag(
                org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind.CHAR,
                "System.Char",
            ),
        )
        for (ch in "lumia") {
            bcl.invoke("System.Text.StringBuilder", "Append", true, true, sb, listOf(ch.code), charSig)
        }
        val text = bcl.invoke("System.Text.StringBuilder", "ToString", true, true, sb, emptyList()).returnValue
        assertEquals("lumia", text)
    }

    @Test
    fun `DependencyProperty Register GetValue and SetValue preserve metadata defaults and instance values`() {
        val bcl = host()
        val meta = bcl.constructObject("System.Windows.PropertyMetadata", listOf(42)) as ManagedObject
        val dp = bcl.invoke(
            "System.Windows.DependencyProperty",
            "Register",
            false,
            true,
            null,
            listOf("ModeAmount", null, null, meta),
        ).returnValue as ManagedObject
        val control = ManagedObject("Nokia.PureViewOne.CaptureButton")

        val defaultRead = bcl.invoke("System.Windows.DependencyObject", "GetValue", true, true, control, listOf(dp)).returnValue
        assertEquals(42, defaultRead)

        bcl.invoke("System.Windows.DependencyObject", "SetValue", true, false, control, listOf(dp, 7))
        val updatedRead = bcl.invoke("System.Windows.DependencyObject", "GetValue", true, true, control, listOf(dp)).returnValue
        assertEquals(7, updatedRead)
    }
}
