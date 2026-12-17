package org.lumiax.runtimes.silverlight.il

/**
 * Executes a straight-line ECMA-335 CIL body with the trusted signature
 * `static int32 (int32)`. This is not a PE loader or Silverlight app host.
 * The caller is responsible for validating method metadata and rejecting
 * exception handlers before supplying a body. No calls, branches or I/O exist.
 */
internal object Int32Method {
    private const val MAX_BODY_BYTES = 256
    private const val MAX_STACK_SLOTS = 16

    fun execute(body: ByteArray, argument: Int): Int {
        require(body.size in 1..MAX_BODY_BYTES) { "CIL body must contain 1 to $MAX_BODY_BYTES bytes" }
        val stack = IntArray(MAX_STACK_SLOTS)
        var depth = 0
        var pc = 0
        fun readByte(): Int {
            require(pc < body.size) { "Incomplete CIL operand" }
            return body[pc++].toInt() and 0xff
        }
        fun push(value: Int) {
            require(depth < stack.size) { "CIL stack limit exceeded" }
            stack[depth++] = value
        }
        fun pop(): Int {
            require(depth > 0) { "CIL stack is empty" }
            return stack[--depth]
        }
        while (pc < body.size) {
            when (val opcode = readByte()) {
                0x02 -> push(argument) // ldarg.0
                in 0x15..0x1e -> push(opcode - 0x16) // ldc.i4.m1 through ldc.i4.8
                0x1f -> push(readByte().toByte().toInt()) // ldc.i4.s
                0x20 -> push(readByte() or (readByte() shl 8) or (readByte() shl 16) or (readByte() shl 24)) // ldc.i4
                0x58 -> { // add
                    val right = pop()
                    push(pop() + right)
                }
                0x59 -> { // sub
                    val right = pop()
                    push(pop() - right)
                }
                0x5a -> { // mul
                    val right = pop()
                    push(pop() * right)
                }
                0x2a -> { // ret
                    require(pc == body.size && depth == 1) { "CIL ret must end the method with exactly one value" }
                    return pop()
                }
                else -> throw IllegalArgumentException("CIL opcode 0x${opcode.toString(16)} is not supported")
            }
        }
        throw IllegalArgumentException("CIL method has no ret instruction")
    }
}
