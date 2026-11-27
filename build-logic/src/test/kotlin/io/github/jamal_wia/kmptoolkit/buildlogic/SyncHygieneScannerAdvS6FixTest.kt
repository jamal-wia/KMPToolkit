package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/** Edges of the SH2 getter, `<receiver>.value`, receiver comparison and marker rules, next to the round 6 cases. */
class SyncHygieneScannerAdvS6FixTest {
    private fun scan(text: String): List<Pair<Int, String>> =
        SyncHygieneScanner.scan("commonMain/kotlin/p/F.kt", text).map { it.line to it.rule }

    private fun sh2(text: String): List<Pair<Int, String>> = scan(text).filter { it.second == "SH2" }

    private fun accessor(getter: String): List<Pair<Int, String>> =
        scan("class A {\n  var clock: Long\n    $getter\n  fun f() { clock++ }\n}\n")

    /** The line of the `clock++` that follows [getter]. */
    private fun statementLine(getter: String): Int = 4 + getter.count { it == '\n' }

    @Test
    fun `a getter body goes on across a line break at the dot of a chain`() {
        for (getter in listOf("get() =\n      a\n      .value", "get() = a.\n      value", "get() =\n      if (on) a.value else 0L")) {
            assertEquals(listOf(statementLine(getter) to "SH2"), accessor(getter), getter)
        }
    }

    @Test
    fun `a getter body ends at the line break and reads nothing after it`() {
        for (getter in listOf("get() = 1L\n    // a.value", "get() = 1L; fun g() = a.value", "get() { return 1L }")) {
            assertEquals(emptyList(), accessor(getter), getter)
        }
    }

    @Test
    fun `a bare value and this value need a registered cell`() {
        assertEquals(emptyList(), scan("class A {\n  var value = 0\n  fun f() { value++; this.value += 1; value = value + 1 }\n}\n"))
        assertEquals(listOf(3 to "SH2"), scan("class A {\n  fun f(h: H) {\n    h.value = h.value + 1\n  }\n}\n"))
    }

    @Test
    fun `receivers are compared without this parentheses and not-null assertions`() {
        val head = "class A { @Volatile var c = 0\n  fun f() {\n    "
        for (statement in listOf("(this).c = c + 1", "c = (this).c + 1", "((a))!!.c = a.c + 1", "this.a.c = ((a)).c + 1")) {
            assertEquals(listOf(3 to "SH2"), sh2("$head$statement\n  }\n}\n"), statement)
        }
        assertEquals(emptyList(), sh2("${head}this.a.c = c + 1\n  }\n}\n"))
    }

    @Test
    fun `a long run of parentheses around both receivers is compared`() {
        val wrapped: String = "(".repeat(20_000) + "a" + ")".repeat(20_000)
        val text = "class A { @Volatile var c = 0\n  fun f() {\n    $wrapped.c = $wrapped.c + 1\n  }\n}\n"
        assertEquals(listOf(3 to "SH2"), sh2(text))
    }

    @Test
    fun `an ambiguous marker suppresses nothing and a marker over a guarded statement only is stale`() {
        val marker = "// sync-hygiene-ignore: SH2 not-a-cell Bar"
        assertEquals(
            listOf(2 to "SH2", 2 to "SH-SUPPRESSION"),
            scan("fun f(a: Bar, b: Bar) {\n  a.value++; b.value++ $marker\n}\n").sortedByDescending { it.second },
        )
        assertEquals(
            listOf(3 to "SH-SUPPRESSION"),
            scan("fun f(a: Bar) {\n  // sync-hygiene-ignore: SH2 guarded-by lock\n  a.value++ $marker\n}\n"),
        )
    }
}
