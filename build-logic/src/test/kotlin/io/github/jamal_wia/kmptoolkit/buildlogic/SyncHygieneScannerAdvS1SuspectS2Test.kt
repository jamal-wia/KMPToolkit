package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 1 SUSPECT S2: synchronized with an explicit type argument is not found by SH3
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS1SuspectS2Test'`
 */
class SyncHygieneScannerAdvS1SuspectS2Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFake: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file}:${it.line}" }

    /** SH3 lists `synchronized(`; `synchronized<Int>(lock) { }` is the same call with a type argument (legal Kotlin). */
    @Test
    fun `synchronized with explicit type argument`() {
        assertEquals(listOf("$main:1"), rules("SH3", main to "val r = synchronized<Int>(lock) { 1 }"))
        assertEquals(listOf("$main:1"), rules("SH3", main to "val r = kotlin.synchronized<Unit>(lock) { }"))
    }
}
