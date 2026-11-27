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

/**
 * Adjacent cases of the round 5 fixes: the invariants behind the breaker's tests (a restart ends with the start-and-rate
 * pair, a poll tick publishes the position before the state, a skip past the unknown real end completes, a prepare cancelled
 * before it began leaves a clean Idle), checked on neighbouring paths.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerRound5FixAdvP5Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    private val made: MutableList<AudioPlayer> = mutableListOf()

    private fun fixTest(block: suspend TestScope.() -> Unit) = runTest {
        try {
            block()
        } finally {
            made.forEach { it.release() }
            made.clear()
        }
    }

    private fun TestScope.newPlayer(engine: PlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler)).also { made += it }

    /** An engine whose `start()` puts the rate back to normal, as `AVPlayer.play()` does. */
    private class RateResettingEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        override fun start() {
            inner.start()
            inner.appliedSpeed = 1.0f
        }
    }

    /** The restart of a repeat-One loop keeps polling: the position flow follows the restarted source. */
    @Test
    fun `a restart under repeat One keeps the poll running and the rate on a resetting engine`() = fixTest {
        val inner = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(RateResettingEngine(inner))
        player.prepare(source)
        player.setPlaybackSpeed(1.5f)
        player.play()
        player.setRepeatMode(RepeatMode.One)
        inner.position = 9_990L
        inner.listener!!.onCompleted()
        inner.position = 300L

        advanceTimeBy(AudioPlayerConfig.DEFAULT_POSITION_UPDATE_INTERVAL_MS + 1L)
        runCurrent()

        assertEquals(PlayerState.Playing(10_000L, 300L), player.stateFlow.value)
        assertEquals(300L, player.playbackPositionFlow.value)
        assertEquals(1.5f, inner.appliedSpeed)
    }

    /** A collector of the position that pauses the player from inside a tick's write is never undone by the tick. */
    @Test
    fun `a pause made by a position collector inside a poll tick stands`() = fixTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.play()
        val collector: Job = backgroundScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            player.playbackPositionFlow.collect { position: Long -> if (position >= 2_000L) player.pause() }
        }
        engine.position = 2_000L
        advanceTimeBy(AudioPlayerConfig.DEFAULT_POSITION_UPDATE_INTERVAL_MS + 1L)
        runCurrent()

        val state: PlayerState = player.stateFlow.value
        assertTrue(state is PlayerState.Paused, "the collector's pause was undone: $state")
        assertEquals(2_000L, (state as PlayerState.Paused).currentPosition)
        assertEquals(2_000L, player.playbackPositionFlow.value)
        collector.cancel()
    }

    /** An engine that clamps a seek onto the real end of a source whose length is unknown, and reports it. */
    private class ClampingEngine(val inner: RecordingPlaybackEngine, val realEnd: Long) : PlaybackEngine by inner {
        override fun seekTo(positionMs: Long) {
            val lands: Boolean = positionMs >= realEnd
            inner.seekTo(minOf(positionMs, realEnd))
            if (lands) inner.listener?.onCompleted()
        }
    }

    /** A skip that stays inside an unknown-length source is not an end: the source goes on playing. */
    @Test
    fun `a skip inside a source of unknown length does not complete`() = fixTest {
        val inner = RecordingPlaybackEngine(duration = 0L)
        val player: AudioPlayer = newPlayer(ClampingEngine(inner, realEnd = 10_000L))
        player.prepare(source)
        player.play()
        inner.position = 2_000L

        player.seekForward(3_000L)
        runCurrent()

        assertEquals(5_000L, inner.position)
        assertTrue(player.stateFlow.value is PlayerState.Playing, "was ${player.stateFlow.value}")
    }

    /** The same end by a backward skip on a known length still leaves the stale completion dropped (the fix is for no length only). */
    @Test
    fun `a seek back from the end of a known length keeps the player playing`() = fixTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val player: AudioPlayer = newPlayer(ClampingEngine(inner, realEnd = 10_000L))
        player.prepare(source)
        player.play()
        inner.position = 9_990L

        player.seekBackward(5_000L)
        runCurrent()

        assertEquals(4_990L, inner.position)
        assertTrue(player.stateFlow.value is PlayerState.Playing, "was ${player.stateFlow.value}")
    }

    /** The cancelled-before-start prepare over a paused source: Idle at 0, nothing polled, and the next prepare works. */
    @Test
    fun `a prepare cancelled before it starts over a paused source leaves Idle at zero and the player usable`() = fixTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.play()
        engine.position = 3_000L
        player.pause()
        assertEquals(3_000L, player.playbackPositionFlow.value, "control: paused at 3000")

        val caller = launch(start = CoroutineStart.ATOMIC) { player.prepare(source) }
        caller.cancelAndJoin()
        runCurrent()

        assertEquals(PlayerState.Idle, player.stateFlow.value)
        assertEquals(0L, player.playbackPositionFlow.value)
        player.prepare(source)
        assertTrue(player.stateFlow.value is PlayerState.Ready, "was ${player.stateFlow.value}")
    }
}
