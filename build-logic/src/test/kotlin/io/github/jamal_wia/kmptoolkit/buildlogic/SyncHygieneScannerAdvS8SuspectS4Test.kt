package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** Unit S round 8. KDoc SH2: the accessor form is "a `var` at the top level or directly in a class, interface, object or enum entry body". Modifiers and annotations may stand between `enum` and `class`. */
class SyncHygieneScannerAdvS8SuspectS4Test {
    private fun hits(text: String): List<Int> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", text).filter { it.rule == "SH2" }.map { it.line }

    @Test
    fun `the documented rule holds`() {
        assertEquals(listOf(10), hits("""class Box(var value: Int)
val cell = Box(0)
interface B
object Bi : B
enum public class E {
    ONE {
    var x: Int
        get() = cell.value
        set(v) { cell.value = v }
    override fun f() { x++ }
    };
    abstract fun f()
}
"""), "enum public class")
        assertEquals(listOf(11), hits("""class Box(var value: Int)
val cell = Box(0)
interface B
object Bi : B
annotation class Ann
enum @Ann class E {
    ONE {
    var x: Int
        get() = cell.value
        set(v) { cell.value = v }
    override fun f() { x++ }
    };
    abstract fun f()
}
"""), "enum annotation class")
    }

    @Test
    fun `control twin`() {
        assertEquals(listOf(10), hits("""class Box(var value: Int)
val cell = Box(0)
interface B
object Bi : B
public enum class E {
    ONE {
    var x: Int
        get() = cell.value
        set(v) { cell.value = v }
    override fun f() { x++ }
    };
    abstract fun f()
}
"""), "public enum class")
    }
}
