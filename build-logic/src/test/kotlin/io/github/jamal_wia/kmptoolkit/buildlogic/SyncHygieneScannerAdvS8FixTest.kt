package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * KDoc SH2, accessor form: a `var` whose getter is written `get() =` or `get(): T`, or, when the `var` has no
 * initializer, `get() {`. An `=` after `set` belongs to the setter and is no initializer.
 */
class SyncHygieneScannerAdvS8FixTest {

    private fun hits(property: String): List<Int> {
        val text = "class A {\n$property\n    fun f() { x++ }\n}\n"
        return SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", text).filter { it.rule == "SH2" }.map { it.line }
    }

    @Test
    fun `a setter written first with an expression getter registers`() {
        assertEquals(listOf(5), hits("    var x: Int\n        set(v) = put(v)\n        get() = cell.value"))
    }

    @Test
    fun `a setter written first with an expression body and a block getter registers`() {
        assertEquals(listOf(5), hits("    var x: Int\n        set(v) = put(v)\n        get() { return cell.value }"))
    }

    @Test
    fun `an initialised var with an expression getter or a typed getter registers`() {
        assertEquals(listOf(4), hits("    var x: Int = 0\n        get() = cell.value"))
        assertEquals(listOf(4), hits("    var x: Int = 0\n        get(): Int { return cell.value }"))
    }

    @Test
    fun `an initialised var with a block getter does not register`() {
        assertEquals(emptyList(), hits("    var x: Int = 0\n        get() { return cell.value }"))
    }

    @Test
    fun `control a var without an initializer and with a block getter registers`() {
        assertEquals(listOf(4), hits("    var x: Int\n        get() { return cell.value }"))
    }
}
