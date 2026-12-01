package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 5 (lexer-adversary), SH2 and SH3, a line break inside parentheses or square brackets.
 * KDoc of SyncHygieneScanner: "line breaks ... between tokens do not matter, except where Kotlin itself ends a statement at a
 * line break". Inside `( )` and `[ ]` Kotlin ends no statement at a line break (its parser turns the line-break rule off there; a
 * `{ }` block or a `${ }` template turns it back on). kotlinc 2.4.21 compiles `val y = (c\n++)`, `if (c\n++ > 0)`, `id(c\n--)`,
 * `arr[c\n++]`, `when (c\n--) { }` and `id(synchronized\n(o) { 3 })`, and each increments `c`. The scanner reads every `newlineBefore`
 * as the end of the statement and reports none of them.
 */
class SyncHygieneScannerAdvS5SuspectS2Test {
    private fun lines(rule: String, text: String): List<Int> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", text).filter { it.rule == rule }.map { it.line }

    /** A class declaring the cell `c` (line 1), `fun f(a: A, o: Any)` opening on line 2; [statement] starts on line 3. */
    private fun body(statement: String): String =
        "class A { @Volatile var c = 0\n fun f(a: A, o: Any, arr: IntArray) {\n$statement\n } }\n"

    @Test
    fun `control the same statements on one line are hits`() {
        for (shape in listOf("val y = (c ++)", "if (c ++ > 0) return", "println(c --)", "val z = arr[c ++]", "val w = when (c --) { else -> 1 }")) {
            assertEquals(listOf(3), lines("SH2", body(shape)), shape)
        }
    }

    @Test
    fun `control at statement level a line break ends the statement`() {
        assertEquals(emptyList(), lines("SH2", body("c\n--")))
        assertEquals(emptyList(), lines("SH2", body("val y = c\n++")))
    }

    @Test
    fun `a line break before a postfix operator inside parentheses does not end the expression`() {
        assertEquals(listOf(3), lines("SH2", body("val y = (c\n++)")), "parenthesised expression")
        assertEquals(listOf(3), lines("SH2", body("if (c\n++ > 0) return")), "if condition")
        assertEquals(listOf(3), lines("SH2", body("println(c\n--)")), "call argument")
        assertEquals(listOf(3), lines("SH2", body("val w = when (c\n--) { else -> 1 }")), "when subject")
        assertEquals(listOf(3), lines("SH2", body("val y = (a.c\n++)")), "qualified name")
    }

    @Test
    fun `a line break before a postfix operator inside square brackets does not end the expression`() {
        assertEquals(listOf(3), lines("SH2", body("val z = arr[c\n++]")))
    }

    @Test
    fun `a line break between synchronized and its parenthesis inside parentheses is still a call`() {
        assertEquals(listOf(1), lines("SH3", "fun f(o: Any) = id(synchronized\n(o) { 3 })\n"))
        assertEquals(listOf(1), lines("SH3", "fun f(o: Any) = id(synchronized(o) { 3 })\n"), "control: one line")
        assertEquals(emptyList(), lines("SH3", "fun f(o: Any) = synchronized\n(o)\n"), "control: at statement level a break ends the call")
    }
}
