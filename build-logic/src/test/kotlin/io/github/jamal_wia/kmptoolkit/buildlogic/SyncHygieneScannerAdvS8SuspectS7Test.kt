package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** Unit S round 8. KDoc SH2: "a local variable has no getter", whatever local class stands before the block. */
class SyncHygieneScannerAdvS8SuspectS7Test {
    private fun hits(text: String): List<Int> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", text).filter { it.rule == "SH2" }.map { it.line }

    @Test
    fun `the documented rule holds`() {
        assertEquals(emptyList(), hits("""class Box(var value: Int)
fun get(block: () -> Unit) = block()
fun f(s: Box) {
    open class Local
    run {
        var v = 0
        get() { println(s.value) }
        v++
    }
}
"""), "local class without a body")
    }

    @Test
    fun `control twin`() {
        assertEquals(emptyList(), hits("""class Box(var value: Int)
fun get(block: () -> Unit) = block()
fun f(s: Box) {
    open class Local {}
    run {
        var v = 0
        get() { println(s.value) }
        v++
    }
}
"""), "local class with a body")
        assertEquals(emptyList(), hits("""class Box(var value: Int)
fun get(block: () -> Unit) = block()
fun f(s: Box) {
    println()
    run {
        var v = 0
        get() { println(s.value) }
        v++
    }
}
"""), "no local class")
    }
}
