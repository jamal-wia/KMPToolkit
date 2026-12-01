package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 2 fixer, own tests for the two invariants behind P2-REFUSED and P2-ENGINE-REENTRY. `PlaybackEngine`
 * ("Contract for implementors"): "If a method throws anyway, the player settles instead of wedging". `AudioPlayer`
 * threading: "none of them can overwrite a state another one just wrote". An engine that calls the player back from inside
 * its own call is answered like a collector that calls back (PLAN 10.6): the call is never undone, and what the
 * interrupted transition already did to the engine is not left contradicting the state the call left.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerRefusedAndReentryAdjacentAdvP2FixTest {

    private val track: AudioSource = AudioSource.Remote("https://example.test/a.mp3")

    private class Hostile(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        var running: Boolean = false
        var refuseSpeedOnce: Boolean = false
        var afterStart: (() -> Unit)? = null
        var afterLooping: (() -> Unit)? = null
        var afterRelease: (() -> Unit)? = null
        var calls: Int = 0

        override fun start() {
            running = true
            inner.start()
            afterStart?.let { hook -> afterStart = null; calls++; hook() }
        }

        override fun pause() { running = false; inner.pause() }

        override fun setSpeed(speed: Float) {
            if (refuseSpeedOnce) {
                refuseSpeedOnce = false
                throw IllegalStateException("refused setSpeed")
            }
            inner.setSpeed(speed)
        }

        override fun setLooping(looping: Boolean) {
            inner.setLooping(looping)
            afterLooping?.let { hook -> afterLooping = null; calls++; hook() }
        }

        override fun release() {
            running = false
            inner.release()
            afterRelease?.let { hook -> afterRelease = null; calls++; hook() }
        }
    }

    private fun TestScope.newPlayer(engine: PlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = Duration.INFINITE, positionUpdateIntervalMs = 100L), StandardTestDispatcher(testScheduler))

    @Test
    fun `a rate the engine refuses inside the rewinding play of a completed source settles on Error`() = runTest {
        val engine = Hostile(RecordingPlaybackEngine(duration = 10_000L))
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.prepare(track)
            player.play()
            engine.inner.position = 10_000L
            engine.inner.listener?.onCompleted()
            runCurrent()
            assertIs<PlayerState.Completed>(player.stateFlow.value, "control: the end was reported")
            engine.refuseSpeedOnce = true
            assertFailsWith<IllegalStateException> { player.play() }
            runCurrent()
            assertIs<PlayerState.Error>(player.stateFlow.value, "the engine was started and refused the rate: the player says so")
            // Control: Error stops the poll, so a moving playhead is not read any more.
            val reads: Int = engine.inner.positionReads
            advanceTimeBy(500L)
            runCurrent()
            assertEquals(reads, engine.inner.positionReads, "an Error player does not poll")
        } finally {
            player.release()
        }
    }

    @Test
    fun `a seek the engine makes inside the start of play leaves a polled player at the engine rate`() = runTest {
        val engine = Hostile(RecordingPlaybackEngine(duration = 10_000L))
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.prepare(track)
            player.setPlaybackSpeed(2f)
            engine.afterStart = { player.seekTo(3_000L) }
            player.play()
            runCurrent()
            assertEquals(1, engine.calls, "control: the engine re-entered")
            val state: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Playing>(state)
            assertEquals(3_000L, state.currentPosition, "the engine's seek stands")
            assertEquals(2f, engine.inner.appliedSpeed, "the rate of the interrupted play still reached the engine")
            engine.inner.position = 4_000L
            advanceTimeBy(250L)
            runCurrent()
            assertEquals(4_000L, player.playbackPositionFlow.value, "Playing is polled")
        } finally {
            player.release()
        }
    }

    @Test
    fun `a mute the engine makes inside the settings push of a new load reaches the engine`() = runTest {
        val engine = Hostile(RecordingPlaybackEngine(duration = 10_000L))
        val player: AudioPlayer = newPlayer(engine)
        try {
            engine.afterLooping = { player.setMuted(true) }
            player.prepare(track)
            runCurrent()
            assertEquals(1, engine.calls, "control: the engine re-entered")
            assertIs<PlayerState.Ready>(player.stateFlow.value)
            assertEquals(true, player.isMutedFlow.value)
            assertEquals(0f, engine.inner.appliedVolume, "the mute made during the push is not lost")
        } finally {
            player.release()
        }
    }

    @Test
    fun `a play the engine makes inside the release of the dropped source does not start the new load`() = runTest {
        val engine = Hostile(RecordingPlaybackEngine(duration = 10_000L))
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.prepare(track)
            engine.afterRelease = { player.play() }
            player.prepare(AudioSource.Remote("https://example.test/b.mp3"))
            runCurrent()
            assertEquals(1, engine.calls, "control: the engine re-entered")
            assertIs<PlayerState.Ready>(player.stateFlow.value, "the play found a player that was preparing, not one playing the old source")
            assertEquals(false, engine.running, "no engine was started under Ready")
        } finally {
            player.release()
        }
    }
}
