package org.lumiax.runtime

import java.io.Reader

/** Fixed vocabulary: instrumentation cannot supply guest strings, arguments, or memory. */
enum class TraceCategory { ASSEMBLY, CIL, REFLECTION, XAML, NETWORK, NATIVE, MEMORY, SYNC, EXCEPTION, LIFECYCLE }
enum class TraceStage(val category: TraceCategory) {
    ASSEMBLY_LOAD(TraceCategory.ASSEMBLY), METHOD_ENTER(TraceCategory.CIL), INSTRUCTION(TraceCategory.CIL),
    REFLECTION_CALL(TraceCategory.REFLECTION), XAML_PARSE(TraceCategory.XAML), XAML_TREE(TraceCategory.XAML),
    REQUEST(TraceCategory.NETWORK), RESPONSE(TraceCategory.NETWORK), CALLBACK(TraceCategory.NETWORK),
    NATIVE_IMAGE(TraceCategory.NATIVE), NATIVE_IMPORT(TraceCategory.NATIVE), NATIVE_RUN(TraceCategory.NATIVE),
    ALLOCATE(TraceCategory.MEMORY), FREE(TraceCategory.MEMORY), MEMORY_FAULT(TraceCategory.MEMORY),
    EVENT_SIGNAL(TraceCategory.SYNC), WAIT(TraceCategory.SYNC), EXCEPTION_DISPATCH(TraceCategory.EXCEPTION),
    COMPATIBILITY_GAP(TraceCategory.CIL), START(TraceCategory.LIFECYCLE), SUSPEND(TraceCategory.LIFECYCLE), RESUME(TraceCategory.LIFECYCLE), CLOSE(TraceCategory.LIFECYCLE),
}
enum class TraceOutcome { BEGIN, OK, FAILED, DENIED, CANCELLED, TIMEOUT, HANDLED, PROPAGATED, STEP, SKIPPED }
/** Static codes only. Never expose file names, guest strings, exceptions or arguments. */
enum class TraceReason { NONE, REQUIRED_FILE_MISSING, REQUIRED_IMAGE_UNREADABLE, MANIFEST_UNREADABLE, MANAGED_LOAD_FAILED,
    ENTRY_ASSEMBLY_MISSING, NATIVE_IMAGE_SKIPPED, RESOURCE_IMAGE_SKIPPED, UNCLASSIFIED_IMAGE_SKIPPED,
    UNSUPPORTED_API, UNSUPPORTED_INSTRUCTION, PAGE_XAML_MISSING }
data class TraceEvent(val sequence: Long, val stage: TraceStage, val outcome: TraceOutcome,
    val reason: TraceReason = TraceReason.NONE) {
    val category: TraceCategory get() = stage.category
    internal val actionable: Boolean get() = when (stage) {
        TraceStage.ASSEMBLY_LOAD, TraceStage.START, TraceStage.XAML_PARSE, TraceStage.XAML_TREE,
        TraceStage.COMPATIBILITY_GAP -> outcome == TraceOutcome.FAILED
        else -> false
    }
}
data class RuntimeTraceSnapshot(val dropped: Long, val events: List<TraceEvent>) {
    /** First retained failure for each stage, in order; not necessarily fatal. */
    val firstFailures: List<TraceEvent> get() = events.filter { it.actionable }.distinctBy { it.stage }

    /** Versioned local text export. No paths, URLs, identifiers, timestamps, payloads or exception messages. */
    fun export(): String = buildString {
        appendLine("LUMIAX_TRACE_V2 $dropped")
        for (event in events) appendLine("${event.sequence} ${event.stage.name} ${event.outcome.name} ${event.reason.name}")
    }
}

/** Optional per-session recorder. Reserve limited slots for first failures in distinct stages. */
class RuntimeTrace(private val capacity: Int = 512, private val includeInstructions: Boolean = false) {
    init { require(capacity in 1..MAX_EVENTS) }
    private val recent = ArrayDeque<TraceEvent>(capacity)
    private val firstFailures = LinkedHashMap<TraceStage, TraceEvent>()
    private val protectedCapacity = (capacity / 4).coerceIn(1, 8)
    private var sequence = 0L
    private var dropped = 0L

    fun record(stage: TraceStage, outcome: TraceOutcome, reason: TraceReason = TraceReason.NONE) {
        if (stage == TraceStage.INSTRUCTION && !includeInstructions) return
        synchronized(this) {
            val event = TraceEvent(++sequence, stage, outcome, reason)
            val pin = event.actionable && firstFailures.size < protectedCapacity && stage !in firstFailures
            if (pin) firstFailures[stage] = event else recent.addLast(event)
            if (recent.size + firstFailures.size > capacity) {
                recent.removeFirst()
                dropped++
            }
        }
    }

    @Synchronized fun snapshot(): RuntimeTraceSnapshot =
        RuntimeTraceSnapshot(dropped, (firstFailures.values + recent).sortedBy { it.sequence })

    companion object {
        const val MAX_EVENTS = 4096
        /** Playback parses records only; it never runs guest code or performs traced actions. */
        fun playback(input: Reader): RuntimeTraceSnapshot {
            fun readLine(): String? = buildString {
                while (true) {
                    val next = input.read()
                    if (next == -1 || next == '\n'.code) {
                        if (next == -1 && isEmpty()) return null
                        break
                    }
                    require(length < 128) { "Trace line too long" }
                    append(next.toChar())
                }
            }
            val header = requireNotNull(readLine()).split(' ')
            require(header.size == 2 && header[0] in setOf("LUMIAX_TRACE_V1", "LUMIAX_TRACE_V2"))
            val legacy = header[0] == "LUMIAX_TRACE_V1"
            val dropped = header[1].toLong()
            require(dropped in 0..(Long.MAX_VALUE - MAX_EVENTS))
            val events = ArrayList<TraceEvent>()
            while (true) {
                val line = readLine() ?: break
                require(events.size < MAX_EVENTS)
                val cols = line.split(' ')
                require(cols.size == if (legacy) 3 else 4)
                val seq = cols[0].toLong()
                require(seq > (events.lastOrNull()?.sequence ?: 0L))
                if (legacy) require(seq == dropped + events.size + 1)
                events += TraceEvent(seq, TraceStage.valueOf(cols[1]), TraceOutcome.valueOf(cols[2]),
                    if (legacy) TraceReason.NONE else TraceReason.valueOf(cols[3]))
            }
            require(if (events.isEmpty()) dropped == 0L
                else events.last().sequence <= dropped + events.size)
            return RuntimeTraceSnapshot(dropped, events)
        }
    }
}
