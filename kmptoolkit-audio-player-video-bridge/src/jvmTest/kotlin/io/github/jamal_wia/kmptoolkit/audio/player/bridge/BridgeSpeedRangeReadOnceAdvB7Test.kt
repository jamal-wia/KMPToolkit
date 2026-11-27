package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 7, unit B, character contract-lawyer: the player over the bridge reads the engine's
 * `supportedSpeedRange` once. Sentence (PlaybackEngine.supportedSpeedRange KDoc): "The player reads it once, when it is
 * created, so it must be constant". The bridge's range is the one its factory was given, so a re-read would not break
 * the bridge, but a consumer's engine may rely on the promise.
 */
class BridgeSpeedRangeReadOnceAdvB7Test {

    private class CountingRange(private val inner: PlaybackEngine, val reads: AtomicInteger) : PlaybackEngine {
        override val supportedSpeedRange: ClosedFloatingPointRange<Float>
            get() {
                reads.incrementAndGet()
                return inner.supportedSpeedRange
            }

        override fun setListener(listener: PlaybackEngineListener?) = inner.setListener(listener)
        override suspend fun load(source: AudioSource) = inner.load(source)
        override fun start() = inner.start()
        override fun pause() = inner.pause()
        override fun seekTo(positionMs: Long) = inner.seekTo(positionMs)
        override fun setSpeed(speed: Float) = inner.setSpeed(speed)
        override fun setVolume(volume: Float) = inner.setVolume(volume)
        override fun setLooping(looping: Boolean) = inner.setLooping(looping)
        override fun durationMs(): Long = inner.durationMs()
        override fun positionMs(): Long = inner.positionMs()
        override fun release() = inner.release()
        override fun dispose() = inner.dispose()
    }

    @Test
    fun `a full player lifecycle reads the supported speed range once`() {
        val reads = AtomicInteger()
        val video = ScriptedVideoEngine().also { it.onLoad = { _ -> } }
        val player: AudioPlayer = createAudioPlayer(
            engine = CountingRange(bridgeOver(video), reads),
            config = AudioPlayerConfig(loadTimeout = Duration.INFINITE, positionUpdateIntervalMs = 1L),
            coroutineContext = Dispatchers.Default,
        )
        assertEquals(1, reads.get(), "creation must read the range exactly once")
        runBlocking {
            withTimeout(HANG_BOUND_MS) {
                player.prepare(AudioSource.File("/tmp/none/a.mp3"))
                player.setPlaybackSpeed(3f)
                player.play()
                player.setPlaybackSpeed(100f)
                player.seekTo(10L)
                player.pause()
                player.unload()
                player.prepare(AudioSource.File("/tmp/none/b.mp3"))
                player.play()
            }
        }
        player.release()
        assertTrue(video.calls.contains("start"), "control: the lifecycle reached the engine")
        assertEquals(1, reads.get(), "the player read the range again after creation")
        assertEquals(1, video.disposeCount.get(), "control: the lifecycle ended in a release")
    }
}
