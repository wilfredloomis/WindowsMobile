package org.lumiax.runtimes.winrt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.emulator.memory.PagedGuestMemory
import org.lumiax.packages.manifest.AppxInProcessServerParser
import org.lumiax.runtime.DefaultLumiaVirtualOs
import org.lumiax.runtime.DiagnosticCategory
import org.lumiax.runtimes.native.NativeDependencyService
import org.lumiax.runtimes.native.NativeProcess
import org.lumiax.runtimes.winrt.abi.BaseWinRtObject
import org.lumiax.runtimes.winrt.abi.TrustLevel
import org.lumiax.runtimes.winrt.abi.WinRtException
import org.lumiax.runtimes.winrt.abi.WinRtGuid
import org.lumiax.runtimes.winrt.abi.WinRtHResult
import org.lumiax.runtimes.winrt.abi.WinRtHStringTable
import org.lumiax.runtimes.winrt.activation.ManagedWinRtActivationFactory
import org.lumiax.runtimes.winrt.activation.ManagedWinRtObject
import org.lumiax.runtimes.winrt.activation.NativeWinRtObjectProxy
import org.lumiax.runtimes.winrt.activation.WinRtComponentActivator
import org.lumiax.runtimes.winrt.metadata.WinMdActivationAttribute
import org.lumiax.runtimes.winrt.metadata.WinMdCatalog
import org.lumiax.runtimes.winrt.metadata.WinMdReader
import org.lumiax.runtimes.winrt.metadata.WinMdTypeKind
import org.lumiax.runtimes.winrt.projection.WinRtDelegate
import org.lumiax.runtimes.winrt.projection.WinRtEventSource
import org.lumiax.runtimes.winrt.projection.WinRtMap
import org.lumiax.runtimes.winrt.projection.WinRtParameterizedType
import org.lumiax.runtimes.winrt.projection.WinRtVector
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Independent automated test suite for Phase 2 — WinRT Metadata and ABI.
 */
class Phase2WinRtMetadataAndAbiTest {

    @Test
    fun `parses genuine WinMD metadata resolving runtime classes interfaces delegates structs enums and attributes`() {
        val widgetIid = WinRtGuid.parse("12345678-1234-5678-9abc-def012345678")
        val winmdBytes = buildSyntheticWinMd(widgetIid)

        val catalog = WinMdCatalog()
        val md = catalog.addWinMd(winmdBytes)

        assertEquals("Demo.winmd", md.moduleName)
        assertEquals("Demo", md.assemblyName)

        val iface = catalog.findType("Demo.IWidget")
        assertNotNull(iface)
        assertEquals(WinMdTypeKind.INTERFACE, iface!!.kind)
        assertEquals(widgetIid, iface.guid)
        assertEquals("Demo.Widget", iface.exclusiveTo)
        assertEquals(iface, catalog.findByGuid(widgetIid))

        val cls = catalog.findType("Demo.Widget")
        assertNotNull(cls)
        assertEquals(WinMdTypeKind.RUNTIME_CLASS, cls!!.kind)
        assertTrue(cls.isWindowsRuntime)
        assertEquals("Demo.IWidget", cls.defaultInterfaceName)
        assertTrue(cls.interfaces.any { it.interfaceName == "Demo.IWidget" && it.isDefault })
        assertTrue(
            cls.activationAttributes.any {
                it.kind == WinMdActivationAttribute.Kind.DIRECT_ACTIVATABLE && it.version == 0x06030000L
            },
        )
        assertTrue(
            cls.activationAttributes.any {
                it.kind == WinMdActivationAttribute.Kind.STATIC_FACTORY &&
                    it.factoryInterfaceName == "Demo.IWidgetStatics"
            },
        )

        val del = catalog.findType("Demo.WidgetHandler")
        assertNotNull(del)
        assertEquals(WinMdTypeKind.DELEGATE, del!!.kind)

        val st = catalog.findType("Demo.WidgetPoint")
        assertNotNull(st)
        assertEquals(WinMdTypeKind.STRUCT, st!!.kind)

        val en = catalog.findType("Demo.WidgetState")
        assertNotNull(en)
        assertEquals(WinMdTypeKind.ENUM, en!!.kind)
        assertEquals(0, en.fields.first { it.name == "Idle" }.constantValue)
        assertEquals(1, en.fields.first { it.name == "Active" }.constantValue)
    }

