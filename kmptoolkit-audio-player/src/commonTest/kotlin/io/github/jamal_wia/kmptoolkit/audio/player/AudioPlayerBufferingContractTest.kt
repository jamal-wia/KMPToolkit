package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** `isBufferingFlow` (PLAN 3.2, 5.3 "Buffering"): independent of the state, held while Preparing, reset with the source. */
class AudioPlayerBufferingContractTest {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    private fun TestScope.newPlayer(engine: RecordingPlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))

    @Test
    fun `a stall is published and cleared through the engine without changing the state`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.play()
        val playing: PlayerState = player.stateFlow.value
        assertFalse(player.isBufferingFlow.value)

        engine.setBuffering(true)
        assertTrue(player.isBufferingFlow.value)
        assertEquals(playing, player.stateFlow.value, "a stall is not a state")

        engine.setBuffering(false)
        assertFalse(player.isBufferingFlow.value)
        player.release()
    }

    @Test
    fun `a stall is accepted while Ready and Paused too`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        engine.setBuffering(true)
        assertTrue(player.isBufferingFlow.value)
        engine.setBuffering(false)
        player.play()
        player.pause()
        engine.setBuffering(true)
        assertTrue(player.isBufferingFlow.value)
        player.release()
    }

    @Test
    fun `a stall while nothing is loaded is ignored`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        val listener: PlaybackEngineListener = requireNotNull(engine.listener)
        listener.onBufferingChanged(true)
        assertFalse(player.isBufferingFlow.value)
        player.release()
    }

    @Test
    fun `a stall after the end is ignored because Completed is never buffering`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.play()
        requireNotNull(engine.listener).onCompleted()
        assertIs<PlayerState.Completed>(player.stateFlow.value)

        engine.setBuffering(true)

        assertFalse(player.isBufferingFlow.value)
        player.release()
    }

    @Test
    fun `completion error unload and release each reset the flag`() = runTest {
        suspend fun TestScope.stalled(action: (RecordingPlaybackEngine, AudioPlayer) -> Unit) {
            val engine = RecordingPlaybackEngine()
            val player: AudioPlayer = newPlayer(engine)
            try {
                player.prepare(source)
                player.play()
                engine.setBuffering(true)
                assertTrue(player.isBufferingFlow.value)
                action(engine, player)
                assertFalse(player.isBufferingFlow.value)
            } finally {
                player.release()
            }
        }
        stalled { engine, _ -> requireNotNull(engine.listener).onCompleted() }
        stalled { engine, _ -> requireNotNull(engine.listener).onFailed(IllegalStateException("boom")) }
        stalled { _, player -> player.unload() }
        stalled { _, player -> player.release() }
    }

    @Test
    fun `a new prepare starts with the flag cleared`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        engine.setBuffering(true)
        assertTrue(player.isBufferingFlow.value)

        engine.loadDelayMs = 1_000L
        val loading: Job = launch { player.prepare(AudioSource.File("/tmp/next.mp3")) }
        runCurrent()

        assertEquals(PlayerState.Preparing, player.stateFlow.value)
        assertFalse(player.isBufferingFlow.value, "the stall belonged to the source that was dropped")
        loading.cancel()
        player.release()
    }

    @Test
    fun `a failed load and a cancelled prepare leave the flag cleared`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        engine.setBuffering(true)
        engine.loadFailure = IllegalStateException("codec")
        player.prepare(source)
        assertIs<PlayerState.Error>(player.stateFlow.value)
        assertFalse(player.isBufferingFlow.value)

        engine.loadFailure = null
        engine.afterLoad = { engine.setBuffering(true) }
        player.prepare(source)
        assertTrue(player.isBufferingFlow.value)
        engine.afterLoad = null
        engine.loadDelayMs = 1_000L
        val loading: Job = launch { player.prepare(source) }
        runCurrent()
        loading.cancel()
        loading.join()
        assertEquals(PlayerState.Idle, player.stateFlow.value)
        assertFalse(player.isBufferingFlow.value)
        player.release()
    }

    @Test
    fun `a stall reported while Preparing is held and published at Ready`() = runTest {
        val engine = RecordingPlaybackEngine()
        engine.afterLoad = { engine.setBuffering(true) }
        val player: AudioPlayer = newPlayer(engine)

        player.prepare(source)

        assertIs<PlayerState.Ready>(player.stateFlow.value)
        assertTrue(player.isBufferingFlow.value, "the stall of the loaded source is published with Ready")
        player.release()
    }

    @Test
    fun `a stall that began and ended during Preparing leaves the flag false`() = runTest {
        val engine = RecordingPlaybackEngine()
        engine.afterLoad = {
            engine.setBuffering(true)
            engine.setBuffering(false)
        }
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        assertFalse(player.isBufferingFlow.value)
        player.release()
    }

    @Test
    fun `the flag is not published while the source is still Preparing`() = runTest {
        val engine = RecordingPlaybackEngine().apply { loadDelayMs = 1_000L }
        val player: AudioPlayer = newPlayer(engine)
        val loading: Job = launch { player.prepare(source) }
        runCurrent()
        engine.setBuffering(true)
        assertEquals(PlayerState.Preparing, player.stateFlow.value)
        assertFalse(player.isBufferingFlow.value, "held, not published, until Ready")
        loading.cancel()
        player.release()
    }
}
