package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.RepeatMode
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.testsupport.stateCell
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 7, unit B, character contract-lawyer: which engine calls does the player make while a `load` is
 * still running? Sentence (PlaybackEngine KDoc): "Any method may be called from any thread ... never two at once."
 */
class PlayerCallsDuringLoadAdvB7Test {

    private class Engine : VideoPlaybackEngine {
        val entered: CompletableDeferred<Unit> = CompletableDeferred()
        var loadInFlight: Boolean by stateCell(false)
        val duringLoad: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()

        private fun note(name: String) {
            if (loadInFlight) duringLoad += name
        }

        override fun setListener(listener: VideoPlaybackEngineListener?) = note("setListener(${if (listener == null) "null" else "x"})")
        override suspend fun load(source: VideoSource) {
            loadInFlight = true
            entered.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                loadInFlight = false
            }
        }

        override fun start() = note("start")
        override fun pause() = note("pause")
        override fun seekTo(positionMs: Long) = note("seekTo")
        override fun setSpeed(speed: Float) = note("setSpeed")
        override fun setVolume(volume: Float) = note("setVolume")
        override fun setLooping(looping: Boolean) = note("setLooping")
        override fun durationMs(): Long = 0L
        override fun positionMs(): Long = 0L
        override fun bufferedPositionMs(): Long = 0L
        override fun release() = note("release")
        override fun dispose() = note("dispose")
    }

    @Test
    fun `player calls made while a load runs do not reach the engine`() {
        val video = Engine()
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
                player.play()
                player.pause()
                player.stop()
                player.seekTo(500L)
                player.seekForward(100L)
                player.seekBackward(100L)
                player.setPlaybackSpeed(1.5f)
                player.setVolume(0.3f)
                player.setMuted(true)
                player.setMuted(false)
                player.setRepeatMode(RepeatMode.One)
                player.setRepeatMode(RepeatMode.Off)
                assertTrue(video.loadInFlight, "control: the load is still parked after the calls")
                player.unload()
                preparing.join()
            }
        }
        assertEquals(emptyList(), video.duringLoad.toList(), "engine calls made while load was running")
    }
}
