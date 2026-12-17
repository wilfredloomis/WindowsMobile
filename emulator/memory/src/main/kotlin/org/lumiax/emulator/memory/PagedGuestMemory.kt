package org.lumiax.emulator.memory

import java.nio.charset.StandardCharsets

class GuestMemoryFaultException(val address: Int, message: String) :
    RuntimeException("Memory fault at 0x${address.toUInt().toString(16).padStart(8, '0')}: $message")

/**
 * Sandboxed 32-bit paged virtual address space for Phase 9 user-mode ARM32
 * execution. Memory is allocated lazily in 4 KB pages up to [maxPages], with
 * per-page Read/Write/Execute permission bits.
 */
class PagedGuestMemory(
    private val maxPages: Int = DEFAULT_MAX_PAGES,
) {
    private class Page(var permissions: Int, val bytes: ByteArray = ByteArray(PAGE_SIZE))

    private val pages = HashMap<Int, Page>()
    val heapAllocator: GuestHeapAllocator = GuestHeapAllocator(this, DEFAULT_HEAP_BASE, DEFAULT_HEAP_LIMIT)
    private val virtualRegions = java.util.TreeMap<Int, Int>()
    private val guestPageBudget = maxPages.also { require(it > 0) }

    val allocatedPageCount: Int @Synchronized get() = pages.size
    val allocatedBytes: Long @Synchronized get() = pages.size.toLong() * PAGE_SIZE

    @Synchronized
    fun mapRegion(baseAddress: Int, sizeBytes: Int, permissions: Int = PERM_READ or PERM_WRITE) {
        require(sizeBytes >= 0) { "Region size cannot be negative" }
        if (sizeBytes == 0) return
        val range = pageRange(baseAddress, sizeBytes) ?: throw GuestMemoryFaultException(baseAddress, "Invalid region")
        if (virtualRegions.any { (base, size) -> base ushr PAGE_SHIFT <= range.last &&
                (base + size - 1) ushr PAGE_SHIFT >= range.first }) {
            throw GuestMemoryFaultException(baseAddress, "Reserved virtual region")
        }
        mapPages(range, permissions, merge = true)
    }

    private fun mapPages(range: IntRange, permissions: Int, merge: Boolean) {
        if (range.count { it !in pages } > guestPageBudget - pages.size) {
            throw GuestMemoryFaultException(range.first shl PAGE_SHIFT, "Guest memory page limit exceeded")
        }
        for (index in range) {
            val existing = pages[index]
            if (existing == null) pages[index] = Page(permissions)
            else if (merge) existing.permissions = existing.permissions or permissions
        }
    }

    private fun pageRange(address: Int, size: Int): IntRange? {
        val base = address.toUInt().toLong()
        val end = base + size.toLong()
        if (size <= 0 || end > 0x1_0000_0000L) return null
        return (base ushr PAGE_SHIFT).toInt()..((end - 1) ushr PAGE_SHIFT).toInt()
    }

    /** True when every page covering `[address, address + size)` is mapped. */
    @Synchronized
    fun isMapped(address: Int, sizeBytes: Int): Boolean =
        sizeBytes == 0 || pageRange(address, sizeBytes)?.all { it in pages } == true

    @Synchronized
    fun setPermissions(baseAddress: Int, sizeBytes: Int, permissions: Int) {
        pageRange(baseAddress, sizeBytes)?.forEach { pages[it]?.permissions = permissions }
    }

    @Synchronized
    fun unmapRegion(baseAddress: Int, sizeBytes: Int) {
        pageRange(baseAddress, sizeBytes)?.forEach { pages.remove(it) }
    }

    fun allocateHeap(sizeBytes: Int, zeroInitialize: Boolean = true, heapHandle: Int = GuestHeapAllocator.DEFAULT_HEAP_HANDLE): Int {
        require(sizeBytes > 0) { "Allocation size must be positive" }
        val addr = heapAllocator.allocate(sizeBytes, zeroInitialize, heapHandle)
        if (addr == 0) {
            throw GuestMemoryFaultException(DEFAULT_HEAP_BASE, "Guest heap exhausted")
        }
        return addr
    }

    fun freeHeap(address: Int, heapHandle: Int = GuestHeapAllocator.DEFAULT_HEAP_HANDLE): Boolean =
        heapAllocator.free(address, heapHandle)

    fun reallocateHeap(address: Int, newSizeBytes: Int, zeroInitialize: Boolean = false, heapHandle: Int = GuestHeapAllocator.DEFAULT_HEAP_HANDLE): Int =
        heapAllocator.reallocate(address, newSizeBytes, zeroInitialize, heapHandle)

    fun heapBlockSize(address: Int, heapHandle: Int = GuestHeapAllocator.DEFAULT_HEAP_HANDLE): Int = heapAllocator.blockSize(address, heapHandle)

    /** Internal stacks use the same bounded guest-only arena, but are not owned by VirtualFree. */
    @Synchronized
    fun virtualAlloc(sizeBytes: Int, permissions: Int = PERM_READ or PERM_WRITE): Int =
        allocateVirtual(0, sizeBytes, reserve = true, commit = true, permissions = permissions, internal = true)

    private val internalRegions = HashSet<Int>()

    @Synchronized
    fun allocateVirtual(address: Int, size: Int, reserve: Boolean, commit: Boolean, permissions: Int, internal: Boolean = false): Int {
        if (size <= 0 || !reserve && !commit || permissions and (PERM_READ or PERM_WRITE).inv() != 0) return 0
        if (!reserve && address != 0) {
            val (base, range) = findVirtualRange(address, size) ?: return 0
            if (base in internalRegions) return 0
            return try { mapPages(range, permissions, false); range.first shl PAGE_SHIFT }
            catch (_: GuestMemoryFaultException) { 0 }
        }
        val base = if (address == 0) findReservation(size) else address and -ALLOCATION_GRANULARITY
        if (base == 0) return 0
        val end = if (address == 0) base.toLong() + size else address.toUInt().toLong() + size
        val roundedEnd = (end + PAGE_MASK) and -PAGE_SIZE.toLong()
        if (base.toLong() < DEFAULT_VIRTUAL_BASE || roundedEnd > DEFAULT_VIRTUAL_LIMIT || roundedEnd <= base) return 0
        val regionSize = (roundedEnd - base).toInt()
        val range = pageRange(base, regionSize) ?: return 0
        if (virtualRegions.floorEntry(base)?.let { it.key + it.value > base } == true ||
            virtualRegions.ceilingKey(base)?.let { it < roundedEnd } == true || range.any { it in pages }) return 0
        try { if (commit) mapPages(range, permissions, false) } catch (_: GuestMemoryFaultException) { return 0 }
        virtualRegions[base] = regionSize
        if (internal) internalRegions += base
        return base
    }

    private fun findReservation(size: Int): Int {
        val aligned = (size.toLong() + PAGE_MASK) and -PAGE_SIZE.toLong()
        var cursor = DEFAULT_VIRTUAL_BASE
        while (cursor + aligned <= DEFAULT_VIRTUAL_LIMIT) {
            val base = cursor.toInt()
            val existing = virtualRegions.floorEntry(base)
            val next = virtualRegions.ceilingEntry(base)
            val collisionEnd = when {
                existing != null && existing.key + existing.value > base -> existing.key + existing.value
                next != null && next.key < cursor + aligned -> next.key + next.value
                else -> {
                    val page = pageRange(base, aligned.toInt())!!.firstOrNull { it in pages } ?: return base
                    (page + 1) shl PAGE_SHIFT
                }
            }
            cursor = (collisionEnd.toLong() + ALLOCATION_GRANULARITY - 1) and -ALLOCATION_GRANULARITY.toLong()
        }
        return 0
    }

    private fun findVirtualRange(address: Int, size: Int): Pair<Int, IntRange>? {
        val range = pageRange(address, size) ?: return null
        val first = range.first shl PAGE_SHIFT
        val last = range.last shl PAGE_SHIFT
        val region = virtualRegions.floorEntry(first) ?: return null
        if (last >= region.key + region.value) return null
        return region.key to range
    }

    @Synchronized
    fun releaseVirtual(address: Int): Boolean = if (address in internalRegions) false else releaseRegion(address)

    @Synchronized
    fun virtualFree(baseAddress: Int): Boolean = releaseRegion(baseAddress)

    private fun releaseRegion(base: Int): Boolean {
        val size = virtualRegions.remove(base) ?: return false
        internalRegions.remove(base)
        unmapRegion(base, size)
        return true
    }

    @Synchronized
    fun decommitVirtual(address: Int, size: Int): Boolean {
        val (base, range) = findVirtualRange(address, size) ?: return false
        if (base in internalRegions) return false
        range.forEach { pages.remove(it) }
        return true
    }

    /** Returns old permissions if the full range and optional output word are valid. */
    @Synchronized
    fun protectVirtual(address: Int, size: Int, permissions: Int, outputOld: Pair<Int, (Int) -> Int>? = null): Int? {
        val (base, range) = findVirtualRange(address, size) ?: return null
        if (base in internalRegions || permissions and (PERM_READ or PERM_WRITE).inv() != 0 || range.any { it !in pages }) return null
        val old = pages.getValue(range.first).permissions
        if (outputOld != null) {
            val (outputAddress, encode) = outputOld
            if (!canWrite(outputAddress, 4)) return null
            writeU32(outputAddress, encode(old))
        }
        range.forEach { pages.getValue(it).permissions = permissions }
        return old
    }

    private fun canWrite(address: Int, size: Int): Boolean = pageRange(address, size)?.let { range ->
        range.first > 0 && range.all { (pages[it]?.permissions ?: 0) and PERM_WRITE != 0 }
    } == true

    @Synchronized
    fun readU8(address: Int, requireExec: Boolean = false): Int {
        val page = pageFor(address, if (requireExec) PERM_EXEC else PERM_READ)
        return page.bytes[address and PAGE_MASK].toInt() and 0xff
    }

    @Synchronized
    fun readU16(address: Int, requireExec: Boolean = false): Int =
        readU8(address, requireExec) or (readU8(address + 1, requireExec) shl 8)

    @Synchronized
    fun readU32(address: Int, requireExec: Boolean = false): Int =
        readU8(address, requireExec) or
            (readU8(address + 1, requireExec) shl 8) or
            (readU8(address + 2, requireExec) shl 16) or
            (readU8(address + 3, requireExec) shl 24)

    @Synchronized
    fun writeU8(address: Int, value: Int) {
        val page = pageFor(address, PERM_WRITE)
        page.bytes[address and PAGE_MASK] = (value and 0xff).toByte()
    }

    @Synchronized
    fun writeU16(address: Int, value: Int) {
        writeU8(address, value)
        writeU8(address + 1, value ushr 8)
    }

    @Synchronized
    fun writeU32(address: Int, value: Int) {
        writeU8(address, value)
        writeU8(address + 1, value ushr 8)
        writeU8(address + 2, value ushr 16)
        writeU8(address + 3, value ushr 24)
    }

    @Synchronized
    fun readU64(address: Int): Long {
        val lo = readU32(address).toLong() and 0xFFFFFFFFL
        val hi = readU32(address + 4).toLong() and 0xFFFFFFFFL
        return lo or (hi shl 32)
    }

    @Synchronized
    fun writeU64(address: Int, value: Long) {
        writeU32(address, value.toInt())
        writeU32(address + 4, (value ushr 32).toInt())
    }

    /** Atomically adds [delta] to the 32-bit word at [address] and returns the updated value. */
    @Synchronized
    fun atomicAddU32(address: Int, delta: Int): Int {
        val updated = readU32(address) + delta
        writeU32(address, updated)
        return updated
    }

    /** Atomically swaps the 32-bit word at [address] with [newValue] and returns the previous value. */
    @Synchronized
    fun atomicExchangeU32(address: Int, newValue: Int): Int {
        val previous = readU32(address)
        writeU32(address, newValue)
        return previous
    }

    /** Atomically compares [address] against [expected], stores [desired] if equal, and returns the previous value. */
    @Synchronized
    fun atomicCompareExchangeU32(address: Int, expected: Int, desired: Int): Int {
        val previous = readU32(address)
        if (previous == expected) {
            writeU32(address, desired)
        }
        return previous
    }

    /** Atomically compares 64-bit value at [address] against [expected], stores [desired] if equal, and returns previous. */
    @Synchronized
    fun atomicCompareExchangeU64(address: Int, expected: Long, desired: Long): Long {
        val previous = readU64(address)
        if (previous == expected) {
            writeU64(address, desired)
        }
        return previous
    }

    @Synchronized
    fun atomicOrU32(address: Int, mask: Int): Int {
        val previous = readU32(address)
        writeU32(address, previous or mask)
        return previous
    }

    @Synchronized
    fun atomicAndU32(address: Int, mask: Int): Int {
        val previous = readU32(address)
        writeU32(address, previous and mask)
        return previous
    }

    @Synchronized
    fun atomicXorU32(address: Int, mask: Int): Int {
        val previous = readU32(address)
        writeU32(address, previous xor mask)
        return previous
    }

    @Synchronized
    fun writeBytes(address: Int, data: ByteArray, offset: Int = 0, length: Int = data.size - offset) {
        for (i in 0 until length) {
            writeU8(address + i, data[offset + i].toInt() and 0xff)
        }
    }

    @Synchronized
    fun readBytes(address: Int, length: Int): ByteArray {
        val out = ByteArray(length)
        for (i in 0 until length) {
            out[i] = readU8(address + i).toByte()
        }
        return out
    }

    @Synchronized
    fun readCStringAscii(address: Int, maxLen: Int = 4096): String {
        if (address == 0) return ""
        val out = ByteArray(maxLen)
        var len = 0
        while (len < maxLen) {
            val b = readU8(address + len)
            if (b == 0) break
            out[len++] = b.toByte()
        }
        return String(out, 0, len, StandardCharsets.UTF_8)
    }

    @Synchronized
    fun readCStringUtf16Le(address: Int, maxChars: Int = 2048): String {
        if (address == 0) return ""
        val sb = StringBuilder()
        var pos = 0
        while (pos < maxChars) {
            val ch = readU16(address + pos * 2)
            if (ch == 0) break
            sb.append(ch.toChar())
            pos++
        }
        return sb.toString()
    }

    @Synchronized
    fun writeCStringAscii(address: Int, text: String): Int {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        writeBytes(address, bytes)
        writeU8(address + bytes.size, 0)
        return bytes.size + 1
    }

    @Synchronized
    fun writeCStringUtf16Le(address: Int, text: String): Int {
        val bytes = text.toByteArray(StandardCharsets.UTF_16LE)
        writeBytes(address, bytes)
        writeU16(address + bytes.size, 0)
        return bytes.size + 2
    }

    private fun pageFor(address: Int, requiredPerm: Int): Page {
        if ((address and 0xfffff000.toInt()) == 0) {
            throw GuestMemoryFaultException(address, "Null page dereference")
        }
        val pageIndex = address ushr PAGE_SHIFT
        val page = pages[pageIndex]
            ?: throw GuestMemoryFaultException(address, "Unmapped page")
        if ((page.permissions and requiredPerm) != requiredPerm) {
            throw GuestMemoryFaultException(address, "Permission violation (required=$requiredPerm, actual=${page.permissions})")
        }
        return page
    }

    companion object {
        const val PAGE_SHIFT = 12
        const val PAGE_SIZE = 1 shl PAGE_SHIFT // 4096
        const val PAGE_MASK = PAGE_SIZE - 1
        const val ALLOCATION_GRANULARITY = 64 * 1024

        const val PERM_READ = 1
        const val PERM_WRITE = 2
        const val PERM_EXEC = 4

        const val DEFAULT_MAX_PAGES = 16_384 // 64 MB cap per guest process
        const val DEFAULT_HEAP_BASE = 0x20000000
        const val DEFAULT_HEAP_LIMIT = 0x40000000L
        const val DEFAULT_VIRTUAL_BASE = 0x40000000L
        const val DEFAULT_VIRTUAL_LIMIT = 0x60000000L
        const val DEFAULT_STACK_BASE = 0x7FF00000
        const val DEFAULT_STACK_SIZE = 256 * 1024
        const val DEFAULT_STACK_TOP = DEFAULT_STACK_BASE + DEFAULT_STACK_SIZE - 16
        const val THUNK_REGION_BASE = 0xFE000000.toInt()
    }
}
