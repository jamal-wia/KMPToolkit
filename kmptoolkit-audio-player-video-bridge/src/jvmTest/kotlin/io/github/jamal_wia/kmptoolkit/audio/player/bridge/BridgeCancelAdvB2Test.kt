package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Adversarial round 2, unit B, character lifecycle-chaos: cancelling a load while the asset is being looked up.
 *
 * Contract sentences (PlaybackEngine KDoc): "`load` honors cancellation and returns promptly after it, whatever the
 * native side does. Work it abandons frees its own resources when it finishes." and "Cancelled, it leaves nothing
 * loaded."
 */
class BridgeCancelAdvB2Test {

    /** A loader that parks in `getResource` until [gate] opens; interruptible when [interruptible]. */
    private class ParkedLoader(
        private val interruptible: Boolean,
        val entered: CountDownLatch,
        val gate: CountDownLatch,
    ) : ClassLoader(null) {
        override fun getResource(name: String): URL? {
            entered.countDown()
            if (interruptible) {
                gate.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)
            } else {
                var interrupted = false
                var open = false
                while (!open) {
                    try {
                        open = gate.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)
                        if (!open) break
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
                if (interrupted) Thread.currentThread().interrupt()
            }
            return null
        }
    }

    private fun cancelledLoadFinishesPromptly(interruptible: Boolean): Pair<Boolean, ScriptedVideoEngine> {
        val video = ScriptedVideoEngine()
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val engine: PlaybackEngine = bridgeOver(video, classLoader = ParkedLoader(interruptible, entered, gate))
        var prompt = false
        try {
            runBlocking {
                val job: Job = launch(Dispatchers.Default) { engine.load(AudioSource.Asset("parked.mp3")) }
                assertTrue(entered.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "the loader was never reached")
                job.cancel()
                prompt = withTimeoutOrNull(PROMPT_BOUND_MS) { job.join(); true } ?: false
            }
        } finally {
            gate.countDown()
        }
        return prompt to video
    }

    /** Control: with an interruptible loader the cancellation is prompt and the video engine is never reached. */
    @Test
    fun `a cancelled load in an interruptible loader ends promptly and never reaches the video engine`() {
        val (prompt: Boolean, video: ScriptedVideoEngine) = cancelledLoadFinishesPromptly(interruptible = true)
        assertTrue(prompt, "control: an interruptible loader must end the load within $PROMPT_BOUND_MS ms")
        assertEquals(emptyList(), video.loaded.toList(), "a cancelled lookup reached the video engine")
        assertTrue(!video.holdsSource, "a cancelled load left a source in the video engine")
    }

    /**
     * Interrupts sent to cancel lookups on a shared pool never stay on a pool thread: after a seeded storm of loads
     * cancelled at random points, a burst of tasks on the same dispatcher sees no interrupt flag.
     */
    @Test
    fun `cancel storm leaves no interrupt flag on the pool threads`() {
        val seed = 20_261_127L
        val random = Random(seed)
        val video = ScriptedVideoEngine()
        video.onLoad = { _ -> }
        val engine: PlaybackEngine = bridgeOver(video, classLoader = ClassLoader.getSystemClassLoader())
        val finished = AtomicInteger()
        runBlocking {
            withTimeout(HANG_BOUND_MS) {
                coroutineScope {
                    repeat(STORM_ROUNDS) { round: Int ->
                        val spins: Int = random.nextInt(0, 4)
                        val job: Job = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                            try {
                                engine.load(AudioSource.Asset("a/b/c-$round.mp3"))
                            } finally {
                                finished.incrementAndGet()
                            }
                        }
                        repeat(spins) { Thread.yield() }
                        job.cancel()
                    }
                }
            }
            val flagged: Int = withTimeout(HANG_BOUND_MS) {
                (1..POOL_PROBES).map { async(Dispatchers.IO) { Thread.currentThread().isInterrupted } }
                    .count { it.await() }
            }
            assertEquals(0, flagged, "seed=$seed: a pool thread carried an interrupt flag after the storm")
        }
        assertEquals(STORM_ROUNDS, finished.get(), "seed=$seed: control: every load ended")
    }

    private companion object {
        const val PROMPT_BOUND_MS: Long = 3_000L
        const val STORM_ROUNDS: Int = 300
        const val POOL_PROBES: Int = 64
    }
}
