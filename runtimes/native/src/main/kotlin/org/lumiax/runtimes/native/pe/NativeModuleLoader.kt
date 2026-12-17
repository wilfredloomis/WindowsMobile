package org.lumiax.runtimes.native.pe

import org.lumiax.emulator.cpu.arm.ArmCpu
import org.lumiax.emulator.memory.PagedGuestMemory

/** A host function exposed to guest ARM code through an import thunk. */
data class NativeImportTarget(
    val label: String,
    val handler: (ArmCpu) -> Unit,
    val dataAddress: Int?,
) {
    constructor(label: String, handler: (ArmCpu) -> Unit) : this(label, handler, null)
}

/** Resolves a PE import (`KERNEL32.dll!Sleep`) to a host implementation. */
fun interface NativeImportResolver {
    fun resolve(module: String, name: String?, ordinal: Int?): NativeImportTarget
}

/** One resolved import together with the SVC thunk id that reaches it. */
data class ResolvedImport(
    val thunkId: Int,
    val label: String,
    val handler: (ArmCpu) -> Unit,
)

/** A PE image mapped into guest memory. */
class LoadedNativeModule(
    val image: NativePeImage,
    val baseAddress: Int,
    val entryPoint: Int,
    val importThunks: Map<Int, ResolvedImport>,
    val exportsByName: Map<String, Int>,
    val exportsByOrdinal: Map<Int, Int>,
    val moduleName: String,
    val forwardedExportsByName: Map<String, String> = emptyMap(),
    val forwardedExportsByOrdinal: Map<Int, String> = emptyMap(),
    val tlsCallbackAddresses: List<Int> = emptyList(),
    val mappedSize: Int = image.sizeOfImage,
) {
    fun exportAddress(name: String): Int? = exportsByName[name] ?: exportsByName.entries
        .firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    fun exportAddressByOrdinal(ordinal: Int): Int? = exportsByOrdinal[ordinal]

    fun forwardedExport(name: String): String? = forwardedExportsByName[name] ?: forwardedExportsByName.entries
        .firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    fun forwardedExportByOrdinal(ordinal: Int): String? = forwardedExportsByOrdinal[ordinal]
}

/**
 * Maps native PE32 ARM/ARMNT images into a [PagedGuestMemory] address space,
 * applies base relocations (including ARM and Thumb-2 MOV32 pairs), patches
 * normal and delay-loaded import tables with `SVC` thunks, preserves ordinal
 * and forwarded export metadata, extracts relocated TLS callback addresses,
 * and supports clean unmapping.
 */
class NativeModuleLoader(private val memory: PagedGuestMemory) {
    private var nextImageBase: Int = DEFAULT_NEXT_IMAGE_BASE
    private var thunkSlotsUsed = 0
    /** Guards thunk slot allocation and the RWX->RX page flip: guest threads may install host thunks concurrently. */
    private val thunkLock = Any()
    private val mappedThunkPages = LinkedHashSet<Int>()

    fun load(
        bytes: ByteArray,
        resolver: NativeImportResolver,
        preferredBase: Int? = null,
        moduleName: String? = null,
    ): LoadedNativeModule = load(NativePeImage.parse(bytes), resolver, preferredBase, moduleName)

