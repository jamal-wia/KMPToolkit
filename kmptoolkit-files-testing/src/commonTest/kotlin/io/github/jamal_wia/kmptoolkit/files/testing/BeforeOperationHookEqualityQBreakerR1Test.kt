// SUSPECT file, not committed. Copy to kmptoolkit-files-testing/src/commonTest/kotlin/io/github/jamal_wia/kmptoolkit/files/testing/BeforeOperationHookEqualityQBreakerR1Test.kt
// then, from the worktree: ANDROID_HOME=$HOME/Library/Android/sdk timeout 300 ./gradlew --console=plain :kmptoolkit-files-testing:jvmTest --tests '*BeforeOperationHookEqualityQBreakerR1Test' --rerun
package io.github.jamal_wia.kmptoolkit.files.testing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Unit Q round 1 breaker, D-9 sweep of the fake file system's hook cell. Contract: [FakeFileAccess.beforeOperation]
 * KDoc, "the hook runs before every operation"; a property setter replaces the previous value, whatever that value's
 * `equals` says (briefs/SYNC.md: a cell holding a callback directly drops an equal write and the replaced callback keeps
 * running).
 */
class BeforeOperationHookEqualityQBreakerR1Test {

    /** Value-equal for every instance (as a data class of identical fields would be), yet each one reports its own tag. */
    private class EqualHook(val tag: String, val hits: MutableList<String>) : (FakeOperation, String) -> Unit {
        override fun invoke(operation: FakeOperation, path: String) {
            hits += tag
        }

        override fun equals(other: Any?): Boolean = other is EqualHook

        override fun hashCode(): Int = 1
    }

    private class ThrowingEqualsHook(val hits: MutableList<String>) : (FakeOperation, String) -> Unit {
        override fun invoke(operation: FakeOperation, path: String) {
            hits += "throwing"
        }

        override fun equals(other: Any?): Boolean = throw IllegalStateException("equals of a consumer hook")

        override fun hashCode(): Int = 7
    }

    private fun operate(fake: FakeFileAccess) {
        fake.readBytes("/probe", 16)
    }

    @Test
    fun replacingTheHookWithAnEqualButDistinctOneRunsOnlyTheSecond() {
        val hits: MutableList<String> = ArrayList()
        val fake: FakeFileAccess = FakeFileAccess()
        fake.beforeOperation = EqualHook("first", hits)
        operate(fake)
        assertTrue(hits.isNotEmpty() && hits.all { it == "first" }, "control: the first hook runs, got $hits")
        hits.clear()

        fake.beforeOperation = EqualHook("second", hits)
        operate(fake)

        assertTrue(hits.isNotEmpty(), "the second hook runs")
        assertEquals(setOf("second"), hits.toSet(), "only the most recently set hook runs, got $hits")
    }

    @Test
    fun aHookWhoseEqualsThrowsCanStillBeClearedAndReplaced() {
        val hits: MutableList<String> = ArrayList()
        val fake: FakeFileAccess = FakeFileAccess()
        fake.beforeOperation = ThrowingEqualsHook(hits)
        operate(fake)
        assertTrue(hits.isNotEmpty(), "control: the hook runs before it is cleared")
        hits.clear()

        fake.beforeOperation = null // must not call the old hook's equals

        operate(fake)
        assertEquals(emptyList(), hits, "a cleared hook no longer runs")

        fake.beforeOperation = ThrowingEqualsHook(hits)
        fake.beforeOperation = EqualHook("replacement", hits) // must not call the old hook's equals either
        hits.clear()
        operate(fake)
        assertEquals(setOf("replacement"), hits.toSet(), "the replacement runs alone, got $hits")
    }
}
