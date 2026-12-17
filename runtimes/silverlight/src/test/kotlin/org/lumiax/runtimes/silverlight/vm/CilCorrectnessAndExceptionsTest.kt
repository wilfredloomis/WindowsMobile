package org.lumiax.runtimes.silverlight.vm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.lumiax.runtimes.silverlight.clr.CliFieldDef
import org.lumiax.runtimes.silverlight.clr.CliMemberRef
import org.junit.Assert.fail
import org.junit.Test
import org.lumiax.runtimes.silverlight.clr.CilExceptionClause
import org.lumiax.runtimes.silverlight.clr.CilMethodBody
import org.lumiax.runtimes.silverlight.clr.CliAssembly
import org.lumiax.runtimes.silverlight.clr.CliMethodDef
import org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind
import org.lumiax.runtimes.silverlight.clr.CliTypeDef
import org.lumiax.runtimes.silverlight.clr.CliTypeRef
import org.lumiax.runtimes.silverlight.clr.CliTypeTag
import org.lumiax.runtimes.silverlight.host.DefaultSilverlightNavigationService
import org.lumiax.runtimes.silverlight.host.QueueSilverlightDispatcher
import org.lumiax.runtimes.silverlight.host.VfsIsolatedStorage
import org.lumiax.runtimes.silverlight.xaml.XamlResourceDictionary
import org.lumiax.vfs.FileVirtualFileSystem
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class CilCorrectnessAndExceptionsTest {
    @get:Rule val folder = TemporaryFolder()

    private fun runSingleMethod(
        code: ByteArray,
        locals: List<CliTypeTag> = emptyList(),
        clauses: List<CilExceptionClause> = emptyList(),
        args: List<Any?> = emptyList(),
        typeRefs: List<CliTypeRef> = emptyList(),
        memberRefs: List<CliMemberRef> = emptyList(),
        extraTypes: List<CliTypeDef> = emptyList(),
        trace: org.lumiax.runtime.RuntimeTrace? = null,
        diagnostics: org.lumiax.runtime.CompatibilityDiagnosticsCollector? = null,
    ): Any? {
        val paramTags = List(args.size) { CliTypeTag(CliPrimitiveKind.OBJECT) }
        val method = CliMethodDef(
            rowIndex = 1,
            ownerFullName = "TestApp.Harness",
            name = "Run",
            rva = 0,
            flags = 0x0016, // public static
            implFlags = 0,
            hasThis = false,
            returnsValue = true,
            returnType = CliTypeTag(CliPrimitiveKind.OBJECT),
            parameterTypes = paramTags,
            body = CilMethodBody(maxStack = 8, code = code, locals = locals, exceptionClauses = clauses),
        )
        val td = CliTypeDef(
            rowIndex = 1,
            namespace = "TestApp",
            name = "Harness",
            baseTypeFullName = "System.Object",
            flags = 0,
            fields = emptyList(),
            methods = listOf(method),
        )
        val asm = CliAssembly(
            assemblyName = "TestApp",
            moduleName = "TestApp.dll",
            version = "1.0.0.0",
            typesByFullName = (listOf(td) + extraTypes).associateBy { it.fullName },
            typeList = listOf(td) + extraTypes,
            typeRefs = typeRefs,
            typeSpecs = emptyList(),
            fields = emptyList(),
            methods = listOf(method),
            memberRefs = memberRefs,
            methodSpecs = emptyList(),
            manifestResources = emptyMap(),
            xamlAndComponentResources = emptyMap(),
            stringResources = emptyMap(),
            userStringsBytes = null,
        )
        val set = CliAssemblySet(primary = asm, assemblies = listOf(asm))
        val vm = CilVirtualMachine(set, trace = trace, diagnostics = diagnostics)
        vm.bclHost = SilverlightBclHost(
            assemblySet = set,
            isolatedStorage = VfsIsolatedStorage(FileVirtualFileSystem(folder.newFolder()), "test"),
            dispatcher = QueueSilverlightDispatcher(),
            navigationService = DefaultSilverlightNavigationService { true },
            appResources = XamlResourceDictionary(),
            loadComponentHandler = { _, _ -> },
            showMessageBoxHandler = { _, _ -> },
            invokeDelegateCallback = { _, _ -> null },
        )
        return vm.invokeStaticMethod("TestApp.Harness", "Run", args)
    }

    @Test
    fun `tracing VM instructions does not change result when the buffer fills`() {
        val code = byteArrayOf(0, 0, 0, 0x17, 0x2a)
        val disabled = runSingleMethod(code)
        val trace = org.lumiax.runtime.RuntimeTrace(capacity = 2, includeInstructions = true)
        assertEquals(disabled, runSingleMethod(code, trace = trace))
        val snapshot = trace.snapshot()
        assertEquals(4L, snapshot.dropped)
        assertEquals(listOf("INSTRUCTION", "INSTRUCTION"), snapshot.events.map { it.stage.name })
    }

    @Test
    fun `guest CIL parses and unboxes declared Int32 enum flags with case and range checks`() {
        val int = CliTypeTag(CliPrimitiveKind.INT32, "System.Int32")
        val objectType = CliTypeTag(CliPrimitiveKind.OBJECT, "System.Object")
        val enumName = "TestApp.Flags"
        val enum = CliTypeDef(2, "TestApp", "Flags", "System.Enum", 0,
            listOf(CliFieldDef(1, enumName, "value__", false, false, int),
                CliFieldDef(2, enumName, "Read", true, true, int, 1),
                CliFieldDef(3, enumName, "Write", true, true, int, 2)), emptyList())
        val refs = listOf(CliMemberRef(1, "System.Type", "GetTypeFromHandle", false, false, true, objectType, listOf(objectType)),
            CliMemberRef(2, "System.Enum", "Parse", false, false, true, objectType, listOf(CliTypeTag(CliPrimitiveKind.OBJECT, "System.Type"),
                CliTypeTag(CliPrimitiveKind.STRING, "System.String"), CliTypeTag(CliPrimitiveKind.BOOLEAN, "System.Boolean"))))
        // ldtoken Flags; call GetTypeFromHandle; ldarg.0; ldarg.1; call Parse; unbox.any Flags; ret
        val code = byteArrayOf(0xd0.toByte(), 2, 0, 0, 2, 0x28, 1, 0, 0, 0xa, 0x02, 0x03,
            0x28, 2, 0, 0, 0xa, 0xa5.toByte(), 2, 0, 0, 2, 0x2a)
        fun parse(s: String, ignoreCase: Int) = runSingleMethod(code, args = listOf(s, ignoreCase), memberRefs = refs, extraTypes = listOf(enum))
        assertEquals(3, parse("Read, Write", 0))
        assertEquals(3, parse("read, write", 1))
        assertEquals(-1, parse("-1", 0))
        val badName = assertThrows(SilverlightExecutionException::class.java) { parse("read", 0) }
        val overflow = assertThrows(SilverlightExecutionException::class.java) { parse("2147483648", 0) }
        assertEquals("System.ArgumentException", (badName.guestException as ManagedObject).typeFullName)
        assertEquals("System.OverflowException", (overflow.guestException as ManagedObject).typeFullName)
    }

    @Test
    fun `enum parsing observes CLI widths signedness and named high bits`() {
        val runs = listOf(
            Triple(GuestEnumStorage.I1, "-128", -128), Triple(GuestEnumStorage.U1, "255", 255),
            Triple(GuestEnumStorage.I2, "-32768", -32768), Triple(GuestEnumStorage.U2, "65535", 65535),
            Triple(GuestEnumStorage.I4, "-2147483648", Int.MIN_VALUE), Triple(GuestEnumStorage.U4, "4294967295", -1),
            Triple(GuestEnumStorage.I8, "-9223372036854775808", Long.MIN_VALUE),
            Triple(GuestEnumStorage.U8, "18446744073709551615", -1L),
        )
        val obj = CliTypeTag(CliPrimitiveKind.OBJECT, "System.Object")
        val type = CliTypeTag(CliPrimitiveKind.OBJECT, "System.Type")
        val str = CliTypeTag(CliPrimitiveKind.STRING, "System.String")
        val refs = listOf(CliMemberRef(1, "System.Type", "GetTypeFromHandle", false, false, true, type, listOf(obj)),
            CliMemberRef(2, "System.Enum", "Parse", false, false, true, obj, listOf(type, str)))
        val code = byteArrayOf(0xd0.toByte(), 2, 0, 0, 2, 0x28, 1, 0, 0, 0xa, 0x02,
            0x28, 2, 0, 0, 0xa, 0xa5.toByte(), 2, 0, 0, 2, 0x2a)
        for ((storage, text, expected) in runs) {
            val tag = CliTypeTag(if (storage.width == 64) CliPrimitiveKind.INT64 else CliPrimitiveKind.INT32, storage.clrName)
            val enum = CliTypeDef(2, "TestApp", "Flags", "System.Enum", 0,
                listOf(CliFieldDef(1, "TestApp.Flags", "value__", false, false, tag),
                    CliFieldDef(2, "TestApp.Flags", "Edge", true, true, tag, expected)), emptyList())
            fun parse(input: String) = runSingleMethod(code, args = listOf(input), memberRefs = refs, extraTypes = listOf(enum))
            assertEquals(storage.name, expected, parse(text))
            assertEquals(storage.name, expected, parse("Edge"))
            val overflow = assertThrows(SilverlightExecutionException::class.java) { parse(text + "0") }
            assertEquals("System.OverflowException", (overflow.guestException as ManagedObject).typeFullName)
            if (!storage.signed) {
                val negative = assertThrows(SilverlightExecutionException::class.java) { parse("-1") }
                assertEquals("System.OverflowException", (negative.guestException as ManagedObject).typeFullName)
            }
        }
    }

    @Test
    fun `observed enum gap describes fixed signature and reason without leaking input or type name`() {
        val diagnostics = org.lumiax.runtime.CompatibilityDiagnosticsCollector()
        val trace = org.lumiax.runtime.RuntimeTrace(capacity = 3)
        val obj = CliTypeTag(CliPrimitiveKind.OBJECT, "System.Object")
        val type = CliTypeTag(CliPrimitiveKind.OBJECT, "System.Type")
        val str = CliTypeTag(CliPrimitiveKind.STRING, "System.String")
        val ref = CliMemberRef(1, "System.Enum", "Parse", false, false, true, obj, listOf(type, str))
        val code = byteArrayOf(0x02, 0x03, 0x28, 1, 0, 0, 0x0a, 0x2a)
        val handle = ManagedObject("System.Type").apply { hostState["stringValue"] = "Private.Type" }
        assertThrows(SilverlightExecutionException::class.java) {
            runSingleMethod(code, args = listOf(handle, "PrivateInput"), memberRefs = listOf(ref), trace = trace,
                diagnostics = diagnostics)
        }
        assertEquals("Enum.Parse (Type, String): enum type metadata unavailable", diagnostics.snapshot().single().detail)
        assertTrue(trace.snapshot().firstFailures.any { it.reason.name == "UNSUPPORTED_API" })
        assertTrue(diagnostics.toFormattedLines().none { "Private" in it })
        assertTrue("Private" !in trace.snapshot().export())
        val other = ref.copy(parameterTypes = listOf(str, str))
        assertThrows(SilverlightExecutionException::class.java) {
            runSingleMethod(code, args = listOf(handle, "PrivateInput"), memberRefs = listOf(other), diagnostics = diagnostics)
        }
        assertEquals("Enum.Parse other signature: unsupported overload", diagnostics.snapshot().last().detail)
    }

    @Test
    fun `guest CIL passes checked unsigned conversion signature to its host`() {
        val resultType = CliTypeTag(CliPrimitiveKind.INT32, "System.Int16")
        val unsigned = CliTypeTag(CliPrimitiveKind.INT32, "System.UInt32")
        val ref = CliMemberRef(1, "System.Convert", "ToInt16", false, false, true, resultType, listOf(unsigned))
        val code = byteArrayOf(0x02, 0x28, 1, 0, 0, 0x0a, 0x2a)
        assertEquals(32767, runSingleMethod(code, args = listOf(32767), memberRefs = listOf(ref)))
        val fault = assertThrows(SilverlightExecutionException::class.java) {
            runSingleMethod(code, args = listOf(-1), memberRefs = listOf(ref))
        }
        assertEquals("System.OverflowException", (fault.guestException as ManagedObject).typeFullName)
    }

    private fun assertOverflow(opcode: Int, input: Any?) {
        // ldarg.0 (0x02), <opcode>, ret (0x2a)
        val code = byteArrayOf(0x02, opcode.toByte(), 0x2a)
        try {
            runSingleMethod(code, args = listOf(input))
            fail("Expected System.OverflowException for opcode 0x${opcode.toString(16)} with input=$input")
        } catch (ex: SilverlightExecutionException) {
            val guest = ex.guestException as? ManagedObject
            assertEquals("System.OverflowException", guest?.typeFullName)
        }
    }

    @Test
    fun `signed conv_ovf opcodes enforce exact bounds and throw OverflowException`() {
        // Valid boundary checks
        assertEquals(-128, runSingleMethod(byteArrayOf(0x02, 0xb3.toByte(), 0x2a), args = listOf(-128))) // conv.ovf.i1
        assertEquals(255, runSingleMethod(byteArrayOf(0x02, 0xb4.toByte(), 0x2a), args = listOf(255))) // conv.ovf.u1
        assertEquals(32767, runSingleMethod(byteArrayOf(0x02, 0xb5.toByte(), 0x2a), args = listOf(32767))) // conv.ovf.i2
        assertEquals(65535, runSingleMethod(byteArrayOf(0x02, 0xb6.toByte(), 0x2a), args = listOf(65535))) // conv.ovf.u2
        assertEquals(Int.MAX_VALUE, runSingleMethod(byteArrayOf(0x02, 0xb7.toByte(), 0x2a), args = listOf(Int.MAX_VALUE.toLong()))) // conv.ovf.i4

        // Out-of-range checks
        assertOverflow(0xb3, 128) // conv.ovf.i1
        assertOverflow(0xb3, -129) // conv.ovf.i1
        assertOverflow(0xb4, -1) // conv.ovf.u1
        assertOverflow(0xb4, 256) // conv.ovf.u1
        assertOverflow(0xb5, 32768) // conv.ovf.i2
        assertOverflow(0xb6, -1) // conv.ovf.u2
        assertOverflow(0xb6, 65536) // conv.ovf.u2
        assertOverflow(0xb7, Int.MAX_VALUE.toLong() + 1L) // conv.ovf.i4
        assertOverflow(0xb8, -1L) // conv.ovf.u4
        assertOverflow(0xb8, 0x1_0000_0000L) // conv.ovf.u4
        assertOverflow(0xb9, Double.NaN) // conv.ovf.i8 from NaN
        assertOverflow(0xb9, Double.POSITIVE_INFINITY) // conv.ovf.i8 from Inf
        assertOverflow(0xba, -1L) // conv.ovf.u8 from negative
        assertOverflow(0xd4, Int.MAX_VALUE.toLong() + 5L) // conv.ovf.i
        assertOverflow(0xd5, -1L) // conv.ovf.u
    }

    @Test
    fun `unsigned source conv_ovf_un opcodes reject negative bit patterns when exceeding signed target`() {
        // -1 as unsigned UInt32 is 0xFFFFFFFF -> exceeds Byte.MAX_VALUE (127), Short.MAX_VALUE, Int.MAX_VALUE
        assertOverflow(0x82, -1) // conv.ovf.i1.un
        assertOverflow(0x83, -1) // conv.ovf.i2.un
        assertOverflow(0x84, -1) // conv.ovf.i4.un
        assertOverflow(0x86, 256) // conv.ovf.u1.un
        assertOverflow(0x87, 65536) // conv.ovf.u2.un
        assertOverflow(0x88, 0x1_0000_0000L) // conv.ovf.u4.un
        assertOverflow(0x85, -1L) // conv.ovf.i8.un (0xFFFFFFFFFFFFFFFF > Long.MAX_VALUE)

        // Valid unsigned conversions
        assertEquals(127, runSingleMethod(byteArrayOf(0x02, 0x82.toByte(), 0x2a), args = listOf(127)))
        assertEquals(255, runSingleMethod(byteArrayOf(0x02, 0x86.toByte(), 0x2a), args = listOf(255)))
    }

    @Test
    fun `checked arithmetic add_ovf sub_ovf mul_ovf throw OverflowException on overflow`() {
        // ldarg.0, ldarg.1, add.ovf (0xd6), ret
        val addOvf = byteArrayOf(0x02, 0x03, 0xd6.toByte(), 0x2a)
        try {
            runSingleMethod(addOvf, args = listOf(Int.MAX_VALUE, 1))
            fail("Expected OverflowException on add.ovf")
        } catch (ex: SilverlightExecutionException) {
            assertEquals("System.OverflowException", (ex.guestException as? ManagedObject)?.typeFullName)
        }

        // sub.ovf.un (0xdb): 0u - 1u underflows!
        val subOvfUn = byteArrayOf(0x02, 0x03, 0xdb.toByte(), 0x2a)
        try {
            runSingleMethod(subOvfUn, args = listOf(0, 1))
            fail("Expected OverflowException on sub.ovf.un")
        } catch (ex: SilverlightExecutionException) {
            assertEquals("System.OverflowException", (ex.guestException as? ManagedObject)?.typeFullName)
        }

        // add.ovf.un (0xd7): 0xFFFFFFFFu + 1u overflows!
        val addOvfUn = byteArrayOf(0x02, 0x03, 0xd7.toByte(), 0x2a)
        try {
            runSingleMethod(addOvfUn, args = listOf(-1, 1))
            fail("Expected OverflowException on add.ovf.un")
        } catch (ex: SilverlightExecutionException) {
            assertEquals("System.OverflowException", (ex.guestException as? ManagedObject)?.typeFullName)
        }
    }

    @Test
    fun `nested try finally chains multiple finally blocks on leave`() {
        // local 0 = accumulator
        // IL_00: ldc.i4.1 (0x17)
        // IL_01: stloc.0  (0x0a)
        // IL_02: leave.s +14 -> IL_12 (0xde, 0x0e)
        // -- inner finally [IL_04..IL_0b): loc0 += 10
        // IL_04: ldloc.0  (0x06)
        // IL_05: ldc.i4.s 10 (0x1f, 0x0a)
        // IL_07: add      (0x58)
        // IL_08: stloc.0  (0x0a)
        // IL_09: endfinally (0xdc)
        // -- outer finally [IL_0a..IL_10): loc0 += 100
        // IL_0a: ldloc.0  (0x06)
        // IL_0b: ldc.i4.s 100 (0x1f, 0x64)
        // IL_0d: add      (0x58)
        // IL_0e: stloc.0  (0x0a)
        // IL_0f: endfinally (0xdc)
        // -- target IL_10:
        // IL_10: ldloc.0  (0x06)
        // IL_11: ret      (0x2a)
        val code = byteArrayOf(
            0x17, 0x0a, 0xde.toByte(), 0x0c,
            0x06, 0x1f, 0x0a, 0x58, 0x0a, 0xdc.toByte(),
            0x06, 0x1f, 0x64, 0x58, 0x0a, 0xdc.toByte(),
            0x06, 0x2a,
        )
        val clauses = listOf(
            CilExceptionClause(flags = 2, tryOffset = 0, tryLength = 4, handlerOffset = 4, handlerLength = 6, catchTypeToken = 0),
            CilExceptionClause(flags = 2, tryOffset = 0, tryLength = 10, handlerOffset = 10, handlerLength = 6, catchTypeToken = 0),
        )
        val result = runSingleMethod(code, locals = listOf(CliTypeTag(CliPrimitiveKind.INT32)), clauses = clauses)
        assertEquals(111, result)
    }

    @Test
    fun `filter clause accepts when endfilter pops non-zero and skips when zero`() {
        // arg0 = filter decision (1 = accept, 0 = reject)
        // try [0..3): ldnull, throw
        // filter1 [3..7): pop, ldarg.0, endfilter (0xfe 0x11)
        // handler1 [7..12): pop, ldc.i4.7, stloc.0, leave.s -> 18
        // fallback catch [12..18): pop, ldc.i4.8, stloc.0, leave.s -> 18
        // IL_18: ldloc.0, ret
        val code = byteArrayOf(
            // 0..2: try
            0x14, 0x7a, 0x00,
            // 3..6: filter (pop ex, ldarg.0, endfilter)
            0x26, 0x02, 0xfe.toByte(), 0x11,
            // 7..11: filter handler (pop ex, ldc.i4.7, stloc.0, leave.s +6 -> 18)
            0x26, 0x1d, 0x0a, 0xde.toByte(), 0x06,
            // 12..17: fallback catch (pop ex, ldc.i4.8, stloc.0, leave.s +0 -> 18)
            0x26, 0x1e, 0x0a, 0xde.toByte(), 0x01, 0x00,
            // 18..19: ldloc.0, ret
            0x06, 0x2a,
        )
        val clauses = listOf(
            CilExceptionClause(flags = 1, tryOffset = 0, tryLength = 3, handlerOffset = 7, handlerLength = 5, catchTypeToken = 3),
            CilExceptionClause(flags = 0, tryOffset = 0, tryLength = 3, handlerOffset = 12, handlerLength = 6, catchTypeToken = 0),
        )
        val locals = listOf(CliTypeTag(CliPrimitiveKind.INT32))
        assertEquals(7, runSingleMethod(code, locals = locals, clauses = clauses, args = listOf(1)))
        assertEquals(8, runSingleMethod(code, locals = locals, clauses = clauses, args = listOf(0)))
    }

    @Test
    fun `exception thrown inside finally replaces original exception and is caught by outer catch`() {
        // outer try [0..10):
        //   inner try [0..4): ldc.i4.s 127, ldc.i4.1, add.ovf (no overflow), ldnull, throw
        //   inner finally [4..8): ldarg.0 (replacement exception), throw
        // outer catch [8..13): stloc.0, leave.s -> 13
        // IL_13: ldloc.0, ret
        val replacement = ManagedObject("TestApp.FinallyReplacementException")
        val code = byteArrayOf(
            // 0..3: inner try
            0x14, 0x7a, 0x00, 0x00,
            // 4..7: inner finally throws arg0
            0x02, 0x7a, 0xdc.toByte(), 0x00,
            // 8..12: outer catch stores caught exception into loc0 and leaves to 13
            0x0a, 0xde.toByte(), 0x02, 0x00, 0x00,
            // 13..14: ldloc.0, ret
            0x06, 0x2a,
        )
        val clauses = listOf(
            CilExceptionClause(flags = 2, tryOffset = 0, tryLength = 4, handlerOffset = 4, handlerLength = 4, catchTypeToken = 0),
            CilExceptionClause(flags = 0, tryOffset = 0, tryLength = 8, handlerOffset = 8, handlerLength = 5, catchTypeToken = 0),
        )
        val caught = runSingleMethod(
            code = code,
            locals = listOf(CliTypeTag(CliPrimitiveKind.OBJECT)),
            clauses = clauses,
            args = listOf(replacement),
        )
        assertTrue(caught === replacement)
    }
}
