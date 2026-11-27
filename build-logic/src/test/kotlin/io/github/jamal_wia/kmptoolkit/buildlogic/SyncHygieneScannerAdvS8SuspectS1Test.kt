package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** Unit S round 8. KDoc SH2: the accessor form is "a `var` at the top level or directly in a class, interface, object or enum entry body". A header that delegates to an object expression still has a body. */
class SyncHygieneScannerAdvS8SuspectS1Test {
    private fun hits(text: String): List<Int> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", text).filter { it.rule == "SH2" }.map { it.line }

    @Test
    fun `the documented rule holds`() {
        assertEquals(listOf(9), hits("""class Box(var value: Int)
val cell = Box(0)
interface B
object Bi : B
class A : B by object : B {} {
    var x: Int
        get() = cell.value
        set(v) { cell.value = v }
    fun f() { x++ }
}
"""), "object delegate")
        assertEquals(listOf(9), hits("""class Box(var value: Int)
val cell = Box(0)
interface B
object Bi : B
class A : B by object : B {}, Comparable<Int> by 1 {
    var x: Int
        get() = cell.value
        set(v) { cell.value = v }
    fun f() { x++ }
}
"""), "object delegate then a second supertype")
    }

    @Test
    fun `control twin`() {
        assertEquals(listOf(9), hits("""class Box(var value: Int)
val cell = Box(0)
interface B
object Bi : B
class A : B by Bi {
    var x: Int
        get() = cell.value
        set(v) { cell.value = v }
    fun f() { x++ }
}
"""), "plain delegate")
        assertEquals(listOf(9), hits("""class Box(var value: Int)
val cell = Box(0)
interface B
object Bi : B
class A : B by (object : B {}) {
    var x: Int
        get() = cell.value
        set(v) { cell.value = v }
    fun f() { x++ }
}
"""), "parenthesised object delegate")
    }
}
