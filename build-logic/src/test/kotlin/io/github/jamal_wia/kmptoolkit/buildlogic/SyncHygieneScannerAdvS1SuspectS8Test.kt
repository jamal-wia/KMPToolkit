package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 1 SUSPECT S8: a read-modify-write broken across lines after the dot or after an opening parenthesis is missed
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS1SuspectS8Test'`
 */
class SyncHygieneScannerAdvS1SuspectS8Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFake: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file}:${it.line}" }

    /** SH2 attack list item 1: line breaks inside the statement (legal Kotlin continues a chain before a dot). */
    @Test
    fun `self assignment broken before the dot`() {
        assertEquals(listOf("$use:1"), rules("SH2", fake to cellFake, use to "f.clock = f\n    .clock + 1"))
    }

    @Test
    fun `self assignment broken after an opening parenthesis`() {
        assertEquals(listOf("$use:1"), rules("SH2", fake to cellFake, use to "f.clock = (\n    f.clock + 1\n)"))
    }

    @Test
    fun `prefix increment broken before the dot`() {
        assertEquals(listOf("$use:1"), rules("SH2", fake to cellFake, use to "++f\n    .clock"))
    }
}
