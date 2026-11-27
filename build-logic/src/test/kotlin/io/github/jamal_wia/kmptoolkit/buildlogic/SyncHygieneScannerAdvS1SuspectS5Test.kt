package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 1 SUSPECT S5: a backtick-quoted @Volatile property name registers the NEXT declaration as the cell, so an unrelated property is flagged
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS1SuspectS5Test'`
 */
class SyncHygieneScannerAdvS1SuspectS5Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFake: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file}:${it.line}" }

    /** SH2 only for "a name declared @Volatile": `other` is a plain property and must never be flagged. */
    @Test
    fun `backticked volatile declaration does not register a neighbour`() {
        val decl: String = "@Volatile var `in` = 0 // low-level-sync: hot-path - ok\nvar other = 0"
        assertEquals(emptyList(), rules("SH2", fake to decl, use to "other++\nf.other++"))
    }
}
