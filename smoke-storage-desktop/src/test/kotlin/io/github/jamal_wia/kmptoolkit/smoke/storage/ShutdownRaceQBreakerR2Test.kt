package io.github.jamal_wia.kmptoolkit.smoke.storage

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Unit Q round 2 breaker (rows SM-1..3, concurrency-storm + contract-lawyer) of [OnceRemoval] and [ShutdownCleanup]. Contract
 * (KDoc of Shutdown.kt): the hook's removal never insists the item exists, the run's own removal removes AGAIN after a hook
 * removal without insisting, "the binding takes one thread at a time, so the two never run together", a hook "never throws" and
 * deletes the directory in every case, "a removal that failed is never reported as done".
 */
class ShutdownRaceQBreakerR2Test {

    private val root: File = File("build/shutdown-race-q-r2-test").absoluteFile

    @BeforeTest
    fun setUp() {
        root.deleteRecursively()
        check(root.mkdirs()) { "could not create $root" }
    }

    @AfterTest
    fun tearDown() {
        root.deleteRecursively()
    }

    private class Recording(private val failFirst: Boolean = false) : KeyItemRemoval {
        val calls: CopyOnWriteArrayList<Boolean> = CopyOnWriteArrayList()
        val active: AtomicInteger = AtomicInteger()
        val maxActive: AtomicInteger = AtomicInteger()

        override fun remove(expectPresent: Boolean) {
            val now: Int = active.incrementAndGet()
            maxActive.accumulateAndGet(now) { a: Int, b: Int -> maxOf(a, b) }
            try {
                calls += expectPresent
                if (failFirst && calls.size == 1) throw SmokeFailure("the hook's removal failed (breaker q r2)")
            } finally {
                active.decrementAndGet()
            }
        }
    }

    @Test
    fun `a hook removal that failed leaves the run's own removal to run and insist as it was asked`() {
        val inner: Recording = Recording(failFirst = true)
        val once: OnceRemoval = OnceRemoval(inner, waitMillis = 5_000L)
        assertFailsWith<SmokeFailure> { once.removeFromHook() }
        once.remove(expectPresent = true)
        assertEquals(listOf(false, true), inner.calls.toList(), "the failed hook removal is not a removal: the run removes, with its own control")
        // A failure of the run's own removal is the failure of every later asker (control that the outcome is recorded).
        val failing: Recording = Recording(failFirst = true)
        val second: OnceRemoval = OnceRemoval(failing, waitMillis = 5_000L)
        assertFailsWith<SmokeFailure> { second.remove(expectPresent = true) }
        assertFailsWith<SmokeFailure> { second.remove(expectPresent = true) }
        assertEquals(1, failing.calls.size, "control: the second ask did not remove again")
    }

    @Test
    fun `a run removal racing the hook removal never insists after the hook removed and never overlaps it`() {
        val seed: Long = 20_261_130L
        val random: Random = Random(seed)
        repeat(300) { round: Int ->
            val inner: Recording = Recording()
            val once: OnceRemoval = OnceRemoval(inner, waitMillis = 5_000L)
            val gate: CountDownLatch = CountDownLatch(1)
            val failures: CopyOnWriteArrayList<Throwable> = CopyOnWriteArrayList()
            val hookFirst: Boolean = random.nextBoolean()
            val run: Thread = Thread {
                gate.await(10, TimeUnit.SECONDS)
                if (hookFirst) Thread.yield()
                try { once.remove(expectPresent = true) } catch (t: Throwable) { failures += t }
            }
            val hook: Thread = Thread {
                gate.await(10, TimeUnit.SECONDS)
                if (!hookFirst) Thread.yield()
                try { once.removeFromHook() } catch (t: Throwable) { failures += t }
            }
            run.start()
            hook.start()
            gate.countDown()
            run.join(15_000)
            hook.join(15_000)
            assertFalse(run.isAlive || hook.isAlive, "seed=$seed round=$round: both threads end")
            assertTrue(failures.isEmpty(), "seed=$seed round=$round: no failure expected, got $failures")
            assertEquals(1, inner.maxActive.get(), "seed=$seed round=$round: the binding takes one thread at a time")
            val calls: List<Boolean> = inner.calls.toList()
            assertTrue(calls == listOf(true) || calls == listOf(false, false), "seed=$seed round=$round: the removals were $calls; the run never insists after the hook removed")
        }
    }

    @Test
    fun `an interrupted hook still returns without throwing, reports and deletes the directory`() {
        val directory: File = File(root, "smoke-dir").also { check(it.mkdirs()) }
        File(directory, "leftover").writeText("x")
        val reports: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        val cleanup: ShutdownCleanup = ShutdownCleanup(directory, boundMillis = 3_000L, runWaitMillis = 5_000L, endsWithMain = true, report = { line: String -> reports += line })
        val inside: CountDownLatch = CountDownLatch(1)
        val unwedge: CountDownLatch = CountDownLatch(1)
        val removal: KeyItemRemoval = cleanup.arm(object : KeyItemRemoval {
            override fun remove(expectPresent: Boolean) {
                inside.countDown()
                unwedge.await(20, TimeUnit.SECONDS)
            }
        })
        val runThread: Thread = Thread { try { removal.remove(expectPresent = true) } catch (_: Throwable) { } }
        runThread.start()
        assertTrue(inside.await(10, TimeUnit.SECONDS), "setup: the run's removal is in progress")
        val escaped: CopyOnWriteArrayList<Throwable> = CopyOnWriteArrayList()
        val hook: Thread = Thread { try { cleanup.runNow() } catch (t: Throwable) { escaped += t } }
        hook.setUncaughtExceptionHandler { _: Thread, t: Throwable -> escaped += t }
        hook.start()
        hook.interrupt() // the JVM can interrupt nothing, but a signal storm or a debugger can
        hook.join(15_000)
        try {
            assertFalse(hook.isAlive, "the hook ends within its bounds although it was interrupted")
            assertTrue(escaped.isEmpty(), "the hook never throws: $escaped")
            assertFalse(directory.exists(), "the directory is deleted in every case")
            assertNull(escaped.firstOrNull())
        } finally {
            unwedge.countDown()
            runThread.join(15_000)
        }
    }
}
