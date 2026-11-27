package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 1 SUSPECT S14: a backtick-quoted identifier hides a real RMW (contests the documented backtick limit)
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS1SuspectS14Test'`
 */
class SyncHygieneScannerAdvS1SuspectS14Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFake: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file}:${it.line}" }

    /** Backtick-quoted names are the only spelling of a property called like a keyword (contesting the documented limit
     *  with the sync-8 round-2 refinement: a backtick token whose content is a plain identifier is code, a test name has spaces). */
    @Test
    fun `cell named like a keyword is registered and its use is found`() {
        val decl: String = "class Fake { var `object`: Long by stateCell(0L) }"
        assertEquals(listOf("$use:1"), rules("SH2", fake to decl, use to "f.`object` += 1"))
    }

    @Test
    fun `backticked identifier use of an ordinary cell is found`() {
        assertEquals(listOf("$use:1"), rules("SH2", fake to cellFake, use to "f.`clock`++"))
    }
}
