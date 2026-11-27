package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 5 (lexer-adversary, reopening round 4 S2), SH2, a parenthesised assignment target after an annotation or a label.
 * KDoc of SyncHygieneScanner: "a parenthesised target (`(x)++`, `(this.x) += 1`; the compiler warns about it, KT-70507, but compiles
 * it)". kotlinc 2.4.21 compiles `@Suppress("x") (c)++`, `l@ (this).c = (this).c + 1` and `@Suppress("x") (this).c = (this).c + 1`
 * (warning KT-70507 only). The scanner reads the `(` after the annotation's argument list, or after the label `l@`, as the
 * argument list of a call (`wrapsTarget` and `calleeBefore` take the last token of an annotation, and a label, for a callee),
 * so the target is not read through its parentheses.
 */
class SyncHygieneScannerAdvS5SuspectS4Test {
    private fun lines(rule: String, text: String): List<Int> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", text).filter { it.rule == rule }.map { it.line }

    /** A class declaring the cell `c` (line 1), `fun f(a: A, o: Any)` opening on line 2; [statement] starts on line 3. */
    private fun body(statement: String): String =
        "class A { @Volatile var c = 0\n fun f(a: A, o: Any, arr: IntArray) {\n$statement\n } }\n"

    @Test
    fun `control a parenthesised target at the start of a statement is a hit`() {
        assertEquals(listOf(3), lines("SH2", body("(c)++")))
        assertEquals(listOf(3), lines("SH2", body("(this).c = (this).c + 1")))
        assertEquals(listOf(3), lines("SH2", body("l@ c++")))
    }

    @Test
    fun `a parenthesised target after an annotation with arguments is a hit`() {
        assertEquals(listOf(3), lines("SH2", body("@Suppress(\"x\") (c)++")))
        assertEquals(listOf(3), lines("SH2", body("@Suppress(\"x\") (this).c = (this).c + 1")))
    }

    @Test
    fun `a parenthesised receiver after a label is a hit`() {
        assertEquals(listOf(3), lines("SH2", body("l@ (this).c = (this).c + 1")))
        assertEquals(listOf(3), lines("SH2", body("l@ (c)++")))
    }
}
