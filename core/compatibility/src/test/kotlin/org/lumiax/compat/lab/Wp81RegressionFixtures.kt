package org.lumiax.compat.lab

import org.lumiax.emulator.cpu.CpuArchitecture
import org.lumiax.packages.AppIdentity
import org.lumiax.packages.FrameworkRequirement
import org.lumiax.packages.FrameworkType
import org.lumiax.packages.PackageDependencies
import org.lumiax.packages.PackageFormat
import org.lumiax.packages.WpPackageInfo
import org.lumiax.packages.binary.NativeBinaryInfo
import org.lumiax.packages.binary.PeMachine
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Self-contained Windows Phone 8.1 regression package fixtures (genuine PE32/ARMNT
 * native DLLs, ECMA-335 managed assemblies, `.winmd` metadata, and `AppxManifest.xml`)
 * for Phase 6 Compatibility Lab automated testing.
 */
object Wp81RegressionFixtures {

    data class FixturePackage(
        val info: WpPackageInfo,
        val files: Map<String, ByteArray>,
    )

    /**
     * Fixture 1: WP8.1 Silverlight app bundling an ARMNT native helper DLL with
     * P/Invoke imports, API-set mappings, a missing transitive DLL, a missing
     * host export, a missing WinRT TypeRef, and unsupported NEON/UDF opcodes.
     */
    fun silverlightWithNativeHelperFixture(includeNeonAndMissingExport: Boolean = true): FixturePackage {
        val managedDll = buildManagedAssemblyPe(
            assemblyName = "Wp81MediaClient",
            assemblyRefs = listOf("mscorlib", "Microsoft.Phone", "MissingHelperLib"),
            typeRefs = listOf(
                "Windows.Foundation.Point", // known foundation struct -> NOT missing
                "Windows.Storage.ApplicationData", // registered in WinRtActivationRegistry -> NOT missing
                "Windows.Media.Transcoding.MediaTranscoder", // unimplemented WinRT class -> MISSING
            ),
            pinvokes = buildList {
                add("CodecNative.dll" to "DecodeFrame")
                if (includeNeonAndMissingExport) {
                    add("CodecNative.dll" to "MissingExportFn")
                }
            },
        )

        val thumbCode = ByteArrayOutputStream().apply {
            // Valid Thumb-16 prologue/body/epilogue: PUSH {r4, lr}; MOVS r0, #1; POP {r4, pc}
            writeU16(0xB510)
            writeU16(0x2001)
            if (includeNeonAndMissingExport) {
                // Unsupported Thumb-2 NEON SIMD instruction: 0xEF00 0x0800 (VADD.I8)
                writeU16(0xEF00)
                writeU16(0x0800)
                // Unsupported Thumb-16 UDF: 0xDE01
                writeU16(0xDE01)
            }
            writeU16(0xBD10)
        }.toByteArray()

        val nativeDll = buildArmNtPeDll(
            dllName = "CodecNative.dll",
            codeBytes = thumbCode,
            imports = buildList {
                add("api-ms-win-core-processthreads-l1-1-1.dll" to "GetCurrentThreadId") // implemented via kernel32
                if (includeNeonAndMissingExport) {
                    add("api-ms-win-core-synch-l1-2-0.dll" to "UnimplementedWin32SyncApi") // unimplemented host export
                    add("MissingTransitive.dll" to "InitCodecCore") // missing transitive native DLL
                }
            },
            exports = listOf("DecodeFrame" to 0x1001),
        )

        val info = WpPackageInfo(
            format = PackageFormat.XAP,
            fileName = "Wp81MediaClient.xap",
            identity = AppIdentity("wp81-media-client", "WP8.1 Media Client", "FixturePublisher", null, "1.0.0.0"),
            framework = FrameworkRequirement(FrameworkType.SILVERLIGHT, "8.1"),
            architecture = CpuArchitecture.ARM,
            dependencies = PackageDependencies(referencedAssemblies = listOf("mscorlib", "Microsoft.Phone")),
            capabilities = listOf("ID_CAP_MEDIALIB_PLAYBACK"),
            screenResolutions = emptyList(),
            entryPoint = "MainPage.xaml",
            iconPath = null,
            nativeBinaries = listOf(
                NativeBinaryInfo("CodecNative.dll", PeMachine.ARM, isManaged = false, ilOnly = false, requires32Bit = true, isDll = true),
            ),
            childPackages = emptyList(),
            fileCount = 2,
            problems = emptyList(),
            isWindowsPhonePackage = true,
        )

        return FixturePackage(
            info = info,
            files = linkedMapOf(
                "Wp81MediaClient.dll" to managedDll,
                "CodecNative.dll" to nativeDll,
            ),
        )
    }

