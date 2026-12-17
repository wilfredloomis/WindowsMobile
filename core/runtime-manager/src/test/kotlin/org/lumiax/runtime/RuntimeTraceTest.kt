package org.lumiax.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RuntimeTraceTest {
    @Test fun `fixed format keeps last events and round trips without invoking a guest`() {
        val trace = RuntimeTrace(2, includeInstructions = true)
        repeat(12) { trace.record(TraceStage.INSTRUCTION, TraceOutcome.STEP) }
        val snapshot = trace.snapshot()
        assertEquals(10L, snapshot.dropped)
        assertEquals(listOf(11L, 12L), snapshot.events.map { it.sequence })
        assertEquals(snapshot, RuntimeTrace.playback(snapshot.export().reader()))
        assertThrows(IllegalArgumentException::class.java) { RuntimeTrace.playback("LUMIAX_TRACE_V1 0\n2 WAIT OK\n".reader()) }
    }

    @Test fun `first actionable failures survive fill and export without guest text`() {
        val trace = RuntimeTrace(12)
        trace.record(TraceStage.ASSEMBLY_LOAD, TraceOutcome.SKIPPED, TraceReason.NATIVE_IMAGE_SKIPPED)
        trace.record(TraceStage.ASSEMBLY_LOAD, TraceOutcome.FAILED, TraceReason.REQUIRED_FILE_MISSING)
        repeat(20) { trace.record(TraceStage.ASSEMBLY_LOAD, TraceOutcome.FAILED, TraceReason.MANAGED_LOAD_FAILED) }
        trace.record(TraceStage.COMPATIBILITY_GAP, TraceOutcome.FAILED, TraceReason.UNSUPPORTED_API)
        repeat(100) { trace.record(TraceStage.METHOD_ENTER, TraceOutcome.BEGIN) }
        val snapshot = trace.snapshot()
        assertEquals(12, snapshot.events.size)
        assertEquals(111L, snapshot.dropped)
        assertEquals(listOf(2L, 23L), snapshot.firstFailures.map { it.sequence })
        assertEquals(listOf(TraceReason.REQUIRED_FILE_MISSING, TraceReason.UNSUPPORTED_API), snapshot.firstFailures.map { it.reason })
        assertEquals(snapshot, RuntimeTrace.playback(snapshot.export().reader()))
    }

    @Test fun `legacy diagnostic capture can still be read`() {
        val snapshot = RuntimeTrace.playback("LUMIAX_TRACE_V1 4\n5 WAIT OK\n".reader())
        assertEquals(listOf(TraceEvent(5, TraceStage.WAIT, TraceOutcome.OK)), snapshot.events)
    }

    @Test fun `instruction detail is opt in`() {
        val trace = RuntimeTrace()
        trace.record(TraceStage.INSTRUCTION, TraceOutcome.STEP)
        trace.record(TraceStage.START, TraceOutcome.BEGIN)
        assertEquals(listOf(TraceEvent(1, TraceStage.START, TraceOutcome.BEGIN)), trace.snapshot().events)
    }
}
