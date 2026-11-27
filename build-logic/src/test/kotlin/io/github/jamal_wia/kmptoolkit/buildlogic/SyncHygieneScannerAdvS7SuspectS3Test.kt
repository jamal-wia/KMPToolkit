package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** KDoc: `x = x <op> ...`; "The receivers of `x = x <op>` are compared token by token after dropping a leading `this.`, parentheses and `!!`". The nullable form of a counter reads `x = x!! + 1`. */
class SyncHygieneScannerAdvS7SuspectS3Test {
    private val main = "commonMain/kotlin/p/F.kt"

    private fun hits(rule: String, text: String): List<Int> =
        SyncHygieneScanner.scan(main, text).filter { it.rule == rule }.map { it.line }

    /** KDoc SH2 self-assignment. */
    @Test
    fun `a self-assignment that asserts non-null on the read is a hit`() {
        assertEquals(listOf(4), hits("SH2", """class A {
@Volatile var c: Int? = 0
fun f() {
c = c!! + 1
}
}
"""), "bare")
        assertEquals(listOf(4), hits("SH2", """class A {
@Volatile var c: Int? = 0
fun f() {
c = (c!!) + 1
}
}
"""), "inside parentheses")
        assertEquals(listOf(4), hits("SH2", """class A {
@Volatile var c: Int? = 0
fun f() {
c = (c)!! + 1
}
}
"""), "after parentheses")
        assertEquals(listOf(2), hits("SH2", """fun f(s: Flow) {
s.value = s.value!! + 1
}
"""), "on a flow value")
    }

    /** control */
    @Test
    fun `control the same without the assertion is a hit`() {
        assertEquals(listOf(4), hits("SH2", """class A {
@Volatile var c: Int? = 0
fun f() {
c = c + 1
}
}
"""), "no assertion")
        assertEquals(listOf(2), hits("SH2", """fun f(s: Flow) {
s.value = s!!.value + 1
}
"""), "assertion on the receiver")
    }

}
