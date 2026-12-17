package org.lumiax.runtimes.silverlight.il

import java.io.File

fun main(args: Array<String>) {
    val plusOne = File(args[0]).readBytes()
    val plusFour = File(args[1]).readBytes()
    fun next(assembly: ByteArray, value: Int) = FirstPartyInt32Assembly.execute(assembly, "", "Counter", "Next", value)
    val first = next(plusOne, 0)
    val second = next(plusOne, first)
    val alternate = next(plusFour, 41)
    check(first == 1 && second == 2 && alternate == 45)
    check(next(plusOne, Int.MAX_VALUE) == Int.MIN_VALUE)
    fun rejects(block: () -> Unit) = check(runCatching(block).exceptionOrNull() is IllegalArgumentException)
    rejects { next(plusOne.copyOf(200), 0) }
    rejects { next(ByteArray(2 * 1024 * 1024 + 1), 0) }
    rejects { next(plusOne.copyOf().also { it[0] = 0 }, 0) }
    rejects { FirstPartyInt32Assembly.execute(plusOne, "", "Counter", "Missing", 0) }
    rejects { FirstPartyInt32Assembly.execute(plusOne, "", "Counter", "WrongSignature", 0) }
    rejects { FirstPartyInt32Assembly.execute(plusOne, "", "Counter", "WithCall", 0) }
    println("Direct PE/CLI discovery and execution: 0 -> $first -> $second; alternate 41 -> $alternate; six rejection cases passed")
}
