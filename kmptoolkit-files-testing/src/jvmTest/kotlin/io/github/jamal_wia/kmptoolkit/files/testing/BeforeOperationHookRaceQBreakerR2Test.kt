package io.github.jamal_wia.kmptoolkit.files.testing

import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Unit Q round 2 breaker (concurrency-storm) against the round 1 holder fix of [FakeFileAccess.beforeOperation].
 * Contract (KDoc of `beforeOperation`): the hook runs before every operation and the property setter replaces it, so
 * an operation that STARTS after a setter returned runs that hook or a later one, never an older one, also when every
 * hook is `equals()` to every other.
 */
class BeforeOperationHookRaceQBreakerR2Test {

    private class EqualHook(val index: Int, val onRun: (Int) -> Unit) : (FakeOperation, String) -> Unit {
        override fun invoke(operation: FakeOperation, path: String) = onRun(index)
        override fun equals(other: Any?): Boolean = other is EqualHook
        override fun hashCode(): Int = 1
    }

    @Test
    fun anOperationStartedAfterASetterReturnedNeverRunsAnOlderEqualHook() {
        val rounds: Int = 500
        val perRound: Int = 10
        val total: Int = 1 + rounds * perRound
        val fake: FakeFileAccess = FakeFileAccess()
        val installed: AtomicInteger = AtomicInteger(-1) // published by the writer AFTER each setter returned
        val violation: java.util.concurrent.atomic.AtomicReference<String?> = java.util.concurrent.atomic.AtomicReference(null)
        val ran: AtomicInteger = AtomicInteger(0)
        val barrier: CyclicBarrier = CyclicBarrier(2)
        // A hang guard only: the barrier breaks, and the run fails, when the other side never arrives.
        fun meet() {
            barrier.await(60, TimeUnit.SECONDS)
        }
        val readerLocal: ThreadLocal<Int> = ThreadLocal.withInitial { -1 }
        val sink: (Int) -> Unit = { index: Int ->
            ran.incrementAndGet()
            val floor: Int = readerLocal.get()
            if (index < floor) violation.compareAndSet(null, "an operation that started after hook $floor was installed ran the older hook $index")
        }
        fake.beforeOperation = EqualHook(0, sink)
        installed.set(0)
        fun operate() {
            readerLocal.set(installed.get())
            fake.readBytes("/probe", 16)
        }
        // Every round the reader operates while the writer replaces the hook, and once more after the writer's last
        // setter of the round has returned, so both windows are met on every run.
        val reader: Thread = Thread {
            repeat(rounds) {
                meet()
                repeat(perRound) { operate() }
                meet()
                operate()
            }
        }
        reader.isDaemon = true
        reader.start()
        var index: Int = 1
        repeat(rounds) {
            meet()
            repeat(perRound) {
                fake.beforeOperation = EqualHook(index, sink)
                installed.set(index)
                index++
            }
            meet()
        }
        reader.join(60_000)
        assertTrue(!reader.isAlive, "the reader ended")
        assertNull(violation.get(), "publication order of equal hooks")
        assertEquals(total, index, "control: every hook was installed")
        assertEquals(rounds * (perRound + 1), ran.get(), "control: every operation of the reader ran a hook")
        val last: EqualHook = EqualHook(total, sink)
        fake.beforeOperation = last
        assertSame(last, fake.beforeOperation, "the getter returns the exact function that was set, equal or not")
    }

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
