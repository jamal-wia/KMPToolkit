package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 1 SUSPECT S6: a trailing not-a-cell marker on a line with two statements also hides the real RMW of the cell
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS1SuspectS6Test'`
 */
class SyncHygieneScannerAdvS1SuspectS6Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFake: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file}:${it.line}" }

    /** CONTRIBUTING: not-a-cell is "for a same-named property of another type"; here the first statement is the real cell. */
    @Test
    fun `trailing marker on a line with two statements`() {
        val ctl: List<SyncHygieneViolation> = SyncHygieneScanner.scanModule(
            listOf(fake to cellFake, use to "other.clock++ // sync-hygiene-ignore: SH2 not-a-cell Other"),
        )
        assertEquals(emptyList(), ctl) // control: the marker suppresses a line with only the foreign statement
        val line: String = "fake.clock++; other.clock++ // sync-hygiene-ignore: SH2 not-a-cell Other"
        assertEquals(listOf("$use:1"), rules("SH2", fake to cellFake, use to line))
    }
}
