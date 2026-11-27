package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 4 (lexer-adversary), SH2 forms. KDoc: "`x++`, `x--`, ... `x += ` ... and the self-assignment `x = x <op> ...`".
 * A parenthesised assignment target is legal Kotlin today (kotlinc 2.3.21 and 2.4.21: warning KT-70507 "will become an error in a
 * future release", still compiles): `(count) += 1`, `(count)++`, `(count) = (count) + 1`, `(this.count)++`. The name is followed
 * by `)`, so no form matches. (Low: the compiler already deprecates it.)
 */
class SyncHygieneScannerAdvS4SuspectS2Test {
    private val decl: String = "class F { @Volatile var count = 0\n"
    private fun sh2(body: String): List<String> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", decl + body + "\n}\n").filter { it.rule == "SH2" }.map { "${it.line}" }

    @Test
    fun `control the plain forms are hits`() {
        assertEquals(listOf("2"), sh2("  fun f() { count += 1 }"), "control")
        assertEquals(listOf("2"), sh2("  fun f() { count++ }"), "control")
    }

    @Test
    fun `a parenthesised compound target`() = assertEquals(listOf("2"), sh2("  fun f() { (count) += 1 }"))

    @Test
    fun `a parenthesised postfix target`() = assertEquals(listOf("2"), sh2("  fun f() { (count)++ }"))

    @Test
    fun `a parenthesised self-assignment target`() = assertEquals(listOf("2"), sh2("  fun f() { (count) = (count) + 1 }"))

    @Test
    fun `a parenthesised this target`() = assertEquals(listOf("2"), sh2("  fun f() { (this.count)++ }"))
}
