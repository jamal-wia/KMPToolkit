package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 7: an engine that calls the player from inside the position read a relative skip makes first.
 * EngineAudioPlayer KDoc: "An engine that calls the player from inside one of its own calls is answered the same way" as
 * a collector: "the transition stops at the first write inside which the call changed the player, so the call is never
 * undone"; "after each engine call [interrupted] tells whether such a call changed the player; the transition then stops".
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerSkipReentryAdvP7Test {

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

    private fun skip(name: String, drive: (AudioPlayer) -> Unit) = runTest(timeout = 60.seconds) {
        val engine = ReadingEngine(RecordingPlaybackEngine())
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
        try {
            player.prepare(source)
            player.play()
            player.pause()
            player.seekTo(4_000L)
            engine.duringPosition = { player.stop() }
            drive(player)
            assertEquals(1, engine.calls, "control: the engine called stop from inside the read")
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value, "$name: stop made from inside the read")
            assertEquals(0L, engine.inner.position, "$name undid the stop: the playhead moved on from 0")
            assertEquals(0L, player.playbackPositionFlow.value, "$name undid the stop")
        } finally {
            player.release()
        }
    }

    @Test
    fun `a stop from inside the read of a forward skip stands`() = skip("seekForward") { it.seekForward(3_000L) }

    @Test
    fun `a stop from inside the read of a backward skip stands`() = skip("seekBackward") { it.seekBackward(1_000L) }
}
