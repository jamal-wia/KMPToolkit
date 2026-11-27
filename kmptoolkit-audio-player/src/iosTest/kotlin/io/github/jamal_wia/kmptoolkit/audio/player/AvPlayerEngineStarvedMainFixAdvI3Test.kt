package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Unit I, round 3, the fixer's companion of `AvPlayerEngineStarvedMainAdvI3Test`: the same scenario, with the outcome of
 * the load recorded in a cell instead of read from the cancelled `Deferred` (whose `getCompleted` rethrows its own
 * cancellation whatever the code under test does). `PlaybackEngine`: "[load] honors cancellation and returns promptly
 * after it, whatever the native side does ... Cancelled, it leaves nothing loaded."
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineStarvedMainFixAdvI3Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    /** One cancelled load while main does not turn: it returns, nothing is loaded when main turns, one teardown at most. */
    @Test
    fun aCancelledLoadReturnsWithoutTheMainQueueAndLeavesNothingWhenItTurns() {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        val outcome: MutableStateFlow<Result<Unit>?> = MutableStateFlow(null)
        val scope = CoroutineScope(SupervisorJob())
        try {
            val load: Job = scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                outcome.value = runCatching { engine.load(AudioSource.File(movie.path)) }
            }
            assertTrue(load.isActive, "control: the load is parked on its hop to main")
            assertFalse(engine.hasPlayer, "control: the main queue has not turned, so no session exists yet")
            load.cancel()
            val returned: Boolean = runBlocking { withTimeoutOrNull(2_000L) { load.join(); true } } == true
            val sessionWhileStarved: Boolean = engine.hasPlayer
            pumpMainSlices(slices = 5) { }
            assertFalse(sessionWhileStarved, "control: no session existed while main was starved")
            assertTrue(returned, "a cancelled load did not return while the main queue was not turning")
            assertTrue(outcome.value?.isFailure == true, "the cancelled load must end with a failure, got ${outcome.value}")
            assertFalse(engine.hasPlayer, "a cancelled load left a session loaded")
            assertEquals(0, tearDowns.value, "no session was ever created, so nothing is torn down")
        } finally {
            engine.release()
            scope.cancel()
            pumpMainSlices(slices = 3) { }
        }
    }

    /** Control that the engine still loads after such a cancelled load, and that a cancel after the body ran leaves nothing. */
    @Test
    fun theEngineLoadsAgainAfterACancelledStarvedLoad() = run {
        val engine: AvPlayerEngine = newEngine()
        val scope = CoroutineScope(SupervisorJob())
        try {
            val first: Job = scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                runCatching { engine.load(AudioSource.File(movie.path)) }
            }
            first.cancel()
            pumpMainSlices(slices = 5) { }
            assertFalse(engine.hasPlayer, "the cancelled load left a session loaded")
            val done = AtomicInt(0)
            val second: Job = scope.launch(Dispatchers.Default) {
                engine.load(AudioSource.File(movie.path))
                done.value = 1
            }
            pumpMainUntil("the second load to finish") { done.value == 1 }
            assertTrue(engine.hasPlayer, "control: the second load installed its session")
            second.cancel()
            engine.release()
            pumpMainSlices(slices = 3) { }
            assertFalse(engine.hasPlayer)
        } finally {
            engine.release()
            scope.cancel()
            pumpMainSlices(slices = 3) { }
        }
    }
}
