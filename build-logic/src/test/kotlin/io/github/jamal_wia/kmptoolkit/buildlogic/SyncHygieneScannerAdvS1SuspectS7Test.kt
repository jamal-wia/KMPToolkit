package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 1 SUSPECT S7: x.a.clock = a.clock + 1 is flagged as a self assignment although the two sides are different cells (sync-8 round-2 note 2)
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS1SuspectS7Test'`
 */
class SyncHygieneScannerAdvS1SuspectS7Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFake: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file}:${it.line}" }

    /** SH2 self-assignment "x = x <op>": the right side must be the SAME receiver chain, not a suffix of the left one. */
    @Test
    fun `receiver chain suffix is not a self assignment`() {
        assertEquals(emptyList(), rules("SH2", fake to cellFake, use to "x.a.clock = a.clock + 1"))
        assertEquals(listOf("$use:1"), rules("SH2", fake to cellFake, use to "a.clock = a.clock + 1")) // control
    }
}
