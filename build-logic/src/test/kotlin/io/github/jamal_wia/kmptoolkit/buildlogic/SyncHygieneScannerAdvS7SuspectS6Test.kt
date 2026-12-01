package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** KDoc SH2: the getter reads `.value` of any receiver anywhere. A class literal (`::class`) or a receiver whose name is a soft keyword or `set` ends the scan of the body. */
class SyncHygieneScannerAdvS7SuspectS6Test {
    private val main = "commonMain/kotlin/p/F.kt"

    private fun hits(rule: String, text: String): List<Int> =
        SyncHygieneScanner.scan(main, text).filter { it.rule == rule }.map { it.line }

    /** KDoc SH2 accessor form: "reads `.value` of any receiver anywhere in its body". */
    @Test
    fun `a getter that reads value registers the name`() {
        assertEquals(listOf(5), hits("SH2", """class A {
 var x: Int
  get() = A::class.hashCode() + c.value
 set(v) {}
 fun f() { x++ }
}
"""), "class literal")
        assertEquals(listOf(5), hits("SH2", """class A {
 var x: Int
  get() = set.value
 set(v) {}
 fun f() { x++ }
}
"""), "a receiver named set")
        assertEquals(listOf(5), hits("SH2", """class A {
 var x: Int
  get() = w.init.c.value
 set(v) {}
 fun f() { x++ }
}
"""), "a segment named init")
        assertEquals(listOf(5), hits("SH2", """class A {
 var x: Int
  get() = w.companion.c.value
 set(v) {}
 fun f() { x++ }
}
"""), "a segment named companion")
        assertEquals(listOf(5), hits("SH2", """class A {
 var x: Int
  get() = w.enum.c.value
 set(v) {}
 fun f() { x++ }
}
"""), "a segment named enum")
        assertEquals(listOf(5), hits("SH2", """class A {
 var x: Int
  get() = w.constructor.c.value
 set(v) {}
 fun f() { x++ }
}
"""), "a segment named constructor")
    }

    /** control */
    @Test
    fun `control`() {
        assertEquals(listOf(5), hits("SH2", """class A {
 var x: Int
  get() = flags.value
 set(v) {}
 fun f() { x++ }
}
"""), "another name")
        assertEquals(listOf(5), hits("SH2", """class A {
 var x: Int
  get() = pick(A::class) + c.value
 set(v) {}
 fun f() { x++ }
}
"""), "a class literal in brackets")
        assertEquals(emptyList(), hits("SH2", """class A {
 var x: Int
  get() = A::class.hashCode()
 set(v) {}
 fun f() { x++ }
}
"""), "no value read")
    }

}