    fun load(
        image: NativePeImage,
        resolver: NativeImportResolver,
        preferredBase: Int? = null,
        moduleName: String? = null,
    ): LoadedNativeModule {
        if (image.hasClrHeader) {
            throw NativeImageException("Managed (CLR) image: load it with the Silverlight runtime instead")
        }
        if (!image.isArm) {
            throw NativeImageException("Unsupported machine type 0x${image.machine.toString(16)}: LumiaX emulates ARM only")
        }
        if (image.sizeOfImage <= 0) throw NativeImageException("Invalid SizeOfImage")

        val base = chooseImageBase(preferredBase ?: image.imageBase, image.sizeOfImage)
        // Map writable while relocations and the IAT are patched, then restore
        // each section's real permissions.
        mapImage(image, base)
        applyRelocations(image, base)
        val allImports = image.imports + image.delayImports
        val thunks = installImportThunks(allImports, base, resolver)
        applyFinalPermissions(image, base)

        val exportsByName = LinkedHashMap<String, Int>()
        val exportsByOrdinal = LinkedHashMap<Int, Int>()
        val forwardedByName = LinkedHashMap<String, String>()
        val forwardedByOrdinal = LinkedHashMap<Int, String>()
        for (export in image.exports) {
            if (export.forwarder != null) {
                export.name?.let { forwardedByName[it] = export.forwarder }
                forwardedByOrdinal[export.ordinal] = export.forwarder
                continue
            }
            val address = base + export.rva
            export.name?.let { exportsByName[it] = address }
            exportsByOrdinal[export.ordinal] = address
        }

        val tlsCallbacks = image.tlsDirectory?.callbackRvas?.map { rva -> base + rva }.orEmpty()
        val entryAddr = if (image.entryPointRva != 0) base + image.entryPointRva else 0

        return LoadedNativeModule(
            image = image,
            baseAddress = base,
            entryPoint = entryAddr,
            importThunks = thunks,
            exportsByName = exportsByName,
            exportsByOrdinal = exportsByOrdinal,
            moduleName = moduleName ?: "module-${base.toUInt().toString(16)}",
            forwardedExportsByName = forwardedByName,
            forwardedExportsByOrdinal = forwardedByOrdinal,
            tlsCallbackAddresses = tlsCallbacks,
            mappedSize = alignUp(image.sizeOfImage, PagedGuestMemory.PAGE_SIZE),
        )
    }

    /** Unmaps all pages belonging to [module] from guest memory. */
    fun unload(module: LoadedNativeModule) {
        if (module.image.sizeOfHeaders > 0) {
            memory.unmapRegion(module.baseAddress, module.image.sizeOfHeaders)
        }
        for (section in module.image.sections) {
            val size = section.mappedSize
            if (size > 0) {
                memory.unmapRegion(module.baseAddress + section.virtualAddress, size)
            }
        }
    }

    /** Allocates a standalone SVC thunk slot for a dynamic host target (e.g. forwarded export). */
    fun installStandaloneThunk(target: NativeImportTarget): Pair<ResolvedImport, Int> = synchronized(thunkLock) {
        val (id, thunkAddress) = allocateThunkSlot()
        val pageBase = thunkAddress and -PagedGuestMemory.PAGE_SIZE
        memory.setPermissions(
            pageBase,
            PagedGuestMemory.PAGE_SIZE,
            PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE or PagedGuestMemory.PERM_EXEC,
        )
        memory.writeU32(thunkAddress, 0xEF000000.toInt() or id)
        memory.setPermissions(
            pageBase,
            PagedGuestMemory.PAGE_SIZE,
            PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_EXEC,
        )
        ResolvedImport(id, target.label, target.handler) to thunkAddress
    }

    private fun allocateThunkSlot(): Pair<Int, Int> {
        val slot = thunkSlotsUsed++
        if (slot >= MAX_THUNKS) throw NativeImageException("Import thunk limit exceeded")
        // Reserve the final 4-byte slot of page 0 for EXIT_THUNK_ADDRESS.
        val pageIndex = slot / THUNKS_PER_PAGE
        val offsetInPage = (slot % THUNKS_PER_PAGE) * 4
        val pageBase = PagedGuestMemory.THUNK_REGION_BASE + pageIndex * PagedGuestMemory.PAGE_SIZE
        if (mappedThunkPages.add(pageBase)) {
            memory.mapRegion(
                pageBase,
                PagedGuestMemory.PAGE_SIZE,
                PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_EXEC,
            )
        }
        return slot to (pageBase + offsetInPage)
    }

