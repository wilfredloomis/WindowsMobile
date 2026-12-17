package org.lumiax.runtimes.silverlight

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.lumiax.runtimes.silverlight.host.DefaultSilverlightNavigationService
import org.lumiax.runtimes.silverlight.host.QueueSilverlightDispatcher
import org.lumiax.runtimes.silverlight.host.VfsIsolatedStorage
import org.lumiax.runtimes.silverlight.vm.CliAssemblySet
import org.lumiax.runtimes.silverlight.vm.ManagedArray
import org.lumiax.runtimes.silverlight.vm.ManagedObject
import org.lumiax.runtimes.silverlight.vm.SilverlightBclHost
import org.lumiax.runtimes.silverlight.xaml.XamlResourceDictionary
import org.lumiax.vfs.FileVirtualFileSystem

/** Regression: `LambdaExpression.get_Body` and `Func<..>.Invoke` on a compiled lambda were stubbed. */
class ExpressionLambdaFix19Test {
    @get:Rule val folder = TemporaryFolder()

    private fun newHost() = SilverlightBclHost(
        assemblySet = CliAssemblySet(primary = null, assemblies = emptyList()),
        isolatedStorage = VfsIsolatedStorage(FileVirtualFileSystem(folder.newFolder()), "test-fix19"),
        dispatcher = QueueSilverlightDispatcher(),
        navigationService = DefaultSilverlightNavigationService { true },
        appResources = XamlResourceDictionary.createWp81ThemeDefaults(),
        loadComponentHandler = { _, _ -> },
        showMessageBoxHandler = { _, _ -> },
        invokeDelegateCallback = { _, _ -> null },
        invokeGuestMethodCallback = null,
    )

    private fun call(host: SilverlightBclHost, type: String, method: String, receiver: Any?, vararg args: Any?): Any? =
        host.invoke(type, method, receiver != null, true, receiver, args.toList()).returnValue

    @Test
    fun `lambda Body Parameters and compiled Invoke are implemented`() {
        val host = newHost()
        val expr = "System.Linq.Expressions.Expression"
        val p = call(host, expr, "Parameter", null, null, "x") as ManagedObject
        val c = call(host, expr, "Constant", null, 5) as ManagedObject
        val body = call(host, expr, "GreaterThan", null, p, c) as ManagedObject
        val paramsArr = ManagedArray("System.Linq.Expressions.ParameterExpression", 1).also { it.elements[0] = p }
        val lambda = call(host, expr, "Lambda", null, body, paramsArr) as ManagedObject

        val gotBody = call(host, "System.Linq.Expressions.LambdaExpression", "get_Body", lambda) as ManagedObject
        assertNotNull(gotBody)
        assertEquals("System.Linq.Expressions.BinaryExpression", gotBody.typeFullName)

        val compiled = call(host, "System.Linq.Expressions.LambdaExpression", "Compile", lambda)
        assertEquals(1, call(host, "System.Func", "Invoke", compiled, 9))
        assertEquals(0, call(host, "System.Func", "Invoke", compiled, 2))
    }

    @Test
    fun `Buffer BlockCopy copies bytes and StringReader ReadToEnd works`() {
        val host = newHost()
        val src = ManagedArray("System.Byte", 4).also { for (i in 0..3) it.elements[i] = i + 1 }
        val dst = ManagedArray("System.Byte", 6).also { for (i in 0..5) it.elements[i] = 0 }
        host.invoke("System.Buffer", "BlockCopy", false, false, null, listOf(src, 1, dst, 2, 3))
        assertEquals(listOf(0, 0, 2, 3, 4, 0), dst.elements.toList())

        val reader = host.constructObject("System.IO.StringReader", listOf("hello")) as ManagedObject
        assertEquals("hello", call(host, "System.IO.TextReader", "ReadToEnd", reader))
    }
}
