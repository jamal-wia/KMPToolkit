package io.github.jamal_wia.kmptoolkit.storage.internal.desktop

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Group sto-desktop, phase A breaker round 5 (decisions.md D-23), part A5: the round-6 redesign of thread death in
 * [NativeExecutor] (a dying thread settles its call once more, forgets itself and hands the queue to a replacement; `call()`
 * re-checks the thread after its offer) attacked through the `beforeDelivery` seam, which the executor itself names as the
 * place an `OutOfMemoryError` comes from after a call returned:
 *
 * - the KDoc of `call`: "[discard] receives a result nobody will read", and 05: a late result "is discarded and the key bytes
 *   in it are wiped". A value whose delivery fails is read by nobody, whether its caller already left (abandoned while running)
 *   or is told `Threw`;
 * - thread deaths, a failed thread start and `close()` each answer their call, and the executor recovers.
 *
 * No sleeps; every wait has a hard bound.
 */
class NativeExecutorA5BreakerR5Test {

    private val executors: MutableList<NativeExecutor> = CopyOnWriteArrayList()
    private val threads: MutableList<Thread> = CopyOnWriteArrayList()

    @AfterTest
    fun closeAll() {
        executors.forEach { it.close() }
        threads.forEach { it.join(HANG_BOUND_MS) }
    }

    /** Makes daemon threads, records how they died, and can make `start()` fail for chosen asks (a thread limit). */
    private inner class DeathFactory(private val startFailsOn: (Int) -> Boolean = { false }) : ThreadFactory {
        val asked: AtomicInteger = AtomicInteger()
        val started: AtomicInteger = AtomicInteger()
        val startFailures: AtomicInteger = AtomicInteger()
        val deaths: MutableList<Throwable> = CopyOnWriteArrayList()

        override fun newThread(runnable: Runnable): Thread {
            val index: Int = asked.incrementAndGet()
            val failStart: Boolean = startFailsOn(index)
            val thread: Thread = object : Thread(runnable, "breaker5-a5-native-$index") {
                override fun start() {
                    if (failStart) {
                        startFailures.incrementAndGet()
                        throw OutOfMemoryError("unable to create native thread (breaker A5)")
                    }
                    super.start()
                    started.incrementAndGet()
                }
            }
            thread.isDaemon = true
            // The injected Error ends a thread by design: record it instead of letting the JVM print it.
            thread.setUncaughtExceptionHandler { _: Thread, error: Throwable -> deaths += error }
            threads += thread
            return thread
        }
    }

    /** Throws an [OutOfMemoryError] on the chosen visits of the executor's `beforeDelivery` seam. */
    private class DeliverySeam(private val failOn: Set<Int>) {
        val visits: AtomicInteger = AtomicInteger()
        val thrown: AtomicInteger = AtomicInteger()

        fun visit() {
            if (visits.incrementAndGet() in failOn) {
                thrown.incrementAndGet()
                throw InjectedDeliveryFailure()
            }
        }
    }

    private class InjectedDeliveryFailure : OutOfMemoryError("allocation failed while delivering (breaker A5 seam)")

    private fun executorOf(factory: ThreadFactory, seam: DeliverySeam): NativeExecutor =
        NativeExecutor(factory, beforeDelivery = seam::visit).also { executors += it }

