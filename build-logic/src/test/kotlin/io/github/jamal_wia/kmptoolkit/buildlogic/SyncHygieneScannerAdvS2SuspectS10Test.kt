package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 2 SUSPECT S10: whitespace before the safe-call operator (`a ?. clock++`) hides the receiver
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS2SuspectS10Test'`
 */
class SyncHygieneScannerAdvS2SuspectS10Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cell: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }


    /** Ruling 2.2 / KDoc: "any receiver chain"; `a?.clock++` and a line-leading `?.clock++` are found, `a ?.clock++` (legal: only `?.` itself must be adjacent) is not. */
    @Test
    fun `space before the safe call`() {
        assertEquals(listOf("UseTest.kt:1"), rules("SH2", fake to cell, use to "a ?. clock++"))
        assertEquals(listOf("UseTest.kt:1"), rules("SH2", fake to cell, use to "a ?.clock += 1"))
    }
}
