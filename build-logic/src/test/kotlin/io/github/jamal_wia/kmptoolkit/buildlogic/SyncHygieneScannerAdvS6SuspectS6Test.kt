package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 6 (contract-lawyer), the accessor form is recognised only for one literal getter shape.
 * Contract: KDoc / CONTRIBUTING "accessor form (`var x: T get() = xCell.value`, a block getter `get() { return xCell.value }` too)"
 * and the code comment "a `var` whose getter reads `<cell>.value`". The recogniser takes the qualified name right after `=` (or after `return`),
 * so a getter that reads the same cell in any other expression shape is not a cell: `get() = if (on) a.value else b.value`,
 * `get() = a.let { it.value }`, `get() { val v = a.value; return v }`, `get() = (a).value`. Each of them is a `var` whose getter
 * reads `<cell>.value` and whose setter writes it, so `x++` loses updates exactly as in the literal shape. Every input is legal on
 * kotlinc 2.4.21 (kt/s6.kt).
 */
class SyncHygieneScannerAdvS6SuspectS6Test {
    private fun sh2(getter: String): List<Int> {
        val text = "class A {\n  private val a = MutableStateFlow(0L)\n  private val b = MutableStateFlow(0L)\n  var on = true\n" +
            "  var clock: Long\n    $getter\n    set(v) { a.value = v }\n  fun f() { clock++ }\n}\n"
        return SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", text).filter { it.rule == "SH2" }.map { it.line }
    }

    @Test
    fun `control the literal getter is a cell and a getter that reads no cell is not`() {
        assertEquals(listOf(8), sh2("get() = a.value"))
        assertEquals(listOf(8), sh2("get() { return a.value }"))
        assertEquals(emptyList(), sh2("get() = on.toString().length.toLong()"))
        assertEquals(emptyList(), sh2("get() = 7L"))
    }

    @Test
    fun `a getter that reads the cell value in a conditional expression is a cell`() {
        assertEquals(listOf(8), sh2("get() = if (on) a.value else b.value"))
    }

    @Test
    fun `a getter that reads the cell through let, a local or parentheses is a cell`() {
        assertEquals(listOf(8), sh2("get() = a.let { it.value }"))
        assertEquals(listOf(8), sh2("get() { val v = a.value; return v }"))
        assertEquals(listOf(8), sh2("get() = (a).value"))
    }
}
