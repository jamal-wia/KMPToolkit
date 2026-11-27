package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 6 (hostile engine): reports an engine may legally make from inside its own calls.
 *
 * Sentences: `PlaybackEngine` "The listener may be called from any thread, including from inside one of these calls";
 * "A completion describes the playhead when it was reported. Do not report it synchronously from inside seekTo unless the
 * seek lands on the end"; `AudioPlayer.isBufferingFlow` "reset to false on Completed"; `PlaybackEngineListener`
 * "Its methods must return without waiting for another thread"; lifecycle rule 6 "Late callbacks ... are dropped".
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerEngineReportsAdvP6Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    /** A playhead that is at its end the moment `start()` is called: the platform reports the stall and the end from inside it. */
    private class EndOnStartEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var reportOnStart: Boolean = false
        var reported: Int = 0

        override fun start() {
            inner.start()
            if (reportOnStart) {
                reportOnStart = false
                reported++
                inner.position = inner.duration
                inner.listener!!.onBufferingChanged(true)
                inner.listener!!.onCompleted()
            }
        }
    }

    private fun TestScope.newPlayer(engine: PlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))

    @Test
    fun `an end reported from inside start completes the player and clears the stall`() = runTest(timeout = 20.seconds) {
        val inner = RecordingPlaybackEngine()
        val engine = EndOnStartEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.prepare(source)
            player.seekTo(9_990L)
            engine.reportOnStart = true

            player.play()
            runCurrent()

            assertEquals(1, engine.reported, "control: the engine reported from inside start")
            assertEquals(PlayerState.Completed(10_000L), player.stateFlow.value)
            assertEquals(10_000L, player.playbackPositionFlow.value)
            assertFalse(player.isBufferingFlow.value, "Completed is never buffering")
            val reads: Int = inner.positionReads
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(reads, inner.positionReads, "the poll stopped with the completion")
            // Control: the same player plays again from the start afterwards.
            player.play()
            runCurrent()
            assertEquals(PlayerState.Playing(10_000L, 0L).let { it::class }, player.stateFlow.value::class)
        } finally {
            player.release()
            runCurrent()
        }
    }

    /** Reports from inside the call that installs it, before the player has a source. */
    private class ChattyInstallEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        override fun setListener(listener: PlaybackEngineListener?) {
            inner.setListener(listener)
            listener?.onBufferingChanged(true)
            listener?.onFailed(IllegalStateException("noise before any source"))
            listener?.onCompleted()
        }
    }

    @Test
    fun `reports made while the listener is being installed change nothing`() = runTest(timeout = 20.seconds) {
        val inner = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(ChattyInstallEngine(inner))
        try {
            assertEquals(PlayerState.Idle, player.stateFlow.value)
            assertFalse(player.isBufferingFlow.value, "a stall of nothing is not published")
            player.prepare(source)
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value, "the noise did not leak into the first source")
            assertFalse(player.isBufferingFlow.value)
            // Control: the same reports after the source is loaded do take effect.
            inner.setBuffering(true)
            assertTrue(player.isBufferingFlow.value, "control: a stall of the loaded source is published")
        } finally {
            player.release()
            runCurrent()
        }
    }
}
