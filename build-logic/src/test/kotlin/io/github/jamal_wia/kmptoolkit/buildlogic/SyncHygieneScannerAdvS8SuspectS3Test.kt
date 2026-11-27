package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** Unit S round 8. KDoc SH2: the accessor form is "a `var` at the top level or directly in a class, interface, object or enum entry body". `init` is a soft keyword and an ordinary name in a header. */
class SyncHygieneScannerAdvS8SuspectS3Test {
    private fun hits(text: String): List<Int> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", text).filter { it.rule == "SH2" }.map { it.line }

    @Test
    fun `the documented rule holds`() {
        assertEquals(listOf(9), hits("""class Box(var value: Int)
val cell = Box(0)
interface B
object Bi : B
class A(init: B) : B by init {
    var x: Int
        get() = cell.value
        set(v) { cell.value = v }
    fun f() { x++ }
}
"""), "parameter named init")
        assertEquals(listOf(10), hits("""class Box(var value: Int)
val cell = Box(0)
interface B
object Bi : B
class H(val init: B)
class A(h: H) : B by h.init {
    var x: Int
        get() = cell.value
        set(v) { cell.value = v }
    fun f() { x++ }
}
"""), "property named init")
    }

    @Test
    fun `control twin`() {
        assertEquals(listOf(9), hits("""class Box(var value: Int)
val cell = Box(0)
interface B
object Bi : B
class A(other: B) : B by other {
    var x: Int
        get() = cell.value
        set(v) { cell.value = v }
    fun f() { x++ }
}
"""), "parameter named other")
    }
}
