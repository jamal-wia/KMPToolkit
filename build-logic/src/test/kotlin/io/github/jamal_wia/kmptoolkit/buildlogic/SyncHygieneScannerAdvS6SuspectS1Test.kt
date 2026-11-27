package io.github.jamal_wia.kmptoolkit.buildlogic

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Round 6 (rule-model adversary), SH2 does not see a read-modify-write on the `value` of a MutableStateFlow cell.
 * Contract: the SH2 advice ("loses updates under contention; use a MutableStateFlow with update/getAndUpdate"),
 * plans/volatile-replacement.md row "Counter/budget decremented with --/++/+= on a @Volatile -> MutableStateFlow with
 * update { it + 1 }" ("a volatile RMW loses updates under contention") and CONTRIBUTING SH2 ("a read-modify-write that loses updates").
 * The replacement tool of the rule, `MutableStateFlow`, has the same flaw when it is written `n.value += 1`, `n.value++` or
 * `n.value = n.value + 1`: a get-then-set. The scan registers only @Volatile, stateCell and accessor-backed names, so the
 * converted code carries the old defect and the guard is silent. Real code in 7.0.0 production: FakePermissionController.kt
 * `revision.value += 1`, FakeAudioRecorder.kt `_elapsed.value += duration`. Every input is legal on kotlinc 2.4.21 (kt/s1.kt).
 */
class SyncHygieneScannerAdvS6SuspectS1Test {
    private fun lines(vararg files: Pair<String, String>): Map<String, List<Int>> =
        SyncHygieneScanner.scanModule(files.toList()).filter { it.rule == "SH2" }.groupBy({ it.file }, { it.line })

    /** The declaration is on line 2, the statement on line 4. */
    private fun body(declaration: String, statement: String): String =
        "class A {\n  $declaration\n  fun f() {\n    $statement\n  }\n}\n"

    private val declarations: List<String> = listOf(
        "private val n = MutableStateFlow(0)",
        "private val n: MutableStateFlow<Int> = MutableStateFlow(0)",
    )

    @Test
    fun `a get-then-set on the value of a MutableStateFlow is a hit`() {
        for (declaration in declarations) {
            for (statement in listOf("n.value += 1", "n.value++", "++n.value", "n.value -= 1", "n.value = n.value + 1", "this.n.value += 1")) {
                assertEquals(
                    mapOf("commonMain/kotlin/p/F.kt" to listOf(4)),
                    lines("commonMain/kotlin/p/F.kt" to body(declaration, statement)),
                    "$declaration / $statement",
                )
            }
        }
    }

    @Test
    fun `control update, a plain assignment and a read are no hits`() {
        for (declaration in declarations) {
            for (statement in listOf("n.update { it + 1 }", "n.value = 5", "val y = n.value + 1", "n.getAndUpdate { it + 1 }")) {
                assertEquals(emptyMap(), lines("commonMain/kotlin/p/F.kt" to body(declaration, statement)), "$declaration / $statement")
            }
        }
    }

    @Test
    fun `the same get-then-set through a receiver in another file of the module is a hit`() {
        val holder = "class H { val n = MutableStateFlow(0) }\n"
        val user = "fun g(h: H) {\n  h.n.value += 1\n}\n"
        assertEquals(
            mapOf("commonMain/kotlin/p/U.kt" to listOf(2)),
            lines("commonMain/kotlin/p/H.kt" to holder, "commonMain/kotlin/p/U.kt" to user),
        )
        val update = "fun g(h: H) {\n  h.n.update { it + 1 }\n}\n"
        assertEquals(emptyMap(), lines("commonMain/kotlin/p/H.kt" to holder, "commonMain/kotlin/p/U.kt" to update), "control")
    }
}
