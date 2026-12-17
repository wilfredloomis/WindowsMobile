package org.lumiax.runtimes.winrt.abi

import org.lumiax.emulator.memory.PagedGuestMemory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * 128-bit Windows Runtime / COM GUID with little-endian ABI layout and RFC 4122
 * UUIDv5 parameterized interface IID (PIID) derivation.
 */
class WinRtGuid(
    val data1: Int,
    val data2: Short,
    val data3: Short,
    data4: ByteArray,
) {
    val data4: ByteArray = data4.copyOf()

    init {
        require(data4.size == 8) { "GUID data4 must be exactly 8 bytes" }
    }

    /** Serializes to standard 16-byte Windows ABI layout (Data1/Data2/Data3 LE, Data4 big-endian bytes). */
    fun toLittleEndianBytes(): ByteArray {
        val buf = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(data1)
        buf.putShort(data2)
        buf.putShort(data3)
        buf.put(data4)
        return buf.array()
    }

    /** Serializes to RFC 4122 big-endian network byte order (used for UUIDv5 hashing). */
    fun toBigEndianBytes(): ByteArray {
        val buf = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(data1)
        buf.putShort(data2)
        buf.putShort(data3)
        buf.put(data4)
        return buf.array()
    }

    fun writeToMemory(memory: PagedGuestMemory, address: Int) {
        memory.writeBytes(address, toLittleEndianBytes())
    }

    override fun toString(): String {
        val d1 = (data1.toLong() and 0xFFFFFFFFL).toString(16).padStart(8, '0')
        val d2 = (data2.toInt() and 0xFFFF).toString(16).padStart(4, '0')
        val d3 = (data3.toInt() and 0xFFFF).toString(16).padStart(4, '0')
        val d4a = ((data4[0].toInt() and 0xFF) shl 8 or (data4[1].toInt() and 0xFF)).toString(16).padStart(4, '0')
        val d4b = buildString(12) {
            for (i in 2 until 8) {
                append((data4[i].toInt() and 0xFF).toString(16).padStart(2, '0'))
            }
        }
        return "{$d1-$d2-$d3-$d4a-$d4b}"
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WinRtGuid) return false
        return data1 == other.data1 &&
            data2 == other.data2 &&
            data3 == other.data3 &&
            data4.contentEquals(other.data4)
    }

    override fun hashCode(): Int {
        var result = data1
        result = 31 * result + data2
        result = 31 * result + data3
        result = 31 * result + data4.contentHashCode()
        return result
    }

    companion object {
        /** Official Microsoft WinRT Parameterized Interface Namespace GUID (`11f47ad5-7b73-42c0-abae-878b1e16adee`). */
        val WINRT_PINTERFACE_NAMESPACE: WinRtGuid = parse("11f47ad5-7b73-42c0-abae-878b1e16adee")

        val IID_IUNKNOWN: WinRtGuid = parse("00000000-0000-0000-c000-000000000046")
        val IID_IINSPECTABLE: WinRtGuid = parse("af86e2e0-b12d-4c6a-9c5a-d7aa65101e90")
        val IID_IACTIVATION_FACTORY: WinRtGuid = parse("00000035-0000-0000-c000-000000000046")
        val IID_IAGILE_OBJECT: WinRtGuid = parse("94ea2b94-e9cc-49e0-c0ff-ee64ca8f5b90")

        fun parse(text: String): WinRtGuid {
            val hex = text.trim().removePrefix("{").removeSuffix("}").replace("-", "")
            require(hex.length == 32) { "Invalid GUID string: $text" }
            val d1 = hex.substring(0, 8).toLong(16).toInt()
            val d2 = hex.substring(8, 12).toInt(16).toShort()
            val d3 = hex.substring(12, 16).toInt(16).toShort()
            val d4 = ByteArray(8) { idx ->
                hex.substring(16 + idx * 2, 18 + idx * 2).toInt(16).toByte()
            }
            return WinRtGuid(d1, d2, d3, d4)
        }

        fun fromLittleEndianBytes(bytes: ByteArray, offset: Int = 0): WinRtGuid {
            require(offset >= 0 && offset + 16 <= bytes.size) { "Need 16 bytes for GUID" }
            val buf = ByteBuffer.wrap(bytes, offset, 16).order(ByteOrder.LITTLE_ENDIAN)
            val d1 = buf.int
            val d2 = buf.short
            val d3 = buf.short
            val d4 = ByteArray(8)
            buf.get(d4)
            return WinRtGuid(d1, d2, d3, d4)
        }

        fun readFromMemory(memory: PagedGuestMemory, address: Int): WinRtGuid =
            fromLittleEndianBytes(memory.readBytes(address, 16))

        /**
         * Computes the WinRT Parameterized Interface IID (PIID) per the Windows Runtime
         * specification using SHA-1 UUIDv5 over `WINRT_PINTERFACE_NAMESPACE` and
         * `pinterface({genericPiid};arg1;arg2;...)`.
         */
        fun forParameterizedInterface(genericPiid: WinRtGuid, typeSignatures: List<String>): WinRtGuid {
            require(typeSignatures.isNotEmpty()) { "Parameterized interface requires at least one type argument" }
            val signature = buildString {
                append("pinterface(")
                append(genericPiid.toString().lowercase())
                for (arg in typeSignatures) {
                    append(';')
                    append(arg)
                }
                append(')')
            }
            return fromSha1Signature(signature)
        }

        /** Computes a WinRT UUIDv5 from any canonical WinRT type signature string. */
        fun fromSha1Signature(signature: String): WinRtGuid {
            val md = MessageDigest.getInstance("SHA-1")
            md.update(WINRT_PINTERFACE_NAMESPACE.toBigEndianBytes())
            md.update(signature.toByteArray(StandardCharsets.UTF_8))
            val hash = md.digest()
            // RFC 4122 version 5 (SHA-1) & variant 10xx
            hash[6] = ((hash[6].toInt() and 0x0F) or 0x50).toByte()
            hash[8] = ((hash[8].toInt() and 0x3F) or 0x80).toByte()
            val buf = ByteBuffer.wrap(hash, 0, 16).order(ByteOrder.BIG_ENDIAN)
            val d1 = buf.int
            val d2 = buf.short
            val d3 = buf.short
            val d4 = ByteArray(8)
            buf.get(d4)
            return WinRtGuid(d1, d2, d3, d4)
        }
    }
}

