package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 6 (rule-model adversary, low), the self-assignment compares the two receivers token by token.
 * Contract: KDoc / CONTRIBUTING SH2 "the self-assignment `x = x <op> ...`" with "the `this.x` forms"; the scan reads `a.x = a.x + 1` as a
 * hit and `a.x = b.x + 1` as none. A receiver that is the same object written two ways is read as a different one: a leading
 * `this.` on the left only (`this.a.c = a.c + 1`), redundant parentheses (`a.c = (a).c + 1`), a `!!` on the left only
 * (`n!!.c = n.c + 1`, legal: `n!!` smart-casts `n` for the right side). Each is a get-then-set of one cell. Every input is legal on
 * kotlinc 2.4.21 (kt/s9.kt).
 */
class SyncHygieneScannerAdvS6SuspectS8Test {
    private val foo = "commonMain/kotlin/p/Foo.kt" to "class Foo { @Volatile var c = 0 }\n"

    private fun sh2(statement: String): List<Int> {
        val user = "commonMain/kotlin/p/H.kt" to "class H(val a: Foo, val n: Foo?) {\n  val b = Foo()\n  fun f() {\n    $statement\n  }\n}\n"
        return SyncHygieneScanner.scanModule(listOf(foo, user)).filter { it.rule == "SH2" }.map { it.line }
    }

    @Test
    fun `control the same receiver is a hit and a different receiver is not`() {
        assertEquals(listOf(4), sh2("a.c = a.c + 1"))
        assertEquals(emptyList(), sh2("a.c = b.c + 1"))
        assertEquals(emptyList(), sh2("this.a.c = b.c + 1"))
    }

    @Test
    fun `a leading this on the left only is the same receiver`() {
        assertEquals(listOf(4), sh2("this.a.c = a.c + 1"))
    }

    @Test
    fun `redundant parentheses or a not-null assertion on one side is the same receiver`() {
        assertEquals(listOf(4), sh2("a.c = (a).c + 1"))
        assertEquals(listOf(4), sh2("n!!.c = n.c + 1"))
    }
}