    @Test
    fun `a late result whose delivery fails after its caller left is still handed to discard and wiped`() = runBlocking {
        val seam = DeliverySeam(failOn = setOf(1))
        val factory = DeathFactory()
        val executor: NativeExecutor = executorOf(factory, seam)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secret = ByteArray(32) { 0x5A }
        val discarded: MutableList<ByteArray> = CopyOnWriteArrayList()

        withTimeout(HANG_BOUND_SECONDS.seconds) {
            val caller: Deferred<NativeOutcome<ByteArray>> = async(start = CoroutineStart.UNDISPATCHED) {
                executor.call(null, discard = { value: ByteArray -> discarded += value; value.fill(0) }) {
                    started.countDown()
                    check(release.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)) { "the test never released the call" }
                    secret
                }
            }
            check(started.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)) { "the call never started" }
            // The caller leaves while its call runs: its result now belongs to nobody but `discard`.
            caller.cancelAndJoin()
            release.countDown()
            // One thread, first in first out: when this call answers, the first call's delivery has been handled.
            assertIs<NativeOutcome.Completed<Int>>(executor.call<Int>(null) { 1 }, "control: the executor still serves calls")
        }

        assertEquals(1, seam.thrown.get(), "control: the delivery of the abandoned result failed once (the seam threw)")
        assertEquals(0, factory.deaths.size, "control: one failed delivery does not kill the thread")
        assertEquals(
            1,
            discarded.size,
            "KDoc of call: 'discard receives a result nobody will read'; 05: a late result 'is discarded and the key bytes in it are " +
                "wiped'. The caller had left and the delivery failed, so the 32-byte result was dropped without reaching discard",
        )
        assertTrue(secret.all { it == 0.toByte() }, "the abandoned key bytes were never wiped")
    }

    @Test
    fun `a result whose delivery fails while its caller waits is handed to discard when the caller is told Threw`() = runBlocking {
        val seam = DeliverySeam(failOn = setOf(1))
        val executor: NativeExecutor = executorOf(DeathFactory(), seam)
        val secret = ByteArray(32) { 0x3C }
        val discarded: MutableList<ByteArray> = CopyOnWriteArrayList()

        val outcome: NativeOutcome<ByteArray> = withTimeout(HANG_BOUND_SECONDS.seconds) {
            executor.call(null, discard = { value: ByteArray -> discarded += value; value.fill(0) }) { secret }
        }

        val threw: NativeOutcome.Threw = assertIs<NativeOutcome.Threw>(outcome, "control: the caller is told the delivery failed")
        assertIs<InjectedDeliveryFailure>(threw.cause, "control: the failure is the injected one")
        assertEquals(
            1,
            discarded.size,
            "the call produced a key but its caller got Threw: nobody will ever read that value, so it must reach discard " +
                "('discard receives a result nobody will read'); it was dropped unwiped",
        )
        assertTrue(secret.all { it == 0.toByte() }, "the undelivered key bytes were never wiped")
    }

    @Test
    fun `a thread death, a failed thread start and close each answer their call and the executor recovers`() {
        // Two failed deliveries in a row kill the thread, its replacement cannot be started, the one after that serves,
        // and a closed executor refuses.
        val seam = DeliverySeam(failOn = setOf(1, 2))
        val factory = DeathFactory(startFailsOn = { index: Int -> index == 2 })
        val executor: NativeExecutor = executorOf(factory, seam)
        runBlocking {
            withTimeout(HANG_BOUND_SECONDS.seconds) {
                assertIs<NativeOutcome.Threw>(executor.call<Int>(null) { 1 }, "control: both deliveries failed")
                threads.last().join(HANG_BOUND_MS)
                val noThread: NativeOutcome.Threw = assertIs<NativeOutcome.Threw>(executor.call<Int>(null) { 2 })
                assertIs<OutOfMemoryError>(noThread.cause, "control: the replacement thread could not be started")
                assertIs<NativeOutcome.Completed<Int>>(executor.call<Int>(null) { 3 }, "control: the executor recovers")
                executor.close()
                val refused: NativeOutcome.Threw = assertIs<NativeOutcome.Threw>(executor.call<Int>(null) { 4 })
                assertIs<IllegalStateException>(refused.cause, "control: a closed executor refuses the call")
            }
        }
        assertEquals(2, seam.thrown.get(), "control: the injected delivery failures")
        assertEquals(1, factory.deaths.size, "control: one thread died of them")
        assertEquals(1, factory.startFailures.get(), "control: one thread start failed")
    }

    private companion object {

        /** Hang bounds only, never timing assertions. */
        const val HANG_BOUND_MS: Long = 30_000
        const val HANG_BOUND_SECONDS: Int = 30
    }
}
