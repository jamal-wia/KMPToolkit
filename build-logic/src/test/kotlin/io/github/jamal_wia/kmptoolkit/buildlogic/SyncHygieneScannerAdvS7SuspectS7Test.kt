package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** KDoc SH2: the getter reads `.value` anywhere; "the expression inside a `${...}` template is" code. A template outside brackets ends the search for the getter and the scan of its body. */
class SyncHygieneScannerAdvS7SuspectS7Test {
    private val main = "commonMain/kotlin/p/F.kt"

    private fun hits(rule: String, text: String): List<Int> =
        SyncHygieneScanner.scan(main, text).filter { it.rule == rule }.map { it.line }

    /** KDoc SH2 accessor form: "reads `.value` of any receiver anywhere in its body". */
    @Test
    fun `a getter that reads value registers the name`() {
        assertEquals(listOf(5), hits("SH2", """class A {
 var x: Int
  get() = "${'$'}{tag}".length + c.value
 set(v) {}
 fun f() { x++ }
}
"""), "template before the read")
        assertEquals(listOf(5), hits("SH2", """class A {
 var x: Int = "${'$'}{tag}".length
  get() = c.value
 set(v) {}
 fun f() { x++ }
}
"""), "template in the initialiser")
    }

    /** control */
    @Test
    fun `control`() {
        assertEquals(listOf(5), hits("SH2", """class A {
 var x: Int
  get() = "${'$'}{c.value}".length
 set(v) {}
 fun f() { x++ }
}
"""), "read inside the template")
        assertEquals(listOf(5), hits("SH2", """class A {
 var x: Int
  get() = "${'$'}tag".length + c.value
 set(v) {}
 fun f() { x++ }
}
"""), "simple template")
        assertEquals(emptyList(), hits("SH2", """class A {
 var x: Int
  get() = "${'$'}{tag}".length
 set(v) {}
 fun f() { x++ }
}
"""), "no value read")
    }

}
