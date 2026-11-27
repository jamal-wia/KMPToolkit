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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Adjacent to the round 2 suspects S1/S2. PlaybackEngine KDoc: "`load` honors cancellation and returns promptly after
 * it, whatever the native side does. Work it abandons frees its own resources when it finishes." and "Cancelled, it
 * leaves nothing loaded."
 */
class BridgeAbandonedLookupAdvB2Test {

    /** Parks in `getResource` ignoring interrupts until [gate] opens, then counts the return in [finished]. */
    private class StubbornLoader(val entered: CountDownLatch, val gate: CountDownLatch, val finished: CountDownLatch) :
        ClassLoader(null) {
        val asked: AtomicInteger = AtomicInteger()

        override fun getResource(name: String): URL? {
            asked.incrementAndGet()
            entered.countDown()
            var tries = 0
            while (tries++ < 3) {
                try {
                    if (gate.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)) break
                } catch (_: InterruptedException) {
                    // ignores interrupts on purpose
                }
            }
            finished.countDown()
            return null
        }
    }

    /** An abandoned lookup that returns late publishes nothing: the video engine is never reached. */
    @Test
    fun `a lookup abandoned by cancel never reaches the video engine when it returns late`() {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val loader = StubbornLoader(entered, gate, finished)
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video, classLoader = loader)
        runBlocking {
            val job: Job = launch(Dispatchers.Default) { engine.load(AudioSource.Asset("late.mp3")) }
            assertTrue(entered.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "the loader was never reached")
            job.cancel()
            assertTrue(withTimeoutOrNull(HANG_BOUND_MS) { job.join(); true } ?: false, "cancel did not end the load")
            gate.countDown()
            // Control: the abandoned lookup really did run to its end after the caller had left.
            assertTrue(finished.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "the abandoned lookup never finished")
        }
        engine.dispose()
        assertEquals(1, loader.asked.get())
        assertEquals(emptyList(), video.loaded.toList())
    }

    /** A cancelled load ends in a CancellationException, never in a mapped failure. */
    @Test
    fun `a cancelled load in a stubborn loader ends in cancellation not a mapped failure`() {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val engine: PlaybackEngine = bridgeOver(ScriptedVideoEngine(), classLoader = StubbornLoader(entered, gate, finished))
        var outcome: Throwable? = null
        try {
            runBlocking {
                val job: Job = launch(Dispatchers.Default) {
                    try {
                        engine.load(AudioSource.Asset("c.mp3"))
                    } catch (e: Throwable) {
                        outcome = e
                        throw e
                    }
                }
                assertTrue(entered.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "the loader was never reached")
                job.cancel()
                withTimeoutOrNull(HANG_BOUND_MS) { job.join() }
            }
        } finally {
            gate.countDown()
        }
        assertTrue(outcome is CancellationException, "outcome: $outcome")
    }

    /** Many abandoned lookups at once: every caller still returns promptly. */
    @Test
    fun `a storm of cancelled loads in a stubborn loader returns every caller`() {
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(8)
        val finished = CountDownLatch(8)
        val engine: PlaybackEngine = bridgeOver(ScriptedVideoEngine(), classLoader = StubbornLoader(entered, gate, finished))
        try {
            runBlocking {
                val jobs: List<Job> = List(8) { index: Int ->
                    launch(Dispatchers.Default) { engine.load(AudioSource.Asset("s$index.mp3")) }
                }
                assertTrue(entered.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "not all lookups started")
                jobs.forEach { job: Job -> job.cancel() }
                val all: Boolean = withTimeoutOrNull(HANG_BOUND_MS) { jobs.forEach { job: Job -> job.join() }; true } ?: false
                assertTrue(all, "a cancelled load did not return")
            }
        } finally {
            gate.countDown()
        }
        assertTrue(finished.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "abandoned lookups never finished")
    }
}