    @Test
    fun `computes WinRT GUID round-trips and RFC 4122 parameterized interface PIIDs`() {
        val mem = PagedGuestMemory()
        val addr = mem.virtualAlloc(PagedGuestMemory.PAGE_SIZE)
        val g = WinRtGuid.parse("af86e2e0-b12d-4c6a-9c5a-d7aa65101e90")
        g.writeToMemory(mem, addr)
        assertEquals(g, WinRtGuid.readFromMemory(mem, addr))
        assertEquals("{af86e2e0-b12d-4c6a-9c5a-d7aa65101e90}", g.toString())

        // Official Microsoft WinRT PIID for IVector<String>
        val ivectorString = WinRtParameterizedType.iVector("String")
        assertEquals("{98b9acc1-4b56-532e-ac73-03d5291cca90}", ivectorString.piid.toString())

        // Distinct element types produce distinct deterministic PIIDs
        val ivectorInt = WinRtParameterizedType.iVector("Int32")
        assertTrue(ivectorString.piid != ivectorInt.piid)
        assertEquals(ivectorInt.piid, WinRtParameterizedType.iVector("Int32").piid)
    }

    @Test
    fun `manages HSTRING UTF-16LE buffers refcounting duplication concatenation and comparison`() {
        val mem = PagedGuestMemory()
        val table = WinRtHStringTable(mem)

        val (hrEmpty, hEmpty) = table.createString("")
        assertEquals(WinRtHResult.S_OK, hrEmpty)
        assertEquals(0, hEmpty)
        assertTrue(table.isEmpty(hEmpty))

        val (hr1, h1) = table.createString("Lumia")
        val (hr2, h2) = table.createString("X")
        assertEquals(WinRtHResult.S_OK, hr1)
        assertEquals(WinRtHResult.S_OK, hr2)
        assertEquals(5, table.getLength(h1))

        val (bufPtr, bufLen) = table.getRawBuffer(h1)
        assertTrue(bufPtr != 0)
        assertEquals(5, bufLen)
        // Verify real UTF-16LE bytes + null terminator in guest memory
        assertEquals('L'.code, mem.readU16(bufPtr))
        assertEquals(0, mem.readU16(bufPtr + 10))

        val (hrDup, hDup) = table.duplicateString(h1)
        assertEquals(WinRtHResult.S_OK, hrDup)
        assertEquals(h1, hDup)
        assertEquals(2, table.refCount(h1))

        val (hrCat, hCat) = table.concatStrings(h1, h2)
        assertEquals(WinRtHResult.S_OK, hrCat)
        assertEquals("LumiaX", table.getString(hCat))
        assertEquals(0, table.compareOrdinal(hCat, hCat))
        assertTrue(table.compareOrdinal(h1, hCat) < 0)

        assertEquals(WinRtHResult.S_OK, table.deleteString(h1))
        assertEquals(1, table.refCount(h1))
        assertEquals(WinRtHResult.S_OK, table.deleteString(hDup))
        assertEquals(0, table.refCount(h1))
        assertEquals(WinRtHResult.S_OK, table.deleteString(h2))
        assertEquals(WinRtHResult.S_OK, table.deleteString(hCat))
    }

