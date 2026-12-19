package io.github.jamal_wia.kmptoolkit.storage.internal.desktop

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Group sto-desktop, phase A breaker round 6 (decisions.md D-23), part A6: the round-7 fix of [NativeExecutor] (10e06bc7:
 * "a value a call returned that does not reach its caller as Completed reaches discard exactly once"; the catch in `call`
 * widened from `CancellationException` to `Throwable`) attacked where the round-7 audit says "by reading only":
 *
 * - **Audit row 7, made injectable.** A caller that leaves `call` by a Throwable that is not a cancellation. The seam is on the
 *   caller's side, not in production code: the caller runs on a dispatcher that is also the coroutine `Delay`, and its
 *   `invokeOnTimeout` (which `withTimeoutOrNull` calls on the caller's thread) throws an `Error`. Since round 11 (A9-m1: a limited
 *   call is queued inside its limit's scope, after the watch on that scope) the timer is armed BEFORE the call is queued, so the
 *   Error leaves `call` before anything is queued. Test 1 keeps the task-queued shape (an executor whose native thread is busy);
 *   tests 2 and 3 were written for the old order (the Error thrown after the call started, after it finished) and were rewritten
 *   in round 11, as the lead ruled and an Opus advisor confirmed, to the same attack in the new order: on an IDLE executor (a task
 *   offered now would run at once) and after an earlier call of the same caller finished: the call must never be queued, run or
 *   leak, nothing is discarded that was never produced, an earlier delivered value stays intact, the executor serves the next call,
 *   and the Error reaches the caller as the very same instance (neither swallowed nor wrapped nor turned into an outcome).
 * - **Per-value accounting under failing deliveries.** Every value a block produced must end in exactly one place: handed
 *   to its caller as `Completed` (and still intact there), or handed to `discard` once (and wiped).
 *
 * No sleeps; every wait is a latch or join with a hard bound (hang bounds only). The caller-side Error leaves the caller's `withTimeoutOrNull` child coroutine unfinished
 * (kotlinx never started its body), so those callers run in a scope of their own that the test never joins.
 */
@OptIn(InternalCoroutinesApi::class)
class NativeExecutorA6BreakerR6Test {

    private val executors: MutableList<NativeExecutor> = CopyOnWriteArrayList()
    private val threads: MutableList<Thread> = CopyOnWriteArrayList()
    private val pools: MutableList<ExecutorService> = CopyOnWriteArrayList()

    @AfterTest
    fun closeAll() {
        executors.forEach { it.close() }
        threads.forEach { it.join(HANG_BOUND_MS) }
        pools.forEach { it.shutdownNow() }
    }

    private val factory: ThreadFactory = ThreadFactory { runnable: Runnable ->
        Thread(runnable, "breaker6-a6-native").apply {
            isDaemon = true
            // An injected Error ends a native thread by design here: do not let the JVM print it.
            setUncaughtExceptionHandler { _: Thread, _: Throwable -> }
            threads += this
        }
    }

    private class InjectedTimerError : Error("the caller's timer could not be armed (breaker A6 caller-side seam)")

    /**
     * The caller's dispatcher: dispatches to a thread of its own, and as the coroutine `Delay` of that context it is what
     * `withTimeoutOrNull` asks to arm the timer. [beforeThrow] runs on the caller's thread before the Error is thrown.
     */
    private inner class TimerFailingDispatcher(private val beforeThrow: () -> Unit) : CoroutineDispatcher(), Delay {
        private val pool: ExecutorService = Executors.newSingleThreadExecutor { runnable: Runnable ->
            Thread(runnable, "breaker6-a6-caller").apply { isDaemon = true }
        }.also { pools += it }
        val armed: AtomicInteger = AtomicInteger()

        /** The Error this dispatcher threw: what the caller must be handed back, the very same instance. */
        val thrown: AtomicReference<InjectedTimerError?> = AtomicReference(null)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            pool.execute(block)
        }

        override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
            throw UnsupportedOperationException("delay() is not used by NativeExecutor.call")
        }

        override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
            armed.incrementAndGet()
            beforeThrow()
            throw InjectedTimerError().also { thrown.set(it) }
        }
    }

    /**
     * One native thread, FIFO: when this answers, every call queued before it has run. It runs on a loop of its own, never on the
     * failing `Delay`, so it can be used from inside the seam.
     */
    private fun fifoProbe(executor: NativeExecutor): NativeOutcome<Int> = runBlocking {
        withTimeoutOrNull(HANG_BOUND_MS.milliseconds) { executor.call(null) { 0 } } ?: fail("hang bound: the FIFO probe never answered")
    }

    private fun await(latch: CountDownLatch, what: String) {
        check(latch.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)) { "hang bound: $what did not happen within ${HANG_BOUND_MS / 1000} s" }
    }

    private class Secret {
        val bytes: ByteArray = ByteArray(32) { 0x5A }
        val discarded: MutableList<ByteArray> = CopyOnWriteArrayList()
        val discard: (ByteArray) -> Unit = { value: ByteArray ->
            discarded += value
            value.fill(0)
        }
    }

    /** Starts one limited call on [dispatcher] in a scope the test never joins; answers what left `call` (or its outcome). */
    private fun callFromFailingTimer(
        executor: NativeExecutor,
        dispatcher: TimerFailingDispatcher,
        discard: (ByteArray) -> Unit,
        block: () -> ByteArray,
    ): CompletableDeferred<Any?> {
        val left = CompletableDeferred<Any?>()
        CoroutineScope(Job() + dispatcher).launch {
            try {
                left.complete(executor.call(30.seconds, discard, block))
            } catch (escaped: Throwable) {
                left.complete(escaped)
            }
        }
        return left
    }

    private fun leftWith(left: CompletableDeferred<Any?>): Any? = runBlocking {
        withTimeoutOrNull(HANG_BOUND_MS.milliseconds) { left.await() } ?: fail("hang bound: the caller never left call()")
    }

    @Test
    fun `a caller that leaves by an Error while its call is still queued withdraws it and the call never runs`() {
        val executor: NativeExecutor = NativeExecutor(factory).also { executors += it }
        val blockerStarted = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)
        // Control: the native thread is busy, so the next call can only be queued when its caller leaves.
        val blocker: CompletableDeferred<Any?> = CompletableDeferred()
        CoroutineScope(Job() + Dispatchers.Default).launch {
            blocker.complete(executor.call<Int>(null) {
                blockerStarted.countDown()
                await(releaseBlocker, "the release of the blocker")
                1
            })
        }
        await(blockerStarted, "the blocker's start")

        val runs = AtomicInteger()
        val secret = Secret()
        val dispatcher = TimerFailingDispatcher(beforeThrow = {})
        val left: CompletableDeferred<Any?> = callFromFailingTimer(executor, dispatcher, secret.discard) {
            runs.incrementAndGet()
            secret.bytes
        }
        val escaped: Any? = leftWith(left)
        assertEquals(1, dispatcher.armed.get(), "control: the caller reached withTimeoutOrNull with its task queued")
        assertIs<InjectedTimerError>(escaped, "the Error must leave call() unchanged (neither swallowed nor turned into an outcome): $escaped")

        releaseBlocker.countDown()
        val blockerOutcome: Any? = leftWith(blocker)
        assertEquals(1, assertIs<NativeOutcome.Completed<*>>(blockerOutcome, "control: the blocker answers").value)
        // FIFO single thread: a call made after the blocker returned runs after anything still queued behind it.
        val after: NativeOutcome<Int> = runBlocking { executor.call(null) { 2 } }
        assertEquals(2, assertIs<NativeOutcome.Completed<Int>>(after, "control: the executor still serves calls").value)

        assertEquals(
            0,
            runs.get(),
            "KDoc: a call whose caller left before it started 'is withdrawn from the queue and never runs'; this one ran after " +
                "its caller had left by an Error (the catch in call() did not withdraw it)",
        )
        assertTrue(secret.discarded.isEmpty(), "a call that never ran has no value to discard: ${secret.discarded.size}")
        assertEquals(0, executor.pendingCalls, "nothing may be left queued")
    }

    @Test
    fun `a caller whose limit cannot be armed on an idle executor gets the Error unchanged and its call is never queued or run`() {
        val executor: NativeExecutor = NativeExecutor(factory).also { executors += it }
        // Control: the native thread exists and waits for work, so a task offered now would run at once.
        assertEquals(1, assertIs<NativeOutcome.Completed<Int>>(runBlocking { executor.call(null) { 1 } }, "control: the native thread is up").value)
        val nativeThread: Thread = threads.single()
        val runs = AtomicInteger()
        val secret = Secret()
        val seen = ArmingSeen(executor, runs)
        val dispatcher = TimerFailingDispatcher(beforeThrow = seen::record)

        val left: CompletableDeferred<Any?> = callFromFailingTimer(executor, dispatcher, secret.discard) {
            runs.incrementAndGet()
            secret.bytes
        }
        val escaped: Any? = leftWith(left)
        assertEquals(1, dispatcher.armed.get(), "control: the caller reached the arming of its limit")
        assertSame(
            dispatcher.thrown.get(),
            escaped,
            "the Error must leave call() as the same instance (neither swallowed, wrapped nor turned into an outcome): $escaped",
        )
        assertEquals(0, assertIs<NativeOutcome.Completed<Int>>(seen.probe.get(), "control: the FIFO probe answered").value)
        assertEquals(0, seen.pendingAtArming.get(), "nothing may be queued or running when the limit is armed")
        assertEquals(
            0,
            seen.runsAfterProbe.get(),
            "KDoc: a limit that cannot be armed leaves call() before anything is queued; the idle native thread ran the call " +
                "(a task offered before its limit was armed) before the caller had a limit",
        )

        val after: NativeOutcome<Int> = runBlocking { executor.call(null) { 3 } }
        assertEquals(3, assertIs<NativeOutcome.Completed<Int>>(after, "control: the executor still serves calls").value)
        assertEquals(0, runs.get(), "the call of a caller that left by an Error before its limit was armed must never run")
        assertTrue(secret.discarded.isEmpty(), "a call that never ran has no value to discard: ${secret.discarded.size}")
        assertTrue(secret.bytes.all { it == 0x5A.toByte() }, "the key was never produced by a call, so nothing may have wiped it")
        assertEquals(0, executor.pendingCalls, "nothing may be left queued or running")
        assertSame(nativeThread, threads.single(), "no replacement native thread may have been made")
        assertTrue(nativeThread.isAlive, "the native thread must outlive a caller's failed arming")
        executor.close()
        nativeThread.join(HANG_BOUND_MS)
        assertFalse(nativeThread.isAlive, "the native thread outlived close")
    }

    @Test
    fun `a caller that finished a call and then cannot arm its next limit keeps the finished value and has nothing discarded`() {
        val executor: NativeExecutor = NativeExecutor(factory).also { executors += it }
        val first = Secret()
        val secondRuns = AtomicInteger()
        val seen = ArmingSeen(executor, secondRuns)
        val dispatcher = TimerFailingDispatcher(beforeThrow = seen::record)
        val firstOutcome: CompletableDeferred<NativeOutcome<ByteArray>> = CompletableDeferred()
        val armedAfterFirst = AtomicInteger(-1)
        val left: CompletableDeferred<Any?> = CompletableDeferred()
        // One caller, one shared discard handler: a value misrouted by either call would show up in it.
        CoroutineScope(Job() + dispatcher).launch {
            try {
                firstOutcome.complete(executor.call(null, first.discard) { first.bytes })
                armedAfterFirst.set(dispatcher.armed.get())
                left.complete(executor.call(30.seconds, first.discard) { secondRuns.incrementAndGet(); ByteArray(32) { 0x33 } })
            } catch (escaped: Throwable) {
                left.complete(escaped)
            }
        }
        val escaped: Any? = leftWith(left)
        val firstValue: NativeOutcome<ByteArray> = runBlocking {
            withTimeoutOrNull(HANG_BOUND_MS.milliseconds) { firstOutcome.await() } ?: fail("hang bound: the first call never answered")
        }
        assertEquals(0, armedAfterFirst.get(), "control: the first call took the unlimited path and armed no timer")
        assertEquals(1, dispatcher.armed.get(), "control: the second call reached the arming of its limit")
        assertSame(dispatcher.thrown.get(), escaped, "the Error must leave call() as the same instance: $escaped")
        assertSame(first.bytes, assertIs<NativeOutcome.Completed<ByteArray>>(firstValue, "control: the first call answered").value)
        assertTrue(first.bytes.all { it == 0x5A.toByte() }, "the first call's delivered value must stay intact after the second call failed")
        assertEquals(0, assertIs<NativeOutcome.Completed<Int>>(seen.probe.get(), "control: the FIFO probe answered").value)
        assertEquals(0, seen.pendingAtArming.get(), "nothing may be queued or running when the second limit is armed")
        assertEquals(0, seen.runsAfterProbe.get(), "the second call ran although its limit could not be armed")

        val after: NativeOutcome<Int> = runBlocking { executor.call(null) { 4 } }
        assertEquals(4, assertIs<NativeOutcome.Completed<Int>>(after, "control: the executor still serves calls").value)
        assertEquals(0, secondRuns.get(), "the second call must never run")
        assertTrue(first.discarded.isEmpty(), "no value was left undelivered, so nothing may reach discard: ${first.discarded.size}")
        assertEquals(0, executor.pendingCalls, "nothing may be left queued or running")
        assertEquals(1, threads.size, "no replacement native thread may have been made")
        val nativeThread: Thread = threads.single()
        executor.close()
        nativeThread.join(HANG_BOUND_MS)
        assertFalse(nativeThread.isAlive, "the native thread outlived close")
    }

    /** What the caller's thread saw at the moment its limit was armed (recorded in the seam, asserted by the test, never inside it). */
    private inner class ArmingSeen(private val executor: NativeExecutor, private val runs: AtomicInteger) {
        val pendingAtArming: AtomicReference<Int?> = AtomicReference(null)
        val probe: AtomicReference<NativeOutcome<Int>?> = AtomicReference(null)
        val runsAfterProbe: AtomicReference<Int?> = AtomicReference(null)

        fun record() {
            pendingAtArming.set(executor.pendingCalls)
            // FIFO and one native thread: if the failing call had been offered already, it has run when the probe answers.
            probe.set(fifoProbe(executor))
            runsAfterProbe.set(runs.get())
        }
    }

    @Test
    fun `a delivered value, an abandoned one and a failed delivery hand every produced value to exactly one place`() {
        // One value delivered, one discarded because its caller left while the call ran, one discarded because its
        // delivery failed.
        val secrets: List<Secret> = List(3) { Secret() }
        val visits = AtomicInteger()
        val executor = NativeExecutor(factory, beforeDelivery = {
            if (visits.incrementAndGet() == 3) throw OutOfMemoryError("allocation failed while delivering (breaker A6 control)")
        }).also { executors += it }
        val running = CountDownLatch(1)
        val release = CountDownLatch(1)
        runBlocking {
            withTimeout(HANG_BOUND_MS.milliseconds) {
                assertIs<NativeOutcome.Completed<ByteArray>>(executor.call(null, secrets[0].discard) { secrets[0].bytes })
                val caller = async(start = CoroutineStart.UNDISPATCHED) {
                    executor.call(null, secrets[1].discard) {
                        running.countDown()
                        await(release, "the release of the abandoned call")
                        secrets[1].bytes
                    }
                }
                await(running, "the start of the call to abandon")
                caller.cancelAndJoin()
                release.countDown()
                assertIs<NativeOutcome.Threw>(executor.call(null, secrets[2].discard) { secrets[2].bytes })
            }
        }
        assertEquals(listOf(0, 1, 1), secrets.map { it.discarded.size }, "control: what reached discard")
    }

    private companion object {

        /** Hang bounds only, never timing assertions. */
        const val HANG_BOUND_MS: Long = 30_000
    }
}
