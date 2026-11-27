package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 2 SUSPECT S8: a UTF-8 byte order mark on the first line makes an `import` header count as code
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS2SuspectS8Test'`
 */
class SyncHygieneScannerAdvS2SuspectS8Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cell: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }


    /** KDoc: "`import` and `package` lines are skipped"; a BOM is not part of the line's text for Kotlin, but `\s` in the header regex does not match U+FEFF. `file.readText()` keeps the BOM. */
    @Test
    fun `a BOM before the first import does not turn it into a hit`() {
        assertEquals(emptyList(), rules("SH3", main to "\uFEFFimport kotlin.concurrent.atomics.AtomicInt\nval a = 1"))
    }
}
