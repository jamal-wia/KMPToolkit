package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * PLAN 2.6 / 5.3 D5: one load deadline in the common player, [AudioPlayerConfig.loadTimeout].
 * Everything runs in virtual time; an engine whose load never finishes is a [RecordingPlaybackEngine] with
 * `loadDelayMs = Long.MAX_VALUE`.
 */
class AudioPlayerLoadTimeoutTest {

    private val source: AudioSource = AudioSource.Remote("https://example.test/never.mp3")

    private fun TestScope.newPlayer(engine: RecordingPlaybackEngine, config: AudioPlayerConfig): AudioPlayer =
        createAudioPlayer(engine, config, StandardTestDispatcher(testScheduler))

    @Test
    fun `a load that never finishes ends in Error with the timeout at exactly thirty seconds`() = runTest {
        val engine = RecordingPlaybackEngine().apply { loadDelayMs = Long.MAX_VALUE }
        val player: AudioPlayer = newPlayer(engine, AudioPlayerConfig())
        try {
            val loading: Job = launch { player.prepare(source) }
            runCurrent()
            advanceTimeBy(29_999L)
            runCurrent()
            assertEquals(PlayerState.Preparing, player.stateFlow.value, "gave up before the deadline")
            assertFalse(loading.isCompleted)

            advanceTimeBy(1L)
            runCurrent()

            assertTrue(loading.isCompleted)
            assertFalse(loading.isCancelled, "a timed-out prepare returns normally, it is not cancelled")
            val state: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Error>(state)
            val cause: Throwable = state.cause
            assertIs<AudioPlayerLoadTimeoutException>(cause)
            assertEquals(30.seconds, cause.timeout)
            assertEquals(0, engine.activeLoads, "the engine's load was cancelled and unwound")
            assertEquals(1, engine.releaseCount, "nothing stays loaded after the timeout")
            assertEquals(0L, player.playbackPositionFlow.value)
        } finally {
            player.release()
        }
    }

    @Test
    fun `a load that finishes just inside the deadline succeeds`() = runTest {
        val engine = RecordingPlaybackEngine().apply { loadDelayMs = 29_999L }
        val player: AudioPlayer = newPlayer(engine, AudioPlayerConfig())
        try {
            val loading: Job = launch { player.prepare(source) }
            runCurrent()
            advanceTimeBy(29_999L)
            runCurrent()
            assertTrue(loading.isCompleted)
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
        } finally {
            player.release()
        }
    }

    @Test
    fun `a custom timeout of five seconds is honoured`() = runTest {
        val engine = RecordingPlaybackEngine().apply { loadDelayMs = Long.MAX_VALUE }
        val player: AudioPlayer = newPlayer(engine, AudioPlayerConfig(loadTimeout = 5.seconds))
        try {
            val loading: Job = launch { player.prepare(source) }
            runCurrent()
            advanceTimeBy(4_999L)
            runCurrent()
            assertEquals(PlayerState.Preparing, player.stateFlow.value)
            advanceTimeBy(1L)
            runCurrent()
            val state: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Error>(state)
            assertEquals(5.seconds, assertIs<AudioPlayerLoadTimeoutException>(state.cause).timeout)
            assertTrue(loading.isCompleted)
        } finally {
            player.release()
        }
    }

    @Test
    fun `INFINITE starts no timer so the player is still Preparing after a day of virtual time`() = runTest {
        val engine = RecordingPlaybackEngine().apply { loadDelayMs = Long.MAX_VALUE }
        val player: AudioPlayer = newPlayer(engine, AudioPlayerConfig(loadTimeout = Duration.INFINITE))
        try {
            val loading: Job = launch { player.prepare(source) }
            runCurrent()
            advanceTimeBy(1.days.inWholeMilliseconds)
            runCurrent()
            assertEquals(PlayerState.Preparing, player.stateFlow.value)
            assertFalse(loading.isCompleted)
            assertEquals(0, engine.releaseCount)
        } finally {
            player.release()
        }
    }

