package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Adjacent to round 3 suspect R3-S2 (the fix, advisor ruling D-24: 16 resolution threads per engine, 64 per process for
 * all vlcj engines, on views of Dispatchers.IO).
 * Sentences checked: the vlcj engine's resolution comment and docs, "an abandoned resolution still has to finish and
 * free its temporary copy" (so every resolution that started ends), and that a queued resolution that was cancelled
 * never starts (no copy is made for a load nobody waits for).
 */
@OptIn(ToolkitInternalApi::class)
class VlcjResolutionBoundFixAdvB3Test {

    private val inline: Executor = Executor { it.run() }

    private fun waitUntil(condition: () -> Boolean): Boolean {
        val settle = CountDownLatch(1)
        var waited = 0L
        while (!condition() && waited < BOUND_MS) {
            settle.await(10, TimeUnit.MILLISECONDS)
            waited += 10
        }
        return condition()
    }

    private class Counters(val gate: CountDownLatch) {
        val entered: AtomicInteger = AtomicInteger()
        val holding: AtomicInteger = AtomicInteger()
        val highest: AtomicInteger = AtomicInteger()
        val exited: AtomicInteger = AtomicInteger()

        fun resolve(): ResolvedMedia {
            entered.incrementAndGet()
            highest.accumulateAndGet(holding.incrementAndGet(), ::maxOf)
            var tries = 0
            while (tries++ < 3) {
                try {
                    if (gate.await(BOUND_MS, TimeUnit.MILLISECONDS)) break
                } catch (_: InterruptedException) {
                    // a blocking stream read does not see the interrupt
                }
            }
            holding.decrementAndGet()
            exited.incrementAndGet()
            return ResolvedMedia("x.mp3", emptyList(), isLocal = true, temporaryFile = null)
        }
    }

    private fun engineOver(counters: Counters): VlcjVideoEngine =
        VlcjVideoEngine(
            vlcArgs = emptyList(),
            discover = { false },
            createRuntime = { FakeVlcRuntime() },
            teardown = inline,
            resolve = { _, _ -> counters.resolve() },
        )

