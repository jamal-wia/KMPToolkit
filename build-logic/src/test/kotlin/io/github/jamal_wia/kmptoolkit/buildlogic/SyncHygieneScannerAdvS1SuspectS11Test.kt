package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 1 SUSPECT S11: clock = (clock) + 1 (parenthesised first operand) is not recognised as x = x <op> ... (low)
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS1SuspectS11Test'`
 */
class SyncHygieneScannerAdvS1SuspectS11Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFake: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file}:${it.line}" }

    /** SH2 KDoc: the self-assignment `x = x <op> ...`; parentheses around the first operand do not change it. */
    @Test
    fun `parenthesised first operand`() {
        val text: String = "@Volatile var clock = 0 // low-level-sync: hot-path - ok\nfun g() { clock = (clock) + 1 }"
        assertEquals(listOf("$fake:2"), rules("SH2", fake to text))
    }
}
