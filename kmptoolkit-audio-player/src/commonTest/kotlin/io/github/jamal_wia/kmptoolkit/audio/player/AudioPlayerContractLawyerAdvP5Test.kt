package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 5 (contract lawyer): sentences of the `AudioPlayer` and `PlaybackEngine` KDoc, `docs/kmptoolkit-audio-player`
 * and the 7.0.0 CHANGELOG that no earlier test pins.
 */
class AudioPlayerContractLawyerAdvP5Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    /** Every player a test makes is released when the test ends, also when an assertion failed: a poll left running would keep runTest's final advanceUntilIdle spinning. */
    private val made: MutableList<AudioPlayer> = mutableListOf()

    private fun TestScope.newPlayer(engine: PlaybackEngine, config: AudioPlayerConfig = AudioPlayerConfig()): AudioPlayer =
        createAudioPlayer(engine, config, StandardTestDispatcher(testScheduler)).also { made += it }

    private fun lawyerTest(block: suspend TestScope.() -> Unit) = runTest {
        try {
            block()
        } finally {
            made.forEach { it.release() }
            made.clear()
        }
    }

    /** An engine whose `start()` puts the rate back to normal, as `AVPlayer.play()` does (the player re-asserts it after every start). */
    private class RateResettingEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        override fun start() {
            inner.start()
            inner.appliedSpeed = 1.0f
        }
    }

    /**
     * The same engine, the other path that restarts a Playing source without a play(): a completion made stale by a
     * seek ("a player that is Playing asserts the start again: the same pair playLocked makes"). Control for the test
     * above: this path is expected to keep the rate.
     */
    @Test
    fun `a stale completion keeps the chosen rate on an engine that resets it at start`() = lawyerTest {
        val inner = RecordingPlaybackEngine()
        var fire = false
        val echoing = object : PlaybackEngine by RateResettingEngine(inner) {
            override fun seekTo(positionMs: Long) {
                inner.seekTo(positionMs)
                if (fire) {
                    fire = false
                    // Reported from inside the seek, the way a platform thread's event queues behind the running transition.
                    inner.listener?.onCompleted()
                }
            }
        }
        val player: AudioPlayer = newPlayer(echoing)
        player.prepare(source)
        player.setPlaybackSpeed(1.5f)
        player.play()
        val startsBefore: Int = inner.started
        fire = true
        player.seekTo(2_000L)
        assertEquals(PlayerState.Playing(10_000L, 2_000L), player.stateFlow.value)
        assertEquals(startsBefore + 1, inner.started, "control: the stale completion made the player start the engine again")
        assertEquals(1.5f, inner.appliedSpeed, "the stale-completion path lost the rate")
        player.release()
    }

    /**
     * Same sentence, every other transition: at each state emission the flows that describe the same source agree with it
     * (Paused and Completed carry their position, Idle and Preparing are at 0 with no stall, Error and Completed have no stall).
     */
    @Test
    fun `every state a transition publishes finds the other flows already updated`() = lawyerTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        val problems: MutableList<String> = mutableListOf()
        var emissions = 0
        val collector: Job = backgroundScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            player.stateFlow.collect { state: PlayerState ->
                emissions++
                val position: Long = player.playbackPositionFlow.value
                val buffering: Boolean = player.isBufferingFlow.value
                when (state) {
                    is PlayerState.Idle, is PlayerState.Preparing -> {
                        if (position != 0L) problems += "$state position flow $position"
                        if (buffering) problems += "$state buffering"
                    }
                    is PlayerState.Paused -> if (position != state.currentPosition) problems += "$state position flow $position"
                    is PlayerState.Completed -> {
                        if (position != state.duration) problems += "$state position flow $position"
                        if (buffering) problems += "$state buffering"
                    }
                    is PlayerState.Error -> if (buffering) problems += "$state buffering"
                    is PlayerState.Ready, is PlayerState.Playing -> Unit
                }
            }
        }
        player.prepare(source)
        engine.setBuffering(true)
        player.play()
        engine.position = 4_000L
        player.pause()
        player.seekTo(2_000L)
        player.seekForward(1_000L)
        player.play()
        engine.position = 10_000L
        engine.listener!!.onCompleted()
        player.seekTo(500L)
        player.replay()
        player.stop()
        engine.setBuffering(true)
        player.unload()
        player.prepare(source)
        engine.setBuffering(true)
        engine.listener!!.onFailed(IllegalStateException("late failure"))
        player.prepare(source)
        player.play()
        player.release()
        assertTrue(emissions >= 12, "control: only $emissions states were emitted")
        assertEquals(emptyList(), problems)
        collector.cancel()
    }

    /**
     * docs 04-api-reference, `unload()`: "Keeps the speed, volume, mute, repeat mode and the engine listener"; `release()`:
     * "detaches the engine listener".
     */
    @Test
    fun `unload keeps the engine listener and release detaches it`() = lawyerTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        val installed: PlaybackEngineListener = assertNotNull(engine.listener, "control: a listener is installed")
        player.unload()
        assertTrue(engine.listener === installed, "unload replaced or removed the listener")
        player.prepare(source)
        player.play()
        engine.position = 10_000L
        installed.onCompleted()
        assertIs<PlayerState.Completed>(player.stateFlow.value, "the listener installed before the unload no longer reaches the player")
        player.release()
        assertEquals(null, engine.listener, "release left the listener installed")
    }

    /**
     * createAudioPlayer KDoc: "A [Job] in it is ignored: the player runs under a job of its own, so that releasing it
     * never cancels a job that belongs to the caller" - and the caller's job going away does not stop the player.
     */
    @Test
    fun `a job in the player context neither ends with release nor ends the player`() = lawyerTest {
        val callerJob: Job = Job()
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler) + callerJob).also { made += it }
        player.prepare(source)
        player.play()
        callerJob.cancel()
        engine.position = 4_000L
        testScheduler.advanceTimeBy(AudioPlayerConfig.DEFAULT_POSITION_UPDATE_INTERVAL_MS + 1L)
        testScheduler.runCurrent()
        assertEquals(PlayerState.Playing(10_000L, 4_000L), player.stateFlow.value, "the caller's cancelled job stopped the poll")
        val liveJob: Job = Job()
        val other: AudioPlayer = createAudioPlayer(RecordingPlaybackEngine(), AudioPlayerConfig(), StandardTestDispatcher(testScheduler) + liveJob)
        other.release()
        assertTrue(liveJob.isActive, "release() cancelled the caller's job")
        player.release()
    }
}