    /** The bound is reached exactly and never exceeded; cancelled resolutions queued behind it never start. */
    @Test
    fun `one engine never holds more resolution threads than the bound and cancelled queued ones never start`() {
        val limit: Int = VlcjVideoEngine.RESOLUTIONS_PER_ENGINE
        val counters = Counters(CountDownLatch(1))
        val engine: VlcjVideoEngine = engineOver(counters)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val loads: List<Deferred<Unit>> = List(limit + 16) { index: Int ->
                scope.async { engine.load(VideoSource.File("r$index")) }
            }
            assertTrue(waitUntil { counters.holding.get() == limit }, "control: the bound was never reached (${counters.holding.get()})")
            loads.forEach { it.cancel() }
            // Every caller has left (and so has cancelled its queued resolution) before a thread can free.
            val left: Boolean = runBlocking { withTimeoutOrNull(BOUND_MS) { loads.forEach { it.join() }; true } } ?: false
            assertTrue(left, "cancel hung")
            counters.gate.countDown()
            assertTrue(waitUntil { counters.exited.get() == limit }, "the abandoned resolutions did not finish (${counters.exited.get()})")
            assertEquals(limit, counters.highest.get(), "more resolutions held threads at once than the bound")
            // Control that the engine still resolves: one more load (the seam answers at once now) is one more entry.
            val outcome: Throwable? = runBlocking { runCatching { engine.load(VideoSource.File("fresh")) }.exceptionOrNull() }
            assertTrue(outcome is VlcUnavailableException, "the engine could not resolve afterwards: $outcome")
            assertEquals(limit + 1, counters.entered.get(), "a cancelled queued resolution started")
        } finally {
            counters.gate.countDown()
            scope.cancel()
            engine.dispose()
        }
    }

    /** A resolution waiting for a free thread is not lost: once threads free, its load goes on (and ends at discover). */
    @Test
    fun `a resolution queued behind the bound runs when a thread frees`() {
        val limit: Int = VlcjVideoEngine.RESOLUTIONS_PER_ENGINE
        val counters = Counters(CountDownLatch(1))
        val engine: VlcjVideoEngine = engineOver(counters)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val loads: List<Deferred<Throwable?>> = List(limit + 4) { index: Int ->
                scope.async { runCatching { engine.load(VideoSource.File("q$index")) }.exceptionOrNull() }
            }
            assertTrue(waitUntil { counters.holding.get() == limit }, "control: the bound was never reached")
            assertTrue(loads.all { it.isActive }, "a load ended while its resolution could not run")
            counters.gate.countDown()
            val results: List<Throwable?>? = runBlocking { withTimeoutOrNull(BOUND_MS) { loads.map { it.await() } } }
            assertTrue(results != null, "queued loads never finished")
            assertEquals(limit + 4, counters.entered.get(), "a queued resolution did not run")
            assertTrue(results.all { it is VlcUnavailableException }, "unexpected outcomes: ${results.map { it?.javaClass?.simpleName }.distinct()}")
        } finally {
            counters.gate.countDown()
            scope.cancel()
            engine.dispose()
        }
    }

    /**
     * The bound holds for the process, not per engine: six engines with stuck resolutions pin 64 threads together,
     * engine churn does not buy new threads, cancelled queued resolutions never start, and once the streams return a
     * a healthy engine's load, queued while the family was exhausted, runs and reaches `discover`.
     */
    @Test
    fun `stuck resolutions of many and of churned engines never hold more threads than the process bound`() {
        val perProcess: Int = VlcjVideoEngine.RESOLUTIONS_PER_PROCESS
        val perEngine: Int = VlcjVideoEngine.RESOLUTIONS_PER_ENGINE
        val counters = Counters(CountDownLatch(1))
        val engines: MutableList<VlcjVideoEngine> = mutableListOf()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val loads: MutableList<Deferred<Unit>> = mutableListOf()
        fun stuckEngine(round: Int) {
            val engine: VlcjVideoEngine = engineOver(counters)
            engines += engine
            repeat(perEngine + 2) { index: Int -> loads += scope.async { engine.load(VideoSource.File("p$round-$index")) } }
        }
        try {
            repeat(perProcess / perEngine + 2) { round: Int -> stuckEngine(round) }
            assertTrue(waitUntil { counters.holding.get() >= perProcess }, "control: the process bound was never reached (${counters.holding.get()})")
            val settle = CountDownLatch(1)
            settle.await(200, TimeUnit.MILLISECONDS)
            assertEquals(perProcess, counters.holding.get(), "stuck resolutions of many engines exceeded the process bound")
            engines.forEach { it.dispose() }
            repeat(4) { round: Int -> stuckEngine(100 + round) }
            settle.await(200, TimeUnit.MILLISECONDS)
            assertEquals(perProcess, counters.holding.get(), "engine churn bought new resolution threads")
            assertEquals(perProcess, counters.entered.get(), "a resolution beyond the process bound entered")
            // The documented degradation: with the family exhausted, a healthy engine's load queues (neither refused nor
            // run) and goes on once a thread frees.
            val healthyEntered = AtomicInteger()
            val queuedEngine: VlcjVideoEngine = VlcjVideoEngine(
                vlcArgs = emptyList(), discover = { false }, createRuntime = { FakeVlcRuntime() }, teardown = inline,
                resolve = { _, _ ->
                    healthyEntered.incrementAndGet()
                    ResolvedMedia("x.mp3", emptyList(), isLocal = true, temporaryFile = null)
                },
            )
            engines += queuedEngine
            val queuedLoad: Deferred<Throwable?> = scope.async { runCatching { queuedEngine.load(VideoSource.File("queued")) }.exceptionOrNull() }
            settle.await(200, TimeUnit.MILLISECONDS)
            assertTrue(queuedLoad.isActive, "the healthy load ended while the family was exhausted")
            assertEquals(0, healthyEntered.get(), "the healthy resolution ran while the family was exhausted")
            loads.forEach { it.cancel() }
            val left: Boolean = runBlocking { withTimeoutOrNull(BOUND_MS) { loads.forEach { it.join() }; true } } ?: false
            assertTrue(left, "cancel hung")
            counters.gate.countDown()
            assertTrue(waitUntil { counters.exited.get() == perProcess }, "the abandoned resolutions did not finish (${counters.exited.get()})")
            assertEquals(perProcess, counters.highest.get(), "more resolutions held threads at once than the process bound")
            assertEquals(perProcess, counters.entered.get(), "a cancelled queued resolution started")
            val outcome: Throwable? = runBlocking { withTimeoutOrNull(BOUND_MS) { queuedLoad.await() } }
            assertTrue(outcome is VlcUnavailableException, "the queued healthy load did not go on once the stuck ones ended: $outcome")
            assertEquals(1, healthyEntered.get(), "the queued healthy resolution did not run exactly once")
        } finally {
            counters.gate.countDown()
            scope.cancel()
            engines.forEach { it.dispose() }
        }
    }

    private companion object {
        const val BOUND_MS: Long = 10_000L
    }
}
