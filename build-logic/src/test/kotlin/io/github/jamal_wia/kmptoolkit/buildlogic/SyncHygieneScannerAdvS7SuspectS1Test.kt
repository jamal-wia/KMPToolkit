package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** KDoc SH2: `++x` and `--x` are counted. The operand of an infix function is a prefix expression: `a to ++c`. */
class SyncHygieneScannerAdvS7SuspectS1Test {
    private val main = "commonMain/kotlin/p/F.kt"

    private fun hits(rule: String, text: String): List<Int> =
        SyncHygieneScanner.scan(main, text).filter { it.rule == rule }.map { it.line }

    /** KDoc SH2: `++x`, `--x`. */
    @Test
    fun `a prefix increment that is the right operand of an infix function is a hit`() {
        assertEquals(listOf(4), hits("SH2", """class A {
@Volatile var c = 0
fun f(a: Int) {
val x = a to ++c
}
}
"""), "a to ++c")
        assertEquals(listOf(4), hits("SH2", """class A {
@Volatile var c = 0
fun f(a: Int) {
val x = a until --c
}
}
"""), "a until --c")
        assertEquals(listOf(4), hits("SH2", """class A {
@Volatile var c = 0
fun f(a: Int) {
val x = a or ++c
}
}
"""), "a or ++c")
        assertEquals(listOf(4), hits("SH2", """class A {
@Volatile var c = 0
fun f(a: Int) {
val x = a downTo ++c
}
}
"""), "a downTo ++c")
    }

    /** control */
    @Test
    fun `control the same increment behind an operator or as a postfix operand is a hit`() {
        assertEquals(listOf(4), hits("SH2", """class A {
@Volatile var c = 0
fun f(a: Int) {
val x = a + ++c
}
}
"""), "a + ++c")
        assertEquals(listOf(4), hits("SH2", """class A {
@Volatile var c = 0
fun f(a: Int) {
val x = a..++c
}
}
"""), "a..++c")
        assertEquals(listOf(4), hits("SH2", """class A {
@Volatile var c = 0
fun f(a: Int) {
val x = a to c++
}
}
"""), "a to c++")
        assertEquals(listOf(4), hits("SH2", """class A {
@Volatile var c = 0
fun f(a: Int) {
val x = a to (++c)
}
}
"""), "a to (++c)")
    }

}
