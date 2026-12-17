package org.lumiax.runtimes.winrt.projection

import org.lumiax.runtimes.winrt.abi.BaseWinRtObject
import org.lumiax.runtimes.winrt.abi.WinRtException
import org.lumiax.runtimes.winrt.abi.WinRtGuid
import org.lumiax.runtimes.winrt.abi.WinRtHResult
import org.lumiax.runtimes.winrt.abi.WinRtUnknown
import java.util.concurrent.atomic.AtomicLong

/**
 * Describes a parameterized WinRT generic interface instantiation
 * (e.g. `IVector<String>`, `IMap<String, Int32>`, `TypedEventHandler<Object, String>`)
 * and computes its exact RFC 4122 WinRT Parameterized Interface IID (PIID).
 */
data class WinRtParameterizedType(
    val genericInterfaceName: String,
    val genericPiid: WinRtGuid,
    val typeArgumentSignatures: List<String>,
) {
    val piid: WinRtGuid = WinRtGuid.forParameterizedInterface(genericPiid, typeArgumentSignatures)

    companion object {
        val PIID_IITERATOR: WinRtGuid = WinRtGuid.parse("6a79e863-4300-459a-9966-cbb660963ee1")
        val PIID_IITERABLE: WinRtGuid = WinRtGuid.parse("faa585ea-6214-4217-afda-7f46de5869b3")
        val PIID_IVECTOR_VIEW: WinRtGuid = WinRtGuid.parse("bbe1fa4c-b0e3-4583-baef-1f1b2e483e56")
        val PIID_IVECTOR: WinRtGuid = WinRtGuid.parse("913337e9-11a1-4345-a3a2-4e7f956e222d")
        val PIID_IKEY_VALUE_PAIR: WinRtGuid = WinRtGuid.parse("02b51929-c1c4-4a7e-8940-0312b5c18500")
        val PIID_IMAP_VIEW: WinRtGuid = WinRtGuid.parse("e480ce40-a338-4ada-adcf-272272e48cb9")
        val PIID_IMAP: WinRtGuid = WinRtGuid.parse("3c2925fe-8519-45c1-aa79-197b6718c1c1")
        val PIID_IASYNC_OPERATION: WinRtGuid = WinRtGuid.parse("9fc2b0bb-e446-44e2-aa61-9cab8f636af2")
        val PIID_EVENT_HANDLER: WinRtGuid = WinRtGuid.parse("9de1c535-6ae1-11e0-84e1-18a905bcc53f")
        val PIID_TYPED_EVENT_HANDLER: WinRtGuid = WinRtGuid.parse("9de1c534-6ae1-11e0-84e1-18a905bcc53f")

        /** Maps standard WinRT primitive type names to their ABI signature strings. */
        fun primitiveSignature(typeName: String): String = when (typeName) {
            "Boolean", "System.Boolean" -> "b1"
            "UInt8", "Byte", "System.Byte" -> "u1"
            "Int16", "System.Int16" -> "i2"
            "UInt16", "System.UInt16" -> "u2"
            "Int32", "System.Int32" -> "i4"
            "UInt32", "System.UInt32" -> "u4"
            "Int64", "System.Int64" -> "i8"
            "UInt64", "System.UInt64" -> "u8"
            "Single", "System.Single" -> "f4"
            "Double", "System.Double" -> "f8"
            "Char16", "Char", "System.Char" -> "c2"
            "String", "System.String" -> "string"
            "Guid", "System.Guid" -> "g16"
            "Object", "System.Object" -> "cinterface(IInspectable)"
            else -> typeName
        }

        fun iVector(elementSignature: String): WinRtParameterizedType =
            WinRtParameterizedType("Windows.Foundation.Collections.IVector`1", PIID_IVECTOR, listOf(primitiveSignature(elementSignature)))

        fun iVectorView(elementSignature: String): WinRtParameterizedType =
            WinRtParameterizedType("Windows.Foundation.Collections.IVectorView`1", PIID_IVECTOR_VIEW, listOf(primitiveSignature(elementSignature)))

        fun iIterable(elementSignature: String): WinRtParameterizedType =
            WinRtParameterizedType("Windows.Foundation.Collections.IIterable`1", PIID_IITERABLE, listOf(primitiveSignature(elementSignature)))

        fun iIterator(elementSignature: String): WinRtParameterizedType =
            WinRtParameterizedType("Windows.Foundation.Collections.IIterator`1", PIID_IITERATOR, listOf(primitiveSignature(elementSignature)))

        fun iKeyValuePair(keySig: String, valueSig: String): WinRtParameterizedType =
            WinRtParameterizedType(
                "Windows.Foundation.Collections.IKeyValuePair`2",
                PIID_IKEY_VALUE_PAIR,
                listOf(primitiveSignature(keySig), primitiveSignature(valueSig)),
            )

        fun iMap(keySig: String, valueSig: String): WinRtParameterizedType =
            WinRtParameterizedType(
                "Windows.Foundation.Collections.IMap`2",
                PIID_IMAP,
                listOf(primitiveSignature(keySig), primitiveSignature(valueSig)),
            )

        fun iMapView(keySig: String, valueSig: String): WinRtParameterizedType =
            WinRtParameterizedType(
                "Windows.Foundation.Collections.IMapView`2",
                PIID_IMAP_VIEW,
                listOf(primitiveSignature(keySig), primitiveSignature(valueSig)),
            )

        fun iAsyncOperation(resultSig: String): WinRtParameterizedType =
            WinRtParameterizedType(
                "Windows.Foundation.IAsyncOperation`1",
                PIID_IASYNC_OPERATION,
                listOf(primitiveSignature(resultSig)),
            )

        fun typedEventHandler(senderSig: String, resultSig: String): WinRtParameterizedType =
            WinRtParameterizedType(
                "Windows.Foundation.TypedEventHandler`2",
                PIID_TYPED_EVENT_HANDLER,
                listOf(primitiveSignature(senderSig), primitiveSignature(resultSig)),
            )
    }
}

