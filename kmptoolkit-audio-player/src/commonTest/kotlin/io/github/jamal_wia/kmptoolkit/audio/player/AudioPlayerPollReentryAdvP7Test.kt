package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 7: an engine that calls the player from inside the poll tick's position read. EngineAudioPlayer KDoc: "The
 * check follows every engine call that a re-entrant call could have preceded (the length read before a position read, the
 * start before the rate push, the poll tick's reads)" and "the transition then stops". AudioPlayer.playbackPositionFlow:
 * "it is `0` in [PlayerState.Idle] and after [prepare], [stop], [unload] and [release]".
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerPollReentryAdvP7Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    private class ReadingEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var duringPosition: (() -> Unit)? = null
        var calls: Int = 0

        override fun positionMs(): Long {
            val read: Long = inner.positionMs()
            val action: (() -> Unit)? = duringPosition
            duringPosition = null
            if (action != null) {
                calls++
                action()
            }
            return read
        }
    }

    private fun tick(action: (AudioPlayer) -> Unit, expected: PlayerState) = runTest(timeout = 60.seconds) {
        val engine = ReadingEngine(RecordingPlaybackEngine())
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
        try {
            player.prepare(source)
            player.play()
            engine.inner.position = 4_000L
            engine.duringPosition = { action(player) }
            advanceTimeBy(AudioPlayerConfig.DEFAULT_POSITION_UPDATE_INTERVAL_MS + 1L)
            runCurrent()
            assertEquals(1, engine.calls, "control: the tick read the position and the engine called back")
            assertEquals(expected, player.stateFlow.value)
            assertEquals(0L, player.playbackPositionFlow.value, "the tick published a position of the playhead the call left behind")
        } finally {
            player.release()
        }
    }

    @Test
    fun `an unload from inside the tick position read leaves the playhead at zero`() =
        tick({ it.unload() }, PlayerState.Idle)

    @Test
    fun `a stop from inside the tick position read leaves the playhead at zero`() =
        tick({ it.stop() }, PlayerState.Ready(10_000L))

    @Test
    fun `a release from inside the tick position read leaves the playhead at zero`() =
        tick({ it.release() }, PlayerState.Idle)
}
