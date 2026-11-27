package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 5 (lexer-adversary), SH2 and SH3, a block comment with a line break between the tokens of a statement.
 * KDoc of SyncHygieneScanner: "Spaces, line breaks and comments between tokens do not matter, except where Kotlin itself ends a
 * statement at a line break." Kotlin does NOT count a line break inside a block comment or KDoc: its parser looks only at
 * whitespace tokens (kotlinc 2.4.21 compiles `c /* x\n y */ ++`, `c /*\n*/ += 1`, `c /*\n*/ = c + 1`, `c = c /*\n*/ + 1`,
 * `synchronized /*\n*/ (o) { }`). The tokenizer's `hasBreak` counts the comment's line break as `newlineBefore`, so each of
 * these statements is read as ended early and the read-modify-write (or the `synchronized` call) is not reported.
 */
class SyncHygieneScannerAdvS5SuspectS1Test {
    private fun lines(rule: String, text: String): List<Int> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", text).filter { it.rule == rule }.map { it.line }

    /** A class declaring the cell `c` (line 1), `fun f(a: A, o: Any)` opening on line 2; [statement] starts on line 3. */
    private fun body(statement: String): String =
        "class A { @Volatile var c = 0\n fun f(a: A, o: Any, arr: IntArray) {\n$statement\n } }\n"

    @Test
    fun `control a real line break before the operator ends the statement`() {
        assertEquals(emptyList(), lines("SH2", body("c\n++")))
        assertEquals(emptyList(), lines("SH2", body("c // note\n++")))
    }

    @Test
    fun `control a block comment without a line break is transparent`() {
        assertEquals(listOf(3), lines("SH2", body("c /* x */ ++")))
        assertEquals(listOf(3), lines("SH2", body("c /* x */ += 1")))
        assertEquals(listOf(3), lines("SH2", body("c /* x */ = c /* y */ + 1")))
    }

    @Test
    fun `a block comment holding a line break does not end a postfix or compound statement`() {
        assertEquals(listOf(3), lines("SH2", body("c /* first\n second */ ++")), "postfix")
        assertEquals(listOf(3), lines("SH2", body("c /*\n*/ += 1")), "compound")
        assertEquals(listOf(3), lines("SH2", body("c /** doc\n */ -= 1")), "KDoc comment")
    }

    @Test
    fun `a block comment holding a line break does not end a self-assignment`() {
        assertEquals(listOf(3), lines("SH2", body("c /*\n*/ = c + 1")), "before the equals sign")
        assertEquals(listOf(3), lines("SH2", body("c = c /*\n*/ + 1")), "before the arithmetic operator")
    }

    @Test
    fun `a block comment holding a line break does not hide a synchronized call`() {
        val control: String = "fun f(o: Any) = synchronized(o) { 1 }\n"
        assertEquals(listOf(1), lines("SH3", control), "control")
        assertEquals(listOf(1), lines("SH3", "fun f(o: Any) = synchronized /*\n*/ (o) { 1 }\n"))
    }
}
