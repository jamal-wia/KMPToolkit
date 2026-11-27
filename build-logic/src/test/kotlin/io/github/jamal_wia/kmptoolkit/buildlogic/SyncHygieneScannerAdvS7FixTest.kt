package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** Neighbours of the round 7 rules: infix position, literal receivers, where a getter can stand and where its body ends. */
class SyncHygieneScannerAdvS7FixTest {
    private val main = "commonMain/kotlin/p/F.kt"

    private fun hits(text: String): List<Int> =
        SyncHygieneScanner.scan(main, text).filter { it.rule == "SH2" }.map { it.line }

    @Test
    fun `a name in infix position takes no postfix sign and the operand after it does`() {
        val head = "@Volatile var c = 0\n@Volatile var b = 0\n"
        assertEquals(listOf(3), hits("${head}val p = a to b to ++c\n"))
        assertEquals(listOf(3), hits("${head}val p = a to (c)++\n"))
        assertEquals(listOf(3), hits("${head}val p = a to b++\n"))
        assertEquals(listOf(3), hits("${head}val p = f() `to` --c\n"))
        assertEquals(listOf(4), hits("${head}fun f() {\n if (o) c++ else ++b }\n"))
    }

    @Test
    fun `literal receivers are compared by their text and not by the spacing inside a template`() {
        fun statement(left: String, right: String): List<Int> = hits("fun f() {\n m[$left].value = m[$right].value + 1\n}\n")
        // Both sides are `.value` candidates only as a self-assignment of one receiver.
        assertEquals(listOf(2), statement("\"k\${x}\"", "\"k\${ x }\""))
        assertEquals(emptyList(), statement("\"\${x}k\"", "\"k\${x}\""))
        assertEquals(emptyList(), statement("\"k\${x}\"", "\"k\${y}\""))
        assertEquals(emptyList(), statement("\"\$x\"", "\$\$\"\$x\""))
    }

    @Test
    fun `a getter is read in every member scope`() {
        val property = "var x: Int\n get() = c.value\n"
        val use = "fun f() { x++ }\n"
        assertEquals(listOf(3), hits(property + use), "top level")
        assertEquals(listOf(4), hits("enum class E { A {\n$property$use} }\n"), "enum entry")
        assertEquals(listOf(4), hits("val o = listOf(object : T {\n$property$use}, 2)\n"), "object expression")
        assertEquals(listOf(4), hits("class A(val b: B) : B by lazy({ b }), C by run { c } {\n$property$use}\n"), "delegation")
        assertEquals(listOf(4), hits("class A : C by run { c } {\n$property$use}\n"), "delegate lambda")
        assertEquals(listOf(5), hits("fun g() {\n class L {\n$property$use} }\n"), "local class")
    }

    @Test
    fun `an expression body ends where the setter or the next member starts`() {
        fun body(after: String): List<Int> = hits("class A {\n var x: Int\n  get() = plain\n$after fun f() { x++ }\n}\n")
        assertEquals(emptyList(), body("  private set(v) { c.value = v }\n"))
        assertEquals(emptyList(), body("  @Marked\n  set(v) { c.value = v }\n"))
        assertEquals(emptyList(), body(" private val y = c.value\n"))
        assertEquals(emptyList(), body(" companion object { val y = c.value }\n"))
        assertEquals(emptyList(), body(" init { c.value }\n"))
        assertEquals(listOf(6), body("   .plus(1) +\n  data.value\n"), "a modifier word used as a name")
    }

    @Test
    fun `long runs of names and modifiers stay linear`() {
        val names: String = "a ".repeat(100_000)
        assertEquals(emptyList(), hits("val p = $names++z\n"))
        val modifiers: String = "data\n".repeat(30_000)
        assertEquals(emptyList(), hits("var x: Int\n get() = plain\n${modifiers}\n"))
        assertEquals(emptyList(), hits("class A\n".repeat(20_000)))
    }
}
