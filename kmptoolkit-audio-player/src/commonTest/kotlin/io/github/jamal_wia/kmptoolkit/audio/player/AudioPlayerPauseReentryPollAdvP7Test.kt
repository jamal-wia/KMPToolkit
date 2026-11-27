package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 7: an engine that starts the player again from inside its own `pause()`. EngineAudioPlayer KDoc: "An engine
 * that calls the player from inside one of its own calls is answered the same way" and "the transition then stops, leaving
 * behind only what the new state owes"; "[settleInterruptedPlay] ... the rate the engine plays at and the poll" is what
 * makes `Playing` true. docs 03: polling runs while the state is `Playing`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerPauseReentryPollAdvP7Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    private class ReentrantPauseEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var duringPause: (() -> Unit)? = null
        var running: Boolean = false
        var calls: Int = 0

        override fun start() {
            running = true
            inner.start()
        }

        override fun pause() {
            running = false
            inner.pause()
            val action: (() -> Unit)? = duringPause
            duringPause = null
            if (action != null) {
                calls++
                action()
            }
        }
    }

    private fun scenario(drive: (AudioPlayer, ReentrantPauseEngine) -> Unit) = runTest(timeout = 60.seconds) {
        val engine = ReentrantPauseEngine(RecordingPlaybackEngine())
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
        try {
            player.prepare(source)
            player.play()
            drive(player, engine)
            assertEquals(1, engine.calls, "control: the engine called back from inside pause")
            assertIs<PlayerState.Playing>(player.stateFlow.value)
            assertEquals(true, engine.running, "control: the nested call started the engine")
            engine.inner.position = 5_000L
            advanceTimeBy(AudioPlayerConfig.DEFAULT_POSITION_UPDATE_INTERVAL_MS * 3)
            runCurrent()
            assertEquals(5_000L, player.playbackPositionFlow.value, "Playing with no poll: the position is frozen")
        } finally {
            player.release()
        }
    }

    @Test
    fun `control - a play without re-entry polls`() = runTest(timeout = 60.seconds) {
        val engine = ReentrantPauseEngine(RecordingPlaybackEngine())
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
        try {
            player.prepare(source)
            player.play()
            engine.inner.position = 5_000L
            advanceTimeBy(AudioPlayerConfig.DEFAULT_POSITION_UPDATE_INTERVAL_MS * 3)
            runCurrent()
            assertEquals(5_000L, player.playbackPositionFlow.value)
        } finally {
            player.release()
        }
    }

    @Test
    fun `a play from inside the pause of pause keeps the poll`() = scenario { player, engine ->
        engine.duringPause = { player.play() }
        player.pause()
    }

    @Test
    fun `a replay from inside the pause of stop keeps the poll`() = scenario { player, engine ->
        engine.duringPause = { player.replay() }
        player.stop()
    }
}
