package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Unit I, round 5 (concurrency-storm): the shared player over the real iOS engine while the main queue does not turn
 * (the test thread is main and never pumps while a call is awaited). Sentences: `AudioPlayerConfig.loadTimeout` ("bounds
 * prepare on every platform", ends in Error holding the timeout exception), `AudioPlayer.unload` ("a prepare still
 * loading is abandoned") and docs 05 (iOS) "A cancelled `load` returns to its caller at once, even while the main thread
 * is busy" and "A `release()` ... during a load ends it at once".
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEnginePlayerStalledMainAdvI5Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    private fun player(engine: AvPlayerEngine, loadTimeoutMs: Int): AudioPlayer = createAudioPlayer(
        engine,
        AudioPlayerConfig(positionUpdateIntervalMs = 50L, loadTimeout = loadTimeoutMs.milliseconds),
        Dispatchers.Default,
    )

    /** A prepare that times out while main stands still ends in Error with the timeout exception, nothing loaded. */
    @Test
    fun aLoadTimeoutWhileMainStandsStillEndsInErrorWithoutMainTurning() {
        val engine: AvPlayerEngine = newEngine()
        val player: AudioPlayer = player(engine, loadTimeoutMs = 400)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prepare: Deferred<Result<Unit>> = scope.async { runCatching { player.prepare(AudioSource.File(movie.path)) } }
            val ended: Result<Unit>? = runBlocking { withTimeoutOrNull(8_000L) { prepare.await() } }
            assertNotNull(ended, "prepare did not end within 8 s while main stood still (loadTimeout 400 ms)")
            val state: PlayerState = player.stateFlow.value
            assertIs<PlayerState.Error>(state, "control: the prepare could not have reached Ready without main")
            assertIs<AudioPlayerLoadTimeoutException>(state.cause)
            assertFalse(engine.hasPlayer, "the timed-out load left a session loaded")
        } finally {
            player.release()
            scope.cancel()
            pumpMainSlices(slices = 3) { }
        }
    }

    /** unload() during a prepare that waits for main returns at once and the next prepare works once main turns. */
    @Test
    fun anUnloadDuringAPrepareWhileMainStandsStillEndsItAndTheNextPrepareWorks() {
        val engine: AvPlayerEngine = newEngine()
        val player: AudioPlayer = player(engine, loadTimeoutMs = 20_000)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prepare: Deferred<Result<Unit>> = scope.async { runCatching { player.prepare(AudioSource.File(movie.path)) } }
            // The prepare reached the engine: its load has no session yet (main does not turn) but the player is Preparing.
            runBlocking {
                withTimeoutOrNull(5_000L) { while (player.stateFlow.value !is PlayerState.Preparing) kotlinx.coroutines.yield() }
            }
            assertIs<PlayerState.Preparing>(player.stateFlow.value, "control: the prepare is in flight")
            val unloading: Deferred<Unit> = scope.async { player.unload() }
            val ended: Result<Unit>? = runBlocking { withTimeoutOrNull(8_000L) { prepare.await() } }
            assertNotNull(ended, "the prepare was not ended by unload() within 8 s while main stood still")
            assertNotNull(runBlocking { withTimeoutOrNull(8_000L) { unloading.await() } }, "unload() did not return")
            assertEquals(PlayerState.Idle, player.stateFlow.value)
            pumpMainSlices(slices = 5) { }
            assertFalse(engine.hasPlayer, "nothing is loaded after the unload once main turned")
            runPumped { player.prepare(AudioSource.File(movie.path)) }
            assertTrue(player.stateFlow.value is PlayerState.Ready, "the next prepare must reach Ready: ${player.stateFlow.value}")
        } finally {
            player.release()
            scope.cancel()
            pumpMainSlices(slices = 3) { }
        }
    }

    /** release() of the player during a prepare that waits for main: the prepare ends, the engine is freed once main turns. */
    @Test
    fun aPlayerReleaseDuringAPrepareWhileMainStandsStillEndsItAndLeavesNothingWhenMainTurns() {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns = kotlin.concurrent.AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        val player: AudioPlayer = player(engine, loadTimeoutMs = 20_000)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prepare: Deferred<Result<Unit>> = scope.async { runCatching { player.prepare(AudioSource.File(movie.path)) } }
            runBlocking {
                withTimeoutOrNull(5_000L) { while (player.stateFlow.value !is PlayerState.Preparing) kotlinx.coroutines.yield() }
            }
            assertIs<PlayerState.Preparing>(player.stateFlow.value, "control: the prepare is in flight")
            val releasing: Deferred<Unit> = scope.async { player.release() }
            assertNotNull(runBlocking { withTimeoutOrNull(8_000L) { releasing.await() } }, "player.release() did not return while main stood still")
            assertNotNull(runBlocking { withTimeoutOrNull(8_000L) { prepare.await() } }, "the prepare was not ended by release() within 8 s while main stood still")
            pumpMainSlices(slices = 5) { }
            assertFalse(engine.hasPlayer, "nothing is loaded after the player was released")
            assertTrue(tearDowns.value <= 1, "at most the one session the abandoned load created is torn down: ${tearDowns.value}")
        } finally {
            scope.cancel()
            pumpMainSlices(slices = 3) { }
        }
    }
}
