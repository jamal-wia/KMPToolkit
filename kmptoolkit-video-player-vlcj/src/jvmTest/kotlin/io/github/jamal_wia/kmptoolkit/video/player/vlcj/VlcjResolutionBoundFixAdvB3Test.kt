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
 * Adjacent to round 3 suspect R3-S2 (the fix: the resolutions of an engine run on a bounded view of Dispatchers.IO).
 * Sentences checked: the vlcj engine's resolution comment and docs, "an abandoned resolution still has to finish and
 * free its temporary copy" (so every resolution that started ends), and that a queued resolution that was cancelled
 * never starts (no copy is made for a load nobody waits for).
 */
@OptIn(ToolkitInternalApi::class)
class VlcjResolutionBoundFixAdvB3Test {

    private val inline: Executor = Executor { it.run() }

    private fun bound(): Int =
        System.getProperty("kotlinx.coroutines.io.parallelism")?.toIntOrNull() ?: maxOf(64, Runtime.getRuntime().availableProcessors())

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
        val limit: Int = bound()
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
        val limit: Int = bound()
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

    private companion object {
        const val BOUND_MS: Long = 10_000L
    }
}
