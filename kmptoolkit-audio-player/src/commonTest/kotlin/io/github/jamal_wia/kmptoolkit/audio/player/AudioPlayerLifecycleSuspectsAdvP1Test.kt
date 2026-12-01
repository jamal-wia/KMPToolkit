package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** Unit P round 1 (catalogue): lifecycle-contract suspects found by reading the code. */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerLifecycleSuspectsAdvP1Test {

    private val track: AudioSource = AudioSource.Remote("https://example.test/a.mp3")

    private fun TestScope.newPlayer(engine: PlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = Duration.INFINITE), StandardTestDispatcher(testScheduler))

    /**
     * `AudioPlayer.prepare` KDoc: "A blank file path is refused. An AudioSource.File whose path is blank ends in
     * PlayerState.Error with an IllegalArgumentException". An engine whose `release()` throws (a case the contract handles:
     * "`release()` leaves the player Idle ... then rethrows") must not change which error the caller hears.
     */
    @Test
    fun `a blank path is refused with an IllegalArgumentException even when the engine release throws`() = runTest {
        val inner = RecordingPlaybackEngine()
        inner.releaseFailure = IllegalStateException("release failed")
        val player: AudioPlayer = newPlayer(inner)
        try {
            player.prepare(AudioSource.File("   "))
            val settled: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Error>(settled)
            assertIs<IllegalArgumentException>(settled.cause, "the blank path is the reason, not the engine's release failure: ${settled.cause}")
        } finally {
            inner.releaseFailure = null
            player.release()
        }
    }

    /**
     * `PlaybackEngine` / `AudioPlayer.unload`: "After it: PlayerState.Idle". A collector of `isBufferingFlow` that gives up on a
     * stall by unloading (the stall was reported while the source was loading, so it is published just before `Ready`) must
     * not be followed by `Ready` over an engine whose source was just freed.
     */
    @Test
    fun `an unload issued from a buffering collector as a load settles does not leave Ready over a freed engine`() = runTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val player: AudioPlayer = newPlayer(inner)
        try {
            inner.afterLoad = { inner.setBuffering(true) }
            var fired = 0
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                player.isBufferingFlow.collect { buffering: Boolean ->
                    if (buffering) {
                        fired++
                        player.unload()
                    }
                }
            }
            runCurrent()

            player.prepare(track)
            runCurrent()

            assertEquals(1, fired, "control: the collector re-entered")
            val state: PlayerState = player.stateFlow.value
            if (state is PlayerState.Ready) assertEquals(0, inner.releaseCount, "Ready, but the engine's source was freed ${inner.releaseCount} time(s)")
            assertTrue(state is PlayerState.Ready || state == PlayerState.Idle, "settled on $state")
        } finally {
            player.release()
        }
    }
    /**
     * Counts reads and throws from the [failAt]-th `positionMs` (1-based, counted from [arm]) or `durationMs` call, once: a
     * platform whose cached read fails intermittently. Everything else is the recording engine.
     */
    private class FlakyReadEngine(val inner: RecordingPlaybackEngine) : PlaybackEngine by inner {
        val cause: IllegalStateException = IllegalStateException("flaky read")
        var running: Boolean = false
        private var positionCalls = 0
        private var durationCalls = 0
        var positionFailAt: Int = 0
        var durationFailAt: Int = 0

        fun arm(positionAt: Int = 0, durationAt: Int = 0) {
            positionCalls = 0
            durationCalls = 0
            positionFailAt = positionAt
            durationFailAt = durationAt
        }

        override fun start() {
            running = true
            inner.start()
        }

        override fun pause() {
            running = false
            inner.pause()
        }

        override fun positionMs(): Long {
            positionCalls++
            if (positionCalls == positionFailAt) throw cause
            return inner.positionMs()
        }

        override fun durationMs(): Long {
            durationCalls++
            if (durationCalls == durationFailAt) throw cause
            return inner.durationMs()
        }
    }

    /**
     * `PlaybackEngine` contract: "If a method throws anyway, the player settles instead of wedging ... a throwing position or
     * completion read ends in PlayerState.Error". A `positionMs` that throws inside `pause()` (after the engine was paused and
     * the poll stopped) must not leave the player `Playing` over a paused engine with nobody polling.
     */
    @Test
    fun `a position read that throws inside pause does not leave Playing over a paused engine`() = runTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val engine = FlakyReadEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.prepare(track)
            player.play()
            engine.arm(positionAt = 1)

            runCatching { player.pause() }

            val state: PlayerState = player.stateFlow.value
            assertTrue(!engine.running, "control: the engine was paused")
            assertTrue(state !is PlayerState.Playing, "state $state while the engine is paused and the poll is stopped")
        } finally {
            engine.arm()
            player.release()
        }
    }

    /**
     * Same contract, `play()`: the engine was started and the speed pushed, then the position read for the published `Playing`
     * state throws. The player must not stay `Ready` (or `Paused`) with the engine running.
     */
    @Test
    fun `a position read that throws inside play does not leave the engine running under a stopped state`() = runTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val engine = FlakyReadEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.prepare(track)
            engine.arm(positionAt = 2) // read 1 is the end-of-source check, read 2 the published position

            runCatching { player.play() }

            val state: PlayerState = player.stateFlow.value
            assertTrue(engine.running, "control: the engine was started")
            assertTrue(state is PlayerState.Playing || state is PlayerState.Error, "state $state while the engine is running")
        } finally {
            engine.arm()
            player.release()
        }
    }

    /**
     * Same contract, `stop()`: the engine was paused and rewound, then the length read for `Ready` throws. The player must not
     * stay `Playing` with a paused engine and no poll.
     */
    @Test
    fun `a length read that throws inside stop does not leave Playing over a paused engine`() = runTest {
        val inner = RecordingPlaybackEngine(duration = 10_000L)
        val engine = FlakyReadEngine(inner)
        val player: AudioPlayer = newPlayer(engine)
        try {
            player.prepare(track)
            player.play()
            engine.arm(durationAt = 1)

            runCatching { player.stop() }

            val state: PlayerState = player.stateFlow.value
            assertTrue(!engine.running, "control: the engine was paused")
            assertTrue(state !is PlayerState.Playing, "state $state while the engine is paused and the poll is stopped")
        } finally {
            engine.arm()
            player.release()
        }
    }
}
