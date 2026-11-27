package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 2 SUSPECT S2: a self-assignment through a labelled this (`this@Outer.x = this@Outer.x + 1`) is missed, in any file
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS2SuspectS2Test'`
 */
class SyncHygieneScannerAdvS2SuspectS2Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cell: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }


    /** KDoc: "`x = x <op> ...` ... also the `this.x` forms" and ruling 2.2 (a qualified self-assignment across files); the compound form `this@Fake.clock += 1` is already found. */
    @Test
    fun `labelled this self assignment is found in another file`() {
        assertEquals(listOf("UseTest.kt:1"), rules("SH2", fake to cell, use to "this@Fake.clock = this@Fake.clock + 1"))
    }

    @Test
    fun `labelled this self assignment is found in the declaring file`() {
        assertEquals(listOf("Fake.kt:2"), rules("SH2", fake to "$cell\nfun f(x: Fake) { this@Fake.clock = this@Fake.clock + 1 }"))
    }
}
