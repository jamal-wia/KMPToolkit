package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerPollOrderSuspectAdvP5Test{

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    private val made: MutableList<AudioPlayer> = mutableListOf()

    private fun TestScope.newPlayer(engine: PlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler)).also { made += it }

    private fun lawyerTest(block: suspend TestScope.() -> Unit) = runTest {
        try {
            block()
        } finally {
            made.forEach { it.release() }
            made.clear()
        }
    }

    /**
     * `EngineAudioPlayer` KDoc, "A collector that calls back" and the class rule: "Every transition therefore does its
     * engine calls first, then publishes its flows and writes [stateFlow] last". A poll tick is listed there as a
     * transition. An inline collector of `stateFlow` that reads `playbackPositionFlow` at the moment a `Playing` state
     * arrives must see the position the state carries.
     */
    @Test
    fun `a poll tick publishes the position before the state that carries it`() = lawyerTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        val seen: MutableList<Triple<Long, Long, Boolean>> = mutableListOf()
        val collector: Job = backgroundScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            player.stateFlow.collect { state: PlayerState ->
                if (state is PlayerState.Playing) seen += Triple(state.currentPosition, player.playbackPositionFlow.value, true)
            }
        }
        player.prepare(source)
        player.play()
        for (step in 1..5) {
            engine.position = step * 1_000L
            testScheduler.advanceTimeBy(AudioPlayerConfig.DEFAULT_POSITION_UPDATE_INTERVAL_MS)
            testScheduler.runCurrent()
        }
        assertTrue(seen.size >= 4, "control: ticks produced Playing states, saw $seen")
        val disagreements: List<Triple<Long, Long, Boolean>> = seen.filter { it.first != it.second }
        assertEquals(emptyList(), disagreements, "state carried position first, the position flow still held the previous tick: $seen")
        collector.cancel()
        player.release()
    }


    /** An engine that lands a seek on a whole second, as a platform that seeks to a sync frame does. */
    private class SnappingEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        override fun seekTo(positionMs: Long) {
            inner.seekTo(positionMs - positionMs % 1_000L)
        }
    }

    /**
     * Same sentence as above, for `play()`: it reads the playhead from the engine after the start and publishes it in the
     * state, but writes `playbackPositionFlow` only for a rewind. After a seek the engine landed elsewhere than requested
     * (the player published the requested target in both), so the state a play publishes and the position flow disagree
     * until the first poll tick.
     */
    @Test
    fun `a play publishes the position it read in both flows`() = lawyerTest {
        val inner = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(SnappingEngine(inner))
        player.prepare(source)
        player.seekTo(4_500L)
        assertEquals(4_000L, inner.position, "control: the engine landed the seek on 4000")

        player.play()

        val state: PlayerState = player.stateFlow.value
        assertTrue(state is PlayerState.Playing, "control: playing, was $state")
        assertEquals((state as PlayerState.Playing).currentPosition, player.playbackPositionFlow.value, "state $state, position flow ${player.playbackPositionFlow.value}")
    }
}
