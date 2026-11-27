package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 2 SUSPECT S4: whitespace after the use-site colon (`@field: Volatile`, `@get: Synchronized`) hides the annotation
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS2SuspectS4Test'`
 */
class SyncHygieneScannerAdvS2SuspectS4Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cell: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }


    /** CONTRIBUTING SH1/SH3: "`@field:Volatile`" use-site forms; Kotlin accepts `@get: Rule`-style spacing after the colon. */
    @Test
    fun `use site target followed by a space still counts as SH1`() {
        assertEquals(listOf("Main.kt:1"), rules("SH1", main to "@field: Volatile var x = 0"))
    }

    @Test
    fun `use site target followed by a space still counts as SH3`() {
        assertEquals(listOf("Main.kt:1"), rules("SH3", main to "@get: Synchronized val b: Int get() = 1"))
    }
}