/**
 * Standard COM / Windows Runtime HRESULT codes and bidirectional exception translation.
 */
object WinRtHResult {
    const val S_OK: Int = 0x00000000
    const val S_FALSE: Int = 0x00000001
    const val E_NOTIMPL: Int = 0x80004001.toInt()
    const val E_NOINTERFACE: Int = 0x80004002.toInt()
    const val E_POINTER: Int = 0x80004003.toInt()
    const val E_ABORT: Int = 0x80004004.toInt()
    const val E_FAIL: Int = 0x80004005.toInt()
    const val E_UNEXPECTED: Int = 0x8000FFFF.toInt()
    const val E_ACCESSDENIED: Int = 0x80070005.toInt()
    const val E_HANDLE: Int = 0x80070006.toInt()
    const val E_OUTOFMEMORY: Int = 0x8007000E.toInt()
    const val E_INVALIDARG: Int = 0x80070057.toInt()
    const val E_BOUNDS: Int = 0x8000000B.toInt()
    const val E_CHANGED_STATE: Int = 0x8000000C.toInt()
    const val E_ILLEGAL_STATE_CHANGE: Int = 0x8000000D.toInt()
    const val E_ILLEGAL_METHOD_CALL: Int = 0x8000000E.toInt()
    const val E_ILLEGAL_DELEGATE_ASSIGNMENT: Int = 0x80000018.toInt()
    const val REGDB_E_CLASSNOTREG: Int = 0x80040154.toInt()
    const val CLASS_E_CLASSNOTAVAILABLE: Int = 0x80040111.toInt()
    const val RO_E_METADATA_NAME_NOT_FOUND: Int = 0x8000000F.toInt()

    fun succeeded(hr: Int): Boolean = hr >= 0
    fun failed(hr: Int): Boolean = hr < 0

    fun format(hr: Int): String = "0x${hr.toUInt().toString(16).uppercase().padStart(8, '0')}"

