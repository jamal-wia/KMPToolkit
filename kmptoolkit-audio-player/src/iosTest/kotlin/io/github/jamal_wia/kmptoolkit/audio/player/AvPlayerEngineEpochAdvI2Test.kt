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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Unit I, round 2: a `release()` from another thread that lands before the load's hop reached the main thread (no session
 * exists yet to swap out). `PlaybackEngine` / docs: "A `release()` or `unload()` during a load ends it at once". Written
 * after the hand mutant that removes the engine's release epoch survived the other round 2 classes.
 */
@OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)
class AvPlayerEngineEpochAdvI2Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    /** Starts the load on this (main) thread up to its hop to main: the main queue is not turning while the test body runs. */
    private fun startParkedLoad(scope: CoroutineScope, engine: AvPlayerEngine): Deferred<Result<Unit>> =
        scope.async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            runCatching { engine.load(AudioSource.File(movie.path)) }
        }

    @Test
    fun aReleaseFromAnotherThreadBeforeTheLoadReachesMainEndsTheLoadWithOneTeardown() {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        val scope = CoroutineScope(SupervisorJob())
        val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val load: Deferred<Result<Unit>> = startParkedLoad(scope, engine)
            assertFalse(load.isCompleted, "control: the load is parked on its hop to main")
            assertFalse(engine.hasPlayer, "control: no session exists before the hop ran")
            runBlocking { withTimeout(5_000L) { background.async { engine.release() }.await() } }

            pumpMainUntil("the parked load to settle") { load.isCompleted }
            val outcome: Result<Unit> = load.getCompleted()
            assertTrue(outcome.isFailure, "a load released before it reached main must not succeed")
            assertFalse(engine.hasPlayer, "a load released before it reached main left a session loaded")
            pumpMainSlices(slices = 3) { }
            assertEquals(1, tearDowns.value, "the session that was created and refused is torn down exactly once")
        } finally {
            engine.release()
            background.cancel()
            scope.cancel()
            pumpMainSlices(slices = 3) { }
        }
    }

    @Test
    fun theSameParkedLoadWithoutAReleaseSucceeds() {
        val engine: AvPlayerEngine = newEngine()
        val scope = CoroutineScope(SupervisorJob())
        try {
            val load: Deferred<Result<Unit>> = startParkedLoad(scope, engine)
            assertFalse(load.isCompleted, "control: the load is parked on its hop to main")
            pumpMainUntil("the parked load to settle") { load.isCompleted }
            assertTrue(load.getCompleted().isSuccess, "control: nobody released, so the load must succeed")
            assertTrue(engine.hasPlayer)
        } finally {
            engine.release()
            scope.cancel()
            pumpMainSlices(slices = 3) { }
        }
    }
}
