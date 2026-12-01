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
class AudioPlayerRestartRateSuspectAdvP5Test{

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

    /** An engine whose `start()` puts the rate back to normal, as `AVPlayer.play()` does (the player re-asserts it after every start). */
    private class RateResettingEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        override fun start() {
            inner.start()
            inner.appliedSpeed = 1.0f
        }
    }

    /**
     * AudioPlayer.setPlaybackSpeed: "Takes effect immediately while playing"; `playbackSpeedFlow`: "The playback rate in
     * effect". The player's own play, stale-completion and resume paths each follow `start()` with `setSpeed(...)` ("the
     * same pair [playLocked] makes"). The restart under `RepeatMode.One` of a completion the platform posted just as the
     * mode changed (docs 03-guide, Repeat: "a source that was playing starts over from 0") calls `start()` and not the
     * rate: an engine that resets the rate on start then plays the restarted source at 1x while the flow says 2x.
     */
    @Test
    fun `a restart under repeat One keeps the chosen rate on an engine that resets it at start`() = lawyerTest {
        val inner = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(RateResettingEngine(inner))
        player.prepare(source)
        player.setPlaybackSpeed(2f)
        player.play()
        assertEquals(2f, inner.appliedSpeed, "control: play() re-asserts the rate after the engine's start reset it")
        player.setRepeatMode(RepeatMode.One)
        inner.position = 9_990L

        inner.listener!!.onCompleted()

        assertEquals(PlayerState.Playing(10_000L, 0L), player.stateFlow.value, "the player did not restart")
        assertEquals(0L, inner.position, "the engine was not rewound")
        assertEquals(2f, player.playbackSpeedFlow.value)
        assertEquals(2f, inner.appliedSpeed, "the restarted source plays at the engine's reset rate, not the rate in effect")
        player.release()
    }

}
