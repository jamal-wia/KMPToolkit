package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerLoadTimeoutException
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import java.io.File
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 2, unit B, character lifecycle-chaos, through the real vlcj audio player where libVLC cannot be
 * used (a refused argument), so no machine needs VLC.
 *
 * Contract sentences (AudioPlayer KDoc): a released player is inert, `prepare` after release reports the same
 * `AudioPlayerReleasedException` error instance, after release the state is Idle; "A load is bounded by
 * `AudioPlayerLoadTimeoutException`" (loadTimeout); the engine of this module never makes a state the platform could not
 * reach (no libVLC: never Ready, Playing or Paused). Jar assets copied for VLC are temporary files that do not outlive
 * the failed load.
 */
class VlcLoadTimeoutSuspectsAdvB2Test {

    /** A loader parked in `getResource` until [gate] opens. */
    private class ParkedLoader(
        private val interruptible: Boolean,
        val entered: CountDownLatch,
        val gate: CountDownLatch,
    ) : ClassLoader(null) {
        override fun getResource(name: String): URL? {
            entered.countDown()
            var interrupted = false
            var open = false
            var tries = 0
            while (!open && tries++ < 3) {
                try {
                    open = gate.await(BOUND_MS, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    if (interruptible) throw e
                    interrupted = true
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
            return null
        }
    }

    private fun timeoutOutcome(interruptible: Boolean): Pair<Boolean, PlayerState> {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val player: AudioPlayer = createVlcjAudioPlayer(
            config = AudioPlayerConfig(loadTimeout = 400.milliseconds),
            classLoader = ParkedLoader(interruptible, entered, gate),
        )
        var returned = false
        try {
            runBlocking {
                val job: Job = launch(Dispatchers.Default) { player.prepare(AudioSource.Asset("parked.mp3")) }
                assertTrue(entered.await(BOUND_MS, TimeUnit.MILLISECONDS), "the loader was never reached")
                returned = withTimeout(BOUND_MS) {
                    kotlinx.coroutines.withTimeoutOrNull(PROMPT_MS) { job.join(); true } ?: false
                }
            }
        } finally {
            gate.countDown()
        }
        val state: PlayerState = player.stateFlow.value
        player.release()
        return returned to state
    }

    /** SUSPECT form: "A load is bounded by loadTimeout ... The same bound applies to every engine", loader ignoring interrupts. */
    @Test
    fun `an uninterruptible loader that hangs still ends in the load timeout error`() {
        val (returned: Boolean, state: PlayerState) = timeoutOutcome(interruptible = false)
        assertTrue(returned, "prepare did not return within $PROMPT_MS ms although loadTimeout is 400 ms")
        assertIs<PlayerState.Error>(state, "$state")
        assertIs<AudioPlayerLoadTimeoutException>(state.cause, "${state.cause}")
    }

    private companion object {
            const val BOUND_MS: Long = 20_000L
        const val PROMPT_MS: Long = 4_000L
    }
}
