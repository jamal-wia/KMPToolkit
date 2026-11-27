package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 1 SUSPECT S1: a very long dotted receiver chain crashes the scan with StackOverflowError instead of finishing
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS1SuspectS1Test'`
 */
class SyncHygieneScannerAdvS1SuspectS1Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFake: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file}:${it.line}" }

    /** The scan must finish on any legal source; a 20 kB single-line chain (8000 segments) must not throw. */
    @Test
    fun `very long receiver chain does not crash`() {
        val line: String = (1..8000).joinToString(".") { "a$it" }
        val v: List<SyncHygieneViolation> = SyncHygieneScanner.scanModule(listOf(fake to cellFake, use to line))
        assertEquals(emptyList(), v.filter { it.rule == "SH2" })
    }
}
