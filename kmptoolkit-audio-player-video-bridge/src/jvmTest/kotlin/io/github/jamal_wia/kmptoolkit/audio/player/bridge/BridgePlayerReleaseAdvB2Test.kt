package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlayerState
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Adversarial round 2, unit B, character lifecycle-chaos: the real player over the bridge, `release()` while the asset
 * lookup is parked in the loader.
 *
 * Contract (AudioPlayer.release KDoc): "The handle is freed immediately, or as soon as a blocking `setDataSource`
 * returns; neither [release], [unload], a newer [prepare] nor the load timeout waits for it"; PlaybackEngine.dispose:
 * "Called exactly once ... after the last release; nothing is called afterwards."
 */
class BridgePlayerReleaseAdvB2Test {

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
                    open = gate.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    if (interruptible) throw e
                    interrupted = true
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
            return null
        }
    }

    private fun releaseDuringParkedLookup(interruptible: Boolean) {
        val video = ScriptedVideoEngine()
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val player: AudioPlayer = createAudioPlayer(
            engine = bridgeOver(video, classLoader = ParkedLoader(interruptible, entered, gate)),
            config = AudioPlayerConfig(loadTimeout = Duration.INFINITE),
            coroutineContext = Dispatchers.Default,
        )
        try {
            runBlocking {
                val prepare: Job = launch(Dispatchers.Default) { player.prepare(AudioSource.Asset("parked.mp3")) }
                assertTrue(entered.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "the loader was never reached")
                val released: Boolean = withTimeoutOrNull(PROMPT_BOUND_MS) { player.release(); true } ?: false
                assertTrue(released, "release() waited for the parked lookup")
                gate.countDown()
                withTimeout(HANG_BOUND_MS) { prepare.join() }
                // dispose arrives once the abandoned load has unwound; observed, not slept for
                val step = CountDownLatch(1)
                var waited = 0
                while (video.disposeCount.get() == 0 && waited < HANG_BOUND_MS) {
                    step.await(STEP_MS, TimeUnit.MILLISECONDS)
                    waited += STEP_MS.toInt()
                }
                assertEquals(1, video.disposeCount.get(), "the engine must be disposed exactly once")
                assertEquals(emptyList(), video.loaded.toList(), "the abandoned lookup reached the video engine")
                assertEquals("dispose", video.calls.last(), "something was called on the engine after dispose: ${video.calls}")
                assertEquals(PlayerState.Idle, player.stateFlow.value)
            }
        } finally {
            gate.countDown()
            player.release()
        }
    }

    @Test
    fun `release during an interruptible parked lookup disposes the engine once and loads nothing`() =
        releaseDuringParkedLookup(interruptible = true)

    @Test
    fun `release during an uninterruptible parked lookup returns and the engine is disposed after it unwinds`() =
        releaseDuringParkedLookup(interruptible = false)

    private companion object {
        const val PROMPT_BOUND_MS: Long = 3_000L
        const val STEP_MS: Long = 50L
    }
}
