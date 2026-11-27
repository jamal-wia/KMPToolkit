package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 4 (contract-lawyer), SH1 use-site forms. KDoc: "use-site forms with or without a space after the colon (`@field:Volatile`)".
 * Kotlin's use-site targets are file, property, field, get, set, receiver, param, setparam, delegate and `all`
 * (the `@all:` meta-target; kotlinc 2.4.21, the project's own version, needs NO flag for it - 2.3.21 wanted `-Xannotation-target-all` - and compiles `class A { @all:Volatile var x = 0 }`
 * and `class B(@all:Volatile var y: Int)` to `private volatile int x` / `y`, checked with javap). `useSiteTargets` lacks `all`,
 * so the annotation is read as an annotation called `all` and SH1 (and the cell registration) is missed.
 */
class SyncHygieneScannerAdvS4SuspectS5Test {
    private fun lines(rule: String, text: String): List<Int> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", text).filter { it.rule == rule }.map { it.line }

    @Test
    fun `control the other use-site targets are counted`() {
        for (target in listOf("field", "property", "get", "set", "param", "delegate")) {
            assertEquals(listOf(1), lines("SH1", "class A { @$target:Volatile var x = 0 }\n"), "control: @$target:")
        }
    }

    @Test
    fun `the all meta-target is a use-site target`() {
        assertEquals(listOf(1), lines("SH1", "class A { @all:Volatile var x = 0 }\n"))
        assertEquals(listOf(1), lines("SH1", "class B(@all:Volatile var y: Int)\n"))
    }

    @Test
    fun `a cell declared with the all meta-target is registered`() {
        assertEquals(listOf(2), lines("SH2", "class A { @all:Volatile var x = 0\n fun f() { x++ } }\n"))
    }
}
