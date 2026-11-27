package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.testsupport.stateCell
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 7, unit B, character concurrency-storm + contract-lawyer (found by BridgeLifecycleStormAdvB7Test):
 * `AudioPlayer.release()` calls `PlaybackEngine.setListener(null)` while the engine's `load` is still running.
 *
 * Sentence (PlaybackEngine KDoc, contract for implementors): "**Any method may be called from any thread** ... never two
 * at once." `load` is a method of the engine; the player's `release()` detaches the listener before it cancels the load
 * and waits for it to unwind.
 */
class PlayerReleaseDuringLoadAdvB7Test {

    private class LoadTrackingEngine : VideoPlaybackEngine {
        val entered: CompletableDeferred<Unit> = CompletableDeferred()
        var loadInFlight: Boolean by stateCell(false)
        var detachedDuringLoad: Boolean by stateCell(false)
        private val detachCounter: java.util.concurrent.atomic.AtomicInteger = java.util.concurrent.atomic.AtomicInteger()
        val detachCalls: Int get() = detachCounter.get()

        override fun setListener(listener: VideoPlaybackEngineListener?) {
            if (listener == null) {
                detachCounter.incrementAndGet()
                if (loadInFlight) detachedDuringLoad = true
            }
        }

        override suspend fun load(source: VideoSource) {
            loadInFlight = true
            entered.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                loadInFlight = false
            }
        }

        override fun start() = Unit
        override fun pause() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun setSpeed(speed: Float) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setLooping(looping: Boolean) = Unit
        override fun durationMs(): Long = 0L
        override fun positionMs(): Long = 0L
        override fun bufferedPositionMs(): Long = 0L
        override fun release() = Unit
    }

    @Test
    fun `release does not detach the listener while a load is still running in the engine`() {
        val video = LoadTrackingEngine()
        val player: AudioPlayer = createAudioPlayer(
            engine = bridgeOver(video),
            config = AudioPlayerConfig(loadTimeout = Duration.INFINITE),
            coroutineContext = Dispatchers.Default,
        )
        runBlocking {
            withTimeout(HANG_BOUND_MS) {
                val preparing = launch(Dispatchers.Default) { player.prepare(AudioSource.File("/tmp/none/a.mp3")) }
                video.entered.await()
                assertTrue(video.loadInFlight, "control: the load is parked in the engine")
                player.release()
                preparing.join()
            }
        }
        assertEquals(1, video.detachCalls, "control: release detached the listener once")
        assertFalse(video.loadInFlight, "control: the load unwound")
        assertFalse(video.detachedDuringLoad, "setListener(null) ran while load was still running in the engine")
    }
}
