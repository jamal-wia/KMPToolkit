package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 1 (catalogue), attack 8 of the list: a collector that re-enters the player from a flow write
 * (PLAN 10.6: "a lost write proven by a test is a FIX of the minimum"). The collectors run on an unconfined
 * dispatcher, which is what `Dispatchers.Main.immediate` or `Dispatchers.Unconfined` do: the collector body runs on the
 * writer's own stack, inside the transition. Contract: `AudioPlayer` threading section, "so none of them can overwrite a
 * state another one just wrote", and the coherence of `stateFlow` with what the engine is doing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerReentrancyAdvP1Test {

    private val track: AudioSource = AudioSource.Remote("https://example.test/a.mp3")
    private val other: AudioSource = AudioSource.File("/music/b.mp3")

    /** Runs [body] and releases every player it made even when an assertion throws (a live poller would spin runTest). */
    private fun playerTest(body: suspend TestScope.() -> Unit) = runTest {
        try {
            body()
        } finally {
            made.forEach { it.release() }
            made.clear()
        }
    }

    private val made: MutableList<AudioPlayer> = mutableListOf()

    private fun TestScope.newPlayer(engine: PlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = Duration.INFINITE), StandardTestDispatcher(testScheduler)).also { made += it }

    /** An engine that remembers whether its last transport call was start (running) or pause. */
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

    private fun TestScope.collectUnconfined(flow: StateFlow<Long>, onValue: (Long) -> Unit) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { flow.collect { onValue(it) } }
    }

    /**
     * A collector of `playbackPositionFlow` that pauses the player when the playhead lands on the seek target (a sleep timer,
     * an A-B loop, a bookmark). Whatever order the two writes take, `stateFlow` must agree with the engine afterwards:
     * `Playing` only while the engine was last told to start.
     */
    @Test
    fun `a pause issued from a position collector during a seek leaves state and engine in agreement`() = playerTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val engine = RunningEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(track)
        player.play()
        var armed = false
        var fired = 0
        collectUnconfined(player.playbackPositionFlow) { position: Long ->
            if (armed && position == 4_000L) {
                armed = false
                fired++
                player.pause()
            }
        }
        runCurrent()
        armed = true

        player.seekTo(4_000L)
        runCurrent()

        assertEquals(1, fired, "control: the collector re-entered")
        val state: PlayerState = player.stateFlow.value
        assertEquals(state is PlayerState.Playing, engine.running, "state $state but the engine's last call was ${if (engine.running) "start" else "pause"}")
        player.release()
    }

    /**
     * A collector of `playbackPositionFlow` that restarts playback when the position resets to `0` (a "stop then play" button
     * wired as a reaction). `stop` ends in `Ready` with the engine stopped; a play issued by the collector in the middle of it
     * must not leave `Ready` over a running engine.
     */
    @Test
    fun `a play issued from a position collector during stop leaves state and engine in agreement`() = playerTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val engine = RunningEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(track)
        player.play()
        inner.position = 3_000L
        player.pause()
        var armed = false
        var fired = 0
        collectUnconfined(player.playbackPositionFlow) { position: Long ->
            if (armed && position == 0L) {
                armed = false
                fired++
                player.play()
            }
        }
        runCurrent()
        armed = true

        player.stop()
        runCurrent()

        assertEquals(1, fired, "control: the collector re-entered")
        val state: PlayerState = player.stateFlow.value
        assertEquals(state is PlayerState.Playing, engine.running, "state $state but the engine's last call was ${if (engine.running) "start" else "pause"}")
        player.release()
    }

    /**
     * `PlayerState.Completed` KDoc: "Playback reached the end of the source" and `AudioPlayer.playbackPositionFlow`:
     * Completed keeps the playhead "the duration". A collector that rewinds on seeing the end position (`seekTo(0)`) re-enters
     * from inside the completion: afterwards the state and the position flow must not disagree about where the playhead is.
     */
    @Test
    fun `a rewind issued from a position collector during a completion leaves state and position in agreement`() = playerTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val player: AudioPlayer = newPlayer(inner)
        player.prepare(track)
        player.play()
        var armed = false
        var fired = 0
        collectUnconfined(player.playbackPositionFlow) { position: Long ->
            if (armed && position == 10_000L) {
                armed = false
                fired++
                player.seekTo(0L)
            }
        }
        runCurrent()
        armed = true

        inner.position = 10_000L
        inner.listener?.onCompleted()
        runCurrent()

        assertEquals(1, fired, "control: the collector re-entered")
        val state: PlayerState = player.stateFlow.value
        val position: Long = player.playbackPositionFlow.value
        val statePosition: Long? = state.playbackPosition ?: if (state is PlayerState.Ready) position else null
        assertEquals(position, statePosition, "state $state vs position flow $position")
        player.release()
    }

    /**
     * `AudioPlayer.pause` KDoc: "keeping the playhead where it is"; `PlayerState.Paused.currentPosition`: "Playback is
     * suspended at currentPosition". A seek issued by a position collector during the pause must leave the state's position equal
     * to the playhead the position flow reports.
     */
    @Test
    fun `a seek issued from a position collector during a pause leaves state and position in agreement`() = playerTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val player: AudioPlayer = newPlayer(inner)
        player.prepare(track)
        player.play()
        inner.position = 2_000L
        var armed = false
        var fired = 0
        collectUnconfined(player.playbackPositionFlow) { position: Long ->
            if (armed && position == 2_000L) {
                armed = false
                fired++
                player.seekTo(7_000L)
            }
        }
        runCurrent()
        armed = true

        player.pause()
        runCurrent()

        assertEquals(1, fired, "control: the collector re-entered")
        val state: PlayerState = player.stateFlow.value
        assertIs<PlayerState.Paused>(state)
        assertEquals(player.playbackPositionFlow.value, state.currentPosition, "state $state vs position flow ${player.playbackPositionFlow.value}")
        assertEquals(inner.position, state.currentPosition, "the engine sits at ${inner.position}")
        player.release()
    }

    /**
     * `AudioPlayer.unload` KDoc: "After it: PlayerState.Idle". An `unload` issued from a position collector while a `prepare`
     * publishes the position reset (the position flow drops to `0` when a new source begins) must still end `Idle`: the prepare
     * must not write `Preparing` over it and return, leaving the player in `Preparing` with nothing loading.
     */
    @Test
    fun `an unload issued from a position collector while prepare begins does not leave Preparing behind`() = playerTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val player: AudioPlayer = newPlayer(inner)
        player.prepare(track)
        player.play()
        inner.position = 5_000L
        player.pause() // the position flow now says 5000
        var armed = false
        var fired = 0
        collectUnconfined(player.playbackPositionFlow) { position: Long ->
            if (armed && position == 0L) {
                armed = false
                fired++
                player.unload()
            }
        }
        runCurrent()
        armed = true

        player.prepare(other)
        runCurrent()

        assertEquals(1, fired, "control: the collector re-entered")
        assertEquals(PlayerState.Idle, player.stateFlow.value, "unload ran after the prepare began, so the state must be Idle")
        player.release()
    }

    /**
     * Same position, with `release` instead of `unload`: `AudioPlayer` lifecycle rule 5: "After release the state is
     * Idle". A release issued from the collector must not be followed by `Preparing` from the prepare it interrupted.
     */
    @Test
    fun `a release issued from a position collector while prepare begins leaves the released player Idle`() = playerTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val player: AudioPlayer = newPlayer(inner)
        player.prepare(track)
        player.play()
        inner.position = 5_000L
        player.pause()
        var armed = false
        var fired = 0
        collectUnconfined(player.playbackPositionFlow) { position: Long ->
            if (armed && position == 0L) {
                armed = false
                fired++
                player.release()
            }
        }
        runCurrent()
        armed = true

        player.prepare(other)
        runCurrent()

        assertEquals(1, fired, "control: the collector re-entered")
        assertEquals(PlayerState.Idle, player.stateFlow.value, "a released player is Idle")
        assertEquals(1, inner.disposeCount)
    }

    /**
     * `AudioPlayer.setRepeatMode` KDoc: "takes effect for the source already loaded". A collector of `repeatModeFlow` that
     * answers `One` with `Off` (a policy that forbids looping) re-enters from inside the setter: the engine must end up
     * looping exactly when the flow says `One`.
     */
    @Test
    fun `a repeat mode changed from a repeat collector leaves the engine agreeing with the flow`() = playerTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val player: AudioPlayer = newPlayer(inner)
        player.prepare(track)
        var fired = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            player.repeatModeFlow.collect { mode: RepeatMode ->
                if (mode == RepeatMode.One) {
                    fired++
                    player.setRepeatMode(RepeatMode.Off)
                }
            }
        }
        runCurrent()

        player.setRepeatMode(RepeatMode.One)
        runCurrent()

        assertEquals(1, fired, "control: the collector re-entered")
        assertEquals(RepeatMode.Off, player.repeatModeFlow.value)
        assertEquals(player.repeatModeFlow.value == RepeatMode.One, inner.appliedLooping, "the engine loops while the flow says ${player.repeatModeFlow.value}")
        player.release()
    }
}