    fun fromThrowable(t: Throwable): Int = when (t) {
        is WinRtException -> t.hresult
        is UnsupportedOperationException -> E_NOTIMPL
        is IndexOutOfBoundsException -> E_BOUNDS
        is IllegalArgumentException -> E_INVALIDARG
        is NullPointerException -> E_POINTER
        is SecurityException -> E_ACCESSDENIED
        is OutOfMemoryError -> E_OUTOFMEMORY
        is IllegalStateException -> E_ILLEGAL_METHOD_CALL
        else -> E_FAIL
    }

    fun toException(hr: Int, message: String? = null): WinRtException =
        WinRtException(hr, message ?: describe(hr))

    fun describe(hr: Int): String = when (hr) {
        S_OK -> "S_OK"
        S_FALSE -> "S_FALSE"
        E_NOTIMPL -> "E_NOTIMPL"
        E_NOINTERFACE -> "E_NOINTERFACE"
        E_POINTER -> "E_POINTER"
        E_ABORT -> "E_ABORT"
        E_FAIL -> "E_FAIL"
        E_UNEXPECTED -> "E_UNEXPECTED"
        E_ACCESSDENIED -> "E_ACCESSDENIED"
        E_HANDLE -> "E_HANDLE"
        E_OUTOFMEMORY -> "E_OUTOFMEMORY"
        E_INVALIDARG -> "E_INVALIDARG"
        E_BOUNDS -> "E_BOUNDS"
        E_CHANGED_STATE -> "E_CHANGED_STATE"
        E_ILLEGAL_STATE_CHANGE -> "E_ILLEGAL_STATE_CHANGE"
        E_ILLEGAL_METHOD_CALL -> "E_ILLEGAL_METHOD_CALL"
        E_ILLEGAL_DELEGATE_ASSIGNMENT -> "E_ILLEGAL_DELEGATE_ASSIGNMENT"
        REGDB_E_CLASSNOTREG -> "REGDB_E_CLASSNOTREG"
        CLASS_E_CLASSNOTAVAILABLE -> "CLASS_E_CLASSNOTAVAILABLE"
        RO_E_METADATA_NAME_NOT_FOUND -> "RO_E_METADATA_NAME_NOT_FOUND"
        else -> "HRESULT(${format(hr)})"
    }
}

class WinRtException(
    val hresult: Int,
    message: String = WinRtHResult.describe(hresult),
    cause: Throwable? = null,
) : RuntimeException("$message (${WinRtHResult.format(hresult)})", cause)

/**
 * Immutable Windows Runtime HSTRING descriptor backed by a UTF-16LE buffer in guest memory.
 */
data class WinRtHString(
    val handle: Int,
    val value: String,
    val bufferAddress: Int,
    val isReference: Boolean = false,
) {
    val length: Int get() = value.length
    val isEmpty: Boolean get() = value.isEmpty()
}

/**
 * Manages Windows Runtime `HSTRING` allocations (`WindowsCreateString`, `WindowsDuplicateString`,
 * `WindowsDeleteString`, `WindowsGetStringRawBuffer`, `WindowsConcatString`, `WindowsCompareStringOrdinal`)
 * backed by real UTF-16LE buffers in [PagedGuestMemory].
 */
