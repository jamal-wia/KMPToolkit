package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 1, fixer's own tests for the invariant behind the breaker's re-entrancy suspects: a transition publishes
 * its flows and writes the state last, a call a collector makes from inside those writes acts on the state being
 * established, and the transition never undoes that call (and never leaves the state, the position or the engine
 * disagreeing). The breaker's tests pin one call per entry point; these pin the other entry points and the guards.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerReentrancyAdjacentFixAdvP1Test {

    private val track: AudioSource = AudioSource.Remote("https://example.test/a.mp3")
    private val other: AudioSource = AudioSource.File("/music/b.mp3")
    private val made: MutableList<AudioPlayer> = mutableListOf()

    private fun playerTest(body: suspend TestScope.() -> Unit) = runTest {
        try {
            body()
        } finally {
            made.forEach { it.release() }
            made.clear()
        }
    }

    private fun TestScope.newPlayer(engine: PlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = Duration.INFINITE, positionUpdateIntervalMs = 100L), StandardTestDispatcher(testScheduler))
            .also { made += it }

    private class RunningEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var running: Boolean = false
        override fun start() {
            running = true
            inner.start()
        }

        override fun pause() {
            running = false
            inner.pause()
        }
    }

    private fun TestScope.onPosition(player: AudioPlayer, react: (Long) -> Unit) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { player.playbackPositionFlow.collect { react(it) } }
    }

    private fun TestScope.onState(player: AudioPlayer, react: (PlayerState) -> Unit) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { player.stateFlow.collect { react(it) } }
    }

    private fun agree(player: AudioPlayer, engine: RunningEngine) {
        val state: PlayerState = player.stateFlow.value
        assertEquals(state is PlayerState.Playing, engine.running, "state $state but the engine is ${if (engine.running) "running" else "paused"}")
    }

    @Test
    fun `a seek from a state collector during a poll tick keeps its position`() = playerTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val player: AudioPlayer = newPlayer(inner)
        player.prepare(track)
        player.play()
        var armed = false
        var fired = 0
        onState(player) { state: PlayerState ->
            if (armed && state is PlayerState.Playing && state.currentPosition == 1_500L) {
                armed = false
                fired++
                player.seekTo(9_000L)
            }
        }
        runCurrent()
        armed = true
        inner.position = 1_500L

        advanceTimeBy(150L)
        runCurrent()

        assertEquals(1, fired, "control: the collector re-entered")
        val state: PlayerState = player.stateFlow.value
        assertIs<PlayerState.Playing>(state)
        assertEquals(9_000L, player.playbackPositionFlow.value, "the poll tick must not write its older position over the seek")
        assertEquals(9_000L, state.currentPosition)
    }

    @Test
    fun `a call that writes nothing does not interrupt the transition`() = playerTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val player: AudioPlayer = newPlayer(inner)
        player.prepare(track)
        player.play()
        var fired = 0
        onPosition(player) { position: Long ->
            if (position == 4_000L) {
                fired++
                player.setVolume(0.5f)
                player.setPlaybackSpeed(1f)
                player.seekForward(0L)
            }
        }
        runCurrent()

        player.seekTo(4_000L)
        runCurrent()

        assertTrue(fired >= 1, "control: the collector re-entered")
        assertEquals(PlayerState.Playing(duration = 10_000L, currentPosition = 4_000L), player.stateFlow.value)
    }

    @Test
    fun `a pause from a position collector during a repeat restart stands`() = playerTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val engine = RunningEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(track)
        player.setRepeatMode(RepeatMode.One)
        player.play()
        inner.position = 10_000L
        player.seekTo(9_000L)
        var armed = false
        var fired = 0
        onPosition(player) { position: Long ->
            if (armed && position == 0L) {
                armed = false
                fired++
                player.pause()
            }
        }
        runCurrent()
        armed = true

        inner.listener?.onCompleted()
        runCurrent()

        assertEquals(1, fired, "control: the collector re-entered")
        assertIs<PlayerState.Paused>(player.stateFlow.value)
        agree(player, engine)
    }

    @Test
    fun `a pause from a position collector during replay stops the replay after its seek`() = playerTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val engine = RunningEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(track)
        player.play()
        player.seekTo(6_000L)
        var armed = false
        var fired = 0
        onPosition(player) { position: Long ->
            if (armed && position == 0L) {
                armed = false
                fired++
                player.pause()
            }
        }
        runCurrent()
        armed = true

        player.replay()
        runCurrent()

        assertEquals(1, fired, "control: the collector re-entered")
        assertIs<PlayerState.Paused>(player.stateFlow.value)
        agree(player, engine)
        assertEquals(0L, player.playbackPositionFlow.value)
    }

    @Test
    fun `a play from a stall collector as a load settles stands`() = playerTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val engine = RunningEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        inner.afterLoad = { inner.setBuffering(true) }
        var fired = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            player.isBufferingFlow.collect { buffering: Boolean ->
                if (buffering) {
                    fired++
                    player.play()
                }
            }
        }
        runCurrent()

        player.prepare(track)
        runCurrent()

        assertEquals(1, fired, "control: the collector re-entered")
        assertIs<PlayerState.Playing>(player.stateFlow.value, "the play called inside the Ready publication must not be overwritten by Ready")
        agree(player, engine)
        assertTrue(player.isBufferingFlow.value, "the stall the engine reported is published")
    }

    @Test
    fun `a prepare started from a collector inside unload owns the state afterwards`() = playerTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val player: AudioPlayer = newPlayer(inner)
        player.prepare(track)
        player.play()
        inner.position = 5_000L
        player.pause()
        var armed = false
        var fired = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            player.playbackPositionFlow.collect { position: Long ->
                if (armed && position == 0L) {
                    armed = false
                    fired++
                    launch(UnconfinedTestDispatcher(testScheduler)) { player.prepare(other) }
                }
            }
        }
        runCurrent()
        armed = true

        player.unload()
        runCurrent()

        assertEquals(1, fired, "control: the collector re-entered")
        assertEquals(listOf<AudioSource>(track, other), inner.loadedSources)
        assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value, "the unload must not overwrite the Ready of the prepare it started")
        assertEquals(0, inner.activeLoads)
    }

    @Test
    fun `a stop from a state collector during a failure never undoes the failure`() = playerTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val engine = RunningEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(track)
        player.play()
        val cause = IllegalStateException("platform error")
        onState(player) { state: PlayerState ->
            if (state is PlayerState.Error) {
                player.stop()
                player.play()
            }
        }
        runCurrent()

        inner.listener?.onFailed(cause)
        runCurrent()

        val state: PlayerState = player.stateFlow.value
        assertIs<PlayerState.Error>(state)
        assertSame(cause, state.cause)
    }

    @Test
    fun `a position read that throws inside pause settles on Error with the engine's exception and prepare recovers`() = playerTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val player: AudioPlayer = newPlayer(inner)
        player.prepare(track)
        player.play()
        val cause = IllegalStateException("flaky position")
        inner.positionFailure = cause

        val thrown: Throwable? = runCatching { player.pause() }.exceptionOrNull()

        assertSame(cause, thrown, "the caller still hears the engine's exception")
        val state: PlayerState = player.stateFlow.value
        assertIs<PlayerState.Error>(state)
        assertSame(cause, state.cause)
        inner.positionFailure = null
        player.prepare(other)
        assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
    }

    @Test
    fun `a blank path with a throwing release keeps the engine failure as suppressed`() = playerTest {
        val inner = RecordingPlaybackEngine()
        val failure = IllegalStateException("release failed")
        inner.releaseFailure = failure
        val player: AudioPlayer = newPlayer(inner)

        player.prepare(AudioSource.File(""))

        val state: PlayerState = player.stateFlow.value
        assertIs<PlayerState.Error>(state)
        assertIs<IllegalArgumentException>(state.cause)
        assertTrue(state.cause.suppressedExceptions.contains(failure), "the engine's release failure rides along")
        inner.releaseFailure = null
    }
}
