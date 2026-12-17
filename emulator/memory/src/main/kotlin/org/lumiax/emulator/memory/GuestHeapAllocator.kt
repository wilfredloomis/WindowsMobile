package org.lumiax.emulator.memory

/**
 * First-fit, coalescing guest heap allocator backed by [PagedGuestMemory].
 *
 * Tracks every allocated and freed block with 16-byte alignment, merges
 * adjacent free blocks on deallocation, reuses freed regions on subsequent
 * allocations, and rejects double-free or unknown-pointer deallocations.
 */
class GuestHeapAllocator(
    private val memory: PagedGuestMemory,
    private val heapBase: Int = PagedGuestMemory.DEFAULT_HEAP_BASE,
    private val heapLimit: Long = PagedGuestMemory.DEFAULT_HEAP_LIMIT,
) {
    private data class Block(
        val address: Int,
        var size: Int,
        var requestedSize: Int = size,
        var free: Boolean,
        var heapHandle: Int = DEFAULT_HEAP_HANDLE,
    )

    /**
     * Byte written over freed payloads. 0xDD (default) catches use-after-free in tests; native
     * guest processes set 0 so code that relies on fresh allocations being zeroed (as with
     * a stock Windows heap) doesn't read poison from reused blocks.
     */
    @Volatile
    var freedScrubByte: Int = 0xDD

    private val blocks = ArrayList<Block>()
    private val liveByAddress = HashMap<Int, Block>()
    private var watermark: Long = heapBase.toLong() and 0xffffffffL

    val liveAllocationCount: Int
        @Synchronized get() = liveByAddress.size

    val liveAllocatedBytes: Long
        @Synchronized get() = liveByAddress.values.sumOf { it.requestedSize.toLong() }

    val freeBlockCount: Int
        @Synchronized get() = blocks.count { it.free }

    @Synchronized
    fun allocate(
        sizeBytes: Int,
        zeroInitialize: Boolean = true,
        heapHandle: Int = DEFAULT_HEAP_HANDLE,
    ): Int {
        if (sizeBytes <= 0) return 0
        val aligned = alignUp(sizeBytes) ?: return 0

        // 1. First-fit reuse from coalesced free list
        for (i in blocks.indices) {
            val block = blocks[i]
            if (block.free && block.size >= aligned) {
                if (block.size - aligned >= MIN_SPLIT_SIZE) {
                    val remainder = Block(
                        address = block.address + aligned,
                        size = block.size - aligned,
                        free = true,
                        heapHandle = DEFAULT_HEAP_HANDLE,
                    )
                    block.size = aligned
                    blocks.add(i + 1, remainder)
                }
                block.requestedSize = sizeBytes
                block.free = false
                block.heapHandle = heapHandle
                liveByAddress[block.address] = block
                if (zeroInitialize) zeroFill(block.address, block.size)
                return block.address
            }
        }

        // 2. Carve new block from heap watermark
        val addr = watermark.toInt()
        val next = watermark + aligned.toLong()
        if (next > heapLimit) {
            return 0
        }
        try {
            memory.mapRegion(addr, aligned, PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE)
        } catch (_: GuestMemoryFaultException) {
            return 0
        }
        if (zeroInitialize) zeroFill(addr, aligned)

        val block = Block(address = addr, size = aligned, requestedSize = sizeBytes, free = false, heapHandle = heapHandle)
        blocks.add(block)
        liveByAddress[addr] = block
        watermark = next
        return addr
    }

    /**
     * Frees a previously allocated block, scrubbing its bytes to catch
     * use-after-free bugs and coalescing adjacent free blocks for reuse.
     *
     * Returns `false` if [address] is not a currently live allocation (e.g.
     * double-free or invalid pointer).
     */
    @Synchronized
    fun free(address: Int, heapHandle: Int? = DEFAULT_HEAP_HANDLE): Boolean {
        if (address == 0) return false
        val block = liveByAddress[address] ?: return false
        if (heapHandle == null || block.heapHandle != heapHandle) {
            return false
        }
        liveByAddress.remove(address)
        block.free = true
        // Scrub freed payload with deterministic poison byte (0xDD)
        for (i in 0 until block.size) {
            memory.writeU8(block.address + i, freedScrubByte)
        }
        coalesceAt(blocks.indexOf(block))
        return true
    }

    @Synchronized
    fun reallocate(
        address: Int,
        newSizeBytes: Int,
        zeroInitialize: Boolean = false,
        heapHandle: Int = DEFAULT_HEAP_HANDLE,
    ): Int {
        if (address == 0) return allocate(newSizeBytes, zeroInitialize, heapHandle)
        if (newSizeBytes < 0) return 0
        val oldBlock = liveByAddress[address]?.takeIf { it.heapHandle == heapHandle } ?: return 0
        if (newSizeBytes == 0) {
            free(address, heapHandle)
            return 0
        }
        val alignedNew = alignUp(newSizeBytes) ?: return 0
        val oldSize = oldBlock.requestedSize
        if (alignedNew <= oldBlock.size) {
            if (zeroInitialize && newSizeBytes > oldSize) zeroFill(address + oldSize, newSizeBytes - oldSize)
            oldBlock.requestedSize = newSizeBytes
            return address
        }
        val newAddr = allocate(newSizeBytes, zeroInitialize = zeroInitialize, heapHandle = heapHandle)
        if (newAddr == 0) return 0
        // Copy at most requested bytes, without a second allocation proportional to the guest block.
        for (i in 0 until oldSize) memory.writeU8(newAddr + i, memory.readU8(address + i))
        free(address, heapHandle)
        return newAddr
    }

    @Synchronized
    fun blockSize(address: Int, heapHandle: Int = DEFAULT_HEAP_HANDLE): Int =
        liveByAddress[address]?.takeIf { it.heapHandle == heapHandle }?.requestedSize ?: -1

    @Synchronized
    fun isLive(address: Int): Boolean = liveByAddress.containsKey(address)

    @Synchronized
    fun destroyHeap(heapHandle: Int): Boolean {
        if (heapHandle == DEFAULT_HEAP_HANDLE) return false
        val owned = liveByAddress.values.filter { it.heapHandle == heapHandle }.map { it.address }
        for (addr in owned) {
            free(addr, heapHandle)
        }
        return true
    }

    private fun coalesceAt(index: Int) {
        if (index < 0 || index >= blocks.size) return
        var idx = index
        // Coalesce with next block if free and contiguous
        while (idx + 1 < blocks.size && blocks[idx + 1].free &&
            blocks[idx].address + blocks[idx].size == blocks[idx + 1].address
        ) {
            blocks[idx].size += blocks[idx + 1].size
            blocks.removeAt(idx + 1)
        }
        // Coalesce with previous block if free and contiguous
        while (idx - 1 >= 0 && blocks[idx - 1].free &&
            blocks[idx - 1].address + blocks[idx - 1].size == blocks[idx].address
        ) {
            blocks[idx - 1].size += blocks[idx].size
            blocks.removeAt(idx)
            idx--
        }
    }

    private fun zeroFill(address: Int, length: Int) {
        for (i in 0 until length) {
            memory.writeU8(address + i, 0)
        }
    }

    private fun alignUp(size: Int): Int? {
        val aligned = (size.toLong() + ALIGNMENT - 1L) and -ALIGNMENT.toLong()
        return aligned.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt()
    }

    companion object {
        const val ALIGNMENT = 16
        const val MIN_SPLIT_SIZE = 32
        const val DEFAULT_HEAP_HANDLE = 0x1000
    }
}
