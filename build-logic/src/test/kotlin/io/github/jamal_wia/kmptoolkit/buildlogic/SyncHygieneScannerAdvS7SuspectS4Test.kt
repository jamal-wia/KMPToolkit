package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** KDoc: "The receivers of `x = x <op>` are compared token by token". Two different string or character literals are different receivers; the token keeps only the quote, so they compare equal and unrelated cells are reported. */
class SyncHygieneScannerAdvS7SuspectS4Test {
    private val main = "commonMain/kotlin/p/F.kt"

    private fun hits(rule: String, text: String): List<Int> =
        SyncHygieneScanner.scan(main, text).filter { it.rule == rule }.map { it.line }

    /** KDoc SH2 receiver comparison. */
    @Test
    fun `different literal keys are different receivers`() {
        assertEquals(emptyList(), hits("SH2", """fun f(m: Reg, x: String, y: String) {
m.get("a").value = m.get("b").value + 1
}
"""), "plain strings")
        assertEquals(emptyList(), hits("SH2", """fun f(m: Reg, x: String, y: String) {
m.get('a').value = m.get('b').value + 1
}
"""), "characters")
        assertEquals(emptyList(), hits("SH2", """fun f(m: Reg, x: String, y: String) {
m["a"]!!.value = m["b"]!!.value + 1
}
"""), "index")
        assertEquals(emptyList(), hits("SH2", """fun f(m: Reg, x: String, y: String) {
m.get("k${'$'}x").value = m.get("k${'$'}y").value + 1
}
"""), "simple templates")
        assertEquals(emptyList(), hits("SH2", """fun f(m: Reg, x: String, y: String) {
m.get(${"\"\"\""}a${"\"\"\""}).value = m.get(${"\"\"\""}b${"\"\"\""}).value + 1
}
"""), "raw strings")
    }

    /** control */
    @Test
    fun `control the same literal key is a hit and different numbers are not`() {
        assertEquals(listOf(2), hits("SH2", """fun f(m: Reg, x: String, y: String) {
m["a"]!!.value = m["a"]!!.value + 1
}
"""), "same key")
        assertEquals(emptyList(), hits("SH2", """fun f(m: Reg, x: String, y: String) {
m[1].value = m[2].value + 1
}
"""), "numbers")
    }

}
