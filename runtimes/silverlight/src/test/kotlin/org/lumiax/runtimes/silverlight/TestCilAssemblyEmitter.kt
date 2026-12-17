package org.lumiax.runtimes.silverlight

import org.lumiax.runtimes.silverlight.clr.DotNetResourceReader
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Builds genuine ECMA-335 PE32 + CLI (`BSJB` metadata + `#~` + `#Strings` +
 * `#US` + `#Blob` + `0xBEEFCACE` `.g.resources`) Silverlight test assemblies in
 * memory so JVM unit tests exercise the full PE/CLI loader, CIL interpreter,
 * XAML parser and host interop without proprietary binaries.
 */
internal object TestCilAssemblyEmitter {

    /**
     * Emits a complete `LumiaXCounter.dll` matching `tests/fixtures/wp81-silverlight-counter`,
     * with `LumiaXCounter.Counter.Next(int)` adding [increment] and `LumiaXCounter.MainPage`
     * loading `MainPage.xaml` from embedded `LumiaXCounter.g.resources` via
     * `Application.LoadComponent` + `FindName("CountText")` and updating `CountText.Text`
     * in `AddButton_Click` via `Counter.Next` + `ldflda` + `Int32.ToString(CultureInfo.InvariantCulture)`.
     */
    fun emitLumiaXCounterDll(increment: Int, mainPageXaml: String, failPageConstructor: Boolean = false): ByteArray {
        require(increment in -128..127)
        val strings = StringHeap()
        val blobs = BlobHeap()
        val us = UserStringHeap()

        val modName = strings.add("LumiaXCounter.dll")
        val asmName = strings.add("LumiaXCounter")

        // AssemblyRefs: 1 = mscorlib, 2 = System.Windows, 3 = Microsoft.Phone, 4 = System
        val refMscorlib = strings.add("mscorlib")
        val refSysWin = strings.add("System.Windows")
        val refMsPhone = strings.add("Microsoft.Phone")
        val refSystem = strings.add("System")

        // TypeRefs (1-based):
        // 1: System.Object
        // 2: Microsoft.Phone.Controls.PhoneApplicationPage
        // 3: System.Windows.Controls.TextBlock
        // 4: System.Windows.Application
        // 5: System.Uri
        // 6: System.Windows.FrameworkElement
        // 7: System.Globalization.CultureInfo
        // 8: System.Int32
        // 9: System.Windows.RoutedEventArgs
        data class TRef(val scopeAsmRef: Int, val ns: Int, val name: Int)
        val typeRefs = listOf(
            TRef(1, strings.add("System"), strings.add("Object")),
            TRef(3, strings.add("Microsoft.Phone.Controls"), strings.add("PhoneApplicationPage")),
            TRef(2, strings.add("System.Windows.Controls"), strings.add("TextBlock")),
            TRef(2, strings.add("System.Windows"), strings.add("Application")),
            TRef(4, strings.add("System"), strings.add("Uri")),
            TRef(2, strings.add("System.Windows"), strings.add("FrameworkElement")),
            TRef(1, strings.add("System.Globalization"), strings.add("CultureInfo")),
            TRef(1, strings.add("System"), strings.add("Int32")),
            TRef(2, strings.add("System.Windows"), strings.add("RoutedEventArgs")),
        )
        fun typeRefCoded(idx1: Int) = (idx1 shl 2) or 1 // TypeDefOrRef tag 1 = TypeRef
        fun memberRefParentTypeRef(idx1: Int) = (idx1 shl 3) or 1 // MemberRefParent tag 1 = TypeRef

        // Field signatures
        val sigFieldInt32 = blobs.add(byteArrayOf(0x06, 0x08))
        val sigFieldBool = blobs.add(byteArrayOf(0x06, 0x02))
        val sigFieldTextBlock = blobs.add(byteArrayOf(0x06, 0x12, typeRefCoded(3).toByte()))

        // Method signatures
        // instance void ()
        val sigInstVoid0 = blobs.add(byteArrayOf(0x20, 0x00, 0x01))
        // instance void (string, int32) -> Uri..ctor(string, UriKind)
        val sigUriCtor = blobs.add(byteArrayOf(0x20, 0x02, 0x01, 0x0e, 0x08))
        // static void (object, class System.Uri) -> Application.LoadComponent
        val sigLoadComponent = blobs.add(byteArrayOf(0x00, 0x02, 0x01, 0x1c, 0x12, typeRefCoded(5).toByte()))
        // instance object (string) -> FrameworkElement.FindName
        val sigFindName = blobs.add(byteArrayOf(0x20, 0x01, 0x1c, 0x0e))
        // static class CultureInfo () -> CultureInfo.get_InvariantCulture
        val sigGetInvariant = blobs.add(byteArrayOf(0x00, 0x00, 0x12, typeRefCoded(7).toByte()))
        // instance string (object) -> Int32.ToString(IFormatProvider)
        val sigIntToString = blobs.add(byteArrayOf(0x20, 0x01, 0x0e, 0x1c))
        // instance void (string) -> TextBlock.set_Text
        val sigSetText = blobs.add(byteArrayOf(0x20, 0x01, 0x01, 0x0e))
        // instance void (object, class RoutedEventArgs) -> AddButton_Click
        val sigClickHandler = blobs.add(byteArrayOf(0x20, 0x02, 0x01, 0x1c, 0x12, typeRefCoded(9).toByte()))
        // static int32 (int32) -> Counter.Next
        val sigStaticIntInt = blobs.add(byteArrayOf(0x00, 0x01, 0x08, 0x08))

        // MemberRefs (1-based -> token 0x0A000001 .. 0x0A000007):
        // 1: PhoneApplicationPage::.ctor()
        // 2: Uri::.ctor(string, int32)
        // 3: Application::LoadComponent(object, Uri)
        // 4: FrameworkElement::FindName(string)
        // 5: CultureInfo::get_InvariantCulture()
        // 6: Int32::ToString(IFormatProvider)
        // 7: TextBlock::set_Text(string)
        data class MRef(val parentCoded: Int, val name: Int, val sig: Int)
        val memberRefs = listOf(
            MRef(memberRefParentTypeRef(2), strings.add(".ctor"), sigInstVoid0),
            MRef(memberRefParentTypeRef(5), strings.add(".ctor"), sigUriCtor),
            MRef(memberRefParentTypeRef(4), strings.add("LoadComponent"), sigLoadComponent),
            MRef(memberRefParentTypeRef(6), strings.add("FindName"), sigFindName),
            MRef(memberRefParentTypeRef(7), strings.add("get_InvariantCulture"), sigGetInvariant),
            MRef(memberRefParentTypeRef(8), strings.add("ToString"), sigIntToString),
            MRef(memberRefParentTypeRef(3), strings.add("set_Text"), sigSetText),
        )

        val usCompUri = us.addToken("/LumiaXCounter;component/MainPage.xaml")
        val usCountText = us.addToken("CountText")

        // Fields on MainPage (0x04000001..0x04000003):
        // 1: count (int32)
        // 2: CountText (TextBlock)
        // 3: _contentLoaded (bool)
        val fields = listOf(
            Triple(0x0001, strings.add("count"), sigFieldInt32),
            Triple(0x0003, strings.add("CountText"), sigFieldTextBlock),
            Triple(0x0001, strings.add("_contentLoaded"), sigFieldBool),
        )

        // MethodDefs (0x06000001..0x06000004):
        // 1: MainPage::.ctor()
        // 2: MainPage::InitializeComponent()
        // 3: MainPage::AddButton_Click(object, RoutedEventArgs)
        // 4: Counter::Next(int32)
        val bodyMainPageCtor = cilTinyOrFat {
            u8(0x02) // ldarg.0
            u8(0x28); i32(0x0A000001) // call PhoneApplicationPage::.ctor()
            u8(0x02) // ldarg.0
            u8(0x28); i32(0x06000002) // call MainPage::InitializeComponent()
            if (failPageConstructor) {
                u8(0x14) // ldnull
                u8(0x7a) // throw
            }
            u8(0x2a) // ret
        }

        val bodyInitComp = cilTinyOrFat {
            // if (_contentLoaded) return;
            u8(0x02) // ldarg.0
            u8(0x7b); i32(0x04000003) // ldfld _contentLoaded
            u8(0x2c); u8(0x01) // brfalse.s +1 (skip ret)
            u8(0x2a) // ret
            // _contentLoaded = true;
            u8(0x02) // ldarg.0
            u8(0x17) // ldc.i4.1
            u8(0x7d); i32(0x04000003) // stfld _contentLoaded
            // Application.LoadComponent(this, new Uri("/LumiaXCounter;component/MainPage.xaml", UriKind.Relative=2))
            u8(0x02) // ldarg.0
            u8(0x72); i32(usCompUri) // ldstr "/LumiaXCounter;component/MainPage.xaml"
            u8(0x18) // ldc.i4.2 (UriKind.Relative)
            u8(0x73); i32(0x0A000002) // newobj Uri::.ctor
            u8(0x28); i32(0x0A000003) // call Application::LoadComponent
            // this.CountText = (TextBlock)this.FindName("CountText");
            u8(0x02) // ldarg.0
            u8(0x02) // ldarg.0
            u8(0x72); i32(usCountText) // ldstr "CountText"
            u8(0x28); i32(0x0A000004) // call FrameworkElement::FindName
            u8(0x74); i32(0x01000003) // castclass TextBlock
            u8(0x7d); i32(0x04000002) // stfld CountText
            u8(0x2a) // ret
        }

        val bodyAddClick = cilTinyOrFat {
            // this.count = Counter.Next(this.count);
            u8(0x02) // ldarg.0
            u8(0x02) // ldarg.0
            u8(0x7b); i32(0x04000001) // ldfld count
            u8(0x28); i32(0x06000004) // call Counter::Next
            u8(0x7d); i32(0x04000001) // stfld count
            // this.CountText.set_Text((&this.count).ToString(CultureInfo.InvariantCulture));
            u8(0x02) // ldarg.0
            u8(0x7b); i32(0x04000002) // ldfld CountText
            u8(0x02) // ldarg.0
            u8(0x7c); i32(0x04000001) // ldflda count
            u8(0x28); i32(0x0A000005) // call CultureInfo::get_InvariantCulture
            u8(0x28); i32(0x0A000006) // call Int32::ToString(IFormatProvider)
            u8(0x6f); i32(0x0A000007) // callvirt TextBlock::set_Text
            u8(0x2a) // ret
        }

        val bodyCounterNext = cilTinyOrFat {
            u8(0x02) // ldarg.0
            if (increment in -1..8) {
                u8(0x16 + increment)
            } else {
                u8(0x1f); u8(increment and 0xff)
            }
            u8(0x58) // add
            u8(0x2a) // ret
        }

        val gResourcesPayload = buildDotNetGResources(
            mapOf("mainpage.xaml" to mainPageXaml.toByteArray(StandardCharsets.UTF_8)),
        )
        val gResManifestName = strings.add("LumiaXCounter.g.resources")

        // Layout .text section starting at RVA 0x2000 (file offset 0x400):
        // [0x00..0x48): CLR Header (72 bytes)
        // [0x48..m1): Method bodies (4-byte aligned)
        // [resStart..resEnd): Embedded CLI resources (4-byte len + gResourcesPayload)
        // [metaStart..metaEnd): BSJB Metadata root
        val textSection = ByteArrayOutputStream()
        // Reserve 72 bytes for CLR header (patched at end)
        textSection.write(ByteArray(72))

        fun appendMethod(encodedBody: ByteArray): Int {
            while (textSection.size() % 4 != 0) textSection.write(0)
            val rva = 0x2000 + textSection.size()
            textSection.write(encodedBody)
            return rva
        }

        val rvaM1 = appendMethod(bodyMainPageCtor)
        val rvaM2 = appendMethod(bodyInitComp)
        val rvaM3 = appendMethod(bodyAddClick)
        val rvaM4 = appendMethod(bodyCounterNext)

        while (textSection.size() % 4 != 0) textSection.write(0)
        val resourcesRva = 0x2000 + textSection.size()
        val resBuf = ByteBuffer.allocate(4 + gResourcesPayload.size).order(ByteOrder.LITTLE_ENDIAN)
        resBuf.putInt(gResourcesPayload.size)
        resBuf.put(gResourcesPayload)
        val resourcesDirBytes = resBuf.array()
        textSection.write(resourcesDirBytes)

        // TypeDefs (1-based):
        // 1: <Module>
        // 2: LumiaXCounter.MainPage : PhoneApplicationPage (fields 1..4, methods 1..4)
        // 3: LumiaXCounter.Counter : System.Object (fields 4..4, methods 4..5)
        val nsLumia = strings.add("LumiaXCounter")
        val tdModuleName = strings.add("<Module>")
        val tdMainPageName = strings.add("MainPage")
        val tdCounterName = strings.add("Counter")

        val mNameCtor = strings.add(".ctor")
        val mNameInit = strings.add("InitializeComponent")
        val mNameAddClick = strings.add("AddButton_Click")
        val mNameNext = strings.add("Next")

        val stringsBytes = strings.toBytesAligned()
        val usBytes = us.toBytesAligned()
        val blobsBytes = blobs.toBytesAligned()

        // Build #~ tables stream
        // Present tables: 0x00 Module (1), 0x01 TypeRef (9), 0x02 TypeDef (3), 0x04 Field (3),
        //                 0x06 MethodDef (4), 0x0A MemberRef (7), 0x20 Assembly (1),
        //                 0x23 AssemblyRef (4), 0x28 ManifestResource (1)
        val tablesOut = ByteArrayOutputStream()
        fun putU8(v: Int) = tablesOut.write(v and 0xff)
        fun putU16(v: Int) { tablesOut.write(v and 0xff); tablesOut.write((v ushr 8) and 0xff) }
        fun putI32(v: Int) { putU16(v); putU16(v ushr 16) }
        fun putI64(v: Long) { putI32(v.toInt()); putI32((v ushr 32).toInt()) }

        val validMask = (1L shl 0x00) or (1L shl 0x01) or (1L shl 0x02) or (1L shl 0x04) or
            (1L shl 0x06) or (1L shl 0x0a) or (1L shl 0x20) or (1L shl 0x23) or (1L shl 0x28)
        putI32(0) // Reserved
        putU8(2) // Major
        putU8(0) // Minor
        putU8(0) // HeapSizes (narrow)
        putU8(1)
        putI64(validMask)
        putI64(0L)
        // Row counts in table ID order
        putI32(1) // 00 Module
        putI32(typeRefs.size) // 01 TypeRef
        putI32(3) // 02 TypeDef
        putI32(fields.size) // 04 Field
        putI32(4) // 06 MethodDef
        putI32(memberRefs.size) // 0A MemberRef
        putI32(1) // 20 Assembly
        putI32(4) // 23 AssemblyRef
        putI32(1) // 28 ManifestResource

        // 00 Module: Generation(2), Name(2), Mvid(2), EncId(2), EncBaseId(2)
        putU16(0); putU16(modName); putU16(0); putU16(0); putU16(0)

        // 01 TypeRef: ResolutionScope(2: AssemblyRef tag = 2), Name(2), Namespace(2)
        for (tr in typeRefs) {
            putU16((tr.scopeAsmRef shl 2) or 2)
            putU16(tr.name)
            putU16(tr.ns)
        }

        // 02 TypeDef: Flags(4), Name(2), Namespace(2), Extends(2), FieldList(2), MethodList(2)
        // <Module>
        putI32(0); putU16(tdModuleName); putU16(0); putU16(0); putU16(1); putU16(1)
        // LumiaXCounter.MainPage : PhoneApplicationPage (TypeRef 2)
        putI32(0x00100001); putU16(tdMainPageName); putU16(nsLumia); putU16(typeRefCoded(2)); putU16(1); putU16(1)
        // LumiaXCounter.Counter : System.Object (TypeRef 1)
        putI32(0x00100181); putU16(tdCounterName); putU16(nsLumia); putU16(typeRefCoded(1)); putU16(4); putU16(4)

        // 04 Field: Flags(2), Name(2), Signature(2)
        for ((fl, nm, sg) in fields) {
            putU16(fl); putU16(nm); putU16(sg)
        }

        // 06 MethodDef: RVA(4), ImplFlags(2), Flags(2), Name(2), Signature(2), ParamList(2)
        putI32(rvaM1); putU16(0); putU16(0x1886); putU16(mNameCtor); putU16(sigInstVoid0); putU16(1)
        putI32(rvaM2); putU16(0); putU16(0x0086); putU16(mNameInit); putU16(sigInstVoid0); putU16(1)
        putI32(rvaM3); putU16(0); putU16(0x0081); putU16(mNameAddClick); putU16(sigClickHandler); putU16(1)
        putI32(rvaM4); putU16(0); putU16(0x0096); putU16(mNameNext); putU16(sigStaticIntInt); putU16(1)

        // 0A MemberRef: Class(2), Name(2), Signature(2)
        for (mr in memberRefs) {
            putU16(mr.parentCoded); putU16(mr.name); putU16(mr.sig)
        }

        // 20 Assembly: HashAlgId(4), Ver(8), Flags(4), PublicKey(2), Name(2), Culture(2)
        putI32(0x8004); putU16(1); putU16(0); putU16(0); putU16(0); putI32(0); putU16(0); putU16(asmName); putU16(0)

        // 23 AssemblyRef (4 rows)
        fun putAsmRef(maj: Int, min: Int, bld: Int, nameIdx: Int) {
            putU16(maj); putU16(min); putU16(bld); putU16(0); putI32(0); putU16(0); putU16(nameIdx); putU16(0); putU16(0)
        }
        putAsmRef(2, 0, 5, refMscorlib)
        putAsmRef(2, 0, 5, refSysWin)
        putAsmRef(8, 0, 0, refMsPhone)
        putAsmRef(2, 0, 5, refSystem)

        // 28 ManifestResource: Offset(4), Flags(4), Name(2), Implementation(2: 0 = embedded)
        putI32(0); putI32(0x0001); putU16(gResManifestName); putU16(0)

        while (tablesOut.size() % 4 != 0) tablesOut.write(0)
        val tablesBytes = tablesOut.toByteArray()

        // Metadata root (BSJB) with 4 streams: #~ (12B hdr), #Strings (20B hdr), #US (12B hdr), #Blob (16B hdr)
        // Header size = 16 + 12 ("v4.0.30319\0\0") + 4 + (12 + 20 + 12 + 16) = 92 bytes
        val metaHeaderSize = 92
        val offTables = metaHeaderSize
        val offStrings = offTables + tablesBytes.size
        val offUs = offStrings + stringsBytes.size
        val offBlobs = offUs + usBytes.size
        val totalMetaSize = offBlobs + blobsBytes.size

        val metaBuf = ByteBuffer.allocate(totalMetaSize).order(ByteOrder.LITTLE_ENDIAN)
        metaBuf.putInt(0x424a5342)
        metaBuf.putShort(1)
        metaBuf.putShort(1)
        metaBuf.putInt(0)
        metaBuf.putInt(12)
        metaBuf.put("v4.0.30319\u0000\u0000".toByteArray(StandardCharsets.US_ASCII))
        metaBuf.putShort(0)
        metaBuf.putShort(4) // 4 streams
        metaBuf.putInt(offTables); metaBuf.putInt(tablesBytes.size); metaBuf.put("#~\u0000\u0000".toByteArray(StandardCharsets.US_ASCII))
        metaBuf.putInt(offStrings); metaBuf.putInt(stringsBytes.size); metaBuf.put("#Strings\u0000\u0000\u0000\u0000".toByteArray(StandardCharsets.US_ASCII))
        metaBuf.putInt(offUs); metaBuf.putInt(usBytes.size); metaBuf.put("#US\u0000".toByteArray(StandardCharsets.US_ASCII))
        metaBuf.putInt(offBlobs); metaBuf.putInt(blobsBytes.size); metaBuf.put("#Blob\u0000\u0000\u0000".toByteArray(StandardCharsets.US_ASCII))
        metaBuf.put(tablesBytes)
        metaBuf.put(stringsBytes)
        metaBuf.put(usBytes)
        metaBuf.put(blobsBytes)

        while (textSection.size() % 4 != 0) textSection.write(0)
        val metadataRva = 0x2000 + textSection.size()
        textSection.write(metaBuf.array())
        while (textSection.size() % 0x200 != 0) textSection.write(0)
        val textBytes = textSection.toByteArray()

        // Patch 72-byte CLR header at start of .text (RVA 0x2000)
        val clrPatch = ByteBuffer.wrap(textBytes, 0, 72).order(ByteOrder.LITTLE_ENDIAN)
        clrPatch.putInt(0, 72)
        clrPatch.putShort(4, 2)
        clrPatch.putShort(6, 5)
        clrPatch.putInt(8, metadataRva)
        clrPatch.putInt(12, totalMetaSize)
        clrPatch.putInt(16, 1) // COMIMAGE_FLAGS_ILONLY
        clrPatch.putInt(24, resourcesRva)
        clrPatch.putInt(28, resourcesDirBytes.size)

        // Wrap in PE32 image (.text at file offset 0x200, RVA 0x2000)
        val pe = ByteBuffer.allocate(0x200 + textBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        pe.put(0, 'M'.code.toByte())
        pe.put(1, 'Z'.code.toByte())
        pe.putInt(0x3c, 0x40)
        pe.putInt(0x40, 0x00004550)
        pe.putShort(0x44, 0x014c) // x86 AnyCPU container
        pe.putShort(0x46, 1) // 1 section
        pe.putShort(0x54, 0xe0) // Optional header size
        pe.putShort(0x56, 0x2102) // DLL
        pe.putShort(0x58, 0x010b) // PE32
        pe.putInt(0x58 + 92, 16) // NumberOfRvaAndSizes
        pe.putInt(0x58 + 96 + 14 * 8, 0x2000) // CLR directory RVA
        pe.putInt(0x58 + 96 + 14 * 8 + 4, 72)
        pe.position(0x138)
        pe.put(".text\u0000\u0000\u0000".toByteArray(StandardCharsets.US_ASCII))
        pe.putInt(textBytes.size) // VirtualSize
        pe.putInt(0x2000) // VirtualAddress
        pe.putInt(textBytes.size) // SizeOfRawData
        pe.putInt(0x200) // PointerToRawData
        pe.position(0x200)
        pe.put(textBytes)
        return pe.array()
    }

    /** Builds a valid `0xBEEFCACE` version-2 `.resources` binary stream with `Stream` (0x21) entries. */
    fun buildDotNetGResources(entries: Map<String, ByteArray>): ByteArray {
        val headerNames = ByteArrayOutputStream().apply {
            write7BitString(this, "System.Resources.ResourceReader, mscorlib")
            write7BitString(this, "System.Resources.RuntimeResourceSet")
        }.toByteArray()

        val out = ByteArrayOutputStream()
        fun putI32(v: Int) {
            out.write(v and 0xff)
            out.write((v ushr 8) and 0xff)
            out.write((v ushr 16) and 0xff)
            out.write((v ushr 24) and 0xff)
        }

        putI32(DotNetResourceReader.MAGIC)
        putI32(1) // Header version
        putI32(headerNames.size)
        out.write(headerNames)

        // RuntimeResourceSet v2
        val list = entries.entries.toList()
        putI32(2) // Runtime version 2
        putI32(list.size)
        putI32(0) // 0 user types
        while (out.size() % 8 != 0) out.write(0)
        // Hashes
        repeat(list.size) { putI32(0) }

        val nameSection = ByteArrayOutputStream()
        val dataSection = ByteArrayOutputStream()
        val namePositions = IntArray(list.size)

        list.forEachIndexed { idx, (key, bytes) ->
            namePositions[idx] = nameSection.size()
            val utf16 = key.toByteArray(StandardCharsets.UTF_16LE)
            write7BitInt(nameSection, utf16.size)
            nameSection.write(utf16)
            val dataOffset = dataSection.size()
            nameSection.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(dataOffset).array())

            // TYPE_STREAM = 0x21 + 4-byte length + raw bytes
            write7BitInt(dataSection, 0x21)
            dataSection.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(bytes.size).array())
            dataSection.write(bytes)
        }

