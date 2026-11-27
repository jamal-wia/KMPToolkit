package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 2 SUSPECT S9: accessor-form registration misses an extension property with a backtick, generic, nullable or parameterised receiver
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS2SuspectS9Test'`
 */
class SyncHygieneScannerAdvS2SuspectS9Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"
    private val main: String = "commonMain/kotlin/p/Main.kt"
    private val cell: String = "class Fake { var clock: Long by stateCell(0L) }"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }


    private val getter: String = "\n get() = cell.value\n set(v) { cell.value = v }"

    /** CONTRIBUTING SH2: "the accessor form (`var x: T get() = xCell.value`)"; the plain extension receiver `var Fake.clock` works, these spellings register the receiver type's name instead of the property. */
    @Test
    fun `backtick named extension accessor`() {
        assertEquals(listOf("UseTest.kt:1"), rules("SH2", fake to "var Fake.`object`: Int$getter", use to "f.`object`++"))
    }

    @Test
    fun `generic receiver extension accessor`() {
        assertEquals(listOf("UseTest.kt:1"), rules("SH2", fake to "var <T> List<T>.clock: Int$getter", use to "f.clock++"))
    }

    @Test
    fun `nullable receiver extension accessor`() {
        assertEquals(listOf("UseTest.kt:1"), rules("SH2", fake to "var Fake?.clock: Int$getter", use to "f.clock++"))
    }

    @Test
    fun `parameterised receiver extension accessor`() {
        assertEquals(listOf("UseTest.kt:1"), rules("SH2", fake to "var Map<String, Int>.clock: Int$getter", use to "f.clock++"))
    }

    @Test
    fun `bounded generic receiver extension accessor`() {
        assertEquals(listOf("UseTest.kt:1"), rules("SH2", fake to "var <T : Comparable<T>> T.clock: Int$getter", use to "f.clock++"))
    }

    @Test
    fun `a wrongly registered receiver name is not a cell`() {
        // control for the registration: the receiver type's name must not become a cell
        assertEquals(emptyList(), rules("SH2", fake to "var <T> List<T>.clock: Int$getter", use to "f.List++"))
    }
}
