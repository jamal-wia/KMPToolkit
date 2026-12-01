package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 1 SUSPECT S3: a bracketed @Volatile annotation broken over several lines is not found by SH1 (and its name not registered)
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS1SuspectS3Test'`
 */
class SyncHygieneScannerAdvS1SuspectS3Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFake: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file}:${it.line}" }

    /** SH1: "the bracketed form (@[JvmField Volatile])"; Kotlin allows line breaks inside the brackets. */
    @Test
    fun `bracketed volatile annotation across lines`() {
        val text: String = "@[\n    JvmField\n    Volatile\n]\nvar x = 0"
        assertEquals(listOf("$main:1"), rules("SH1", main to text))
    }
}
