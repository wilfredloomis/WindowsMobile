package org.lumiax.runtimes.silverlight.vm

/**
 * Small ring buffer of the most recent distinct BCL host calls made by guest code. Used only to make
 * diagnostics such as "WaitOne idle yield" say what the app was doing just before it got stuck.
 */
internal object HostCallTrail {
    private const val CAPACITY = 48
    private val calls = ArrayDeque<String>()

    fun record(entry: String) {
        synchronized(calls) {
            if (calls.lastOrNull() == entry) return
            if (calls.size >= CAPACITY) calls.removeFirst()
            calls.addLast(entry)
        }
    }

    /** The last [count] entries, oldest first, with common noise (waits/sets) left out. */
    fun recent(count: Int = 10): String = synchronized(calls) {
        calls.filterNot { it.endsWith("::WaitOne") || it.endsWith("::Sleep") }
            .takeLast(count)
            .joinToString(" > ") { it.substringAfterLast('.') }
    }
}

/** Generic method type arguments of the host call being dispatched (e.g. `Enum.TryParse<T>`). */
internal object GenericCallContext {
    @Volatile var typeArguments: List<org.lumiax.runtimes.silverlight.clr.CliTypeTag>? = null
}