class WinRtHStringTable(
    private val memory: PagedGuestMemory = PagedGuestMemory(),
) {
    private data class Entry(
        val hstring: WinRtHString,
        val refCount: AtomicInteger,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<Int, Entry>()

    /**
     * Allocates a guest-memory HSTRING using the exact ABI layout shared with `NativeProcess`:
     * `[0] = refCount (u32; 0x7FFFFFFF for fast-pass reference)`, `[4] = length (u32 UTF-16 code units)`,
     * `[8..] = UTF-16LE chars + NUL`. The returned handle IS the real guest heap address.
     */
    private fun allocateGuestHString(value: String, isReference: Boolean): Pair<Int, Int> {
        val utf16 = value.toByteArray(StandardCharsets.UTF_16LE)
        val block = memory.heapAllocator.allocate(8 + utf16.size + 2)
        if (block == 0) return WinRtHResult.E_OUTOFMEMORY to 0
        val initialRef = if (isReference) FAST_PASS_REF_SENTINEL else 1
        memory.writeU32(block, initialRef)
        memory.writeU32(block + 4, value.length)
        if (utf16.isNotEmpty()) {
            memory.writeBytes(block + 8, utf16)
        }
        memory.writeU16(block + 8 + utf16.size, 0)
        synchronized(lock) {
            entries[block] = Entry(
                hstring = WinRtHString(
                    handle = block,
                    value = value,
                    bufferAddress = block + 8,
                    isReference = isReference,
                ),
                refCount = AtomicInteger(1),
            )
        }
        return WinRtHResult.S_OK to block
    }

    /** Creates a new reference-counted HSTRING (returns 0 for empty string per WinRT ABI). */
    fun createString(value: String?): Pair<Int, Int> {
        if (value.isNullOrEmpty()) return WinRtHResult.S_OK to 0
        return allocateGuestHString(value, isReference = false)
    }

    /** Creates a fast-pass HSTRING reference (not heap-freed by DeleteString). */
    fun createStringReference(value: String?): Pair<Int, Int> {
        if (value.isNullOrEmpty()) return WinRtHResult.S_OK to 0
        return allocateGuestHString(value, isReference = true)
    }

    fun duplicateString(handle: Int): Pair<Int, Int> {
        if (handle == 0) return WinRtHResult.S_OK to 0
        val refCopyValue: String? = synchronized(lock) {
            val entry = entries[handle]
            if (entry != null) {
                if (entry.hstring.isReference) {
                    entry.hstring.value
                } else {
                    val newRc = entry.refCount.incrementAndGet()
                    if (memory.isMapped(handle, 4)) memory.writeU32(handle, newRc)
                    return WinRtHResult.S_OK to handle
                }
            } else {
                null
            }
        }
        if (refCopyValue != null) return createString(refCopyValue)
        // Native-created HSTRING in guest memory
        if (!memory.isMapped(handle, 8)) return WinRtHResult.E_INVALIDARG to 0
        val rc = memory.readU32(handle)
        if (rc == FAST_PASS_REF_SENTINEL) {
            return createString(readGuestHStringOrNull(handle))
        }
        memory.writeU32(handle, rc + 1)
        return WinRtHResult.S_OK to handle
    }

    fun deleteString(handle: Int): Int {
        if (handle == 0) return WinRtHResult.S_OK
        val toFreeAddr: Int? = synchronized(lock) {
            val entry = entries[handle]
            if (entry != null) {
                if (entry.hstring.isReference) return WinRtHResult.S_OK
                val rem = entry.refCount.decrementAndGet()
                if (rem <= 0) {
                    entries.remove(handle)
                    handle
                } else {
                    if (memory.isMapped(handle, 4)) memory.writeU32(handle, rem)
                    null
                }
            } else {
                null
            }
        }
        if (toFreeAddr != null) {
            memory.heapAllocator.free(toFreeAddr)
            return WinRtHResult.S_OK
        }
        // Check if this handle was allocated natively in guest memory
        val wasTracked = synchronized(lock) { entries.containsKey(handle) }
        if (!wasTracked && memory.isMapped(handle, 8)) {
            val rc = memory.readU32(handle)
            if (rc != FAST_PASS_REF_SENTINEL) {
                val rem = rc - 1
                if (rem <= 0) {
                    memory.heapAllocator.free(handle)
                } else {
                    memory.writeU32(handle, rem)
                }
            }
        }
        return WinRtHResult.S_OK
    }

    fun getString(handle: Int): String {
        if (handle == 0) return ""
        synchronized(lock) {
            entries[handle]?.hstring?.value?.let { return it }
        }
        return readGuestHStringOrNull(handle) ?: ""
    }

    fun getRawBuffer(handle: Int): Pair<Int, Int> {
        if (handle == 0) return 0 to 0
        synchronized(lock) {
            entries[handle]?.hstring?.let { return it.bufferAddress to it.length }
        }
        if (!memory.isMapped(handle, 8)) return 0 to 0
        val len = memory.readU32(handle + 4).coerceAtLeast(0)
        return (handle + 8) to len
    }

    fun getLength(handle: Int): Int {
        if (handle == 0) return 0
        synchronized(lock) {
            entries[handle]?.hstring?.let { return it.length }
        }
        if (!memory.isMapped(handle, 8)) return 0
        return memory.readU32(handle + 4).coerceAtLeast(0)
    }

    fun isEmpty(handle: Int): Boolean = getLength(handle) == 0

    fun concatStrings(leftHandle: Int, rightHandle: Int): Pair<Int, Int> {
        val combined = getString(leftHandle) + getString(rightHandle)
        return createString(combined)
    }

    fun compareOrdinal(leftHandle: Int, rightHandle: Int): Int {
        val cmp = getString(leftHandle).compareTo(getString(rightHandle))
        return when {
            cmp < 0 -> -1
            cmp > 0 -> 1
            else -> 0
        }
    }

    fun refCount(handle: Int): Int {
        if (handle == 0) return 0
        synchronized(lock) {
            entries[handle]?.refCount?.get()?.let { return it }
        }
        return if (memory.isMapped(handle, 4)) memory.readU32(handle) else 0
    }

    private fun readGuestHStringOrNull(handle: Int): String? {
        if (handle == 0 || !memory.isMapped(handle, 8)) return null
        val len = memory.readU32(handle + 4)
        if (len <= 0 || len > MAX_HSTRING_CHARS) return ""
        val byteLen = len * 2
        if (!memory.isMapped(handle + 8, byteLen)) return null
        return String(memory.readBytes(handle + 8, byteLen), StandardCharsets.UTF_16LE)
    }

    companion object {
        const val FAST_PASS_REF_SENTINEL: Int = 0x7FFFFFFF
        private const val MAX_HSTRING_CHARS: Int = 1_048_576
    }
}

/** WinRT `TrustLevel` enumeration (`IInspectable::GetTrustLevel`). */
enum class TrustLevel(val abiValue: Int) {
    BASE_TRUST(0),
    PARTIAL_TRUST(1),
    FULL_TRUST(2),
}

/** COM `IUnknown` ABI contract. */
interface WinRtUnknown {
    val refCount: Int
    fun queryInterface(iid: WinRtGuid): Pair<Int, Any?>
    fun addRef(): Int
    fun release(): Int
}

/** WinRT `IInspectable` ABI contract. */
interface WinRtInspectable : WinRtUnknown {
    fun getIids(): List<WinRtGuid>
    fun getRuntimeClassName(): String
    fun getTrustLevel(): TrustLevel
}

/** WinRT `IActivationFactory` ABI contract. */
interface WinRtActivationFactory : WinRtInspectable {
    fun activateInstance(): Pair<Int, WinRtInspectable?>
}

/**
 * Thread-safe base implementation of `IUnknown` and `IInspectable` with atomic
 * reference counting, interface table dispatch, and final-release cleanup hook.
 */
open class BaseWinRtObject(
    private val className: String,
    private val trustLevel: TrustLevel = TrustLevel.BASE_TRUST,
) : WinRtInspectable {
    private val refs = AtomicInteger(1)
    private val interfaceMap = LinkedHashMap<WinRtGuid, Any>()

    override val refCount: Int get() = refs.get()

    protected fun registerInterface(iid: WinRtGuid, target: Any = this) {
        interfaceMap[iid] = target
    }

    override fun queryInterface(iid: WinRtGuid): Pair<Int, Any?> {
        val target = when (iid) {
            WinRtGuid.IID_IUNKNOWN, WinRtGuid.IID_IINSPECTABLE -> this
            else -> interfaceMap[iid]
        } ?: return WinRtHResult.E_NOINTERFACE to null
        addRef()
        return WinRtHResult.S_OK to target
    }

    override fun addRef(): Int = refs.incrementAndGet()

    override fun release(): Int {
        val remaining = refs.decrementAndGet()
        if (remaining == 0) {
            onFinalRelease()
        }
        return remaining.coerceAtLeast(0)
    }

    protected open fun onFinalRelease() {}

    override fun getIids(): List<WinRtGuid> = interfaceMap.keys.toList()

    override fun getRuntimeClassName(): String = className

    override fun getTrustLevel(): TrustLevel = trustLevel
}
