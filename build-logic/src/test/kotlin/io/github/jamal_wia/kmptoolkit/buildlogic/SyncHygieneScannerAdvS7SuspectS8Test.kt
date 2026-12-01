package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** KDoc SH2: the accessor form is a `var` whose GETTER reads `.value`. A call `store.get() { ... }` with a trailing lambda is no getter, but it registers the preceding local. */
class SyncHygieneScannerAdvS7SuspectS8Test {
    private val main = "commonMain/kotlin/p/F.kt"

    private fun hits(rule: String, text: String): List<Int> =
        SyncHygieneScanner.scan(main, text).filter { it.rule == rule }.map { it.line }

    /** KDoc SH2 accessor form. */
    @Test
    fun `a call named get with a trailing lambda does not register the variable above it`() {
        assertEquals(emptyList(), hits("SH2", """class A {
 fun f(store: Store, k: Flow) {
  var attempts = 0
  store.get() { println(k.value) }
  attempts++
 }
}
"""), "qualified call")
        assertEquals(emptyList(), hits("SH2", """class A {
 fun f(store: Store, k: Flow) {
  var attempts = 0
  get() { println(k.value) }
  attempts++
 }
}
"""), "bare call")
    }

    /** control */
    @Test
    fun `control a real getter registers and a plain read does not`() {
        assertEquals(listOf(5), hits("SH2", """class A {
 var attempts: Int
  get() { return k.value }
 set(v) {}
 fun f() { attempts++ }
}
"""), "getter")
        assertEquals(emptyList(), hits("SH2", """class A {
 fun f(store: Store, k: Flow) {
  var attempts = 0
  println(k.value)
  attempts++
 }
}
"""), "plain read")
    }

}
