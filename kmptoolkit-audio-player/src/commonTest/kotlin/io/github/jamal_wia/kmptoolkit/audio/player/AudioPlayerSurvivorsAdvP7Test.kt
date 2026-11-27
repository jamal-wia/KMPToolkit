package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel

/**
 * Unit P round 7: behaviour of the restart, poll and cancel paths. EngineAudioPlayer KDoc: "the transition stops at the
 * first write inside which the call changed the player, so the call is never undone" and "leaving behind only what the new
 * state owes" (the rate the engine plays at and the poll).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerSurvivorsAdvP7Test {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    private class HookEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var duringStart: (() -> Unit)? = null
        var calls: Int = 0
        var rate: Float = 1f

        override fun start() {
            inner.start()
            rate = 1f
            val action: (() -> Unit)? = duringStart
            duringStart = null
            if (action != null) {
                calls++
                action()
            }
        }

        override fun setSpeed(speed: Float) {
            rate = speed
            inner.setSpeed(speed)
        }
    }

    private fun scenario(block: suspend TestScope.(AudioPlayer, HookEngine) -> Unit) = runTest(timeout = 60.seconds) {
        val engine = HookEngine(RecordingPlaybackEngine())
        val player: AudioPlayer = createAudioPlayer(engine, AudioPlayerConfig(), StandardTestDispatcher(testScheduler))
        try {
            player.prepare(source)
            block(player, engine)
        } finally {
            player.release()
        }
    }

    @Test
    fun `a seek made by a position collector during a tick stands even when it restores the previous state`() = scenario { player, engine ->
        player.play()
        var seeks = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            player.playbackPositionFlow.collect { position: Long ->
                if (position == 4_000L && seeks == 0) {
                    seeks++
                    player.seekTo(0L)
                }
            }
        }
        engine.inner.position = 4_000L
        advanceTimeBy(AudioPlayerConfig.DEFAULT_POSITION_UPDATE_INTERVAL_MS + 1L)
        runCurrent()
        assertEquals(1, seeks, "control: the collector sought during the tick")
        assertEquals(PlayerState.Playing(10_000L, 0L), player.stateFlow.value, "the tick overwrote the collector's seek")
        assertEquals(0L, player.playbackPositionFlow.value)
    }

    @Test
    fun `a seek made inside the start of a restart keeps the chosen rate`() = scenario { player, engine ->
        player.setPlaybackSpeed(2f)
        player.play()
        player.setRepeatMode(RepeatMode.One)
        engine.duringStart = { player.seekTo(2_000L) }
        engine.inner.listener!!.onCompleted()
        runCurrent()
        assertEquals(1, engine.calls, "control")
        assertEquals(2f, engine.rate, "the engine plays at its reset rate")
    }

    @Test
    fun `a cancelled prepare hands the engine release failure to its caller as suppressed`() = scenario { player, engine ->
        val failure = IllegalStateException("cannot free")
        engine.inner.releaseFailure = failure
        var caught: Throwable? = null
        val caller: Job = launch(start = CoroutineStart.UNDISPATCHED) {
            coroutineContext.cancel()
            try {
                player.prepare(source)
            } catch (cancellation: CancellationException) {
                caught = cancellation
                throw cancellation
            }
        }
        caller.join()
        engine.inner.releaseFailure = null
        assertTrue(caught != null, "control: the prepare threw its cancellation")
        assertTrue(failure in caught!!.suppressedExceptions, "suppressed: " + caught!!.suppressedExceptions)
    }
}
