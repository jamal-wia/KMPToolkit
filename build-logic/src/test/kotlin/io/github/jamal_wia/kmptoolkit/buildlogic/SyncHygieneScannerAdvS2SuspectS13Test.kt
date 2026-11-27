package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 2 SUSPECT S13: a plain var followed within three lines by an unrelated class holding `get() = x.value` is registered as an accessor-form cell (false positive, build break)
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS2SuspectS13Test'`
 */
class SyncHygieneScannerAdvS2SuspectS13Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cell: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }


    /** ruling 2.1: the accessor form is "a `var <name>` declaration line, where one of the next 3 code lines (the `var` line itself included) matches `get() = ....value`"; the span stops only at a line that starts a var/val/fun, so a nested class line hands its getter to the previous plain var. A plain `count++` then fails the build. */
    @Test
    fun `nested class getter does not make the previous plain var a cell`() {
        val source = "private var count = 0\nprivate class H(val c: Cell) { val v: Int get() = c.value }\nfun f() { count++ }"
        assertEquals(emptyList(), rules("SH2", fake to source))
    }

    @Test
    fun `object getter does not make the previous plain var a cell`() {
        val source = "var count = 0\nobject O { val v: Int get() = c.value }\nfun f() { count++ }"
        assertEquals(emptyList(), rules("SH2", fake to source))
    }
}
