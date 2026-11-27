package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 2 suspects. `PlaybackEngine` ("Contract for implementors"): "If a method throws anyway, the player settles
 * instead of wedging". A transport call the platform refuses halfway through a transition must not leave the state telling
 * the opposite of what the engine was last told (the same weakest coherence statement as round 1's P1-POSREAD-*).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerRefusedCallSuspectsAdvP2Test {

    private val track: AudioSource = AudioSource.Remote("https://example.test/a.mp3")

    private class Refusing(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var running: Boolean = false
        var refuse: String? = null

        private fun gate(name: String) {
            if (refuse == name) {
                refuse = null
                throw IllegalStateException("refused $name")
            }
        }

        override fun start() { gate("start"); running = true; inner.start() }
        override fun pause() { gate("pause"); running = false; inner.pause() }
        override fun seekTo(positionMs: Long) { gate("seekTo"); inner.seekTo(positionMs) }
        override fun setSpeed(speed: Float) { gate("setSpeed"); inner.setSpeed(speed) }
        override fun release() { running = false; inner.release() }
    }

    private fun TestScope.newPlayer(engine: PlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = Duration.INFINITE, positionUpdateIntervalMs = 100L), StandardTestDispatcher(testScheduler))

    private fun agree(player: AudioPlayer, engine: Refusing) {
        val state: PlayerState = player.stateFlow.value
        if (state is PlayerState.Playing) assertEquals(true, engine.running, "state $state but the last transport call to the engine was pause")
        if (state is PlayerState.Ready || state is PlayerState.Paused) assertEquals(false, engine.running, "state $state but the engine was started and never paused")
    }

    @Test
    fun `a seek the engine refuses inside stop does not leave Playing over a paused engine`() = runTest {
        val engine = Refusing(RecordingPlaybackEngine(duration = 10_000L))
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.prepare(track)
            player.play()
            engine.refuse = "seekTo"
            assertFailsWith<IllegalStateException> { player.stop() }
            runCurrent()
            agree(player, engine)
            // A Playing state must also poll: the playhead moves and the player shows it.
            val state: PlayerState = player.stateFlow.value
            if (state is PlayerState.Playing) {
                engine.inner.position = 1_234L
                advanceTimeBy(250L)
                runCurrent()
                assertEquals(1_234L, player.playbackPositionFlow.value, "Playing, but nothing polls the engine any more")
            }
        } finally {
            player.release()
        }
    }

    @Test
    fun `a speed the engine refuses inside play does not leave Ready over a running engine`() = runTest {
        val engine = Refusing(RecordingPlaybackEngine(duration = 10_000L))
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.prepare(track)
            engine.refuse = "setSpeed"
            // Ready is entered with one setSpeed of the player itself; refuse the next one, the one inside play().
            assertFailsWith<IllegalStateException> { player.play() }
            runCurrent()
            agree(player, engine)
        } finally {
            player.release()
        }
    }

    @Test
    fun `a speed the engine refuses inside replay does not leave Paused over a running engine`() = runTest {
        val engine = Refusing(RecordingPlaybackEngine(duration = 10_000L))
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.prepare(track)
            player.play()
            player.pause()
            engine.refuse = "setSpeed"
            assertFailsWith<IllegalStateException> { player.replay() }
            runCurrent()
            agree(player, engine)
        } finally {
            player.release()
        }
    }
}
