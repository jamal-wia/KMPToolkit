package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 7: a prepare whose caller is already cancelled drops a playable source; the engine calls the player from
 * inside that `release()`. EngineAudioPlayer KDoc: "An engine that calls the player from inside one of its own calls is
 * answered the same way" as a collector, and "[unload], [release] and a cancelled [prepare] are the exceptions: the reset
 * is their point". docs 03: "polling stops entirely whenever the state is not `Playing`".
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerCancelledPrepareReentryAdvP7Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    private class ReentrantReleaseEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var inRelease: (() -> Unit)? = null
        var startsInsideRelease: Int = 0
        private var releasing: Boolean = false

        override fun start() {
            if (releasing) startsInsideRelease++
            inner.start()
        }

        override fun release() {
            val action: (() -> Unit)? = inRelease
            inRelease = null
            releasing = true
            try {
                action?.invoke()
                inner.release()
            } finally {
                releasing = false
            }
        }
    }

    private var armed: () -> Int = { 0 }

    private fun cancelledPrepare(drop: suspend TestScope.(AudioPlayer, ReentrantReleaseEngine) -> Unit) = runTest(timeout = 60.seconds) {
        val engine = ReentrantReleaseEngine(RecordingPlaybackEngine())
        val timers = CountingDispatcherAdvP4(StandardTestDispatcher(testScheduler))
        armed = { timers.armed.value }
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), timers)
        try {
            player.prepare(source)
            player.play()
            player.pause()
            drop(player, engine)
        } finally {
            player.release()
        }
    }

    @Test
    fun `control - a play from inside the release of an unload does not start the dropped source`() = cancelledPrepare { player, engine ->
        engine.inRelease = { player.play() }
        player.unload()
        runCurrent()
        assertEquals(PlayerState.Idle, player.stateFlow.value)
        assertEquals(0, engine.startsInsideRelease)
    }

    @Test
    fun `a play from inside the release of a cancelled prepare does not start the dropped source or leave a poll`() =
        cancelledPrepare { player, engine ->
            var releases: Int = 0
            engine.inRelease = { releases++; player.play() }
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                coroutineContext.cancel()
                player.prepare(source)
            }
            job.join()
            runCurrent()
            assertEquals(1, releases, "control: the cancelled prepare released the source")
            assertEquals(PlayerState.Idle, player.stateFlow.value)
            val before: Int = armed()
            advanceTimeBy(5_000L)
            runCurrent()
            val problems: MutableList<String> = mutableListOf()
            if (engine.startsInsideRelease != 0) problems += "the dropped source was started from inside its own release"
            if (armed() != before) problems += "the position poll keeps ticking in Idle (armed $before -> ${armed()})"
            assertEquals(emptyList(), problems)
        }
}
