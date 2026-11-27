package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit P round 2: a collector that answers the `Error` of a load deadline (or of a failed load) with a player call, made
 * from inside the write that publishes it, while the timed-out `prepare` has not yet unwound. `AudioPlayer.prepare`: "One
 * load at a time"; `unload`: "After it: Idle"; lifecycle rule 5 for `release`; `loadTimeout` ends in `Error`
 * with an `AudioPlayerLoadTimeoutException`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudioPlayerTimeoutReentryAdvP2Test {

    private val track: AudioSource = AudioSource.Remote("https://example.test/a.mp3")
    private val retry: AudioSource = AudioSource.Remote("https://example.test/retry.mp3")

    private fun TestScope.newPlayer(engine: PlaybackEngine): AudioPlayer =
        createAudioPlayer(engine, AudioPlayerConfig(loadTimeout = 100.milliseconds, positionUpdateIntervalMs = 100L), StandardTestDispatcher(testScheduler))

    private fun TestScope.onError(player: AudioPlayer, react: (PlayerState.Error) -> Unit) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            player.stateFlow.collect { state: PlayerState -> if (state is PlayerState.Error) react(state) }
        }
    }

    @Test
    fun `an unload from the collector of a timeout leaves Idle and a working player`() = runTest {
        val engine = RecordingPlaybackEngine(duration = 10_000L).apply { loadDelayMs = 500L; unwindDelayMs = 20L }
        val player: AudioPlayer = newPlayer(engine)
        var fired = 0
        try {
            onError(player) { error: PlayerState.Error ->
                if (error.cause is AudioPlayerLoadTimeoutException) { fired++; player.unload() }
            }
            val call = launch { player.prepare(track) }
            advanceTimeBy(150L)
            runCurrent()
            call.join()
            assertEquals(1, fired, "control: the collector saw the timeout")
            assertEquals(PlayerState.Idle, player.stateFlow.value, "unload ends in Idle")
            assertEquals(0, engine.activeLoads, "no load is left running")
            assertEquals(0, engine.releasesDuringLoad, "the engine was never freed under a load")
            engine.loadDelayMs = 0L
            player.prepare(retry)
            assertIs<PlayerState.Ready>(player.stateFlow.value, "the player still loads after the reset")
        } finally {
            player.release()
        }
    }

    @Test
    fun `a retry from the collector of a timeout is the only load and ends Ready`() = runTest {
        val engine = RecordingPlaybackEngine(duration = 10_000L).apply { loadDelayMs = 500L; unwindDelayMs = 20L }
        val player: AudioPlayer = newPlayer(engine)
        var fired = 0
        try {
            onError(player) { error: PlayerState.Error ->
                if (error.cause is AudioPlayerLoadTimeoutException && fired == 0) {
                    fired++
                    engine.loadDelayMs = 0L
                    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { player.prepare(retry) }
                }
            }
            val call = launch { player.prepare(track) }
            advanceTimeBy(150L)
            runCurrent()
            call.join()
            runCurrent()
            assertEquals(1, fired, "control: the collector retried once")
            assertIs<PlayerState.Ready>(player.stateFlow.value, "the retry's source is loaded")
            assertEquals(listOf(track, retry), engine.loadedSources, "exactly the two loads were made")
            assertTrue(engine.maxConcurrentLoads <= 1, "one load at a time")
            assertEquals(0, engine.releasesDuringLoad, "the engine was never freed under a load")
        } finally {
            player.release()
        }
    }

    @Test
    fun `a release from the collector of a timeout leaves a released Idle player`() = runTest {
        val engine = RecordingPlaybackEngine(duration = 10_000L).apply { loadDelayMs = 500L; unwindDelayMs = 20L }
        val player: AudioPlayer = newPlayer(engine)
        var fired = 0
        onError(player) { error: PlayerState.Error ->
            if (error.cause is AudioPlayerLoadTimeoutException) { fired++; player.release() }
        }
        val call = launch { player.prepare(track) }
        advanceTimeBy(150L)
        runCurrent()
        call.join()
        runCurrent()
        assertEquals(1, fired, "control: the collector saw the timeout")
        assertEquals(PlayerState.Idle, player.stateFlow.value, "a released player is Idle")
        assertEquals(1, engine.disposeCount, "dispose exactly once")
        assertEquals(0, engine.activeLoads, "no load is left running")
        assertEquals(0, engine.releasesDuringLoad, "the engine was never freed under a load")
        assertTrue(engine.releaseCount >= 1, "control: the source was freed")
    }

    @Test
    fun `a retry from the collector of a failed load ends Ready with one load at a time`() = runTest {
        val engine = RecordingPlaybackEngine(duration = 10_000L).apply { loadFailure = IllegalStateException("first load fails") }
        val player: AudioPlayer = newPlayer(engine)
        var fired = 0
        try {
            onError(player) { error: PlayerState.Error ->
                if (error.cause is IllegalStateException && fired == 0) {
                    fired++
                    engine.loadFailure = null
                    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { player.prepare(retry) }
                }
            }
            player.prepare(track)
            runCurrent()
            assertEquals(1, fired, "control: the collector retried")
            assertIs<PlayerState.Ready>(player.stateFlow.value)
            assertTrue(engine.maxConcurrentLoads <= 1, "one load at a time")
            assertEquals(0, engine.releasesDuringLoad, "the engine was never freed under a load")
        } finally {
            player.release()
        }
    }
}
