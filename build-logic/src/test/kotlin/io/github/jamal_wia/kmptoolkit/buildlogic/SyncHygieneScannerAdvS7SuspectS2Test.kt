package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** KDoc: `x = x <op> ...` with `||` and `&&`; "Spaces, line breaks and comments between tokens do not matter, except where Kotlin itself ends a statement at a line break". Kotlin does not end a statement before `||` or `&&`. */
class SyncHygieneScannerAdvS7SuspectS2Test {
    private val main = "commonMain/kotlin/p/F.kt"

    private fun hits(rule: String, text: String): List<Int> =
        SyncHygieneScanner.scan(main, text).filter { it.rule == rule }.map { it.line }

    /** KDoc SH2 and the line break sentence. */
    @Test
    fun `a self-assignment continued by a leading logical operator is a hit`() {
        assertEquals(listOf(4), hits("SH2", """class A {
@Volatile var on = false
fun f(o: Boolean) {
on = on
    || o
}
}
"""), "or on the next line")
        assertEquals(listOf(4), hits("SH2", """class A {
@Volatile var on = false
fun f(o: Boolean) {
on = on
    && o
}
}
"""), "and on the next line")
        assertEquals(listOf(4), hits("SH2", """class A {
@Volatile var on = false
fun f(o: Boolean) {
on = on // why
    && o
}
}
"""), "after a line comment")
        assertEquals(listOf(4), hits("SH2", """fun f(s: Flow, o: Boolean) {


s.value = s.value
    || o
}
"""), "on a flow value")
    }

    /** control */
    @Test
    fun `control one line is a hit and an operator that cannot start a continuation line is not`() {
        assertEquals(listOf(4), hits("SH2", """class A {
@Volatile var on = false
fun f(o: Boolean) {
on = on || o
}
}
"""), "one line")
        assertEquals(emptyList(), hits("SH2", """class A {
@Volatile var c = 0
fun f() {
c = c
    - 1
}
}
"""), "minus starts a new statement")
    }

}
