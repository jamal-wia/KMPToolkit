package io.github.jamal_wia.kmptoolkit.storage.internal.desktop

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ThreadFactory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Breaker round 1 of group sync-4 (ticket 7.0.0, plans/volatile-replacement.md § 2.5 ST-4 and ruling 14): attacks on the native
 * thread reference of [NativeExecutor] after its `@Volatile var thread` became a `MutableStateFlow<Thread?>` cell, written only under
 * `startLock` and read lock-free by `ensureStarted`'s fast path, by `enqueue` after its offer, and by `close`.
 *
 * Contract (NativeExecutor KDoc, "One thread" and "The thread outlives what a call does to it"): one native thread runs the calls,
 * one at a time; a thread that dies (only an `Error` can end the loop) is replaced by the next call or hands what is queued to its
 * replacement; queued calls are neither lost nor left without a thread. So, whatever the interleaving of concurrent callers with
 * thread deaths: no two calls ever run at the same time, each death is followed by at most one replacement (threads made <= deaths + 1),
 * every caller is answered, and a value whose delivery killed the thread reaches `discard` exactly once.
 *
 * Mechanism: a call chosen by `Random(seed)` arms two failures of the `beforeDelivery` seam (the documented way to make the loop die:
 * the delivery fails, then the loop's own settle fails), so its thread dies right after it, while up to [CALLERS] callers on
 * `Dispatchers.Default` race to queue behind it and to see the dead thread. No sleeps; every wait has a hard real-time bound (hang
 * bound only); every message carries `seed=`.
 *
 * Mutation by reading: creating the thread without `startLock` (or with a compare-and-set on the cell outside it, the "CAS-only"
 * version ruling 14 rejects) lets two callers that both read a dead thread start two threads: two calls overlap, or more threads are
 * made than deaths + 1. A cell write that does not store (the `retire` clear or the publication of `created` lost), or `retire` no
 * longer handing a non-empty queue to a replacement, leaves a queued caller without a thread: red at the hang bound.
 */
class NativeExecutorS4BreakerR1Test {

    private val executors: MutableList<NativeExecutor> = CopyOnWriteArrayList()
    private val threads: MutableList<Thread> = CopyOnWriteArrayList()

    @AfterTest
    fun closeAll() {
        executors.forEach { it.close() }
        threads.forEach { it.join(HANG_BOUND_MS) }
    }

    @Test
    fun `concurrent callers racing native thread deaths never run two calls at once and get at most one replacement per death`() {
        var totalDeaths = 0
        for (round: Int in 0 until ROUNDS) {
            val random = Random(SEED * 1_000 + round)
            val kills: Set<Int> = (0 until CALLERS).filter { random.nextInt(KILL_ONE_IN) == 0 }.toSet()
            val context = "seed=$SEED round=$round kills=${kills.sorted()}"

            val made: MutableStateFlow<Int> = MutableStateFlow(0)
            val deaths: MutableStateFlow<Int> = MutableStateFlow(0)
            val factory = ThreadFactory { loop: Runnable ->
                made.update { it + 1 }
                Thread({
                    try {
                        loop.run()
                    } catch (_: Throwable) {
                        // The injected Error ends the loop by design; counted, not printed.
                        deaths.update { it + 1 }
                    }
                }, "sync4-breaker-native").apply {
                    isDaemon = true
                    threads += this
                }
            }
            val failuresArmed: MutableStateFlow<Int> = MutableStateFlow(0)
            val executor = NativeExecutor(factory, beforeDelivery = {
                if (failuresArmed.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) {
                    throw OutOfMemoryError("allocation failed while delivering (breaker sync-4 R1, $context)")
                }
            }).also { executors += it }

            val inCall: MutableStateFlow<Int> = MutableStateFlow(0)
            val mostAtOnce: MutableStateFlow<Int> = MutableStateFlow(0)
            val discarded: MutableStateFlow<List<Int>> = MutableStateFlow(emptyList())

            val outcomes: List<NativeOutcome<Int>>? = runBlocking {
                withTimeoutOrNull(HANG_BOUND_MS.milliseconds) {
                    val callers: List<Deferred<NativeOutcome<Int>>> = List(CALLERS) { id: Int ->
                        async(Dispatchers.Default) {
                            executor.call(null, discard = { value: Int -> discarded.update { it + value } }) {
                                val now: Int = inCall.updateAndGet { it + 1 }
                                mostAtOnce.update { maxOf(it, now) }
                                inCall.update { it - 1 }
                                // Two failures in a row: the delivery of this value fails, then the loop's own settle fails, and the
                                // native thread dies right after this call (the third visit, the death handler's settle, passes).
                                if (id in kills) failuresArmed.value = 2
                                id
                            }
                        }
                    }
                    callers.awaitAll()
                }
            }
            if (outcomes == null) {
                val alive: String = threads.filter { it.isAlive }.joinToString { "${it.name} ${it.state} ${it.stackTrace.take(4).joinToString(" <- ")}" }
                fail("$context: a caller was never answered within ${HANG_BOUND_MS / 1_000} s (made=${made.value} deaths=${deaths.value}; alive: $alive)")
            }

            outcomes.forEachIndexed { id: Int, outcome: NativeOutcome<Int> ->
                if (id in kills) {
                    assertIs<NativeOutcome.Threw>(outcome, "$context: call $id, whose delivery killed the thread, was answered $outcome")
                    assertIs<OutOfMemoryError>(outcome.cause, "$context: call $id was answered with the wrong cause")
                } else {
                    assertIs<NativeOutcome.Completed<Int>>(outcome, "$context: call $id was answered $outcome")
                    assertEquals(id, outcome.value, "$context: call $id got another call's value")
                }
            }
            assertEquals(1, mostAtOnce.value, "$context: ${mostAtOnce.value} calls ran at the same time; the executor has ONE native thread")
            assertEquals(kills.sorted(), discarded.value.sorted(), "$context: every value whose delivery failed reaches discard exactly once")

            executor.close()
            for (thread: Thread in threads) {
                thread.join(HANG_BOUND_MS)
                assertFalse(thread.isAlive, "$context: ${thread.name} outlived close")
            }
            threads.clear()
            assertEquals(kills.size, deaths.value, "$context: control: each armed call killed exactly one native thread")
            assertTrue(made.value >= 1, "$context: control: a native thread was made")
            assertTrue(
                made.value <= deaths.value + 1,
                "$context: ${made.value} native threads were made for ${deaths.value} deaths; a death is replaced at most once",
            )
            assertEquals(0, executor.pendingCalls, "$context: calls were left queued or running after close")
            totalDeaths += deaths.value
        }
        assertTrue(totalDeaths >= ROUNDS, "seed=$SEED control: the storm killed the native thread only $totalDeaths times in $ROUNDS rounds")
    }

    private companion object {
        const val SEED: Int = 7_004
        const val ROUNDS: Int = 60
        const val CALLERS: Int = 32
        const val KILL_ONE_IN: Int = 4
        const val HANG_BOUND_MS: Long = 30_000L
    }
}
