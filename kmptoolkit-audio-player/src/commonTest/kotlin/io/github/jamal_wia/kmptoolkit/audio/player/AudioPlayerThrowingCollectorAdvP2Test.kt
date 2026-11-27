package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 2: a collector that throws, or whose own call into the player throws (an engine that refuses the call),
 * from inside the write that woke it. The exception ends the collector's coroutine, never the transition that wrote:
 * `AudioPlayer` threading ("so none of them can overwrite a state another one just wrote") and "A collector that calls
 * back" in the class contract: the player keeps answering afterwards, with no transition left half-established.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerThrowingCollectorAdvP2Test {

    private val track: AudioSource = AudioSource.Remote("https://example.test/a.mp3")

    private class RefusingSeek(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var refuseSeek: Boolean = false
        override fun seekTo(positionMs: Long) {
            if (refuseSeek) throw IllegalStateException("seek refused")
            inner.seekTo(positionMs)
        }
    }

    private fun TestScope.newPlayer(engine: PlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(positionUpdateIntervalMs = 100L), StandardTestDispatcher(testScheduler))

    @Test
    fun `a collector that throws does not break the transition that woke it`() = runTest {
        val engine = RecordingPlaybackEngine(duration = 10_000L)
        val player: AudioPlayer = newPlayer(engine)
        var handled = 0
        val handler = CoroutineExceptionHandler { _, _ -> handled++ }
        // A root scope of its own: a child of backgroundScope would hand the exception to the test instead of the handler.
        val collectors = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + SupervisorJob() + handler)
        try {
            collectors.launch {
                player.stateFlow.collect { state: PlayerState -> if (state is PlayerState.Playing) error("collector failed") }
            }
            collectors.launch {
                player.playbackPositionFlow.collect { position: Long -> if (position == 4_000L) error("collector failed") }
            }
            runCurrent()
            player.prepare(track)
            player.play()
            assertEquals(1, handled, "control: the state collector threw")
            assertIs<PlayerState.Playing>(player.stateFlow.value, "the play stands")
            player.seekTo(4_000L)
            assertEquals(2, handled, "control: the position collector threw")
            assertEquals(PlayerState.Playing(duration = 10_000L, currentPosition = 4_000L), player.stateFlow.value)
            player.pause()
            assertEquals(PlayerState.Paused(duration = 10_000L, currentPosition = 4_000L), player.stateFlow.value)
            assertEquals(4_000L, player.playbackPositionFlow.value)
        } finally {
            collectors.cancel()
            player.release()
        }
    }

    @Test
    fun `a collector whose call is refused by the engine leaves the transition and the next call intact`() = runTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val engine = RefusingSeek(inner)
        val player: AudioPlayer = newPlayer(engine)
        var handled = 0
        val handler = CoroutineExceptionHandler { _, _ -> handled++ }
        // A root scope of its own: a child of backgroundScope would hand the exception to the test instead of the handler.
        val collectors = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + SupervisorJob() + handler)
        try {
            player.prepare(track)
            player.play()
            collectors.launch {
                player.playbackPositionFlow.collect { position: Long ->
                    if (position == 3_000L) {
                        engine.refuseSeek = true
                        player.seekTo(8_000L)
                    }
                }
            }
            runCurrent()
            player.pause()
            engine.refuseSeek = false
            player.seekTo(3_000L)
            assertEquals(1, handled, "control: the collector's own seek was refused")
            assertEquals(PlayerState.Paused(duration = 10_000L, currentPosition = 3_000L), player.stateFlow.value, "the outer seek stands")
            assertEquals(3_000L, player.playbackPositionFlow.value)
            // Nothing is left established: the next call sees the published state.
            player.play()
            assertIs<PlayerState.Playing>(player.stateFlow.value)
            player.pause()
            assertIs<PlayerState.Paused>(player.stateFlow.value)
        } finally {
            collectors.cancel()
            player.release()
        }
    }
}
