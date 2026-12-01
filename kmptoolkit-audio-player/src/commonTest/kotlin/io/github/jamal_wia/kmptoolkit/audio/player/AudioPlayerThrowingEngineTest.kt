package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * G1 (PLAN 5.3): an engine call that throws must not break the lock invariant or wedge the player. Every
 * engine in the plan's list is made to throw and the player has to settle where the contract (3.2.2) says.
 */
class AudioPlayerThrowingEngineTest {

    private val source: AudioSource = AudioSource.Remote("https://example.test/track.mp3")

    private fun TestScope.newPlayer(engine: RecordingPlaybackEngine, config: AudioPlayerConfig = AudioPlayerConfig()): AudioPlayer =
        createAudioPlayer(engine, config, StandardTestDispatcher(testScheduler))

    @Test
    fun `a position read that throws during a poll ends in Error with that cause and the poll stops`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.play()
        val boom = IllegalStateException("position read failed")
        engine.positionFailure = boom

        advanceTimeBy(AudioPlayerConfig.DEFAULT_POSITION_UPDATE_INTERVAL_MS)
        runCurrent()

        val state: PlayerState = player.stateFlow.value
        assertIs<PlayerState.Error>(state)
        assertSame(boom, state.cause)

        engine.positionFailure = null
        val readsAtError: Int = engine.positionReads
        advanceTimeBy(10 * AudioPlayerConfig.DEFAULT_POSITION_UPDATE_INTERVAL_MS)
        runCurrent()
        assertEquals(readsAtError, engine.positionReads, "the poll kept reading after the failure")
        assertSame(boom, assertIs<PlayerState.Error>(player.stateFlow.value).cause)
        player.release()
    }

    @Test
    fun `a duration read that throws while a poll refreshes the state also ends in Error`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.play()
        val boom = IllegalStateException("duration read failed")
        engine.durationFailure = boom

        advanceTimeBy(AudioPlayerConfig.DEFAULT_POSITION_UPDATE_INTERVAL_MS)
        runCurrent()

        assertSame(boom, assertIs<PlayerState.Error>(player.stateFlow.value).cause)
        player.release()
    }

    @Test
    fun `a duration read that throws inside onCompleted ends in Error`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.play()
        val boom = IllegalStateException("duration read failed")
        engine.durationFailure = boom

        requireNotNull(engine.listener).onCompleted()

        assertSame(boom, assertIs<PlayerState.Error>(player.stateFlow.value).cause)
        player.release()
    }

    @Test
    fun `after a failing completion the player is not wedged and prepares again`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.play()
        engine.durationFailure = IllegalStateException("x")
        requireNotNull(engine.listener).onCompleted()
        engine.durationFailure = null

        player.prepare(source)

        assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
        player.release()
    }

    @Test
    fun `a release that throws leaves Idle at position zero rethrows and a second release is a no-op`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.play()
        val boom = IllegalStateException("release failed")
        engine.releaseFailure = boom

        val thrown: IllegalStateException = assertFailsWith { player.release() }

        assertSame(boom, thrown)
        assertEquals(PlayerState.Idle, player.stateFlow.value)
        assertEquals(0L, player.playbackPositionFlow.value)
        assertTrue(engine.listener == null, "the listener was detached before the failing release")
        val releases: Int = engine.releaseCount

        player.release()
        player.close()

        assertEquals(releases, engine.releaseCount, "a second release must not touch the engine")
        assertEquals(PlayerState.Idle, player.stateFlow.value)
    }

    @Test
    fun `after a throwing release the released player still refuses prepare with the released error`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        engine.releaseFailure = IllegalStateException("release failed")
        assertFailsWith<IllegalStateException> { player.release() }

        player.prepare(source)

        val state: PlayerState = player.stateFlow.value
        assertIs<PlayerState.Error>(state)
        assertIs<AudioPlayerReleasedException>(state.cause)
    }

    @Test
    fun `an unload whose release throws leaves Idle rethrows and the next prepare is not wedged`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        player.play()
        val boom = IllegalStateException("release failed")
        engine.releaseFailure = boom

        val thrown: IllegalStateException = assertFailsWith { player.unload() }

        assertSame(boom, thrown)
        assertEquals(PlayerState.Idle, player.stateFlow.value)
        assertEquals(0L, player.playbackPositionFlow.value)

        engine.releaseFailure = null
        val loading: Job = launch { player.prepare(source) }
        runCurrent()
        assertTrue(loading.isCompleted, "the next prepare waits forever for a placeholder that never completed")
        assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
        player.release()
    }

    @Test
    fun `a release that throws on the deferred path after an abandoned load is swallowed and the next prepare is not wedged`() = runTest {
        val engine = RecordingPlaybackEngine().apply {
            loadDelayMs = Long.MAX_VALUE
            unwindDelayMs = 500L
        }
        val player: AudioPlayer = newPlayer(engine, AudioPlayerConfig(loadTimeout = kotlin.time.Duration.INFINITE))
        val first: Job = launch { player.prepare(source) }
        runCurrent()
        assertEquals(PlayerState.Preparing, player.stateFlow.value)

        // The load is cancelled, but it needs 500 ms to unwind, so the engine is freed later, from a callback.
        player.unload()
        engine.releaseFailure = IllegalStateException("deferred release failed")
        assertEquals(PlayerState.Idle, player.stateFlow.value)

        advanceTimeBy(500L)
        runCurrent()
        assertTrue(first.isCompleted)
        assertEquals(PlayerState.Idle, player.stateFlow.value, "the swallowed failure must not change the state")

        engine.releaseFailure = null
        engine.loadDelayMs = 0L
        val second: Job = launch { player.prepare(source) }
        advanceTimeBy(1.seconds.inWholeMilliseconds)
        runCurrent()
        assertTrue(second.isCompleted, "the placeholder of the abandoned load never completed")
        assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
        player.release()
    }

    @Test
    fun `a setting the engine refuses at the end of prepare settles on Error and frees the source`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        val boom = IllegalStateException("setSpeed failed")
        engine.settingFailure = boom

        player.prepare(source)

        assertSame(boom, assertIs<PlayerState.Error>(player.stateFlow.value).cause)
        assertEquals(1, engine.releaseCount, "the half-published source is freed")

        engine.settingFailure = null
        player.prepare(source)
        assertEquals(PlayerState.Ready(10_000L), player.stateFlow.value)
        player.release()
    }

    @Test
    fun `a duration read that throws at the end of prepare settles on Error`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        val boom = IllegalStateException("duration failed")
        engine.durationFailure = boom

        player.prepare(source)

        assertSame(boom, assertIs<PlayerState.Error>(player.stateFlow.value).cause)
        player.release()
    }

    @Test
    fun `a cancelled prepare whose release throws still ends Idle and the cancellation carries the failure`() = runTest {
        val engine = RecordingPlaybackEngine().apply { loadDelayMs = 1_000L }
        val player: AudioPlayer = newPlayer(engine)
        val boom = IllegalStateException("release failed")
        val loading: Job = launch { player.prepare(source) }
        runCurrent()
        engine.releaseFailure = boom

        loading.cancel()
        loading.join()

        assertTrue(loading.isCancelled)
        assertEquals(PlayerState.Idle, player.stateFlow.value)
        assertEquals(1, engine.releaseCount, "the cancelled prepare released the engine, and it threw")
        engine.releaseFailure = null
        player.release()
    }

    @Test
    fun `a timed-out load whose release throws still reports the timeout`() = runTest {
        val engine = RecordingPlaybackEngine().apply { loadDelayMs = Long.MAX_VALUE }
        val player: AudioPlayer = newPlayer(engine, AudioPlayerConfig(loadTimeout = 1.seconds))
        val boom = IllegalStateException("release failed")
        val loading: Job = launch { player.prepare(source) }
        runCurrent()
        engine.releaseFailure = boom

        advanceTimeBy(1_000L)
        runCurrent()

        assertTrue(loading.isCompleted)
        val state: PlayerState = player.stateFlow.value
        assertIs<PlayerState.Error>(state)
        assertIs<AudioPlayerLoadTimeoutException>(state.cause)
        assertTrue(state.cause.suppressedExceptions.contains(boom), "the engine failure rides along as suppressed")
        engine.releaseFailure = null
        player.release()
    }

    @Test
    fun `a prepare that cannot free the previous source settles on Error and a later prepare recovers`() = runTest {
        val engine = RecordingPlaybackEngine()
        val player: AudioPlayer = newPlayer(engine)
        player.prepare(source)
        val boom = IllegalStateException("release of the replaced source failed")
        engine.releaseFailure = boom

        player.prepare(source)

        val state: PlayerState.Error = assertIs(player.stateFlow.value)
        assertSame(boom, state.cause)
        assertEquals(false, player.isBufferingFlow.value)
        engine.releaseFailure = null
        player.prepare(source)
        assertIs<PlayerState.Ready>(player.stateFlow.value)
        player.release()
    }
}