    /**
     * Fixture 2: WP8.1 WinRT APPX declaring multiple native `<InProcessServer>`
     * components (one missing DLL, one missing `DllGetActivationFactory`, one
     * returning `CLASS_E_CLASSNOTAVAILABLE` from ARM Thumb-2 code) + a `.winmd`.
     */
    fun winRtInProcessServerFixture(): FixturePackage {
        val manifestXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <Package xmlns="http://schemas.microsoft.com/appx/2010/manifest">
              <Identity Name="Contoso.WinRtFixture" Publisher="CN=Contoso" Version="1.0.0.0" ProcessorArchitecture="arm" />
              <Properties>
                <DisplayName>WinRT Fixture</DisplayName>
                <PublisherDisplayName>Contoso</PublisherDisplayName>
              </Properties>
              <Extensions>
                <Extension Category="windows.activatableClass.inProcessServer">
                  <InProcessServer>
                    <Path>FailingFactory.dll</Path>
                    <ActivatableClass ActivatableClassId="Contoso.Native.FailingComponent" ThreadingModel="both" />
                  </InProcessServer>
                </Extension>
                <Extension Category="windows.activatableClass.inProcessServer">
                  <InProcessServer>
                    <Path>NoExportServer.dll</Path>
                    <ActivatableClass ActivatableClassId="Contoso.Native.NoFactoryComponent" ThreadingModel="both" />
                  </InProcessServer>
                </Extension>
                <Extension Category="windows.activatableClass.inProcessServer">
                  <InProcessServer>
                    <Path>MissingServer.dll</Path>
                    <ActivatableClass ActivatableClassId="Contoso.Native.MissingDllComponent" ThreadingModel="both" />
                  </InProcessServer>
                </Extension>
              </Extensions>
            </Package>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        // Thumb-2 DllGetActivationFactory that returns CLASS_E_CLASSNOTAVAILABLE (0x80040111):
        // MOVW r0, #0x0111  -> 0xF240 0x1011
        // MOVT r0, #0x8004  -> 0xF2C8 0x0004
        // BX lr             -> 0x4770
        val failingFactoryCode = ByteArrayOutputStream().apply {
            writeU16(0xF240); writeU16(0x1011)
            writeU16(0xF2C8); writeU16(0x0004)
            writeU16(0x4770)
        }.toByteArray()

        val failingFactoryDll = buildArmNtPeDll(
            dllName = "FailingFactory.dll",
            codeBytes = failingFactoryCode,
            imports = emptyList(),
            exports = listOf("DllGetActivationFactory" to 0x1001),
        )

        val noExportDll = buildArmNtPeDll(
            dllName = "NoExportServer.dll",
            codeBytes = ByteArrayOutputStream().apply { writeU16(0x2001); writeU16(0x4770) }.toByteArray(),
            imports = emptyList(),
            exports = listOf("SomeOtherExport" to 0x1001),
        )

        val winmdBytes = buildMinimalWinMd(
            assemblyName = "Contoso.Native",
            namespace = "Contoso.Native",
            className = "FailingComponent",
        )

        val info = WpPackageInfo(
            format = PackageFormat.APPX,
            fileName = "ContosoWinRtFixture.appx",
            identity = AppIdentity("Contoso.WinRtFixture", "WinRT Fixture", "Contoso", null, "1.0.0.0"),
            framework = FrameworkRequirement(FrameworkType.WINRT, "8.1"),
            architecture = CpuArchitecture.ARM,
            dependencies = PackageDependencies(),
            capabilities = emptyList(),
            screenResolutions = emptyList(),
            entryPoint = "Contoso.App",
            iconPath = null,
            nativeBinaries = listOf(
                NativeBinaryInfo("FailingFactory.dll", PeMachine.ARM, isManaged = false, ilOnly = false, requires32Bit = true, isDll = true),
                NativeBinaryInfo("NoExportServer.dll", PeMachine.ARM, isManaged = false, ilOnly = false, requires32Bit = true, isDll = true),
            ),
            childPackages = emptyList(),
            fileCount = 4,
            problems = emptyList(),
            isWindowsPhonePackage = true,
        )

        return FixturePackage(
            info = info,
            files = linkedMapOf(
                "AppxManifest.xml" to manifestXml,
                "Contoso.Native.winmd" to winmdBytes,
                "FailingFactory.dll" to failingFactoryDll,
                "NoExportServer.dll" to noExportDll,
            ),
        )
    }

