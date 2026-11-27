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
class AudioPlayerUnknownEndSuspectAdvP5Test{

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    private val made: MutableList<AudioPlayer> = mutableListOf()

    private fun suspectTest(block: suspend TestScope.() -> Unit) = runTest {
        try {
            block()
        } finally {
            made.forEach { it.release() }
            made.clear()
        }
    }

    /** A real end the player does not know: `durationMs()` is 0, and a seek past the end lands on it and reports it. */
    private class ClampingEngine(val inner: RecordingPlaybackEngine, val realEnd: Long) : PlaybackEngine by inner {
        override fun seekTo(positionMs: Long) {
            val lands: Boolean = positionMs >= realEnd
            inner.seekTo(minOf(positionMs, realEnd))
            // PlaybackEngine: "Do not report it synchronously from inside seekTo unless the seek lands on the end."
            if (lands) inner.listener?.onCompleted()
        }
    }

    /**
     * PlaybackEngine KDoc: "A completion describes the playhead when it was reported. Do not report it synchronously from
     * inside [seekTo] unless the seek lands on the end" and "While it is unknown, a relative skip can pass the real end,
     * and the engine clamps or ignores it". The player drops a completion reported inside a seek that moves the playhead
     * off the end (CHANGELOG 7.0.0); with a known length it keeps one whose seek lands on the end. With an unknown length
     * ([PlayerState] doc: "A source of unknown length that plays to its end completes") a relative skip past the real end
     * lands on the end too, and its completion is dropped as stale: the player stays Playing, starts the engine again at
     * its end, and never completes.
     */
    @Test
    fun `a relative skip past the real end of a source of unknown length still completes`() = suspectTest {
        val inner = RecordingPlaybackEngine(duration = 0L)
        val player: AudioPlayer = createAudioPlayer(ClampingEngine(inner, realEnd = 10_000L), AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
        made += player
        player.prepare(source)
        player.play()
        inner.position = 9_000L
        val startsBefore: Int = inner.started

        player.seekForward(5_000L)
        runCurrent()

        assertEquals(10_000L, inner.position, "control: the engine clamped the seek to its real end")
        assertEquals(PlayerState.Completed(10_000L), player.stateFlow.value, "the completion at the real end was dropped as stale")
        assertEquals(startsBefore, inner.started, "the player started the engine again at its end")
    }

    /** Control for the test above: the same engine with a known length completes (the seek is clamped onto the end). */
    @Test
    fun `control - the same skip on a source of known length completes`() = suspectTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val player: AudioPlayer = createAudioPlayer(ClampingEngine(inner, realEnd = 10_000L), AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
        made += player
        player.prepare(source)
        player.play()
        inner.position = 9_000L
        player.seekForward(5_000L)
        runCurrent()
        assertEquals(PlayerState.Completed(10_000L), player.stateFlow.value)
    }

}
