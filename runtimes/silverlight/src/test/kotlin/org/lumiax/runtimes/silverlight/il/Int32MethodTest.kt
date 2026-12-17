package org.lumiax.runtimes.silverlight.il

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class Int32MethodTest {
    private fun body(vararg bytes: Int) = ByteArray(bytes.size) { bytes[it].toByte() }

    @Test fun `executes the optimized Roslyn counter fixture`() {
        // See tests/fixtures/managed-counter for the public compiler and extraction procedure.
        val code = body(0x02, 0x17, 0x58, 0x2a)
        assertEquals(42, Int32Method.execute(code, 41))
        assertEquals(0, Int32Method.execute(code, -1))
        assertEquals(Int.MIN_VALUE, Int32Method.execute(code, Int.MAX_VALUE))
    }

    @Test fun `uses signed constants and the correct subtraction order`() {
        assertEquals(7, Int32Method.execute(body(0x02, 0x1f, 0xfd, 0x59, 0x2a), 4))
        assertEquals(0x12345678, Int32Method.execute(body(0x20, 0x78, 0x56, 0x34, 0x12, 0x2a), 0))
    }

    @Test fun `rejects unsupported code and malformed bodies`() {
        val invalid = listOf(
            body(0x02, 0x28, 0x2a), // call is unsupported
            body(0x20, 0x01, 0x02), // truncated operand
            body(0x58, 0x2a),       // stack underflow
            body(0x02, 0x17, 0x2a), // stack has two values at ret
            body(0x02, 0x2a, 0x17), // bytes after ret
            body(0x02),             // no ret
            ByteArray(17) { 0x17 }, // stack limit
            ByteArray(257),         // body limit
        )
        for (code in invalid) {
            assertThrows(IllegalArgumentException::class.java) { Int32Method.execute(code, 0) }
        }
    }
}