    // -------------------------------------------------------------------------
    // Minimal genuine PE32/ARMNT and ECMA-335 builders for regression fixtures
    // -------------------------------------------------------------------------

    fun buildArmNtPeDll(
        dllName: String,
        codeBytes: ByteArray,
        imports: List<Pair<String, String>>,
        exports: List<Pair<String, Int>>,
    ): ByteArray {
        val textRva = 0x1000
        val rdataRva = 0x2000
        val textOff = 0x200
        val rdataOff = 0x400

        // Build .rdata: Export Directory (if any) + Import Directory (if any)
        val rdata = ByteArray(0x1000)
        val rb = ByteBuffer.wrap(rdata).order(ByteOrder.LITTLE_ENDIAN)
        var cursor = 0

        var exportDirRva = 0
        var exportDirSize = 0
        if (exports.isNotEmpty()) {
            exportDirRva = rdataRva + cursor
            val dirOff = cursor
            cursor += 40
            val dllNameOff = cursor
            putCString(rdata, dllNameOff, dllName)
            cursor += dllName.length + 1
            cursor = align4(cursor)

            val eatOff = cursor; cursor += exports.size * 4
            val enptOff = cursor; cursor += exports.size * 4
            val eotOff = cursor; cursor += align4(exports.size * 2)

            for ((i, pair) in exports.withIndex()) {
                val (expName, expRva) = pair
                rb.putInt(eatOff + i * 4, expRva)
                rb.putShort(eotOff + i * 2, i.toShort())
                val nameOff = cursor
                putCString(rdata, nameOff, expName)
                cursor = align4(cursor + expName.length + 1)
                rb.putInt(enptOff + i * 4, rdataRva + nameOff)
            }

            rb.putInt(dirOff + 12, rdataRva + dllNameOff) // Name RVA
            rb.putInt(dirOff + 16, 1) // Base ordinal
            rb.putInt(dirOff + 20, exports.size) // NumberOfFunctions
            rb.putInt(dirOff + 24, exports.size) // NumberOfNames
            rb.putInt(dirOff + 28, rdataRva + eatOff)
            rb.putInt(dirOff + 32, rdataRva + enptOff)
            rb.putInt(dirOff + 36, rdataRva + eotOff)
            exportDirSize = cursor - dirOff
        }

        var importDirRva = 0
        var importDirSize = 0
        if (imports.isNotEmpty()) {
            val grouped = imports.groupBy({ it.first }, { it.second })
            importDirRva = rdataRva + cursor
            val descOff = cursor
            cursor += (grouped.size + 1) * 20
            var descIdx = 0
            for ((modName, syms) in grouped) {
                val modNameOff = cursor
                putCString(rdata, modNameOff, modName)
                cursor = align4(cursor + modName.length + 1)

                val iltOff = cursor
                cursor += (syms.size + 1) * 4
                val iatOff = cursor
                cursor += (syms.size + 1) * 4

                for ((i, sym) in syms.withIndex()) {
                    val hintNameOff = cursor
                    rb.putShort(hintNameOff, 0)
                    putCString(rdata, hintNameOff + 2, sym)
                    cursor = align4(cursor + 2 + sym.length + 1)
                    rb.putInt(iltOff + i * 4, rdataRva + hintNameOff)
                    rb.putInt(iatOff + i * 4, rdataRva + hintNameOff)
                }

                val d = descOff + descIdx * 20
                rb.putInt(d + 0, rdataRva + iltOff) // OriginalFirstThunk
                rb.putInt(d + 12, rdataRva + modNameOff) // Name
                rb.putInt(d + 16, rdataRva + iatOff) // FirstThunk
                descIdx++
            }
            importDirSize = (grouped.size + 1) * 20
        }

        val totalFileSize = rdataOff + 0x1000
        val pe = ByteArray(totalFileSize)
        val bb = ByteBuffer.wrap(pe).order(ByteOrder.LITTLE_ENDIAN)

        // DOS header
        pe[0] = 'M'.code.toByte(); pe[1] = 'Z'.code.toByte()
        bb.putInt(0x3C, 0x80)

        // PE header at 0x80
        val peOff = 0x80
        bb.putInt(peOff, 0x00004550) // "PE\0\0"
        bb.putShort(peOff + 4, 0x01C4.toShort()) // IMAGE_FILE_MACHINE_ARMNT
        bb.putShort(peOff + 6, 2) // NumberOfSections
        bb.putShort(peOff + 20, 224) // SizeOfOptionalHeader
        bb.putShort(peOff + 22, 0x2102.toShort()) // EXECUTABLE | 32BIT | DLL

        // Optional header (PE32)
        val opt = peOff + 24
        bb.putShort(opt + 0, 0x010B) // PE32 magic
        bb.putInt(opt + 16, 0) // AddressOfEntryPoint (0 -> no DllMain needed)
        bb.putInt(opt + 28, 0x10000000) // ImageBase
        bb.putInt(opt + 32, 0x1000) // SectionAlignment
        bb.putInt(opt + 36, 0x200) // FileAlignment
        bb.putInt(opt + 56, 0x3000) // SizeOfImage
        bb.putInt(opt + 60, 0x200) // SizeOfHeaders
        bb.putInt(opt + 92, 16) // NumberOfRvaAndSizes

        // Data directories
        val dd = opt + 96
        bb.putInt(dd + 0, exportDirRva); bb.putInt(dd + 4, exportDirSize)
        bb.putInt(dd + 8, importDirRva); bb.putInt(dd + 12, importDirSize)

        // Section 1: .text
        val sec1 = opt + 224
        putCString(pe, sec1, ".text")
        bb.putInt(sec1 + 8, codeBytes.size) // VirtualSize
        bb.putInt(sec1 + 12, textRva)
        bb.putInt(sec1 + 16, 0x200) // SizeOfRawData
        bb.putInt(sec1 + 20, textOff)
        bb.putInt(sec1 + 36, 0x60000020) // CNT_CODE | MEM_EXECUTE | MEM_READ

        // Section 2: .rdata
        val sec2 = sec1 + 40
        putCString(pe, sec2, ".rdata")
        bb.putInt(sec2 + 8, 0x1000)
        bb.putInt(sec2 + 12, rdataRva)
        bb.putInt(sec2 + 16, 0x1000)
        bb.putInt(sec2 + 20, rdataOff)
        bb.putInt(sec2 + 36, 0x40000040) // CNT_INITIALIZED_DATA | MEM_READ

        System.arraycopy(codeBytes, 0, pe, textOff, minOf(codeBytes.size, 0x200))
        System.arraycopy(rdata, 0, pe, rdataOff, 0x1000)
        return pe
    }

