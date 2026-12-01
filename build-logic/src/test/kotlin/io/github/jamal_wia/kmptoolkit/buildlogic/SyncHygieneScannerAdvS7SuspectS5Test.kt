package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** KDoc SH2: the accessor form is a `var` whose getter reads `.value` anywhere in its body. An expression body that Kotlin continues on the next line is cut at the line break. */
class SyncHygieneScannerAdvS7SuspectS5Test {
    private val main = "commonMain/kotlin/p/F.kt"

    private fun hits(rule: String, text: String): List<Int> =
        SyncHygieneScanner.scan(main, text).filter { it.rule == rule }.map { it.line }

    /** KDoc SH2 accessor form: "reads `.value` of any receiver anywhere in its body". */
    @Test
    fun `a getter that reads value registers the name`() {
        assertEquals(listOf(6), hits("SH2", """class A {
 var x: Int
  get() = if (on) 0
   else c.value
 set(v) {}
 fun f() { x++ }
}
"""), "else on its own line")
        assertEquals(listOf(8), hits("SH2", """class A {
 var x: Int
  get() = if (on)
   a.value
  else
   b.value
 set(v) {}
 fun f() { x++ }
}
"""), "if and else on separate lines")
        assertEquals(listOf(6), hits("SH2", """class A {
 var x: Int
  get() = o
   ?: c.value
 set(v) {}
 fun f() { x++ }
}
"""), "elvis on the next line")
        assertEquals(listOf(6), hits("SH2", """class A {
 var x: Int
  get() = base +
   c.value
 set(v) {}
 fun f() { x++ }
}
"""), "operator at the end of the line")
        assertEquals(listOf(8), hits("SH2", """class A {
 var x: Int
  get() = if (on
  ) 0 else 1
   .plus(0) +
   c.value
 set(v) {}
 fun f() { x++ }
}
"""), "logical operator on the next line")
    }

    /** control */
    @Test
    fun `control`() {
        assertEquals(listOf(5), hits("SH2", """class A {
 var x: Int
  get() = if (on) a.value else b.value
 set(v) {}
 fun f() { x++ }
}
"""), "one line")
        assertEquals(listOf(6), hits("SH2", """class A {
 var x: Int
  get() = c
   .value
 set(v) {}
 fun f() { x++ }
}
"""), "a dot break")
        assertEquals(emptyList(), hits("SH2", """class A {
 var x: Int
  get() = base +
   other
 set(v) {}
 fun f() { x++ }
}
"""), "no value read")
    }

}
