package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Adversarial round 5, unit B, character hostile-engine: a video engine that answers a negative length or playhead (a
 * platform's "unknown" is often -1).
 *
 * Sentence checked: PlaybackEngine "`durationMs`, `positionMs` and `supportedSpeedRange` are cheap ... They return `0`
 * when unknown, never a negative or NaN-derived value." The video contract says only "return 0 when unknown", so the
 * bridge's header claim that it inherits everything the audio contract asks of the engine does not cover the second half
 * of that sentence; the audio player publishes the position it reads as it is.
 */
class BridgeNegativeReadingsAdvB5Test {

    private class ReadingsVideo(var duration: Long, var position: Long) : VideoPlaybackEngine {
        override fun setListener(listener: VideoPlaybackEngineListener?) = Unit
        override suspend fun load(source: VideoSource) = Unit
        override fun start() = Unit
        override fun pause() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun setSpeed(speed: Float) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setLooping(looping: Boolean) = Unit
        override fun durationMs(): Long = duration
        override fun positionMs(): Long = position
        override fun bufferedPositionMs(): Long = 0L
        override fun release() = Unit
        override fun dispose() = Unit
    }

    @Test
    fun `positive readings pass through (control)`() {
        val engine: PlaybackEngine = bridgeOver(ReadingsVideo(duration = 4_000L, position = 1_500L))
        assertEquals(4_000L, engine.durationMs())
        assertEquals(1_500L, engine.positionMs())
    }

    @Test
    fun `a negative duration is reported as unknown zero`() {
        val engine: PlaybackEngine = bridgeOver(ReadingsVideo(duration = -1L, position = 0L))
        assertEquals(0L, engine.durationMs(), "a negative length reached the player")
    }

    @Test
    fun `a negative playhead is reported as zero`() {
        val engine: PlaybackEngine = bridgeOver(ReadingsVideo(duration = 4_000L, position = -1L))
        assertEquals(0L, engine.positionMs(), "a negative playhead reached the player")
    }

    @Test
    fun `the extreme negative readings are reported as zero`() {
        val engine: PlaybackEngine = bridgeOver(ReadingsVideo(duration = Long.MIN_VALUE, position = Long.MIN_VALUE))
        assertEquals(0L, engine.durationMs())
        assertEquals(0L, engine.positionMs())
    }
}