    @Test
    fun `a caller cancelled at ten seconds returns to Idle with a CancellationException and no timeout follows`() = runTest {
        val engine = RecordingPlaybackEngine().apply { loadDelayMs = Long.MAX_VALUE }
        val player: AudioPlayer = newPlayer(engine, AudioPlayerConfig())
        try {
            val loading: Job = launch { player.prepare(source) }
            runCurrent()
            advanceTimeBy(10_000L)
            runCurrent()
            loading.cancel()
            loading.join()
            assertTrue(loading.isCancelled)
            assertEquals(PlayerState.Idle, player.stateFlow.value)

            advanceTimeBy(60_000L)
            runCurrent()
            assertEquals(PlayerState.Idle, player.stateFlow.value, "a stale timer wrote an Error after the cancel")
        } finally {
            player.release()
        }
    }

    @Test
    fun `a prepare superseded at ten seconds leaks no timeout error and the new load gets its own full deadline`() = runTest {
        val engine = RecordingPlaybackEngine().apply { loadDelayMs = Long.MAX_VALUE }
        val player: AudioPlayer = newPlayer(engine, AudioPlayerConfig())
        val seen: MutableList<PlayerState> = mutableListOf()
        try {
            val first: Job = launch { player.prepare(source) }
            runCurrent()
            advanceTimeBy(10_000L)
            runCurrent()

            engine.loadDelayMs = 25_000L
            val second: Job = launch { player.prepare(AudioSource.File("/tmp/second.mp3")) }
            runCurrent()
            assertTrue(first.isCompleted, "the superseded prepare returns quietly")
            assertFalse(first.isCancelled)

            // The old timer would fire at 30 s total, 20 s from now; the new load needs 25 s and has 30 s.
            advanceTimeBy(20_001L)
            runCurrent()
            seen += player.stateFlow.value
            assertEquals(PlayerState.Preparing, player.stateFlow.value, "the superseded load's timer fired: $seen")
            advanceTimeBy(5_000L)
            runCurrent()
            assertTrue(second.isCompleted)
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
        } finally {
            player.release()
        }
    }

    @Test
    fun `the engine's own CancellationException is still an Error carrying that exception and not a timeout`() = runTest {
        val own = CancellationException("engine gave up on its own")
        val engine = RecordingPlaybackEngine().apply { loadFailure = own }
        val player: AudioPlayer = newPlayer(engine, AudioPlayerConfig())
        try {
            player.prepare(source)
            val state: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Error>(state)
            assertSame(own, state.cause)
        } finally {
            player.release()
        }
    }

    @Test
    fun `a timed-out load does not wedge the player and the next prepare works`() = runTest {
        val engine = RecordingPlaybackEngine().apply { loadDelayMs = Long.MAX_VALUE }
        val player: AudioPlayer = newPlayer(engine, AudioPlayerConfig(loadTimeout = 1.seconds))
        try {
            val loading: Job = launch { player.prepare(source) }
            runCurrent()
            advanceTimeBy(1_000L)
            runCurrent()
            assertTrue(loading.isCompleted)
            assertIs<PlayerState.Error>(player.stateFlow.value)

            engine.loadDelayMs = 0L
            player.prepare(source)
            assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
            assertEquals(2, engine.loadedSources.size)
        } finally {
            player.release()
        }
    }

    @Test
    fun `the config rejects a zero and a negative timeout and accepts INFINITE`() {
        assertFailsWith<IllegalArgumentException> { AudioPlayerConfig(loadTimeout = Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { AudioPlayerConfig(loadTimeout = (-1).milliseconds) }
        assertFailsWith<IllegalArgumentException> { AudioPlayerConfig(loadTimeout = Duration.INFINITE.unaryMinus()) }
        assertEquals(Duration.INFINITE, AudioPlayerConfig(loadTimeout = Duration.INFINITE).loadTimeout)
        assertEquals(30.seconds, AudioPlayerConfig().loadTimeout)
        assertEquals(30.seconds, AudioPlayerConfig.DEFAULT_LOAD_TIMEOUT)
    }

    @Test
    fun `the timeout exception is a plain Exception and never a CancellationException`() {
        val exception = AudioPlayerLoadTimeoutException(2.seconds)
        assertEquals(2.seconds, exception.timeout)
        assertFalse((exception as Throwable) is CancellationException)
        assertTrue(exception.message.orEmpty().contains("2s"), exception.message)
    }
}
