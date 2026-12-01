package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 6 (rule-model adversary), SH2 self-assignment only knows the five arithmetic operators.
 * Contract: SH2 advice "x = x <op> ..." and its purpose, CONTRIBUTING "a read-modify-write that loses updates"; the documented
 * limit is "an RMW written as a call (x = x.plus(1), x = x.let { })" and "x = 1 + x". `||`, `&&` are operators, not calls, and
 * `or and xor shl shr ushr` are the bit-flag updates of a volatile Int (`flags = flags or MASK`), the textbook lost update. `d = d || e` and `c = c or 4`
 * are the same get-then-set as `c = c + 4`, which is a hit. Every input is legal on kotlinc 2.4.21 (kt/s4.kt).
 */
class SyncHygieneScannerAdvS6SuspectS4Test {
    private fun body(statement: String): String =
        "class A {\n  @Volatile var c = 0\n  @Volatile var d = false\n  val e = true\n  fun f() {\n    $statement\n  }\n}\n"

    private fun sh2(statement: String): List<Int> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", body(statement)).filter { it.rule == "SH2" }.map { it.line }

    @Test
    fun `control an arithmetic self-assignment is a hit and a read of another name is not`() {
        assertEquals(listOf(6), sh2("c = c + 4"))
        assertEquals(emptyList(), sh2("c = 4 or 1"))
        assertEquals(emptyList(), sh2("d = e || e"))
    }

    @Test
    fun `a boolean operator self-assignment is a hit`() {
        assertEquals(listOf(6), sh2("d = d || e"))
        assertEquals(listOf(6), sh2("d = d && e"))
    }

    @Test
    fun `a bit operator self-assignment is a hit`() {
        for (op in listOf("or 4", "and 3", "xor 1", "shl 1", "shr 1", "ushr 1")) {
            assertEquals(listOf(6), sh2("c = c $op"), "c = c $op")
        }
    }
}