    private fun chooseImageBase(preferred: Int, size: Int): Int {
        val alignedSize = alignUp(size, PagedGuestMemory.PAGE_SIZE)
        if (preferred > 0x1000 && !memory.isMapped(preferred, alignedSize)) return preferred
        var candidate = nextImageBase
        var attempts = 0
        while (memory.isMapped(candidate, alignedSize) && attempts < 4096) {
            candidate += alignUp(alignedSize, 0x10000)
            attempts++
        }
        nextImageBase = candidate + alignUp(alignedSize, 0x10000)
        return candidate
    }

    private fun mapImage(image: NativePeImage, base: Int) {
        if (image.sizeOfHeaders > 0) {
            memory.mapRegion(
                base,
                image.sizeOfHeaders,
                PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE,
            )
            memory.writeBytes(base, image.bytes, 0, image.sizeOfHeaders.coerceAtMost(image.bytes.size))
        }
        for (section in image.sections) {
            val size = section.mappedSize
            if (size <= 0) continue
            memory.mapRegion(
                base + section.virtualAddress,
                size,
                PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE or PagedGuestMemory.PERM_EXEC,
            )
            if (section.rawSize > 0) {
                memory.writeBytes(
                    base + section.virtualAddress,
                    image.bytes,
                    section.rawOffset,
                    section.rawSize.coerceAtMost(size),
                )
            }
        }
    }

    private fun applyFinalPermissions(image: NativePeImage, base: Int) {
        if (image.sizeOfHeaders > 0) {
            memory.setPermissions(base, image.sizeOfHeaders, PagedGuestMemory.PERM_READ)
        }
        for (section in image.sections) {
            val size = section.mappedSize
            if (size <= 0) continue
            var permissions = PagedGuestMemory.PERM_READ
            if (section.isWritable) permissions = permissions or PagedGuestMemory.PERM_WRITE
            if (section.isExecutable || section.containsCode) permissions = permissions or PagedGuestMemory.PERM_EXEC
            memory.setPermissions(base + section.virtualAddress, size, permissions)
        }
    }

    private fun applyRelocations(image: NativePeImage, base: Int) {
        val delta = base - image.imageBase
        if (delta == 0) return
        for ((pageRva, entries) in image.relocations) {
            for ((type, offset) in entries) {
                val address = base + pageRva + offset
                when (type) {
                    0 -> Unit // IMAGE_REL_BASED_ABSOLUTE (padding)
                    1 -> { // IMAGE_REL_BASED_HIGH
                        val value = memory.readU16(address)
                        memory.writeU16(address, value + ((delta ushr 16) and 0xFFFF))
                    }
                    2 -> { // IMAGE_REL_BASED_LOW
                        val value = memory.readU16(address)
                        memory.writeU16(address, value + (delta and 0xFFFF))
                    }
                    3 -> { // IMAGE_REL_BASED_HIGHLOW
                        val value = memory.readU32(address)
                        memory.writeU32(address, value + delta)
                    }
                    5 -> { // IMAGE_REL_BASED_ARM_MOV32 (ARM MOVW + MOVT pair)
                        val movw = memory.readU32(address)
                        val movt = memory.readU32(address + 4)
                        val lo = (((movw ushr 16) and 0xF) shl 12) or (movw and 0xFFF)
                        val hi = (((movt ushr 16) and 0xF) shl 12) or (movt and 0xFFF)
                        val updated = ((hi shl 16) or lo) + delta
                        val newLo = updated and 0xFFFF
                        val newHi = (updated ushr 16) and 0xFFFF
                        val patchedMovw = (movw and 0xFFF0F000.toInt()) or (((newLo ushr 12) and 0xF) shl 16) or (newLo and 0xFFF)
                        val patchedMovt = (movt and 0xFFF0F000.toInt()) or (((newHi ushr 12) and 0xF) shl 16) or (newHi and 0xFFF)
                        memory.writeU32(address, patchedMovw)
                        memory.writeU32(address + 4, patchedMovt)
                    }
                    7 -> { // IMAGE_REL_BASED_THUMB_MOV32 (Thumb-2 MOVW + MOVT pair)
                        val hw1 = memory.readU16(address)
                        val hw2 = memory.readU16(address + 2)
                        val hw3 = memory.readU16(address + 4)
                        val hw4 = memory.readU16(address + 6)
                        val lo = decodeThumbMov16(hw1, hw2)
                        val hi = decodeThumbMov16(hw3, hw4)
                        val updated = ((hi shl 16) or lo) + delta
                        val (pHw1, pHw2) = encodeThumbMov16(hw1, hw2, updated and 0xFFFF)
                        val (pHw3, pHw4) = encodeThumbMov16(hw3, hw4, (updated ushr 16) and 0xFFFF)
                        memory.writeU16(address, pHw1)
                        memory.writeU16(address + 2, pHw2)
                        memory.writeU16(address + 4, pHw3)
                        memory.writeU16(address + 6, pHw4)
                    }
                    else -> throw NativeImageException("Unsupported relocation type $type")
                }
            }
        }
    }

