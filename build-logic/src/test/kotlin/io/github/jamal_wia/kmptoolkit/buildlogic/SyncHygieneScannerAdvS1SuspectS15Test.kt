package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 1 SUSPECT S15: a fully qualified kotlin.concurrent.atomics.AtomicInt counts as two hits (one per occurrence is the contract)
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS1SuspectS15Test'`
 */
class SyncHygieneScannerAdvS1SuspectS15Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cellFake: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file}:${it.line}" }

    /** SyncHygieneScanner KDoc: "Rules, one hit per occurrence". The baseline counts depend on it. */
    @Test
    fun `qualified kotlin atomics type is one occurrence`() {
        assertEquals(listOf("$main:1"), rules("SH3", main to "val a: AtomicInt = AtomicInt(0)").take(1)) // control: bare name
        assertEquals(listOf("$main:1"), rules("SH3", main to "val a = kotlin.concurrent.atomics.AtomicInt(0)"))
        assertEquals(listOf("$main:1"), rules("SH3", main to "val a = kotlin.concurrent.atomics.AtomicIntArray(3)"))
    }
}
