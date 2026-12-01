package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 2 SUSPECT S17: `by stateCell<T>(` is not registered when the type argument holds parentheses (a function type)
 * Run: copy this file to build-logic/src/test/kotlin/io/github/jamal_wia/kmptoolkit/buildlogic/ and run
 * `:build-logic:test --tests 'io.github.jamal_wia.kmptoolkit.buildlogic.SyncHygieneScannerAdvS2SuspectS17Test'`
 */
class SyncHygieneScannerAdvS2SuspectS17Test {
    private val fake: String = "jvmTest/kotlin/p/Fake.kt"
    private val use: String = "commonTest/kotlin/p/UseTest.kt"

    private fun rules(rule: String, vararg files: Pair<String, String>): List<String> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == rule }.map { "${it.file.substringAfterLast('/')}:${it.line}" }

    /** KDoc: names declared "`by stateCell(` / `by stateCell<T>(`"; ruling 2.4 case 8 (`b += "a" to 1` on a collection cell). The type-argument pattern excludes `(`, so a listener-list cell with an explicit type is not a cell. */
    @Test
    fun `list of lambdas as the explicit type argument`() {
        val declaration = "var listeners: List<() -> Unit> by stateCell<List<() -> Unit>>(emptyList())"
        assertEquals(listOf("UseTest.kt:1"), rules("SH2", fake to declaration, use to "f.listeners += cb"))
    }

    @Test
    fun `map with a function value as the explicit type argument`() {
        val declaration = "var m: Map<String, (Int) -> Int> by stateCell<Map<String, (Int) -> Int>>(emptyMap())"
        assertEquals(listOf("UseTest.kt:1"), rules("SH2", fake to declaration, use to "f.m += (\"a\" to g)"))
    }

    /** Control: the same shape with a type argument that holds no parenthesis is registered (so the test can fail for the right reason only). */
    @Test
    fun `control plain type argument is registered`() {
        val declaration = "var m: List<Int> by stateCell<List<Int>>(emptyList())"
        assertEquals(listOf("UseTest.kt:1"), rules("SH2", fake to declaration, use to "f.m += 1"))
    }
}