    @Test
    fun `implements IUnknown IInspectable refcounting QueryInterface and HRESULT translation`() {
        assertEquals(WinRtHResult.E_BOUNDS, WinRtHResult.fromThrowable(IndexOutOfBoundsException()))
        assertEquals(WinRtHResult.E_INVALIDARG, WinRtHResult.fromThrowable(IllegalArgumentException()))
        assertEquals(WinRtHResult.E_NOTIMPL, WinRtHResult.fromThrowable(UnsupportedOperationException()))
        val ex = WinRtHResult.toException(WinRtHResult.REGDB_E_CLASSNOTREG)
        assertEquals(WinRtHResult.REGDB_E_CLASSNOTREG, ex.hresult)

        val customIid = WinRtGuid.parse("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
        var released = false
        val obj = object : BaseWinRtObject("Demo.CustomObject", TrustLevel.PARTIAL_TRUST) {
            init {
                registerInterface(customIid, this)
            }
            override fun onFinalRelease() {
                released = true
            }
        }

        assertEquals(1, obj.refCount)
        assertEquals("Demo.CustomObject", obj.getRuntimeClassName())
        assertEquals(TrustLevel.PARTIAL_TRUST, obj.getTrustLevel())
        assertEquals(listOf(customIid), obj.getIids())

        val (hrOk, iface) = obj.queryInterface(customIid)
        assertEquals(WinRtHResult.S_OK, hrOk)
        assertEquals(obj, iface)
        assertEquals(2, obj.refCount)

        val (hrMiss, miss) = obj.queryInterface(WinRtGuid.parse("11111111-1111-1111-1111-111111111111"))
        assertEquals(WinRtHResult.E_NOINTERFACE, hrMiss)
        assertNull(miss)

        assertEquals(1, obj.release())
        assertFalse(released)
        assertEquals(0, obj.release())
        assertTrue(released)
    }

    @Test
    fun `projects WinRT IVector IMap IIterator and TypedEventHandler delegates with PIID support`() {
        val vec = WinRtVector<String>("String", listOf("alpha", "beta"))
        vec.append("gamma")
        vec.insertAt(1, "inserted")
        assertEquals(4, vec.size)
        assertEquals("inserted", vec.getAt(1))
        assertEquals(true to 2, vec.indexOf("beta"))
        vec.removeAt(1)
        assertEquals(3, vec.size)

        val (hrVec, vecIface) = vec.queryInterface(WinRtParameterizedType.iVector("String").piid)
        assertEquals(WinRtHResult.S_OK, hrVec)
        assertNotNull(vecIface)
        vec.release()

        val it = vec.first()
        val seen = ArrayList<String>()
        while (it.hasCurrent) {
            seen += it.current
            it.moveNext()
        }
        assertEquals(listOf("alpha", "beta", "gamma"), seen)

        val boundsEx = assertThrows(WinRtException::class.java) { vec.getAt(99) }
        assertEquals(WinRtHResult.E_BOUNDS, boundsEx.hresult)

        val map = WinRtMap<String, Int>("String", "Int32")
        assertFalse(map.insert("a", 1))
        assertTrue(map.insert("a", 2))
        assertEquals(2, map.lookup("a"))
        assertTrue(map.hasKey("a"))
        val (hrMap, _) = map.queryInterface(WinRtParameterizedType.iMap("String", "Int32").piid)
        assertEquals(WinRtHResult.S_OK, hrMap)
        map.release()

        // Delegate & EventSource
        val handlerPiid = WinRtParameterizedType.typedEventHandler("Object", "String").piid
        val received = ArrayList<String>()
        val delegate = WinRtDelegate<Unit>(handlerPiid) { args ->
            received += "${args[0]}:${args[1]}"
        }
        val source = WinRtEventSource<String, String>()
        val token = source.add(delegate)
        assertEquals(2, delegate.refCount)
        source.raise("Sender", "Payload")
        assertEquals(listOf("Sender:Payload"), received)
        assertTrue(source.remove(token))
        assertEquals(1, delegate.refCount)
        source.raise("Sender", "Ignored")
        assertEquals(1, received.size)
    }

    @Test
    fun `parses AppxManifest InProcessServer DLLServer registrations`() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <Package xmlns="http://schemas.microsoft.com/appx/2010/manifest">
              <Identity Name="Demo.App" Publisher="CN=Demo" Version="1.0.0.0" ProcessorArchitecture="arm" />
              <Extensions>
                <Extension Category="windows.activatableClass.inProcessServer">
                  <InProcessServer>
                    <Path>DemoNativeWinRt.dll</Path>
                    <ActivatableClass ActivatableClassId="Demo.NativeWidget" ThreadingModel="both" />
                    <ActivatableClass ActivatableClassId="Demo.NativeAudio" ThreadingModel="MTA" />
                  </InProcessServer>
                </Extension>
              </Extensions>
            </Package>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val servers = AppxInProcessServerParser.parse(xml)
        assertEquals(1, servers.size)
        assertEquals("DemoNativeWinRt.dll", servers[0].dllPath)
        assertEquals(2, servers[0].activatableClasses.size)
        assertEquals("Demo.NativeWidget", servers[0].activatableClasses[0].activatableClassId)
        assertEquals("both", servers[0].activatableClasses[0].threadingModel)
        assertEquals("MTA", servers[0].activatableClasses[1].threadingModel)
    }

