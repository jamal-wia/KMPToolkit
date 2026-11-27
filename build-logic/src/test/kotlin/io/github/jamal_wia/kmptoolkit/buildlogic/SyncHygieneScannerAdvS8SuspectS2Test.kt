package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** Unit S round 8. KDoc SH2: the accessor form is "a `var` at the top level or directly in a class, interface, object or enum entry body". The braces of an if/else or try delegate belong to the header. */
class SyncHygieneScannerAdvS8SuspectS2Test {
    private fun hits(text: String): List<Int> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", text).filter { it.rule == "SH2" }.map { it.line }

    @Test
    fun `the documented rule holds`() {
        assertEquals(listOf(9), hits("""class Box(var value: Int)
val cell = Box(0)
interface B
object Bi : B
class A(on: Boolean) : B by if (on) { Bi } else { Bi } {
    var x: Int
        get() = cell.value
        set(v) { cell.value = v }
    fun f() { x++ }
}
"""), "if else")
        assertEquals(listOf(9), hits("""class Box(var value: Int)
val cell = Box(0)
interface B
object Bi : B
class A : B by try { Bi } finally { } {
    var x: Int
        get() = cell.value
        set(v) { cell.value = v }
    fun f() { x++ }
}
"""), "try finally")
        assertEquals(listOf(9), hits("""class Box(var value: Int)
val cell = Box(0)
interface B
object Bi : B
class A : B by try { Bi } catch (e: Exception) { Bi } {
    var x: Int
        get() = cell.value
        set(v) { cell.value = v }
    fun f() { x++ }
}
"""), "try catch")
    }

    @Test
    fun `control twin`() {
        assertEquals(listOf(9), hits("""class Box(var value: Int)
val cell = Box(0)
interface B
object Bi : B
class A(on: Boolean) : B by if (on) Bi else Bi {
    var x: Int
        get() = cell.value
        set(v) { cell.value = v }
    fun f() { x++ }
}
"""), "if else without braces")
        assertEquals(listOf(9), hits("""class Box(var value: Int)
val cell = Box(0)
interface B
object Bi : B
class A(on: Boolean) : B by when { on -> Bi; else -> Bi } {
    var x: Int
        get() = cell.value
        set(v) { cell.value = v }
    fun f() { x++ }
}
"""), "when")
    }
}
