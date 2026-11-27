package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 2 SUSPECT S14: a parenthesised receiver hides the self-assignment and the prefix forms though the postfix form sees it
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS2SuspectS14Test'`
 */
class SyncHygieneScannerAdvS2SuspectS14Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cell: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }


    /** Ruling 2.2 / KDoc: `x++` and `x = x <op> ...` on the same receivers; `(x as Fake).clock++` is found, `(x as Fake).clock = (x as Fake).clock + 1` and `++(a).clock` are not. */
    @Test
    fun `cast receiver self assignment`() {
        assertEquals(listOf("UseTest.kt:1"), rules("SH2", fake to cell, use to "(x as Fake).clock = (x as Fake).clock + 1"))
    }

    @Test
    fun `parenthesised receiver prefix increment`() {
        assertEquals(listOf("UseTest.kt:1"), rules("SH2", fake to cell, use to "++(a).clock"))
    }
}