    fun buildManagedAssemblyPe(
        assemblyName: String,
        assemblyRefs: List<String>,
        typeRefs: List<String>,
        pinvokes: List<Pair<String, String>>,
        isWinMd: Boolean = false,
        typeDefNamespace: String? = null,
        typeDefName: String? = null,
    ): ByteArray {
        val strHeap = ByteArrayOutputStream().apply { write(0) }
        val strMap = LinkedHashMap<String, Int>()
        fun intern(s: String): Int = strMap.getOrPut(s) {
            val idx = strHeap.size()
            strHeap.write(s.toByteArray(StandardCharsets.UTF_8))
            strHeap.write(0)
            idx
        }

        val modNameIdx = intern("$assemblyName.dll")
        val asmNameIdx = intern(assemblyName)
        val typeRefIndices = typeRefs.map { tr ->
            val ns = tr.substringBeforeLast('.', "")
            val nm = tr.substringAfterLast('.')
            intern(ns) to intern(nm)
        }
        val tdNsIdx = typeDefNamespace?.let { intern(it) } ?: 0
        val tdNmIdx = typeDefName?.let { intern(it) } ?: 0
        val uniquePinvokeMods = pinvokes.map { it.first }.distinct()
        val modRefIndices = uniquePinvokeMods.map { intern(it) }
        val implMapEntries = pinvokes.map { (mod, fn) ->
            (uniquePinvokeMods.indexOf(mod) + 1) to intern(fn)
        }
        val asmRefIndices = assemblyRefs.map { intern(it) }

        val tables = ByteArrayOutputStream()
        // #~ header (24 bytes)
        tables.writeU32(0) // Reserved
        tables.write(2); tables.write(0) // Major/Minor 2.0
        tables.write(0) // HeapSizes (all 2-byte indices)
        tables.write(1) // Reserved

        var validMask = 0L
        fun mark(tbl: Int) { validMask = validMask or (1L shl tbl) }
        mark(0x00) // Module
        if (typeRefIndices.isNotEmpty()) mark(0x01) // TypeRef
        if (typeDefName != null) mark(0x02) // TypeDef
        if (modRefIndices.isNotEmpty()) mark(0x1A) // ModuleRef
        if (implMapEntries.isNotEmpty()) mark(0x1C) // ImplMap
        mark(0x20) // Assembly
        if (asmRefIndices.isNotEmpty()) mark(0x23) // AssemblyRef

        tables.writeU64(validMask)
        tables.writeU64(0L) // Sorted

        // Row counts in ascending table ID order
        tables.writeU32(1) // Module
        if (typeRefIndices.isNotEmpty()) tables.writeU32(typeRefIndices.size)
        if (typeDefName != null) tables.writeU32(1)
        if (modRefIndices.isNotEmpty()) tables.writeU32(modRefIndices.size)
        if (implMapEntries.isNotEmpty()) tables.writeU32(implMapEntries.size)
        tables.writeU32(1) // Assembly
        if (asmRefIndices.isNotEmpty()) tables.writeU32(asmRefIndices.size)

        // Module row (10 bytes): Generation(2), Name(2), Mvid(2), EncId(2), EncBaseId(2)
        tables.writeU16(0); tables.writeU16(modNameIdx); tables.writeU16(1); tables.writeU16(0); tables.writeU16(0)

        // TypeRef rows (6 bytes): ResolutionScope(2), Name(2), Namespace(2)
        for ((nsIdx, nmIdx) in typeRefIndices) {
            tables.writeU16(0); tables.writeU16(nmIdx); tables.writeU16(nsIdx)
        }

        // TypeDef row (14 bytes) if requested (for minimal .winmd)
        if (typeDefName != null) {
            val flags = if (isWinMd) 0x00004101 else 0x00000001 // Public | Sealed | WindowsRuntime
            tables.writeU32(flags)
            tables.writeU16(tdNmIdx)
            tables.writeU16(tdNsIdx)
            tables.writeU16(0) // Extends
            tables.writeU16(1) // FieldList
            tables.writeU16(1) // MethodList
        }

        // ModuleRef rows (2 bytes): Name(2)
        for (idx in modRefIndices) tables.writeU16(idx)

        // ImplMap rows (8 bytes): MappingFlags(2), MemberForwarded(2), ImportName(2), ImportScope(2)
        for ((modRef1Based, fnIdx) in implMapEntries) {
            tables.writeU16(0); tables.writeU16(0); tables.writeU16(fnIdx); tables.writeU16(modRef1Based)
        }

        // Assembly row (22 bytes): HashAlgId(4), Ver(8), Flags(4), PublicKey(2), Name(2), Culture(2)
        tables.writeU32(0x8004)
        tables.writeU16(1); tables.writeU16(0); tables.writeU16(0); tables.writeU16(0)
        tables.writeU32(0)
        tables.writeU16(0); tables.writeU16(asmNameIdx); tables.writeU16(0)

        // AssemblyRef rows (20 bytes): Ver(8), Flags(4), PubKey(2), Name(2), Culture(2), HashVal(2)
        for (idx in asmRefIndices) {
            tables.writeU16(1); tables.writeU16(0); tables.writeU16(0); tables.writeU16(0)
            tables.writeU32(0)
            tables.writeU16(0); tables.writeU16(idx); tables.writeU16(0); tables.writeU16(0)
        }

        val tablesBytes = pad4(tables.toByteArray())
        val stringsBytes = pad4(strHeap.toByteArray())
        val guidBytes = ByteArray(16)
        val blobBytes = byteArrayOf(0, 0, 0, 0)

        // Metadata root (BSJB)
        val verString = if (isWinMd) "WindowsRuntime 1.3;CLR v4.0.30319" else "v4.0.30319"
        val verBytes = pad4(verString.toByteArray(StandardCharsets.UTF_8) + byteArrayOf(0))
        val streamHeaders = listOf(
            "#~" to tablesBytes,
            "#Strings" to stringsBytes,
            "#GUID" to guidBytes,
            "#Blob" to blobBytes,
        )
        val mdRootHeaderSize = 16 + verBytes.size + 4 + streamHeaders.sumOf { (n, _) -> 8 + align4(n.length + 1) }
        val mdOut = ByteArrayOutputStream()
        mdOut.writeU32(0x424A5342) // BSJB
        mdOut.writeU16(1); mdOut.writeU16(1)
        mdOut.writeU32(0)
        mdOut.writeU32(verBytes.size)
        mdOut.write(verBytes)
        mdOut.writeU16(0) // Flags
        mdOut.writeU16(streamHeaders.size)

        var streamOff = mdRootHeaderSize
        for ((name, data) in streamHeaders) {
            mdOut.writeU32(streamOff)
            mdOut.writeU32(data.size)
            val nb = pad4(name.toByteArray(StandardCharsets.US_ASCII) + byteArrayOf(0))
            mdOut.write(nb)
            streamOff += data.size
        }
        for ((_, data) in streamHeaders) mdOut.write(data)
        val mdBytes = mdOut.toByteArray()

        // Wrap inside a minimal PE32 with a single .text section containing CLI header + metadata
        val textRva = 0x2000
        val textOff = 0x200
        val cliHeaderSize = 72
        val rawSecSize = maxOf(0x200, ((cliHeaderSize + mdBytes.size + 0x1FF) / 0x200) * 0x200)
        val pe = ByteArray(textOff + rawSecSize)
        val bb = ByteBuffer.wrap(pe).order(ByteOrder.LITTLE_ENDIAN)

        pe[0] = 'M'.code.toByte(); pe[1] = 'Z'.code.toByte()
        bb.putInt(0x3C, 0x80)
        val peOff = 0x80
        bb.putInt(peOff, 0x00004550)
        bb.putShort(peOff + 4, 0x014C) // AnyCPU / I386 ILONLY
        bb.putShort(peOff + 6, 1) // 1 section
        bb.putShort(peOff + 20, 224)
        bb.putShort(peOff + 22, 0x2102.toShort())

        val opt = peOff + 24
        bb.putShort(opt + 0, 0x010B)
        bb.putInt(opt + 28, 0x10000000)
        bb.putInt(opt + 32, 0x2000)
        bb.putInt(opt + 36, 0x200)
        bb.putInt(opt + 56, textRva + rawSecSize + 0x2000)
        bb.putInt(opt + 60, 0x200)
        bb.putInt(opt + 92, 16)
        // CLR Data Directory (index 14)
        bb.putInt(opt + 96 + 14 * 8, textRva)
        bb.putInt(opt + 96 + 14 * 8 + 4, cliHeaderSize)

        val sec = opt + 224
        putCString(pe, sec, ".text")
        bb.putInt(sec + 8, cliHeaderSize + mdBytes.size)
        bb.putInt(sec + 12, textRva)
        bb.putInt(sec + 16, rawSecSize)
        bb.putInt(sec + 20, textOff)
        bb.putInt(sec + 36, 0x60000020)

        // CLI header at textOff
        bb.putInt(textOff + 0, cliHeaderSize)
        bb.putShort(textOff + 4, 2); bb.putShort(textOff + 6, 5)
        bb.putInt(textOff + 8, textRva + cliHeaderSize) // Metadata RVA
        bb.putInt(textOff + 12, mdBytes.size) // Metadata Size
        bb.putInt(textOff + 16, 1) // COMIMAGE_FLAGS_ILONLY

        System.arraycopy(mdBytes, 0, pe, textOff + cliHeaderSize, mdBytes.size)
        return pe
    }

