package io.github.jamal_wia.kmptoolkit.files.testing

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Unit Q round 1 breaker: replacing the [FakeFileAccess.beforeOperation] hook from inside a running hook, and with
 * plainly different functions. Contract (KDoc of `beforeOperation`): the hook runs before every operation; the setter
 * replaces it. Passing controls next to the equal-hook suspects.
 */
class BeforeOperationHookSwapQBreakerR1Test {

    private fun operate(fake: FakeFileAccess) {
        fake.readBytes("/probe", 16)
    }

    @Test
    fun aHookThatReplacesItselfRunsOncePerGeneration() {
        val seen: MutableList<String> = ArrayList()
        val fake: FakeFileAccess = FakeFileAccess()
        fake.beforeOperation = { _: FakeOperation, _: String ->
            seen += "first"
            fake.beforeOperation = { _: FakeOperation, _: String -> seen += "second" }
        }
        operate(fake)
        assertEquals(listOf("first"), seen.take(1), "the first hook runs for the operation that installed it")
        val afterFirst: Int = seen.size
        operate(fake)
        assertEquals("second", seen[afterFirst], "the replacement runs for the next operation")
        assertEquals(setOf("first", "second"), seen.toSet(), "control: both generations ran")
    }

    @Test
    fun aHookThatClearsItselfStopsAfterItsOwnOperation() {
        var runs = 0
        val fake: FakeFileAccess = FakeFileAccess()
        fake.beforeOperation = { _: FakeOperation, _: String ->
            runs++
            fake.beforeOperation = null
        }
        operate(fake)
        val afterFirst: Int = runs
        operate(fake)
        assertEquals(1, afterFirst, "control: the hook ran for the first operation")
        assertEquals(afterFirst, runs, "a cleared hook does not run for the next operation")
    }
}
