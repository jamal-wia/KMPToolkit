package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 4 (lexer-adversary), identifiers. Round 1 S10 lifted the ASCII-only identifier limit; the tokenizer still classifies
 * single UTF-16 units (`Char.isLetter()`), so a letter outside the Basic Multilingual Plane (a surrogate pair, e.g. U+1D465
 * MATHEMATICAL ITALIC SMALL X) is two one-character OP tokens. kotlinc 2.4.21 accepts `@Volatile var 𝑥 = 0` and
 * `𝑥++` (checked: no diagnostics, volatile field emitted), so the cell is never registered and its RMW is missed.
 * Round 3 listed this as "not tried, negligible".
 */
class SyncHygieneScannerAdvS4SuspectS6Test {
    private fun lines(rule: String, text: String): List<Int> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", text).filter { it.rule == rule }.map { it.line }

    private val bmp: String = "ä"
    private val astral: String = "𝑥"

    @Test
    fun `control a letter of the basic plane names a cell`() {
        assertEquals(listOf(2), lines("SH2", "class A { @Volatile var $bmp = 0\n fun f() { $bmp++ } }\n"), "control")
    }

    @Test
    fun `a supplementary plane letter names a cell`() {
        assertEquals(listOf(2), lines("SH2", "class A { @Volatile var $astral = 0\n fun f() { $astral++ } }\n"))
    }

    @Test
    fun `a supplementary plane letter inside a name`() {
        assertEquals(listOf(2), lines("SH2", "class A { @Volatile var a${astral}b = 0\n fun f() { a${astral}b++ } }\n"))
    }
}
