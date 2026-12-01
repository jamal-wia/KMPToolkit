package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 5 (lexer-adversary, reopening round 4 "annotated expression"), SH2, a prefix `++x` / `--x` after an annotation.
 * KDoc of SyncHygieneScanner: "`x++`, `x--`, `++x`, `--x` ...". An annotated expression is legal Kotlin (kotlinc 2.4.21 compiles
 * `@Suppress("UNUSED_EXPRESSION") ++c`, `@Suppress ++c` and `@[Suppress("x")] --c`; each increments `c`). The scanner decides that a
 * `++` is a postfix operator when the token before it can end an operand, and the last token of an annotation (its name, its
 * closing parenthesis or its closing bracket) can, so the prefix is taken as a postfix of the annotation and the statement is not reported.
 */
class SyncHygieneScannerAdvS5SuspectS3Test {
    private fun lines(rule: String, text: String): List<Int> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", text).filter { it.rule == rule }.map { it.line }

    /** A class declaring the cell `c` (line 1), `fun f(a: A, o: Any)` opening on line 2; [statement] starts on line 3. */
    private fun body(statement: String): String =
        "class A { @Volatile var c = 0\n fun f(a: A, o: Any, arr: IntArray) {\n$statement\n } }\n"

    @Test
    fun `control a postfix operator after an annotation and a prefix after a label are hits`() {
        assertEquals(listOf(3), lines("SH2", body("@Suppress(\"x\") c++")))
        assertEquals(listOf(3), lines("SH2", body("l@ ++c")))
        assertEquals(listOf(3), lines("SH2", body("++c")))
    }

    @Test
    fun `a prefix operator after an annotation with arguments is a hit`() {
        assertEquals(listOf(3), lines("SH2", body("@Suppress(\"UNUSED_EXPRESSION\") ++c")))
        assertEquals(listOf(3), lines("SH2", body("@Suppress(\"x\", \"y\") --c")))
    }

    @Test
    fun `a prefix operator after an annotation without arguments is a hit`() {
        assertEquals(listOf(3), lines("SH2", body("@Suppress ++c")))
    }

    @Test
    fun `a prefix operator after a bracketed annotation is a hit`() {
        assertEquals(listOf(3), lines("SH2", body("@[Suppress(\"x\")] --c")))
    }
}