/** WinRT `Windows.Foundation.Collections.IIterator<T>` projection. */
class WinRtIterator<T>(
    private val items: List<T>,
    elementTypeSignature: String,
) : BaseWinRtObject("Windows.Foundation.Collections.IIterator`1<$elementTypeSignature>") {
    private var index = 0

    init {
        registerInterface(WinRtParameterizedType.iIterator(elementTypeSignature).piid, this)
    }

    val hasCurrent: Boolean get() = index < items.size

    val current: T
        get() {
            if (!hasCurrent) throw WinRtException(WinRtHResult.E_BOUNDS, "Iterator out of bounds")
            return items[index]
        }

    fun moveNext(): Boolean {
        if (index < items.size) index++
        return hasCurrent
    }

    fun getMany(maxCount: Int): List<T> {
        if (maxCount <= 0 || !hasCurrent) return emptyList()
        val end = minOf(items.size, index + maxCount)
        val slice = items.subList(index, end).toList()
        index = end
        return slice
    }
}

/** WinRT `Windows.Foundation.Collections.IVectorView<T>` projection. */
class WinRtVectorView<T>(
    private val snapshot: List<T>,
    private val elementTypeSignature: String,
) : BaseWinRtObject("Windows.Foundation.Collections.IVectorView`1<$elementTypeSignature>") {
    init {
        registerInterface(WinRtParameterizedType.iVectorView(elementTypeSignature).piid, this)
        registerInterface(WinRtParameterizedType.iIterable(elementTypeSignature).piid, this)
    }

    val size: Int get() = snapshot.size

    fun getAt(index: Int): T {
        if (index !in snapshot.indices) throw WinRtException(WinRtHResult.E_BOUNDS, "Index $index out of range 0..${snapshot.size}")
        return snapshot[index]
    }

    fun indexOf(value: T): Pair<Boolean, Int> {
        val idx = snapshot.indexOf(value)
        return if (idx >= 0) true to idx else false to 0
    }

    fun first(): WinRtIterator<T> = WinRtIterator(snapshot, elementTypeSignature)
}