    private fun decodeThumbMov16(hw1: Int, hw2: Int): Int {
        val imm4 = hw1 and 0xF
        val i = (hw1 ushr 10) and 0x1
        val imm3 = (hw2 ushr 12) and 0x7
        val imm8 = hw2 and 0xFF
        return (imm4 shl 12) or (i shl 11) or (imm3 shl 8) or imm8
    }

    private fun encodeThumbMov16(hw1: Int, hw2: Int, imm16: Int): Pair<Int, Int> {
        val imm4 = (imm16 ushr 12) and 0xF
        val i = (imm16 ushr 11) and 0x1
        val imm3 = (imm16 ushr 8) and 0x7
        val imm8 = imm16 and 0xFF
        val newHw1 = (hw1 and 0xFBF0) or (i shl 10) or imm4
        val newHw2 = (hw2 and 0x8F00) or (imm3 shl 12) or imm8
        return newHw1 to newHw2
    }

    private fun installImportThunks(
        imports: List<ImportedSymbol>,
        base: Int,
        resolver: NativeImportResolver,
    ): Map<Int, ResolvedImport> {
        if (imports.isEmpty()) return emptyMap()
        val thunks = LinkedHashMap<Int, ResolvedImport>()
        val touchedPages = LinkedHashSet<Int>()
        for (import in imports) {
            val target = resolver.resolve(import.module, import.name, import.ordinal)
            if (target.dataAddress != null) {
                memory.writeU32(base + import.iatRva, target.dataAddress)
                continue
            }
            // resolver.resolve() above runs outside the lock (it may install host thunks itself);
            // only slot allocation and the page-permission flip are serialised.
            synchronized(thunkLock) {
                val (id, thunkAddress) = allocateThunkSlot()
                val pageBase = thunkAddress and -PagedGuestMemory.PAGE_SIZE
                touchedPages.add(pageBase)
                memory.setPermissions(
                    pageBase,
                    PagedGuestMemory.PAGE_SIZE,
                    PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE or PagedGuestMemory.PERM_EXEC,
                )
                // SVC #id: traps into the host, which dispatches by id.
                memory.writeU32(thunkAddress, 0xEF000000.toInt() or id)
                memory.writeU32(base + import.iatRva, thunkAddress)
                memory.setPermissions(
                    pageBase,
                    PagedGuestMemory.PAGE_SIZE,
                    PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_EXEC,
                )
                thunks[id] = ResolvedImport(id, target.label, target.handler)
            }
        }
        return thunks
    }

    private fun alignUp(value: Int, alignment: Int): Int =
        (value + alignment - 1) / alignment * alignment

    companion object {
        const val DEFAULT_NEXT_IMAGE_BASE = 0x10000000
        private const val THUNKS_PER_PAGE = (PagedGuestMemory.PAGE_SIZE / 4) - 1
        const val MAX_THUNKS = THUNKS_PER_PAGE * 16
    }
}
