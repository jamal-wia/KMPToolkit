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
class BridgeCancelSuspectsAdvB2Test {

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

    /**
     * SUSPECT form: a loader that ignores interrupts (a blocking network or file system call). Cancelling the load must
     * still return promptly, "whatever the native side does".
     */
    @Test
    fun `a cancelled load in an uninterruptible loader returns promptly`() {
        val (prompt: Boolean, video: ScriptedVideoEngine) = cancelledLoadFinishesPromptly(interruptible = false)
        assertTrue(prompt, "cancel did not end the load within $PROMPT_BOUND_MS ms while the loader ignored the interrupt")
        assertEquals(emptyList(), video.loaded.toList())
    }

    private companion object {
        const val PROMPT_BOUND_MS: Long = 3_000L
    }
}