/** WinRT `Windows.Foundation.Collections.IVector<T>` projection. */
class WinRtVector<T>(
    private val elementTypeSignature: String,
    initialItems: Collection<T> = emptyList(),
) : BaseWinRtObject("Windows.Foundation.Collections.IVector`1<$elementTypeSignature>") {
    private val backing = ArrayList<T>(initialItems)

    init {
        registerInterface(WinRtParameterizedType.iVector(elementTypeSignature).piid, this)
        registerInterface(WinRtParameterizedType.iVectorView(elementTypeSignature).piid, this)
        registerInterface(WinRtParameterizedType.iIterable(elementTypeSignature).piid, this)
    }

    val size: Int get() = backing.size

    fun getAt(index: Int): T {
        if (index !in backing.indices) throw WinRtException(WinRtHResult.E_BOUNDS, "Index $index out of range")
        return backing[index]
    }

    fun getView(): WinRtVectorView<T> = WinRtVectorView(backing.toList(), elementTypeSignature)

    fun indexOf(value: T): Pair<Boolean, Int> {
        val idx = backing.indexOf(value)
        return if (idx >= 0) true to idx else false to 0
    }

    fun setAt(index: Int, value: T) {
        if (index !in backing.indices) throw WinRtException(WinRtHResult.E_BOUNDS, "Index $index out of range")
        backing[index] = value
    }

    fun insertAt(index: Int, value: T) {
        if (index < 0 || index > backing.size) throw WinRtException(WinRtHResult.E_BOUNDS, "Index $index out of range")
        backing.add(index, value)
    }

    fun removeAt(index: Int) {
        if (index !in backing.indices) throw WinRtException(WinRtHResult.E_BOUNDS, "Index $index out of range")
        backing.removeAt(index)
    }

    fun append(value: T) {
        backing.add(value)
    }

    fun removeAtEnd() {
        if (backing.isEmpty()) throw WinRtException(WinRtHResult.E_BOUNDS, "Vector is empty")
        backing.removeAt(backing.lastIndex)
    }

    fun clear() = backing.clear()

    fun first(): WinRtIterator<T> = WinRtIterator(backing.toList(), elementTypeSignature)
}

/** WinRT `Windows.Foundation.Collections.IKeyValuePair<K, V>` projection. */
class WinRtKeyValuePair<K, V>(
    val key: K,
    val value: V,
    keySig: String,
    valueSig: String,
) : BaseWinRtObject("Windows.Foundation.Collections.IKeyValuePair`2<$keySig,$valueSig>") {
    init {
        registerInterface(WinRtParameterizedType.iKeyValuePair(keySig, valueSig).piid, this)
    }
}

/** WinRT `Windows.Foundation.Collections.IMapView<K, V>` projection. */
class WinRtMapView<K, V>(
    private val snapshot: Map<K, V>,
    private val keySig: String,
    private val valueSig: String,
) : BaseWinRtObject("Windows.Foundation.Collections.IMapView`2<$keySig,$valueSig>") {
    init {
        registerInterface(WinRtParameterizedType.iMapView(keySig, valueSig).piid, this)
        val kvpSig = "pinterface(${WinRtParameterizedType.PIID_IKEY_VALUE_PAIR.toString().lowercase()};" +
            "${WinRtParameterizedType.primitiveSignature(keySig)};${WinRtParameterizedType.primitiveSignature(valueSig)})"
        registerInterface(WinRtParameterizedType.iIterable(kvpSig).piid, this)
    }

    val size: Int get() = snapshot.size
    fun hasKey(key: K): Boolean = snapshot.containsKey(key)

    fun lookup(key: K): V {
        if (!snapshot.containsKey(key)) throw WinRtException(WinRtHResult.E_BOUNDS, "Key not found: $key")
        @Suppress("UNCHECKED_CAST")
        return snapshot[key] as V
    }

    fun first(): WinRtIterator<WinRtKeyValuePair<K, V>> = WinRtIterator(
        snapshot.entries.map { (k, v) -> WinRtKeyValuePair(k, v, keySig, valueSig) },
        "IKeyValuePair<$keySig,$valueSig>",
    )
}