    fun buildMinimalWinMd(assemblyName: String, namespace: String, className: String): ByteArray =
        buildManagedAssemblyPe(
            assemblyName = assemblyName,
            assemblyRefs = listOf("Windows.Foundation"),
            typeRefs = emptyList(),
            pinvokes = emptyList(),
            isWinMd = true,
            typeDefNamespace = namespace,
            typeDefName = className,
        )

    private fun putCString(buf: ByteArray, offset: Int, text: String) {
        val bytes = text.toByteArray(StandardCharsets.US_ASCII)
        System.arraycopy(bytes, 0, buf, offset, bytes.size)
        buf[offset + bytes.size] = 0
    }

    private fun align4(v: Int): Int = (v + 3) and 3.inv()
    private fun pad4(b: ByteArray): ByteArray = if (b.size % 4 == 0) b else b + ByteArray(4 - (b.size % 4))

    private fun ByteArrayOutputStream.writeU16(v: Int) {
        write(v and 0xFF)
        write((v ushr 8) and 0xFF)
    }

    private fun ByteArrayOutputStream.writeU32(v: Int) {
        write(v and 0xFF)
        write((v ushr 8) and 0xFF)
        write((v ushr 16) and 0xFF)
        write((v ushr 24) and 0xFF)
    }

    private fun ByteArrayOutputStream.writeU64(v: Long) {
        writeU32(v.toInt())
        writeU32((v ushr 32).toInt())
    }
}
