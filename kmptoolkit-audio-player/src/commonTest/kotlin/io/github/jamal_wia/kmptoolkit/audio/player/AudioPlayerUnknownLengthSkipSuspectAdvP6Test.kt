package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 6 (hostile engine, unknown length): a relative skip past the real end of a source whose length the platform
 * never reports, while the player is NOT playing.
 *
 * Contract: `AudioPlayer.seekForward` "Moves the playhead amountMs later, clamped to the end of the source";
 * `PlaybackEngine.seekTo` "While it is unknown, a relative skip can pass the real end, and the engine clamps or ignores it";
 * `PlayerState.Paused` "Playback is suspended at currentPosition"; `AudioPlayer.playbackPositionFlow` "Paused the position it
 * paused at, Ready the position of the last seek".
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerUnknownLengthSkipSuspectAdvP6Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    /** Real length 10 s that the platform never reports (`durationMs()` is `0`); the engine clamps seeks to its real end. */
    private class ClampingEngine : PlaybackEngine {
        var sink: PlaybackEngineListener? = null
        var pos: Long = 0L
        var running: Boolean = false
        val realLength: Long = 10_000L
        override fun setListener(listener: PlaybackEngineListener?) { sink = listener }
        override suspend fun load(source: AudioSource) { pos = 0L; running = false }
        override fun start() { running = true }
        override fun pause() { running = false }
        override fun seekTo(positionMs: Long) { pos = positionMs.coerceIn(0L, realLength) }
        override fun setSpeed(speed: Float) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setLooping(looping: Boolean) = Unit
        override fun durationMs(): Long = 0L
        override fun positionMs(): Long = pos
        override fun release() { running = false; pos = 0L }
    }

    /** A live, non-seekable source of unknown length: the engine ignores every seek ("clamps or ignores it"). */
    private class IgnoringEngine : PlaybackEngine {
        var pos: Long = 0L
        override fun setListener(listener: PlaybackEngineListener?) = Unit
        override suspend fun load(source: AudioSource) { pos = 0L }
        override fun start() = Unit
        override fun pause() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun setSpeed(speed: Float) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setLooping(looping: Boolean) = Unit
        override fun durationMs(): Long = 0L
        override fun positionMs(): Long = pos
        override fun release() { pos = 0L }
    }

    @Test
    fun `a ready skip the engine ignores leaves the position where the engine is`() = runTest(timeout = 20.seconds) {
        val engine = IgnoringEngine()
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
        try {
            player.prepare(source)
            engine.pos = 9_000L
            player.seekForward(5_000L)

            assertEquals(9_000L, engine.pos, "control: the engine ignored the skip")
            assertEquals(engine.pos, player.playbackPositionFlow.value, "the position flow moved to ${player.playbackPositionFlow.value}; the engine did not move")
        } finally {
            player.release()
            runCurrent()
        }
    }

    @Test
    fun `a paused skip past the real end of an unknown length source publishes the position the engine holds`() =
        runTest(timeout = 20.seconds) {
            val engine = ClampingEngine()
            val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
            try {
                player.prepare(source)
                player.play()
                engine.pos = 9_000L
                advanceTimeBy(150L)
                runCurrent()
                player.pause()
                assertEquals(PlayerState.Paused(0L, 9_000L), player.stateFlow.value, "control: paused at 9 s, length unknown")

                player.seekForward(5_000L)

                assertEquals(10_000L, engine.pos, "control: the engine clamped to its real end")
                val state: PlayerState = player.stateFlow.value
                assertIs<PlayerState.Paused>(state)
                assertEquals(engine.pos, player.playbackPositionFlow.value, "the position flow shows a playhead the engine never had: $state")
                assertEquals(engine.pos, state.currentPosition, "Paused carries a position beyond the end of the source: $state")
            } finally {
                player.release()
                runCurrent()
            }
        }
}