/** WinRT `Windows.Foundation.Collections.IMap<K, V>` projection. */
class WinRtMap<K, V>(
    private val keySig: String,
    private val valueSig: String,
    initial: Map<K, V> = emptyMap(),
) : BaseWinRtObject("Windows.Foundation.Collections.IMap`2<$keySig,$valueSig>") {
    private val backing = LinkedHashMap<K, V>(initial)

    init {
        registerInterface(WinRtParameterizedType.iMap(keySig, valueSig).piid, this)
        registerInterface(WinRtParameterizedType.iMapView(keySig, valueSig).piid, this)
        val kvpSig = "pinterface(${WinRtParameterizedType.PIID_IKEY_VALUE_PAIR.toString().lowercase()};" +
            "${WinRtParameterizedType.primitiveSignature(keySig)};${WinRtParameterizedType.primitiveSignature(valueSig)})"
        registerInterface(WinRtParameterizedType.iIterable(kvpSig).piid, this)
    }

    val size: Int get() = backing.size
    fun hasKey(key: K): Boolean = backing.containsKey(key)

    fun lookup(key: K): V {
        if (!backing.containsKey(key)) throw WinRtException(WinRtHResult.E_BOUNDS, "Key not found: $key")
        @Suppress("UNCHECKED_CAST")
        return backing[key] as V
    }

    fun getView(): WinRtMapView<K, V> = WinRtMapView(LinkedHashMap(backing), keySig, valueSig)

    /** Inserts or replaces [key]; returns true if an existing entry was replaced (per WinRT `IMap::Insert`). */
    fun insert(key: K, value: V): Boolean {
        val replaced = backing.containsKey(key)
        backing[key] = value
        return replaced
    }

    fun remove(key: K) {
        if (!backing.containsKey(key)) throw WinRtException(WinRtHResult.E_BOUNDS, "Key not found: $key")
        backing.remove(key)
    }

    fun clear() = backing.clear()

    fun first(): WinRtIterator<WinRtKeyValuePair<K, V>> = WinRtIterator(
        backing.entries.map { (k, v) -> WinRtKeyValuePair(k, v, keySig, valueSig) },
        "IKeyValuePair<$keySig,$valueSig>",
    )
}

/** WinRT `EventRegistrationToken` value type. */
data class EventRegistrationToken(val value: Long)

/**
 * WinRT delegate projection implementing `IUnknown` with a specific delegate IID.
 */
class WinRtDelegate<TResult>(
    val delegateIid: WinRtGuid,
    private val handler: (List<Any?>) -> TResult,
) : WinRtUnknown {
    private val refs = java.util.concurrent.atomic.AtomicInteger(1)
    override val refCount: Int get() = refs.get()

    override fun queryInterface(iid: WinRtGuid): Pair<Int, Any?> {
        if (iid == WinRtGuid.IID_IUNKNOWN || iid == delegateIid || iid == WinRtGuid.IID_IAGILE_OBJECT) {
            addRef()
            return WinRtHResult.S_OK to this
        }
        return WinRtHResult.E_NOINTERFACE to null
    }

    override fun addRef(): Int = refs.incrementAndGet()
    override fun release(): Int = refs.decrementAndGet().coerceAtLeast(0)

    fun invoke(vararg args: Any?): TResult = handler(args.toList())
    fun invokeList(args: List<Any?>): TResult = handler(args)
}

/**
 * Token-keyed WinRT event source supporting `TypedEventHandler<TSender, TArgs>`
 * registration (`add`), unregistration (`remove`), and deterministic delivery (`raise`).
 */
class WinRtEventSource<TSender, TArgs> {
    private val nextToken = AtomicLong(1L)
    private val listeners = LinkedHashMap<Long, WinRtDelegate<Unit>>()

    @Synchronized
    fun add(delegate: WinRtDelegate<Unit>): EventRegistrationToken {
        val token = nextToken.getAndIncrement()
        delegate.addRef()
        listeners[token] = delegate
        return EventRegistrationToken(token)
    }

    @Synchronized
    fun remove(token: EventRegistrationToken): Boolean {
        val removed = listeners.remove(token.value) ?: return false
        removed.release()
        return true
    }

    fun raise(sender: TSender, args: TArgs) {
        val snapshot = synchronized(this) { listeners.values.toList() }
        for (listener in snapshot) {
            listener.invoke(sender, args)
        }
    }

    @Synchronized
    fun listenerCount(): Int = listeners.size
}
