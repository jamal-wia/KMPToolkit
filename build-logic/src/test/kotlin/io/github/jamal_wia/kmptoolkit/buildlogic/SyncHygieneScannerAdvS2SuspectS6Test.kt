package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 2 SUSPECT S6: `synchronized<...>(` is missed when the type argument holds parentheses (a function type) or a line break
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS2SuspectS6Test'`
 */
class SyncHygieneScannerAdvS2SuspectS6Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cell: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }


    /** KDoc SH3: "`synchronized<T>(` with a type argument" (round 1 S2); the type argument regex excludes `(`, `)` and line breaks, both legal inside type arguments. */
    @Test
    fun `function type argument`() {
        assertEquals(listOf("Main.kt:1"), rules("SH3", main to "val r = synchronized<(Int) -> Int>(lock) { { it } }"))
    }

    @Test
    fun `type argument broken over lines`() {
        assertEquals(listOf("Main.kt:1"), rules("SH3", main to "val r = synchronized<\n    Int>(lock) { 1 }"))
    }
}
