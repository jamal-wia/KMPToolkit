package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest

/**
 * With no length known, an end reported during a seek is kept only for a skip that does not move the playhead back: a
 * seek that moves it back supersedes any end reported meanwhile.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerForeignEndAdjacentAdvP7FixTest {

    private class EndingEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var endDuringSeek: PlaybackEngineListener? = null
        private var sink: PlaybackEngineListener? = null

        override fun setListener(listener: PlaybackEngineListener?) {
            sink = listener
            inner.setListener(listener)
        }

        fun arm() {
            endDuringSeek = sink
        }

        override fun seekTo(positionMs: Long) {
            inner.seekTo(positionMs)
            val listener: PlaybackEngineListener? = endDuringSeek
            endDuringSeek = null
            listener?.onCompleted()
        }
    }

    private fun skipAtTheEnd(action: (AudioPlayer) -> Unit, expected: PlayerState) = runTest(timeout = 60.seconds) {
        val engine = EndingEngine(RecordingPlaybackEngine().apply { duration = 0L })
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
        try {
            player.prepare(AudioSource.Remote("https://example.test/stream.mp3"))
            player.play()
            engine.inner.position = 9_000L
            engine.arm()
            action(player)
            assertEquals(null, engine.endDuringSeek, "control: the end was reported during the seek")
            assertEquals(expected, player.stateFlow.value)
        } finally {
            player.release()
        }
    }

    @Test
    fun `a backward skip of zero at the real end keeps the end reported during it`() =
        skipAtTheEnd({ it.seekBackward(0L) }, PlayerState.Completed(9_000L))

    @Test
    fun `a forward skip of a negative amount drops the end reported during it`() =
        skipAtTheEnd({ it.seekForward(-100L) }, PlayerState.Playing(duration = 0L, currentPosition = 8_900L))
}
