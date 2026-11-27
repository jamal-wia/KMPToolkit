package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 2 SUSPECT S16: whitespace or a line break around the dots of a qualified name hides it (accessor getter, java.util.concurrent.Semaphore)
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS2SuspectS16Test'`
 */
class SyncHygieneScannerAdvS2SuspectS16Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cell: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }


    /** ruling 2.1: the getter `get() = xCell.value` (the span of up to four lines is joined with a space); a chain broken before `.value` is the same getter. */
    @Test
    fun `getter with the value access on the next line`() {
        assertEquals(listOf("UseTest.kt:1"), rules("SH2", fake to "var x: Long\n get() = cell\n .value\n set(v) { cell.value = v }", use to "f.x++"))
    }

    /** KDoc SH3: "`java.util.concurrent.Semaphore`" counts when qualified; a line break before the last dot is legal Kotlin. */
    @Test
    fun `qualified Semaphore broken before the class name`() {
        assertEquals(listOf("Main.kt:1"), rules("SH3", main to "val s = java.util.concurrent\n    .Semaphore(1)"))
    }

    @Test
    fun `semaphore import with spaces around the dots makes the bare name count`() {
        assertEquals(listOf("Main.kt:2"), rules("SH3", main to "import java . util . concurrent . Semaphore\nval s = Semaphore(1)"))
    }
}
