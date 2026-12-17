package org.lumiax.runtimes.silverlight.il

import java.io.File

fun main(args: Array<String>) {
    val incrementOne = File(args[0]).readBytes()
    val incrementFour = File(args[1]).readBytes()
    val first = Int32Method.execute(incrementOne, 0)
    val second = Int32Method.execute(incrementOne, first)
    val alternate = Int32Method.execute(incrementFour, 41)
    check(first == 1 && second == 2 && alternate == 45)
    println("Roslyn CIL on JVM: 0 -> $first -> $second; alternate guest 41 -> $alternate")
}
