package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 7: the restart of a source under `RepeatMode.One` and an engine that calls the player from inside the
 * restart's rewind. EngineAudioPlayer KDoc: "after each engine call [interrupted] tells whether such a call changed the
 * player; the transition then stops, leaving behind only what the new state owes (settleInterruptedPlay,
 * resumeAfterInterruptedEnd)". A player left `Playing` at an end owes a started engine ([resumeAfterInterruptedEnd]:
 * "If that call left the player Playing, the engine, which stopped at its end, is started again and polled").
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerRestartSeekReentryAdvP7Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    /** A platform that stops at its end; [duringSeek] / [duringStart] run once from inside the matching call. */
    private class EndStoppingEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var running: Boolean = false
        var duringSeek: (() -> Unit)? = null
        var duringStart: (() -> Unit)? = null

        override fun start() {
            running = true
            inner.start()
            val action: (() -> Unit)? = duringStart
            duringStart = null
            action?.invoke()
        }

        override fun pause() {
            running = false
            inner.pause()
        }

        override fun seekTo(positionMs: Long) {
            inner.seekTo(positionMs)
            val action: (() -> Unit)? = duringSeek
            duringSeek = null
            action?.invoke()
        }

        fun reachEnd() {
            running = false
            inner.position = inner.duration
            inner.listener!!.onCompleted()
        }
    }

    private fun scenario(block: suspend TestScope.(AudioPlayer, EndStoppingEngine) -> Unit) = runTest(timeout = 60.seconds) {
        val engine = EndStoppingEngine(RecordingPlaybackEngine())
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
        try {
            player.prepare(source)
            player.play()
            // The platform posted the end just as the mode changed to One.
            player.setRepeatMode(RepeatMode.One)
            block(player, engine)
        } finally {
            player.release()
        }
    }

    @Test
    fun `control - a seek made from inside the restart start leaves Playing over a started engine`() = scenario { player, engine ->
        var made: Int = 0
        engine.duringStart = { made++; player.seekTo(2_000L) }
        engine.reachEnd()
        runCurrent()
        assertEquals(1, made, "control")
        assertIs<PlayerState.Playing>(player.stateFlow.value)
        assertEquals(true, engine.running)
    }

    @Test
    fun `a seek made from inside the restart rewind does not leave Playing over a stopped engine`() = scenario { player, engine ->
        var made: Int = 0
        engine.duringSeek = { made++; player.seekTo(2_000L) }
        engine.reachEnd()
        runCurrent()
        assertEquals(1, made, "control: the engine called back from inside the restart rewind")
        assertIs<PlayerState.Playing>(player.stateFlow.value)
        assertEquals(true, engine.running, "state is " + player.stateFlow.value + " but the engine that stopped at its end was never started")
    }
}
