package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * With no length known the player cannot clamp a seek, so the position it publishes is the one the engine reports after
 * the seek (the engine clamps a skip past the real end or ignores it); with a length known the player clamps and its
 * target stands. Covers every transport state and both seek directions.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerSeekPublishesEnginePositionTest {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    /** Real length 10 s, reported as [reportedLength]; clamps every seek to 0..10 s. */
    private class ClampingEngine(private val reportedLength: Long) : PlaybackEngine {
        var sink: PlaybackEngineListener? = null
        var pos: Long = 0L
        val realLength: Long = 10_000L
        override fun setListener(listener: PlaybackEngineListener?) { sink = listener }
        override suspend fun load(source: AudioSource) { pos = 0L }
        override fun start() = Unit
        override fun pause() = Unit
        override fun seekTo(positionMs: Long) { pos = positionMs.coerceIn(0L, realLength) }
        override fun setSpeed(speed: Float) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setLooping(looping: Boolean) = Unit
        override fun durationMs(): Long = reportedLength
        override fun positionMs(): Long = pos
        override fun release() { pos = 0L }
    }

    private fun kotlinx.coroutines.test.TestScope.playerOver(engine: PlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))

    @Test
    fun `a playing skip past the real end publishes the clamped position`() = runTest(timeout = 20.seconds) {
        val engine = ClampingEngine(reportedLength = 0L)
        val player: AudioPlayer = playerOver(engine)
        try {
            player.prepare(source)
            player.play()
            engine.pos = 9_000L
            player.seekForward(5_000L)

            assertEquals(10_000L, engine.pos, "control: the engine clamped")
            assertEquals(10_000L, player.playbackPositionFlow.value)
            val state: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Playing>(state)
            assertEquals(10_000L, state.currentPosition)
        } finally {
            player.release()
            runCurrent()
        }
    }

    @Test
    fun `a ready skip past the real end publishes the clamped position`() = runTest(timeout = 20.seconds) {
        val engine = ClampingEngine(reportedLength = 0L)
        val player: AudioPlayer = playerOver(engine)
        try {
            player.prepare(source)
            engine.pos = 9_000L
            player.seekForward(5_000L)

            assertEquals(10_000L, engine.pos, "control: the engine clamped")
            assertEquals(10_000L, player.playbackPositionFlow.value)
        } finally {
            player.release()
            runCurrent()
        }
    }

    @Test
    fun `a backward skip below zero publishes the clamped position`() = runTest(timeout = 20.seconds) {
        val engine = ClampingEngine(reportedLength = 0L)
        val player: AudioPlayer = playerOver(engine)
        try {
            player.prepare(source)
            engine.pos = 2_000L
            player.seekBackward(5_000L)

            assertEquals(0L, engine.pos, "control: the engine clamped")
            assertEquals(0L, player.playbackPositionFlow.value)
        } finally {
            player.release()
            runCurrent()
        }
    }

    @Test
    fun `an absolute seek the engine lands elsewhere publishes where it landed`() = runTest(timeout = 20.seconds) {
        val engine = ClampingEngine(reportedLength = 0L)
        val player: AudioPlayer = playerOver(engine)
        try {
            player.prepare(source)
            engine.pos = 9_000L
            player.seekTo(4_000L)

            assertEquals(player.playbackPositionFlow.value, engine.pos)
        } finally {
            player.release()
            runCurrent()
        }
    }

    @Test
    fun `a skip from the completed state publishes the position the engine holds`() = runTest(timeout = 20.seconds) {
        val engine = ClampingEngine(reportedLength = 0L)
        val player: AudioPlayer = playerOver(engine)
        try {
            player.prepare(source)
            player.play()
            engine.pos = 10_000L
            engine.sink?.onCompleted()
            runCurrent()
            assertIs<PlayerState.Completed>(player.stateFlow.value)

            player.seekForward(5_000L)

            assertEquals(10_000L, engine.pos, "control: the engine clamped")
            assertEquals(10_000L, player.playbackPositionFlow.value)
            val state: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Paused>(state)
            assertEquals(10_000L, state.currentPosition)
        } finally {
            player.release()
            runCurrent()
        }
    }

    @Test
    fun `with a known length the clamp of the player stands`() = runTest(timeout = 20.seconds) {
        val engine = ClampingEngine(reportedLength = 10_000L)
        val player: AudioPlayer = playerOver(engine)
        try {
            player.prepare(source)
            player.play()
            player.seekTo(9_000L)
            player.seekForward(5_000L)

            assertEquals(10_000L, engine.pos)
            assertEquals(10_000L, player.playbackPositionFlow.value)
        } finally {
            player.release()
            runCurrent()
        }
    }
}
