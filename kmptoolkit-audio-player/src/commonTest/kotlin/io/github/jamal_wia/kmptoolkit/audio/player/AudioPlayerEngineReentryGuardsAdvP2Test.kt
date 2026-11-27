package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 2, `hostile-engine`: an engine that calls the player back from inside one of its own calls (an app callback
 * the engine forwards synchronously, a platform error handler that releases the player). The player's lock is reentrant, so
 * the call runs at once, in the middle of the transition that is calling the engine. `AudioPlayer` lifecycle rule 5: "After
 * [release] the state is Idle"; `unload`: "After it: Idle"; `AudioPlayer` threading: "none of them can overwrite a state
 * another one just wrote".
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerEngineReentryGuardsAdvP2Test {

    private val track: AudioSource = AudioSource.Remote("https://example.test/a.mp3")

    /** The engine calls [reenter] once, after the named call has done its work, from inside that call. */
    private class HostileEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var running: Boolean = false
        var armedFor: String? = null
        var reenter: (() -> Unit)? = null
        var fired: Int = 0

        private fun after(name: String) {
            if (armedFor == name) {
                armedFor = null
                fired++
                reenter?.invoke()
            }
        }

        override fun start() { running = true; inner.start(); after("start") }
        override fun pause() { running = false; inner.pause(); after("pause") }
        override fun seekTo(positionMs: Long) { inner.seekTo(positionMs); after("seekTo") }
        override fun setLooping(looping: Boolean) { inner.setLooping(looping); after("setLooping") }
        override fun positionMs(): Long = inner.positionMs().also { after("positionMs") }
        override fun release() { running = false; inner.release() }
    }

    private fun TestScope.newPlayer(engine: PlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = Duration.INFINITE, positionUpdateIntervalMs = 100L), StandardTestDispatcher(testScheduler))

    private fun assertReleased(player: AudioPlayer, engine: HostileEngine, what: String) {
        assertEquals(1, engine.fired, "control: the engine re-entered ($what)")
        assertEquals(PlayerState.Idle, player.stateFlow.value, "a released player is Idle ($what)")
        assertEquals(0L, player.playbackPositionFlow.value, "a released player's position is 0 ($what)")
    }

    @Test
    fun `a release made by the engine while prepare pushes the settings is not overwritten by Ready`() = runTest {
        val engine = HostileEngine(RecordingPlaybackEngine(duration = 10_000L))
        val player: AudioPlayer = newPlayer(engine)
        engine.armedFor = "setLooping"
        engine.reenter = { player.release() }
        player.prepare(track)
        runCurrent()
        assertReleased(player, engine, "prepare")
    }

    @Test
    fun `a pause made by the engine inside a poll tick is not overwritten by the tick`() = runTest {
        val engine = HostileEngine(RecordingPlaybackEngine(duration = 10_000L))
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.prepare(track)
            player.play()
            engine.inner.position = 2_000L
            engine.armedFor = "positionMs"
            engine.reenter = { player.pause() }
            advanceTimeBy(150L)
            runCurrent()
            assertEquals(1, engine.fired, "control: the engine re-entered during the tick")
            assertIs<PlayerState.Paused>(player.stateFlow.value, "the tick must not write Playing over the pause")
            assertEquals(false, engine.running, "the pause reached the engine")
        } finally {
            player.release()
        }
    }
}
