package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 5 (lexer-adversary, reopening round 4 S2), SH2 false positive, a parenthesised operand followed by a line break and a binary-looking operator.
 * CONTRIBUTING SH2 / KDoc: the self-assignment `x = x <op> ...`; a line break before the operator ends the statement. In
 * `c = (c)` + line break + `- 1` the right side is `(c)`: the assignment `c = c` is complete, and `- 1` is an unused expression of its own
 * (kotlinc 2.4.21 reports "expression is unused" for it, nothing else). The scanner skips a leading `(` to find the operand and then
 * allows a line break before the operator whenever it skipped one parenthesis, although the operator lies OUTSIDE that
 * parenthesis (its closer comes first); it reports a read-modify-write that Kotlin does not have.
 */
class SyncHygieneScannerAdvS5SuspectS6Test {
    private fun lines(rule: String, text: String): List<Int> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", text).filter { it.rule == rule }.map { it.line }

    /** A class declaring the cell `c` (line 1), `fun f(a: A, o: Any)` opening on line 2; [statement] starts on line 3. */
    private fun body(statement: String): String =
        "class A { @Volatile var c = 0\n fun f(a: A, o: Any, arr: IntArray) {\n$statement\n } }\n"

    @Test
    fun `control the operator inside the parenthesis may follow a line break`() {
        assertEquals(listOf(3), lines("SH2", body("c = (c\n- 1)")))
        assertEquals(listOf(3), lines("SH2", body("c = (c) - 1")))
    }

    @Test
    fun `control a line break before the operator without a parenthesis ends the statement`() {
        assertEquals(emptyList(), lines("SH2", body("c = c\n- 1")))
    }

    @Test
    fun `a line break after a closed parenthesised operand ends the statement`() {
        assertEquals(emptyList(), lines("SH2", body("c = (c)\n- 1")))
        assertEquals(emptyList(), lines("SH2", body("c = ((c))\n+ 1")))
        assertEquals(emptyList(), lines("SH2", body("c = (c)\n// note\n- 1")))
    }
}
