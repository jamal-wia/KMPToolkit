package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Adjacent to round 3 suspect R3-S1 (the fix, advisor ruling D-24: 16 lookup threads per engine, 64 per process for all
 * bridge engines, on views of Dispatchers.IO). Contract sentences: the VideoBackedPlaybackEngine KDoc "at most 16 threads
 * per engine and 64 per process ... a lookup beyond the bound waits in the queue ... a queued lookup that was cancelled
 * never starts", and PlaybackEngine "Work it abandons frees its own resources when it finishes".
 */
class BridgeLookupBoundFixAdvB3Test {

    /** Ignores interrupts while [gate] is closed; counts entries, concurrent holders and the highest concurrency seen. */
    private class HungLoader(val gate: CountDownLatch) : ClassLoader(null) {
        val entered: AtomicInteger = AtomicInteger()
        val holding: AtomicInteger = AtomicInteger()
        val highest: AtomicInteger = AtomicInteger()
        val exited: AtomicInteger = AtomicInteger()

        override fun getResource(name: String): URL? {
            entered.incrementAndGet()
            highest.accumulateAndGet(holding.incrementAndGet(), ::maxOf)
            var tries = 0
            while (tries++ < 3) {
                try {
                    if (gate.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)) break
                } catch (_: InterruptedException) {
                    // a blocking call does not see the interrupt
                }
            }
            holding.decrementAndGet()
            exited.incrementAndGet()
            return null
        }
    }

    private fun waitUntil(condition: () -> Boolean): Boolean {
        val settle = CountDownLatch(1)
        var waited = 0L
        while (!condition() && waited < HANG_BOUND_MS) {
            settle.await(10, TimeUnit.MILLISECONDS)
            waited += 10
        }
        return condition()
    }

    /** Cancelled loads beyond the bound never start their lookup; the bound is reached exactly and never exceeded. */
    @Test
    fun `one engine never holds more lookup threads than the bound and cancelled queued lookups never start`() {
        val limit: Int = VideoBackedPlaybackEngine.LOOKUPS_PER_ENGINE
        val gate = CountDownLatch(1)
        val loader = HungLoader(gate)
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video, classLoader = loader)
        try {
            runBlocking {
                // Undispatched: each load has reached its wait before the test goes on.
                val jobs: List<Job> = List(limit + 16) { index: Int ->
                    launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { engine.load(AudioSource.Asset("a$index.mp3")) }
                }
                assertTrue(waitUntil { loader.holding.get() == limit }, "control: the bound was never reached (${loader.holding.get()})")
                jobs.forEach { it.cancel() }
                assertTrue(withTimeoutOrNull(HANG_BOUND_MS) { jobs.forEach { it.join() }; true } ?: false, "cancel hung")
                gate.countDown()
                assertTrue(waitUntil { loader.exited.get() == limit }, "the abandoned lookups did not finish (${loader.exited.get()})")
                assertEquals(limit, loader.highest.get(), "more lookups held threads at once than the bound")
                // The 16 queued lookups were cancelled before a thread reached them: they never entered the loader.
                // A control that the engine still works: a fresh load (the loader answers at once now) is one more entry.
                engine.load(AudioSource.Asset("fresh.mp3"))
                assertEquals(limit + 1, loader.entered.get(), "a cancelled queued lookup started")
                assertEquals(1, video.loaded.size)
            }
        } finally {
            gate.countDown()
        }
    }

    /** A lookup that waits for a free thread is not lost: once threads free, its caller's load completes. */
    @Test
    fun `a lookup queued behind the bound runs when a thread frees`() {
        val limit: Int = VideoBackedPlaybackEngine.LOOKUPS_PER_ENGINE
        val gate = CountDownLatch(1)
        val loader = HungLoader(gate)
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video, classLoader = loader)
        try {
            runBlocking {
                // Undispatched: each load has reached its wait before the test goes on.
                val jobs: List<Job> = List(limit + 4) { index: Int ->
                    launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { engine.load(AudioSource.Asset("q$index.mp3")) }
                }
                assertTrue(waitUntil { loader.holding.get() == limit }, "control: the bound was never reached")
                assertTrue(jobs.all { it.isActive }, "a load ended while its lookup could not run")
                gate.countDown()
                assertTrue(withTimeoutOrNull(HANG_BOUND_MS) { jobs.forEach { it.join() }; true } ?: false, "queued loads never finished")
                assertEquals(limit + 4, loader.entered.get(), "a queued lookup did not run")
                assertEquals(limit + 4, video.loaded.size)
            }
        } finally {
            gate.countDown()
        }
    }

    /**
     * The bound holds for the process, not per engine: six engines with stuck lookups pin 64 threads together, engine
     * churn does not buy new threads, cancelled queued lookups never start, and once the loader returns a healthy engine
     * loads.
     */
    @Test
    fun `stuck lookups of many and of churned engines never hold more threads than the process bound`() {
        val perProcess: Int = VideoBackedPlaybackEngine.LOOKUPS_PER_PROCESS
        val perEngine: Int = VideoBackedPlaybackEngine.LOOKUPS_PER_ENGINE
        val gate = CountDownLatch(1)
        val loader = HungLoader(gate)
        val healthyDir = privateDir()
        val engines: MutableList<PlaybackEngine> = mutableListOf()
        try {
            healthyDir.writeResource("tone.mp3")
            runBlocking {
                val jobs: MutableList<Job> = mutableListOf()
                fun stuckEngine(round: Int) {
                    val engine: PlaybackEngine = bridgeOver(ScriptedVideoEngine(), classLoader = loader)
                    engines += engine
                    // Undispatched: each load has reached its wait before the test goes on.
                    repeat(perEngine + 2) { index: Int ->
                        jobs += launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                            engine.load(AudioSource.Asset("p$round-$index.mp3"))
                        }
                    }
                }
                repeat(perProcess / perEngine + 2) { round: Int -> stuckEngine(round) }
                assertTrue(waitUntil { loader.holding.get() >= perProcess }, "control: the process bound was never reached (${loader.holding.get()})")
                val settle = CountDownLatch(1)
                settle.await(200, TimeUnit.MILLISECONDS)
                assertEquals(perProcess, loader.holding.get(), "stuck lookups of many engines exceeded the process bound")
                // Churn: dispose the engines (their lookups stay parked) and start new ones: no new thread appears.
                engines.forEach { it.dispose() }
                repeat(4) { round: Int -> stuckEngine(100 + round) }
                settle.await(200, TimeUnit.MILLISECONDS)
                assertEquals(perProcess, loader.holding.get(), "engine churn bought new lookup threads")
                assertEquals(perProcess, loader.entered.get(), "a lookup beyond the process bound entered the loader")
                // The documented degradation: with the family exhausted, a healthy engine's load queues (it is neither
                // refused nor run) and runs once a thread frees.
                val video = ScriptedVideoEngine()
                val healthy: PlaybackEngine = bridgeOver(video, classLoader = isolatedLoader(healthyDir))
                // Undispatched: the load has reached its wait before the test goes on.
                val healthyLoad: Job = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    healthy.load(AudioSource.Asset("tone.mp3"))
                }
                settle.await(200, TimeUnit.MILLISECONDS)
                assertTrue(healthyLoad.isActive, "the healthy load ended while the family was exhausted")
                assertEquals(0, video.loaded.size, "the healthy load ran while the family was exhausted")
                jobs.forEach { it.cancel() }
                assertTrue(withTimeoutOrNull(HANG_BOUND_MS) { jobs.forEach { it.join() }; true } ?: false, "cancel hung")
                gate.countDown()
                assertTrue(waitUntil { loader.exited.get() == perProcess }, "the abandoned lookups did not finish (${loader.exited.get()})")
                assertEquals(perProcess, loader.highest.get(), "more lookups held threads at once than the process bound")
                assertEquals(perProcess, loader.entered.get(), "a cancelled queued lookup started")
                val loaded: Boolean = withTimeoutOrNull(HANG_BOUND_MS) { healthyLoad.join(); true } ?: false
                assertTrue(loaded, "the queued healthy load did not run once the stuck lookups ended")
                assertEquals(1, video.loaded.size)
                healthy.dispose()
            }
        } finally {
            gate.countDown()
            engines.forEach { it.dispose() }
            healthyDir.deleteRecursively()
        }
    }
}