    @Test
    fun `activates managed and native InProcessServer WinRT components via DllGetActivationFactory`() {
        val os = DefaultLumiaVirtualOs()
        val process = NativeProcess(virtualOs = os)

        // Build a guest ARM DLL exporting DllGetActivationFactory that returns a real COM IActivationFactory*
        // whose ActivateInstance returns an IInspectable* with GetTrustLevel() == PARTIAL_TRUST (1).
        val nativeDllBytes = buildNativeWinRtServerArmDll(imageBase = 0x00520000)
        val depService = NativeDependencyService(process) { name ->
            if (name.lowercase().startsWith("demonativewinrt")) nativeDllBytes else null
        }

        val activator = WinRtComponentActivator(
            virtualOs = os,
            nativeDependencyService = depService,
        )

        // Register via AppxManifest InProcessServer XML
        val manifestXml = """
            <Package xmlns="http://schemas.microsoft.com/appx/2010/manifest">
              <Extensions>
                <Extension Category="windows.activatableClass.inProcessServer">
                  <InProcessServer>
                    <Path>DemoNativeWinRt.dll</Path>
                    <ActivatableClass ActivatableClassId="Demo.NativeWidget" ThreadingModel="both" />
                  </InProcessServer>
                </Extension>
              </Extensions>
            </Package>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)
        activator.registerInProcessServers(AppxInProcessServerParser.parse(manifestXml))

        // 1. Native component activation via DllGetActivationFactory -> IActivationFactory::ActivateInstance
        val (nativeHr, nativeObj) = activator.activateInstance("Demo.NativeWidget")
        assertEquals(WinRtHResult.S_OK, nativeHr)
        assertNotNull(nativeObj)
        assertTrue(nativeObj is NativeWinRtObjectProxy)
        assertEquals(TrustLevel.PARTIAL_TRUST, nativeObj!!.getTrustLevel())

        // 2. Managed component activation via WinRtActivationRegistry
        val (managedHr, managedObj) = activator.activateInstance("Windows.Storage.ApplicationData")
        assertEquals(WinRtHResult.S_OK, managedHr)
        assertTrue(managedObj is ManagedWinRtObject)
        assertEquals("Windows.Storage.ApplicationData", managedObj!!.getRuntimeClassName())

        // 3. Explicit managed IActivationFactory
        activator.registerManagedFactory(
            "Demo.ManagedWidget",
            ManagedWinRtActivationFactory("Demo.ManagedWidget") { BaseWinRtObject("Demo.ManagedWidget") },
        )
        val (customHr, customObj) = activator.activateInstance("Demo.ManagedWidget")
        assertEquals(WinRtHResult.S_OK, customHr)
        assertEquals("Demo.ManagedWidget", customObj!!.getRuntimeClassName())

        // 4. Unregistered class fails honestly with REGDB_E_CLASSNOTREG + diagnostic
        val (missHr, missObj) = activator.activateInstance("Demo.DoesNotExist")
        assertEquals(WinRtHResult.REGDB_E_CLASSNOTREG, missHr)
        assertNull(missObj)
        assertTrue(
            os.diagnostics.snapshot().any {
                it.category == DiagnosticCategory.UNSUPPORTED_OS_SERVICE && it.symbol == "Demo.DoesNotExist"
            },
        )
    }

    // -------------------------------------------------------------------------
    // Helper 1: Builds a genuine ARM PE32 DLL implementing DllGetActivationFactory
    // and a 7-slot COM IActivationFactory / IInspectable vtable in guest memory.
    // -------------------------------------------------------------------------

    private fun buildNativeWinRtServerArmDll(imageBase: Int): ByteArray {
        val secFileOff = 0x400
        val secRva = 0x1000
        val secSize = 0x1000
        val buf = ByteBuffer.allocate(secFileOff + secSize).order(ByteOrder.LITTLE_ENDIAN)

        buf.put(0, 'M'.code.toByte())
        buf.put(1, 'Z'.code.toByte())
        buf.putInt(0x3C, 0x40)
        buf.putInt(0x40, 0x00004550)
        buf.putShort(0x44, 0x01C4.toShort()) // ARMNT
        buf.putShort(0x46, 1)
        buf.putShort(0x54, 0xE0)
        buf.putShort(0x56, 0x2102.toShort())

        val opt = 0x58
        buf.putShort(opt, 0x10B.toShort())
        buf.putInt(opt + 16, 0) // no DllMain needed
        buf.putInt(opt + 28, imageBase)
        buf.putInt(opt + 32, 0x1000)
        buf.putInt(opt + 36, 0x200)
        buf.putInt(opt + 56, 0x2000)
        buf.putInt(opt + 60, secFileOff)
        buf.putInt(opt + 92, 16)

        val sec = 0x138
        ".text".toByteArray(Charsets.US_ASCII).forEachIndexed { i, b -> buf.put(sec + i, b) }
        buf.putInt(sec + 8, secSize)
        buf.putInt(sec + 12, secRva)
        buf.putInt(sec + 16, secSize)
        buf.putInt(sec + 20, secFileOff)
        buf.putInt(sec + 36, 0xE0000020.toInt())

        fun encodeMov(isTop: Boolean, rd: Int, imm16: Int): Int {
            val base = if (isTop) 0xE3400000.toInt() else 0xE3000000.toInt()
            return base or (((imm16 ushr 12) and 0xF) shl 16) or ((rd and 0xF) shl 12) or (imm16 and 0xFFF)
        }

        // Fixed RVAs inside .text:
        // 0x1000: DllGetActivationFactory(r0=hstr, r1=outFactoryPtr) -> *r1 = factoryObjAddr ; return S_OK (0)
        // 0x1020: AddRef / Release -> return 1
        // 0x1030: GetTrustLevel(r0=this, r1=outLevel) -> *r1 = 1 (PARTIAL_TRUST) ; return S_OK
        // 0x1050: ActivateInstance(r0=this, r1=outInstancePtr) -> *r1 = instanceObjAddr ; return S_OK
        // 0x1100: factoryObj (1 word: vtablePtr = imageBase + 0x1120)
        // 0x1110: instanceObj (1 word: vtablePtr = imageBase + 0x1120)
        // 0x1120: vtable[7]: [QI=0, AddRef=0x1020, Release=0x1020, GetIids=0, GetRuntimeClassName=0, GetTrustLevel=0x1030, ActivateInstance=0x1050]
        val factoryObjVa = imageBase + 0x1100
        val instanceObjVa = imageBase + 0x1110
        val vtableVa = imageBase + 0x1120

        fun putCode(rvaOffset: Int, words: IntArray) {
            for (i in words.indices) buf.putInt(secFileOff + rvaOffset + i * 4, words[i])
        }

        putCode(
            0x00,
            intArrayOf(
                encodeMov(false, 2, factoryObjVa and 0xFFFF),
                encodeMov(true, 2, (factoryObjVa ushr 16) and 0xFFFF),
                0xE5812000.toInt(), // STR r2, [r1]
                0xE3A00000.toInt(), // MOV r0, #0 (S_OK)
                0xE12FFF1E.toInt(), // BX lr
            ),
        )
        putCode(
            0x20,
            intArrayOf(
                0xE3A00001.toInt(), // MOV r0, #1
                0xE12FFF1E.toInt(), // BX lr
            ),
        )
        putCode(
            0x30,
            intArrayOf(
                0xE3A02001.toInt(), // MOV r2, #1 (PARTIAL_TRUST)
                0xE5812000.toInt(), // STR r2, [r1]
                0xE3A00000.toInt(), // MOV r0, #0 (S_OK)
                0xE12FFF1E.toInt(), // BX lr
            ),
        )
        putCode(
            0x50,
            intArrayOf(
                encodeMov(false, 2, instanceObjVa and 0xFFFF),
                encodeMov(true, 2, (instanceObjVa ushr 16) and 0xFFFF),
                0xE5812000.toInt(), // STR r2, [r1]
                0xE3A00000.toInt(), // MOV r0, #0 (S_OK)
                0xE12FFF1E.toInt(), // BX lr
            ),
        )

        buf.putInt(secFileOff + 0x100, vtableVa)
        buf.putInt(secFileOff + 0x110, vtableVa)
        buf.putInt(secFileOff + 0x120 + 0, 0)
        buf.putInt(secFileOff + 0x120 + 4, imageBase + 0x1020)
        buf.putInt(secFileOff + 0x120 + 8, imageBase + 0x1020)
        buf.putInt(secFileOff + 0x120 + 12, 0)
        buf.putInt(secFileOff + 0x120 + 16, 0)
        buf.putInt(secFileOff + 0x120 + 20, imageBase + 0x1030)
        buf.putInt(secFileOff + 0x120 + 24, imageBase + 0x1050)

        // Export directory at RVA 0x1200 exporting DllGetActivationFactory -> RVA 0x1000
        val exp = secFileOff + 0x200
        buf.putInt(exp + 12, 0x1230)
        buf.putInt(exp + 16, 1)
        buf.putInt(exp + 20, 1)
        buf.putInt(exp + 24, 1)
        buf.putInt(exp + 28, 0x1240)
        buf.putInt(exp + 32, 0x1250)
        buf.putInt(exp + 36, 0x1260)
        "DemoNativeWinRt.dll\u0000".toByteArray(Charsets.US_ASCII).forEachIndexed { i, b -> buf.put(secFileOff + 0x230 + i, b) }
        buf.putInt(secFileOff + 0x240, 0x1000)
        buf.putInt(secFileOff + 0x250, 0x1270)
        buf.putShort(secFileOff + 0x260, 0)
        "DllGetActivationFactory\u0000".toByteArray(Charsets.US_ASCII).forEachIndexed { i, b -> buf.put(secFileOff + 0x270 + i, b) }

        buf.putInt(opt + 96 + 0, 0x1200)
        buf.putInt(opt + 96 + 4, 0x100)

        return buf.array()
    }

    // -------------------------------------------------------------------------
    // Helper 2: Builds a valid ECMA-335 PE32 .winmd binary with real BSJB
    // metadata streams (#~, #Strings, #Blob) to test WinMdReader end-to-end.
    // -------------------------------------------------------------------------

    private fun buildSyntheticWinMd(widgetIid: WinRtGuid): ByteArray {
        val stringsOut = ByteArrayOutputStream().apply { write(0) }
        fun addString(s: String): Int {
            val idx = stringsOut.size()
            stringsOut.write(s.toByteArray(StandardCharsets.UTF_8))
            stringsOut.write(0)
            return idx
        }

        val blobsOut = ByteArrayOutputStream().apply { write(0) }
        fun addBlob(data: ByteArray): Int {
            val idx = blobsOut.size()
            require(data.size < 128)
            blobsOut.write(data.size)
            blobsOut.write(data)
            return idx
        }

        fun makeSerStringAttr(str: String): ByteArray {
            val b = str.toByteArray(StandardCharsets.UTF_8)
            val out = ByteArrayOutputStream()
            out.write(1); out.write(0) // prolog
            out.write(b.size)
            out.write(b)
            out.write(0); out.write(0) // numNamed
            return out.toByteArray()
        }

        fun makeDirectActivatableAttr(ver: Int): ByteArray = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(1).putInt(ver).putShort(0).array()

        fun makeStaticAttr(iface: String, ver: Int): ByteArray {
            val b = iface.toByteArray(StandardCharsets.UTF_8)
            val bb = ByteBuffer.allocate(2 + 1 + b.size + 4 + 2).order(ByteOrder.LITTLE_ENDIAN)
            bb.putShort(1).put(b.size.toByte()).put(b).putInt(ver).putShort(0)
            return bb.array()
        }

        fun makeGuidAttr(g: WinRtGuid): ByteArray {
            val bb = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
            bb.putShort(1).put(g.toLittleEndianBytes()).putShort(0)
            return bb.array()
        }

        // Strings
        val sModule = addString("Demo.winmd")
        val sAsm = addString("Demo")
        val sModType = addString("<Module>")
        val sDemoNs = addString("Demo")
        val sSysNs = addString("System")
        val sMetaNs = addString("Windows.Foundation.Metadata")
        val sObject = addString("Object")
        val sValueType = addString("ValueType")
        val sEnum = addString("Enum")
        val sMulticastDelegate = addString("MulticastDelegate")
        val sGuidAttr = addString("GuidAttribute")
        val sExclusiveAttr = addString("ExclusiveToAttribute")
        val sActivatableAttr = addString("ActivatableAttribute")
        val sStaticAttr = addString("StaticAttribute")
        val sDefaultAttr = addString("DefaultAttribute")
        val sCtor = addString(".ctor")
        val sIWidget = addString("IWidget")
        val sWidget = addString("Widget")
        val sWidgetHandler = addString("WidgetHandler")
        val sWidgetPoint = addString("WidgetPoint")
        val sWidgetState = addString("WidgetState")
        val sIdle = addString("Idle")
        val sActive = addString("Active")

        // Blobs
        val bGuid = addBlob(makeGuidAttr(widgetIid))
        val bExclusive = addBlob(makeSerStringAttr("Demo.Widget"))
        val bActivatable = addBlob(makeDirectActivatableAttr(0x06030000))
        val bStatic = addBlob(makeStaticAttr("Demo.IWidgetStatics", 0x06030000))
        val bDefault = addBlob(byteArrayOf(1, 0, 0, 0))
        val bZero = addBlob(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0).array())
        val bOne = addBlob(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(1).array())

        // Tables present: Module(0), TypeRef(1), TypeDef(2), Field(4), InterfaceImpl(9), MemberRef(10), Constant(11), CustomAttribute(12), Assembly(32)
        val validMask = (1L shl 0) or (1L shl 1) or (1L shl 2) or (1L shl 4) or
            (1L shl 9) or (1L shl 10) or (1L shl 11) or (1L shl 12) or (1L shl 32)

        val tBuf = ByteArrayOutputStream()
        fun putU16(v: Int) { tBuf.write(v and 0xFF); tBuf.write((v ushr 8) and 0xFF) }
        fun putU32(v: Int) {
            tBuf.write(v and 0xFF); tBuf.write((v ushr 8) and 0xFF)
            tBuf.write((v ushr 16) and 0xFF); tBuf.write((v ushr 24) and 0xFF)
        }
        fun putU64(v: Long) { putU32(v.toInt()); putU32((v ushr 32).toInt()) }

        // #~ header (24 bytes)
        putU32(0) // reserved
        tBuf.write(2); tBuf.write(0) // major/minor
        tBuf.write(0) // heapSizes = 0 (all 2-byte indices)
        tBuf.write(1) // reserved
        putU64(validMask)
        putU64(0L) // sorted

        // Row counts: Module=1, TypeRef=9, TypeDef=6, Field=2, InterfaceImpl=1, MemberRef=5, Constant=2, CustomAttribute=5, Assembly=1
        for (c in intArrayOf(1, 9, 6, 2, 1, 5, 2, 5, 1)) putU32(c)

        // 0x00 Module (1 row: gen=2, name=2, mvid=2, enc=2, encBase=2)
        putU16(0); putU16(sModule); putU16(0); putU16(0); putU16(0)

        // 0x01 TypeRef (9 rows: scope=2, name=2, ns=2)
        val typeRefs = listOf(
            sObject to sSysNs,           // 1
            sValueType to sSysNs,        // 2
            sEnum to sSysNs,             // 3
            sMulticastDelegate to sSysNs,// 4
            sGuidAttr to sMetaNs,        // 5
            sExclusiveAttr to sMetaNs,   // 6
            sActivatableAttr to sMetaNs, // 7
            sStaticAttr to sMetaNs,      // 8
            sDefaultAttr to sMetaNs,     // 9
        )
        for ((n, ns) in typeRefs) { putU16(0); putU16(n); putU16(ns) }

        // TypeDefOrRef coded helper: tag 0 = TypeDef, tag 1 = TypeRef
        fun tdRef(idx: Int) = (idx shl 2) or 0
        fun trRef(idx: Int) = (idx shl 2) or 1

        // 0x02 TypeDef (6 rows: flags=4, name=2, ns=2, extends=2, fieldList=2, methodList=2)
        // 1: <Module>
        putU32(0); putU16(sModType); putU16(0); putU16(0); putU16(1); putU16(1)
        // 2: Demo.IWidget (Interface | Public | WindowsRuntime)
        putU32(0x00004021); putU16(sIWidget); putU16(sDemoNs); putU16(0); putU16(1); putU16(1)
        // 3: Demo.Widget (Public | Sealed | WindowsRuntime) extends System.Object
        putU32(0x00004101); putU16(sWidget); putU16(sDemoNs); putU16(trRef(1)); putU16(1); putU16(1)
        // 4: Demo.WidgetHandler extends System.MulticastDelegate
        putU32(0x00004101); putU16(sWidgetHandler); putU16(sDemoNs); putU16(trRef(4)); putU16(1); putU16(1)
        // 5: Demo.WidgetPoint extends System.ValueType
        putU32(0x00004101); putU16(sWidgetPoint); putU16(sDemoNs); putU16(trRef(2)); putU16(1); putU16(1)
        // 6: Demo.WidgetState extends System.Enum (owns Fields 1..2)
        putU32(0x00004101); putU16(sWidgetState); putU16(sDemoNs); putU16(trRef(3)); putU16(1); putU16(1)

        // 0x04 Field (2 rows: flags=2, name=2, sig=2)
        putU16(0x8056); putU16(sIdle); putU16(0)   // Field 1
        putU16(0x8056); putU16(sActive); putU16(0) // Field 2

        // 0x09 InterfaceImpl (1 row: class=TypeDef 3 Demo.Widget, interface=TypeDef 2 Demo.IWidget)
        putU16(3); putU16(tdRef(2))

        // 0x0A MemberRef (5 rows: class=MemberRefParent(TypeRef=tag 1), name=.ctor, sig=0)
        for (trIdx in 5..9) {
            putU16((trIdx shl 3) or 1)
            putU16(sCtor)
            putU16(0)
        }

        // 0x0B Constant (2 rows: type=1, pad=1, parent=HasConstant(Field=tag 0), value=2)
        tBuf.write(0x08); tBuf.write(0); putU16((1 shl 2) or 0); putU16(bZero)
        tBuf.write(0x08); tBuf.write(0); putU16((2 shl 2) or 0); putU16(bOne)

        // 0x0C CustomAttribute (5 rows: parent=HasCustomAttribute, type=CustomAttributeType(MemberRef=tag 3), value=2)
        fun hasAttrTypeDef(tdIdx: Int) = (tdIdx shl 5) or 3
        fun hasAttrIfaceImpl(iiIdx: Int) = (iiIdx shl 5) or 5
        fun attrTypeMemberRef(mrIdx: Int) = (mrIdx shl 3) or 3
        putU16(hasAttrTypeDef(2)); putU16(attrTypeMemberRef(1)); putU16(bGuid)        // Guid on IWidget
        putU16(hasAttrTypeDef(2)); putU16(attrTypeMemberRef(2)); putU16(bExclusive)   // ExclusiveTo on IWidget
        putU16(hasAttrTypeDef(3)); putU16(attrTypeMemberRef(3)); putU16(bActivatable) // Activatable on Widget
        putU16(hasAttrTypeDef(3)); putU16(attrTypeMemberRef(4)); putU16(bStatic)      // Static on Widget
        putU16(hasAttrIfaceImpl(1)); putU16(attrTypeMemberRef(5)); putU16(bDefault)   // Default on InterfaceImpl 1

        // 0x20 Assembly (1 row: hashAlg=4, ver=8, flags=4, pubKey=2, name=2, culture=2)
        putU32(0x8004); putU16(1); putU16(0); putU16(0); putU16(0); putU32(0); putU16(0); putU16(sAsm); putU16(0)

        fun pad4(b: ByteArray): ByteArray {
            val rem = b.size % 4
            return if (rem == 0) b else b + ByteArray(4 - rem)
        }
        val tablesBytes = pad4(tBuf.toByteArray())
        val stringsBytes = pad4(stringsOut.toByteArray())
        val blobBytes = pad4(blobsOut.toByteArray())

        // Build BSJB metadata root
        val verBytes = "WindowsRuntime 1.3\u0000\u0000".toByteArray(StandardCharsets.US_ASCII) // 20 bytes (4-byte aligned)
        val mdOut = ByteArrayOutputStream()
        fun md32(v: Int) {
            mdOut.write(v and 0xFF); mdOut.write((v ushr 8) and 0xFF)
            mdOut.write((v ushr 16) and 0xFF); mdOut.write((v ushr 24) and 0xFF)
        }
        fun md16(v: Int) { mdOut.write(v and 0xFF); mdOut.write((v ushr 8) and 0xFF) }

        val headerSize = 16 + verBytes.size + 4 + (8 + 4) + (8 + 12) + (8 + 8)
        val offTables = headerSize
        val offStrings = offTables + tablesBytes.size
        val offBlobs = offStrings + stringsBytes.size

        md32(0x424A5342) // BSJB
        md16(1); md16(1); md32(0)
        md32(verBytes.size)
        mdOut.write(verBytes)
        md16(0); md16(3) // flags=0, 3 streams

        md32(offTables); md32(tablesBytes.size); mdOut.write("#~\u0000\u0000".toByteArray(StandardCharsets.US_ASCII))
        md32(offStrings); md32(stringsBytes.size); mdOut.write("#Strings\u0000\u0000\u0000\u0000".toByteArray(StandardCharsets.US_ASCII))
        md32(offBlobs); md32(blobBytes.size); mdOut.write("#Blob\u0000\u0000\u0000".toByteArray(StandardCharsets.US_ASCII))

        mdOut.write(tablesBytes)
        mdOut.write(stringsBytes)
        mdOut.write(blobBytes)
        val mdBytes = mdOut.toByteArray()

        // Wrap in minimal PE32 with CLR header at RVA 0x2000 and BSJB metadata at RVA 0x2080
        val secFileOff = 0x200
        val totalSize = secFileOff + 0x1000
        val pe = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        pe.put(0, 'M'.code.toByte()); pe.put(1, 'Z'.code.toByte())
        pe.putInt(0x3C, 0x40)
        pe.putInt(0x40, 0x00004550)
        pe.putShort(0x44, 0x014C.toShort()) // I386/AnyCPU WinMD
        pe.putShort(0x46, 1)
        pe.putShort(0x54, 0xE0)
        pe.putShort(0x56, 0x2102.toShort())

        val opt = 0x58
        pe.putShort(opt, 0x10B.toShort())
        pe.putInt(opt + 28, 0x00400000)
        pe.putInt(opt + 32, 0x1000)
        pe.putInt(opt + 36, 0x200)
        pe.putInt(opt + 56, 0x3000)
        pe.putInt(opt + 60, secFileOff)
        pe.putInt(opt + 92, 16)
        // Data Directory 14: CLR Runtime Header at RVA 0x2000, size 72
        pe.putInt(opt + 96 + 14 * 8, 0x2000)
        pe.putInt(opt + 96 + 14 * 8 + 4, 72)

        val sec = 0x138
        ".text".toByteArray(Charsets.US_ASCII).forEachIndexed { i, b -> pe.put(sec + i, b) }
        pe.putInt(sec + 8, 0x1000)
        pe.putInt(sec + 12, 0x2000)
        pe.putInt(sec + 16, 0x1000)
        pe.putInt(sec + 20, secFileOff)
        pe.putInt(sec + 36, 0x60000020)

        // COR20 header at RVA 0x2000 (file offset 0x200)
        pe.putInt(secFileOff + 0, 72)
        pe.putShort(secFileOff + 4, 2)
        pe.putShort(secFileOff + 6, 5)
        pe.putInt(secFileOff + 8, 0x2080) // MetaData RVA
        pe.putInt(secFileOff + 12, mdBytes.size)
        pe.putInt(secFileOff + 16, 1) // COMIMAGE_FLAGS_ILONLY

        // Copy BSJB metadata to RVA 0x2080 (file offset 0x280)
        for (i in mdBytes.indices) pe.put(secFileOff + 0x80 + i, mdBytes[i])

        return pe.array()
    }
}
