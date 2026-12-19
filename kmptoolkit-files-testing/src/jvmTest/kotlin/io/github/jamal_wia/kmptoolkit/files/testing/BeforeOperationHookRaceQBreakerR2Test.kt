package io.github.jamal_wia.kmptoolkit.files.testing

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * Unit Q round 2 breaker against the round 1 holder fix of [FakeFileAccess.beforeOperation].
 * Contract (KDoc of `beforeOperation`): the hook runs before every operation and the property setter replaces it,
 * whatever its `equals()` says.
 */
class BeforeOperationHookRaceQBreakerR2Test {

    @Test
    fun aHookWhoseEqualsHashCodeAndToStringThrowIsSetRunClearedAndReplacedWithoutAnyOfThemRunning() {
        val runs: AtomicInteger = AtomicInteger(0)
        val hostile: (FakeOperation, String) -> Unit = object : (FakeOperation, String) -> Unit {
            override fun invoke(operation: FakeOperation, path: String) {
                runs.incrementAndGet()
            }
            override fun equals(other: Any?): Boolean = throw IllegalStateException("equals of a consumer hook")
            override fun hashCode(): Int = throw IllegalStateException("hashCode of a consumer hook")
            override fun toString(): String = throw IllegalStateException("toString of a consumer hook")
        }
        val fake: FakeFileAccess = FakeFileAccess()
        fake.beforeOperation = hostile
        fake.readBytes("/probe", 16)
        assertEquals(1, runs.get(), "control: the hostile hook ran for the operation")
        assertSame(hostile, fake.beforeOperation)
        fake.beforeOperation = hostile // the very same object again: a real store, not a no-op
        fake.readBytes("/probe", 16)
        assertEquals(2, runs.get(), "setting the same hook again keeps it running")
        fake.beforeOperation = null
        fake.readBytes("/probe", 16)
        assertEquals(2, runs.get(), "a cleared hook no longer runs")
        assertNull(fake.beforeOperation)
    }
}