        for (pos in namePositions) putI32(pos)
        val dataSectionAbsoluteOffset = out.size() + 4 + nameSection.size()
        putI32(dataSectionAbsoluteOffset)
        out.write(nameSection.toByteArray())
        out.write(dataSection.toByteArray())
        return out.toByteArray()
    }

    private fun write7BitInt(out: ByteArrayOutputStream, value: Int) {
        var v = value
        while (v >= 0x80) {
            out.write((v and 0x7f) or 0x80)
            v = v ushr 7
        }
        out.write(v)
    }

    private fun write7BitString(out: ByteArrayOutputStream, s: String) {
        val bytes = s.toByteArray(StandardCharsets.UTF_8)
        write7BitInt(out, bytes.size)
        out.write(bytes)
    }

    private class StringHeap {
        private val out = ByteArrayOutputStream().apply { write(0) }
        fun add(value: String): Int {
            val pos = out.size()
            out.write(value.toByteArray(StandardCharsets.UTF_8))
            out.write(0)
            return pos
        }
        fun toBytesAligned(): ByteArray {
            while (out.size() % 4 != 0) out.write(0)
            return out.toByteArray()
        }
    }

    private class BlobHeap {
        private val out = ByteArrayOutputStream().apply { write(0) }
        fun add(payload: ByteArray): Int {
            val pos = out.size()
            require(payload.size < 128)
            out.write(payload.size)
            out.write(payload)
            return pos
        }
        fun toBytesAligned(): ByteArray {
            while (out.size() % 4 != 0) out.write(0)
            return out.toByteArray()
        }
    }

    private class UserStringHeap {
        private val out = ByteArrayOutputStream().apply { write(0) }
        fun addToken(value: String): Int {
            val pos = out.size()
            val utf16 = value.toByteArray(StandardCharsets.UTF_16LE)
            val totalLen = utf16.size + 1
            if (totalLen < 0x80) {
                out.write(totalLen)
            } else {
                out.write(0x80 or ((totalLen ushr 8) and 0x3f))
                out.write(totalLen and 0xff)
            }
            out.write(utf16)
            out.write(0)
            return 0x70000000 or pos
        }
        fun toBytesAligned(): ByteArray {
            while (out.size() % 4 != 0) out.write(0)
            return out.toByteArray()
        }
    }

    private class CilWriter {
        val out = ByteArrayOutputStream()
        fun u8(b: Int) = out.write(b and 0xff)
        fun i32(v: Int) {
            u8(v); u8(v ushr 8); u8(v ushr 16); u8(v ushr 24)
        }
    }

    private fun cilTinyOrFat(block: CilWriter.() -> Unit): ByteArray {
        val w = CilWriter().apply(block)
        val body = w.out.toByteArray()
        return if (body.size < 64) {
            byteArrayOf(((body.size shl 2) or 0x02).toByte()) + body
        } else {
            val header = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            header.putShort(0x3003) // Fat format, 3 dwords
            header.putShort(8) // maxStack
            header.putInt(body.size)
            header.putInt(0) // localVarSigTok
            header.array() + body
        }
    }

    /**
     * Emits `EnumLib.dll`: a library declaring `EnumLib.Outer` with a nested enum
     * `NestedFlags` (`value__ : int32`, literal fields `Read = 1`, `Write = 2`) linked
     * through the NestedClass table, matching C# compiler output for `Outer.NestedFlags`.
     */
    fun emitEnumLibraryDll(): ByteArray {
        val strings = StringHeap()
        val blobs = BlobHeap()
        val us = UserStringHeap()

        val modName = strings.add("EnumLib.dll")
        val asmName = strings.add("EnumLib")
        val refMscorlib = strings.add("mscorlib")
        val nsEnumLib = strings.add("EnumLib")
        val nsSystem = strings.add("System")
        val nameModule = strings.add("<Module>")
        val nameOuter = strings.add("Outer")
        val nameNested = strings.add("NestedFlags")
        val nameObject = strings.add("Object")
        val nameEnum = strings.add("Enum")
        val nameValue = strings.add("value__")
        val nameRead = strings.add("Read")
        val nameWrite = strings.add("Write")

        val sigFieldInt32 = blobs.add(byteArrayOf(0x06, 0x08))
        val constRead = blobs.add(byteArrayOf(1, 0, 0, 0))
        val constWrite = blobs.add(byteArrayOf(2, 0, 0, 0))

        val t = TablesWriter()
        val validMask = (1L shl 0x00) or (1L shl 0x01) or (1L shl 0x02) or (1L shl 0x04) or
            (1L shl 0x0b) or (1L shl 0x20) or (1L shl 0x23) or (1L shl 0x29)
        t.u32(0); t.u8(2); t.u8(0); t.u8(0); t.u8(1); t.u64(validMask); t.u64(0L)
        t.u32(1) // 00 Module
        t.u32(2) // 01 TypeRef
        t.u32(3) // 02 TypeDef
        t.u32(3) // 04 Field
        t.u32(2) // 0B Constant
        t.u32(1) // 20 Assembly
        t.u32(1) // 23 AssemblyRef
        t.u32(1) // 29 NestedClass

        // 00 Module: Generation(2), Name(2), Mvid(2), EncId(2), EncBaseId(2)
        t.u16(0); t.u16(modName); t.u16(0); t.u16(0); t.u16(0)
        // 01 TypeRef: ResolutionScope(2: AssemblyRef 1 = mscorlib), Name(2), Namespace(2)
        t.u16((1 shl 2) or 2); t.u16(nameObject); t.u16(nsSystem)
        t.u16((1 shl 2) or 2); t.u16(nameEnum); t.u16(nsSystem)
        // 02 TypeDef: Flags(4), Name(2), Namespace(2), Extends(2), FieldList(2), MethodList(2)
        t.u32(0); t.u16(nameModule); t.u16(0); t.u16(0); t.u16(1); t.u16(1)
        t.u32(0x00100001); t.u16(nameOuter); t.u16(nsEnumLib); t.u16((1 shl 2) or 1); t.u16(1); t.u16(1)
        t.u32(0x00002102); t.u16(nameNested); t.u16(nsEnumLib); t.u16((2 shl 2) or 1); t.u16(1); t.u16(1)
        // 04 Field: Flags(2), Name(2), Signature(2)
        t.u16(0x0606); t.u16(nameValue); t.u16(sigFieldInt32) // value__: public specialname rtspecialname
        t.u16(0x8056); t.u16(nameRead); t.u16(sigFieldInt32) // Read: public static literal hasdefault
        t.u16(0x8056); t.u16(nameWrite); t.u16(sigFieldInt32)
        // 0B Constant: Type(1: I4), Padding(1), Parent(2: HasConstant tag 0 = Field), Value(2 blob)
        t.u8(0x08); t.u8(0); t.u16(2 shl 2); t.u16(constRead)
        t.u8(0x08); t.u8(0); t.u16(3 shl 2); t.u16(constWrite)
        // 20 Assembly: HashAlgId(4), Ver(8), Flags(4), PublicKey(2), Name(2), Culture(2)
        t.u32(0x8004); t.u16(1); t.u16(0); t.u16(0); t.u16(0); t.u32(0); t.u16(0); t.u16(asmName); t.u16(0)
        // 23 AssemblyRef: Ver(8), Flags(4), PublicKeyOrToken(2), Name(2), Culture(2), HashValue(2)
        t.u16(2); t.u16(0); t.u16(5); t.u16(0); t.u32(0); t.u16(0); t.u16(refMscorlib); t.u16(0); t.u16(0)
        // 29 NestedClass: NestedClass(2), EnclosingClass(2)
        t.u16(3); t.u16(2)

        return packAssembly(emptyList(), t.bytes(), strings.toBytesAligned(), us.toBytesAligned(), blobs.toBytesAligned())
    }

    /**
     * Emits `EnumConsumer.dll`: `EnumConsumer.Harness` with three static `int32 RunXxx(string)`
     * methods that `ldtoken` a TypeRef, call `Type.GetTypeFromHandle` + `Enum.Parse(Type, String)`
     * and `unbox.any` the result.
     * - `RunNested` references `EnumLib.Outer/NestedFlags` through a TypeRef scoped to another
     *   TypeRef (the cross-assembly nested-enum path real compilers emit).
     * - `RunFramework` references `System.ConsoleColor` in mscorlib (a framework enum).
     * - `RunMissing` references `MissingLib.Widget` in an assembly that is never loaded.
     */
    fun emitEnumConsumerDll(): ByteArray {
        val strings = StringHeap()
        val blobs = BlobHeap()
        val us = UserStringHeap()

        val modName = strings.add("EnumConsumer.dll")
        val asmName = strings.add("EnumConsumer")
        val refMscorlib = strings.add("mscorlib")
        val refEnumLib = strings.add("EnumLib")
        val refMissingLib = strings.add("MissingLib")
        val nsEnumConsumer = strings.add("EnumConsumer")
        val nsEnumLib = strings.add("EnumLib")
        val nsMissingLib = strings.add("MissingLib")
        val nsSystem = strings.add("System")
        val nameModule = strings.add("<Module>")
        val nameHarness = strings.add("Harness")
        val nameObject = strings.add("Object")
        val nameOuter = strings.add("Outer")
        val nameNested = strings.add("NestedFlags")
        val nameType = strings.add("Type")
        val nameEnum = strings.add("Enum")
        val nameConsoleColor = strings.add("ConsoleColor")
        val nameWidget = strings.add("Widget")
        val nameRth = strings.add("RuntimeTypeHandle")
        val nameGetTypeFromHandle = strings.add("GetTypeFromHandle")
        val nameParse = strings.add("Parse")
        val nameRunNested = strings.add("RunNested")
        val nameRunFramework = strings.add("RunFramework")
        val nameRunMissing = strings.add("RunMissing")

        fun typeRefCoded(idx1: Int) = (idx1 shl 2) or 1 // TypeDefOrRef tag 1 = TypeRef
        // static class System.Type (valuetype System.RuntimeTypeHandle)
        val sigGetTypeFromHandle = blobs.add(byteArrayOf(0x00, 0x01, 0x12, typeRefCoded(4).toByte(), 0x11, typeRefCoded(8).toByte()))
        // static object (class System.Type, string)
        val sigEnumParse = blobs.add(byteArrayOf(0x00, 0x02, 0x1c, 0x12, typeRefCoded(4).toByte(), 0x0e))
        // static int32 (string)
        val sigRun = blobs.add(byteArrayOf(0x00, 0x01, 0x08, 0x0e))

        fun body(typeRefRow: Int): ByteArray = cilTinyOrFat {
            u8(0xd0); i32(0x01000000 or typeRefRow) // ldtoken TypeRef
            u8(0x28); i32(0x0A000001) // call Type.GetTypeFromHandle
            u8(0x02) // ldarg.0
            u8(0x28); i32(0x0A000002) // call Enum.Parse(Type, String)
            u8(0xa5); i32(0x01000000 or typeRefRow) // unbox.any TypeRef
            u8(0x2a) // ret
        }
        val bodies = listOf(body(3), body(6), body(7))
        val rvas = methodRvas(bodies)

        val t = TablesWriter()
        val validMask = (1L shl 0x00) or (1L shl 0x01) or (1L shl 0x02) or (1L shl 0x06) or
            (1L shl 0x0a) or (1L shl 0x20) or (1L shl 0x23)
        t.u32(0); t.u8(2); t.u8(0); t.u8(0); t.u8(1); t.u64(validMask); t.u64(0L)
        t.u32(1) // 00 Module
        t.u32(8) // 01 TypeRef
        t.u32(2) // 02 TypeDef
        t.u32(3) // 06 MethodDef
        t.u32(2) // 0A MemberRef
        t.u32(1) // 20 Assembly
        t.u32(3) // 23 AssemblyRef

        fun scopeAsmRef(idx1: Int) = (idx1 shl 2) or 2 // ResolutionScope tag 2 = AssemblyRef
        // 00 Module
        t.u16(0); t.u16(modName); t.u16(0); t.u16(0); t.u16(0)
        // 01 TypeRef: ResolutionScope(2), Name(2), Namespace(2)
        t.u16(scopeAsmRef(1)); t.u16(nameObject); t.u16(nsSystem) // 1 System.Object
        t.u16(scopeAsmRef(2)); t.u16(nameOuter); t.u16(nsEnumLib) // 2 EnumLib.Outer
        t.u16((2 shl 2) or 3); t.u16(nameNested); t.u16(0) // 3 NestedFlags, scoped to TypeRef 2
        t.u16(scopeAsmRef(1)); t.u16(nameType); t.u16(nsSystem) // 4 System.Type
        t.u16(scopeAsmRef(1)); t.u16(nameEnum); t.u16(nsSystem) // 5 System.Enum
        t.u16(scopeAsmRef(1)); t.u16(nameConsoleColor); t.u16(nsSystem) // 6 System.ConsoleColor
        t.u16(scopeAsmRef(3)); t.u16(nameWidget); t.u16(nsMissingLib) // 7 MissingLib.Widget
        t.u16(scopeAsmRef(1)); t.u16(nameRth); t.u16(nsSystem) // 8 System.RuntimeTypeHandle
        // 02 TypeDef
        t.u32(0); t.u16(nameModule); t.u16(0); t.u16(0); t.u16(1); t.u16(1)
        t.u32(0x00100001); t.u16(nameHarness); t.u16(nsEnumConsumer); t.u16(typeRefCoded(1)); t.u16(1); t.u16(1)
        // 06 MethodDef: RVA(4), ImplFlags(2), Flags(2), Name(2), Signature(2), ParamList(2)
        t.u32(rvas[0]); t.u16(0); t.u16(0x0096); t.u16(nameRunNested); t.u16(sigRun); t.u16(1)
        t.u32(rvas[1]); t.u16(0); t.u16(0x0096); t.u16(nameRunFramework); t.u16(sigRun); t.u16(1)
        t.u32(rvas[2]); t.u16(0); t.u16(0x0096); t.u16(nameRunMissing); t.u16(sigRun); t.u16(1)
        // 0A MemberRef: Class(2: MemberRefParent tag 1 = TypeRef), Name(2), Signature(2)
        t.u16((4 shl 3) or 1); t.u16(nameGetTypeFromHandle); t.u16(sigGetTypeFromHandle)
        t.u16((5 shl 3) or 1); t.u16(nameParse); t.u16(sigEnumParse)
        // 20 Assembly
        t.u32(0x8004); t.u16(1); t.u16(0); t.u16(0); t.u16(0); t.u32(0); t.u16(0); t.u16(asmName); t.u16(0)
        // 23 AssemblyRef
        t.u16(2); t.u16(0); t.u16(5); t.u16(0); t.u32(0); t.u16(0); t.u16(refMscorlib); t.u16(0); t.u16(0)
        t.u16(1); t.u16(0); t.u16(0); t.u16(0); t.u32(0); t.u16(0); t.u16(refEnumLib); t.u16(0); t.u16(0)
        t.u16(1); t.u16(0); t.u16(0); t.u16(0); t.u32(0); t.u16(0); t.u16(refMissingLib); t.u16(0); t.u16(0)

        return packAssembly(bodies, t.bytes(), strings.toBytesAligned(), us.toBytesAligned(), blobs.toBytesAligned())
    }

    /** A static call via MemberRef -> TypeSpec -> local generic TypeDef. */
    fun emitGenericMemberFixture(): ByteArray {
        val strings = StringHeap()
        val blobs = BlobHeap()
        val module = strings.add("GenericFixture.dll")
        val moduleType = strings.add("<Module>")
        val fixture = strings.add("Fixture")
        val factory = strings.add("Factory`1")
        val harness = strings.add("Harness")
        val create = strings.add("Create")
        val run = strings.add("Run")
        val typeParam = strings.add("T")
        val system = strings.add("System")
        val obj = strings.add("Object")
        val core = strings.add("mscorlib")
        val sig = blobs.add(byteArrayOf(0x00, 0x00, 0x08))
        val typeSpec = blobs.add(byteArrayOf(0x15, 0x12, 0x08, 0x01, 0x08)) // Factory<int>
        val bodies = listOf(
            cilTinyOrFat { u8(0x1f); u8(42); u8(0x2a) },
            cilTinyOrFat { u8(0x28); i32(0x0a000001); u8(0x2a) },
        )
        val rvas = methodRvas(bodies)
        val t = TablesWriter()
        val counts = linkedMapOf(0x00 to 1, 0x01 to 1, 0x02 to 3, 0x06 to 2,
            0x0a to 1, 0x1b to 1, 0x23 to 1, 0x2a to 1)
        t.u32(0); t.u8(2); t.u8(0); t.u8(0); t.u8(1)
        t.u64(counts.keys.fold(0L) { v, k -> v or (1L shl k) }); t.u64(0L)
        counts.values.forEach(t::u32)
        t.u16(0); t.u16(module); t.u16(0); t.u16(0); t.u16(0)
        t.u16(6); t.u16(obj); t.u16(system)
        t.u32(0); t.u16(moduleType); t.u16(0); t.u16(0); t.u16(1); t.u16(1)
        t.u32(1); t.u16(factory); t.u16(fixture); t.u16(5); t.u16(1); t.u16(1)
        t.u32(1); t.u16(harness); t.u16(fixture); t.u16(5); t.u16(1); t.u16(2)
        listOf(create, run).forEachIndexed { i, name ->
            t.u32(rvas[i]); t.u16(0); t.u16(0x0096); t.u16(name); t.u16(sig); t.u16(1)
        }
        t.u16(12); t.u16(create); t.u16(sig)
        t.u16(typeSpec)
        t.u16(2); t.u16(0); t.u16(5); t.u16(0); t.u32(0); t.u16(0); t.u16(core); t.u16(0); t.u16(0)
        t.u16(0); t.u16(0); t.u16(4); t.u16(typeParam) // GenericParam T, owner TypeDef 2
        return packAssembly(bodies, t.bytes(), strings.toBytesAligned(), ByteArray(4), blobs.toBytesAligned())
    }

    /** Instance construction and virtual call via MemberRef -> TypeSpec -> local generic TypeDef. */
    fun emitGenericInstanceMemberFixture(): ByteArray {
        val strings = StringHeap()
        val blobs = BlobHeap()
        val module = strings.add("GenericInstance.dll")
        val moduleType = strings.add("<Module>")
        val fixture = strings.add("Fixture")
        val bag = strings.add("Bag`1")
        val harness = strings.add("Harness")
        val ctor = strings.add(".ctor")
        val get = strings.add("Get")
        val run = strings.add("Run")
        val typeParam = strings.add("T")
        val system = strings.add("System")
        val obj = strings.add("Object")
        val core = strings.add("mscorlib")
        val sigCtor = blobs.add(byteArrayOf(0x20, 0x00, 0x01)) // instance void ()
        val sigGet = blobs.add(byteArrayOf(0x20, 0x00, 0x08)) // instance int32 ()
        val sigRun = blobs.add(byteArrayOf(0x00, 0x00, 0x08)) // static int32 ()
        val typeSpec = blobs.add(byteArrayOf(0x15, 0x12, 0x08, 0x01, 0x08)) // Bag<int> (TypeDef row 2)
        val bodies = listOf(
            cilTinyOrFat { u8(0x2a) }, // .ctor: ret
            cilTinyOrFat { u8(0x1f); u8(42); u8(0x2a) }, // Get: 42
            cilTinyOrFat {
                u8(0x73); i32(0x0a000001) // newobj Bag<int>::.ctor
                u8(0x6f); i32(0x0a000002) // callvirt Bag<int>::Get
                u8(0x2a) // ret
            },
        )
        val rvas = methodRvas(bodies)
        val t = TablesWriter()
        val counts = linkedMapOf(0x00 to 1, 0x01 to 1, 0x02 to 3, 0x06 to 3,
            0x0a to 2, 0x1b to 1, 0x23 to 1, 0x2a to 1)
        t.u32(0); t.u8(2); t.u8(0); t.u8(0); t.u8(1)
        t.u64(counts.keys.fold(0L) { v, k -> v or (1L shl k) }); t.u64(0L)
        counts.values.forEach(t::u32)
        t.u16(0); t.u16(module); t.u16(0); t.u16(0); t.u16(0)
        t.u16(6); t.u16(obj); t.u16(system)
        t.u32(0); t.u16(moduleType); t.u16(0); t.u16(0); t.u16(1); t.u16(1)
        t.u32(1); t.u16(bag); t.u16(fixture); t.u16(5); t.u16(1); t.u16(1)
        t.u32(1); t.u16(harness); t.u16(fixture); t.u16(5); t.u16(1); t.u16(3)
        t.u32(rvas[0]); t.u16(0); t.u16(0x1886); t.u16(ctor); t.u16(sigCtor); t.u16(1)
        t.u32(rvas[1]); t.u16(0); t.u16(0x0086); t.u16(get); t.u16(sigGet); t.u16(1)
        t.u32(rvas[2]); t.u16(0); t.u16(0x0096); t.u16(run); t.u16(sigRun); t.u16(1)
        t.u16(12); t.u16(ctor); t.u16(sigCtor)
        t.u16(12); t.u16(get); t.u16(sigGet)
        t.u16(typeSpec)
        t.u16(2); t.u16(0); t.u16(5); t.u16(0); t.u32(0); t.u16(0); t.u16(core); t.u16(0); t.u16(0)
        t.u16(0); t.u16(0); t.u16(8); t.u16(typeParam) // GenericParam T, owner TypeDef 2
        return packAssembly(bodies, t.bytes(), strings.toBytesAligned(), ByteArray(4), blobs.toBytesAligned())
    }

    /** Generic type definition in a referenced library assembly: Toolkit.Service`1 with a static Create. */
    fun emitGenericServiceLibraryDll(): ByteArray {
        val strings = StringHeap()
        val blobs = BlobHeap()
        val module = strings.add("ToolkitLib.dll")
        val asmName = strings.add("ToolkitLib")
        val moduleType = strings.add("<Module>")
        val toolkit = strings.add("Toolkit")
        val service = strings.add("Service`1")
        val create = strings.add("Create")
        val typeParam = strings.add("T")
        val system = strings.add("System")
        val obj = strings.add("Object")
        val core = strings.add("mscorlib")
        val sigCreate = blobs.add(byteArrayOf(0x00, 0x00, 0x08)) // static int32 ()
        val bodies = listOf(cilTinyOrFat { u8(0x1f); u8(42); u8(0x2a) })
        val rvas = methodRvas(bodies)
        val t = TablesWriter()
        val counts = linkedMapOf(0x00 to 1, 0x01 to 1, 0x02 to 2, 0x06 to 1,
            0x20 to 1, 0x23 to 1, 0x2a to 1)
        t.u32(0); t.u8(2); t.u8(0); t.u8(0); t.u8(1)
        t.u64(counts.keys.fold(0L) { v, k -> v or (1L shl k) }); t.u64(0L)
        counts.values.forEach(t::u32)
        t.u16(0); t.u16(module); t.u16(0); t.u16(0); t.u16(0)
        t.u16(6); t.u16(obj); t.u16(system)
        t.u32(0); t.u16(moduleType); t.u16(0); t.u16(0); t.u16(1); t.u16(1)
        t.u32(1); t.u16(service); t.u16(toolkit); t.u16(5); t.u16(1); t.u16(1)
        t.u32(rvas[0]); t.u16(0); t.u16(0x0096); t.u16(create); t.u16(sigCreate); t.u16(1)
        t.u32(0x8004); t.u16(1); t.u16(0); t.u16(0); t.u16(0); t.u32(0); t.u16(0); t.u16(asmName); t.u16(0)
        t.u16(2); t.u16(0); t.u16(5); t.u16(0); t.u32(0); t.u16(0); t.u16(core); t.u16(0); t.u16(0)
        t.u16(0); t.u16(0); t.u16(8); t.u16(typeParam) // GenericParam T, owner TypeDef 2
        return packAssembly(bodies, t.bytes(), strings.toBytesAligned(), ByteArray(4), blobs.toBytesAligned())
    }

    /** Static calls on a closed generic defined in a referenced assembly (MemberRef -> TypeSpec -> TypeRef). */
    fun emitGenericServiceConsumerDll(): ByteArray {
        val strings = StringHeap()
        val blobs = BlobHeap()
        val module = strings.add("Consumer.dll")
        val asmName = strings.add("Consumer")
        val moduleType = strings.add("<Module>")
        val nsConsumer = strings.add("Consumer")
        val harness = strings.add("Harness")
        val toolkit = strings.add("Toolkit")
        val service = strings.add("Service`1")
        val create = strings.add("Create")
        val missing = strings.add("Missing")
        val runCreate = strings.add("RunCreate")
        val runMissing = strings.add("RunMissing")
        val system = strings.add("System")
        val obj = strings.add("Object")
        val core = strings.add("mscorlib")
        val lib = strings.add("ToolkitLib")
        val sig = blobs.add(byteArrayOf(0x00, 0x00, 0x08)) // static int32 ()
        val typeSpec = blobs.add(byteArrayOf(0x15, 0x12, 0x09, 0x01, 0x08)) // Service<int> via TypeRef row 2
        val bodies = listOf(
            cilTinyOrFat { u8(0x28); i32(0x0a000001); u8(0x2a) }, // call Create
            cilTinyOrFat { u8(0x28); i32(0x0a000002); u8(0x2a) }, // call Missing
        )
        val rvas = methodRvas(bodies)
        val t = TablesWriter()
        val counts = linkedMapOf(0x00 to 1, 0x01 to 2, 0x02 to 2, 0x06 to 2,
            0x0a to 2, 0x1b to 1, 0x20 to 1, 0x23 to 2)
        t.u32(0); t.u8(2); t.u8(0); t.u8(0); t.u8(1)
        t.u64(counts.keys.fold(0L) { v, k -> v or (1L shl k) }); t.u64(0L)
        counts.values.forEach(t::u32)
        t.u16(0); t.u16(module); t.u16(0); t.u16(0); t.u16(0)
        t.u16(6); t.u16(obj); t.u16(system)
        t.u16(10); t.u16(service); t.u16(toolkit) // scope AssemblyRef row 2 = ToolkitLib
        t.u32(0); t.u16(moduleType); t.u16(0); t.u16(0); t.u16(1); t.u16(1)
        t.u32(1); t.u16(harness); t.u16(nsConsumer); t.u16(5); t.u16(1); t.u16(1)
        t.u32(rvas[0]); t.u16(0); t.u16(0x0096); t.u16(runCreate); t.u16(sig); t.u16(1)
        t.u32(rvas[1]); t.u16(0); t.u16(0x0096); t.u16(runMissing); t.u16(sig); t.u16(1)
        t.u16(12); t.u16(create); t.u16(sig)
        t.u16(12); t.u16(missing); t.u16(sig)
        t.u16(typeSpec)
        t.u32(0x8004); t.u16(1); t.u16(0); t.u16(0); t.u16(0); t.u32(0); t.u16(0); t.u16(asmName); t.u16(0)
        t.u16(2); t.u16(0); t.u16(5); t.u16(0); t.u32(0); t.u16(0); t.u16(core); t.u16(0); t.u16(0)
        t.u16(1); t.u16(0); t.u16(0); t.u16(0); t.u32(0); t.u16(0); t.u16(lib); t.u16(0); t.u16(0)
        return packAssembly(bodies, t.bytes(), strings.toBytesAligned(), ByteArray(4), blobs.toBytesAligned())
    }


    /** RVAs that [packAssembly] assigns to method bodies laid out after the 72-byte CLR header. */
    private fun methodRvas(methodBodies: List<ByteArray>): List<Int> {
        var offset = 72
        val rvas = ArrayList<Int>(methodBodies.size)
        for (body in methodBodies) {
            while (offset % 4 != 0) offset++
            rvas += 0x2000 + offset
            offset += body.size
        }
        return rvas
    }

    /** Layout and PE32 wrap shared by the small synthetic fixtures: [CLR header][methods][metadata] in one .text section. */
    private fun packAssembly(
        methodBodies: List<ByteArray>,
        tablesBytes: ByteArray,
        stringsBytes: ByteArray,
        usBytes: ByteArray,
        blobsBytes: ByteArray,
    ): ByteArray {
        val textSection = ByteArrayOutputStream()
        textSection.write(ByteArray(72)) // CLR header, patched below
        for (body in methodBodies) {
            while (textSection.size() % 4 != 0) textSection.write(0)
            textSection.write(body)
        }
        while (textSection.size() % 4 != 0) textSection.write(0)
        val metadataRva = 0x2000 + textSection.size()

        // Metadata root with 4 streams; header size = 16 + 12 ("v4.0.30319\0\0") + 4 + (12 + 20 + 12 + 16) = 92
        val metaHeaderSize = 92
        val offTables = metaHeaderSize
        val offStrings = offTables + tablesBytes.size
        val offUs = offStrings + stringsBytes.size
        val offBlobs = offUs + usBytes.size
        val totalMetaSize = offBlobs + blobsBytes.size
        val metaBuf = ByteBuffer.allocate(totalMetaSize).order(ByteOrder.LITTLE_ENDIAN)
        metaBuf.putInt(0x424a5342)
        metaBuf.putShort(1)
        metaBuf.putShort(1)
        metaBuf.putInt(0)
        metaBuf.putInt(12)
        metaBuf.put("v4.0.30319\u0000\u0000".toByteArray(StandardCharsets.US_ASCII))
        metaBuf.putShort(0)
        metaBuf.putShort(4) // 4 streams
        metaBuf.putInt(offTables); metaBuf.putInt(tablesBytes.size); metaBuf.put("#~\u0000\u0000".toByteArray(StandardCharsets.US_ASCII))
        metaBuf.putInt(offStrings); metaBuf.putInt(stringsBytes.size); metaBuf.put("#Strings\u0000\u0000\u0000\u0000".toByteArray(StandardCharsets.US_ASCII))
        metaBuf.putInt(offUs); metaBuf.putInt(usBytes.size); metaBuf.put("#US\u0000".toByteArray(StandardCharsets.US_ASCII))
        metaBuf.putInt(offBlobs); metaBuf.putInt(blobsBytes.size); metaBuf.put("#Blob\u0000\u0000\u0000".toByteArray(StandardCharsets.US_ASCII))
        metaBuf.put(tablesBytes)
        metaBuf.put(stringsBytes)
        metaBuf.put(usBytes)
        metaBuf.put(blobsBytes)
        textSection.write(metaBuf.array())
        while (textSection.size() % 0x200 != 0) textSection.write(0)
        val textBytes = textSection.toByteArray()

        val clrPatch = ByteBuffer.wrap(textBytes, 0, 72).order(ByteOrder.LITTLE_ENDIAN)
        clrPatch.putInt(0, 72)
        clrPatch.putShort(4, 2)
        clrPatch.putShort(6, 5)
        clrPatch.putInt(8, metadataRva)
        clrPatch.putInt(12, totalMetaSize)
        clrPatch.putInt(16, 1) // COMIMAGE_FLAGS_ILONLY

        val pe = ByteBuffer.allocate(0x200 + textBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        pe.put(0, 'M'.code.toByte())
        pe.put(1, 'Z'.code.toByte())
        pe.putInt(0x3c, 0x40)
        pe.putInt(0x40, 0x00004550)
        pe.putShort(0x44, 0x014c) // x86 AnyCPU container
        pe.putShort(0x46, 1) // 1 section
        pe.putShort(0x54, 0xe0) // Optional header size
        pe.putShort(0x56, 0x2102) // DLL
        pe.putShort(0x58, 0x010b) // PE32
        pe.putInt(0x58 + 92, 16) // NumberOfRvaAndSizes
        pe.putInt(0x58 + 96 + 14 * 8, 0x2000) // CLR directory RVA
        pe.putInt(0x58 + 96 + 14 * 8 + 4, 72)
        pe.position(0x138)
        pe.put(".text\u0000\u0000\u0000".toByteArray(StandardCharsets.US_ASCII))
        pe.putInt(textBytes.size) // VirtualSize
        pe.putInt(0x2000) // VirtualAddress
        pe.putInt(textBytes.size) // SizeOfRawData
        pe.putInt(0x200) // PointerToRawData
        pe.position(0x200)
        pe.put(textBytes)
        return pe.array()
    }

    private class TablesWriter {
        private val out = ByteArrayOutputStream()
        fun u8(v: Int) = out.write(v and 0xff)
        fun u16(v: Int) { u8(v); u8(v ushr 8) }
        fun u32(v: Int) { u16(v); u16(v ushr 16) }
        fun u64(v: Long) { u32(v.toInt()); u32((v ushr 32).toInt()) }
        fun bytes(): ByteArray {
            while (out.size() % 4 != 0) out.write(0)
            return out.toByteArray()
        }
    }
}
