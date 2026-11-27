package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 2 SUSPECT S1: a spaced, commented or backticked `this` in another file is still `this`, which never counts there (ruling 2.4 case 13)
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS2SuspectS1Test'`
 */
class SyncHygieneScannerAdvS2SuspectS1Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cell: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }


    /** Ruling 2.2: "`this.` is excluded because `this` there is a different class"; the plain `this.clock++` already passes. */
    @Test
    fun `this with whitespace a comment or a line break is still this`() {
        for (source in listOf("this . clock++", "this.\n clock++", "this./* c */clock++", "this .clock += 1")) {
            assertEquals(emptyList(), rules("SH2", fake to cell, use to source), "source: $source")
        }
    }

    @Test
    fun `this with a plain identifier backtick name is still this`() {
        assertEquals(emptyList(), rules("SH2", fake to cell, use to "this.`clock`++"))
        assertEquals(emptyList(), rules("SH2", fake to cell, use to "this.`clock` += 1"))
    }
}
