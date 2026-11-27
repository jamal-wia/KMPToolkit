package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Unit I, round 4 fix: a `release()` ends a load that is in flight, whatever stage it is in and whatever the main queue
 * or the caller's dispatcher is doing. Sentences: docs 05 (iOS) "A `release()` or `unload()` during a load ends it at
 * once and frees the `AVPlayer`"; `PlaybackEngine` "[load] after [release] must work".
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineReleaseEndsLoadAdvI4FixTest {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    @Test
    fun aLoadAfterAReleaseInTheDoneWindowWorksAndTheReleasedSessionIsTornDownOnce() {
        val rig = DoneWindowRig(newEngine(), movie.path)
        try {
            rig.runLoadToTheDoneWindow()
            releaseFromAnotherThread(rig.engine)
            rig.dispatcher.drain()
            val result: Result<Unit> = checkNotNull(rig.outcome.value) { "the load never returned" }
            assertTrue(result.isFailure, "a load released in the window does not succeed")
            assertFalse(rig.engine.hasPlayer, "nothing is loaded after the failed load")

            runPumped { rig.engine.load(AudioSource.File(movie.path)) }
            pumpMainSlices(slices = 5) { }
            assertTrue(rig.engine.hasPlayer, "the next load's session survives the old session's teardown")
            assertEquals(1, rig.tearDowns.value, "only the released session was torn down so far")
            rig.engine.release()
            pumpMainSlices(slices = 3) { }
            assertEquals(2, rig.tearDowns.value, "control: the counter counts the second teardown")
        } finally {
            rig.finish()
        }
    }

    @Test
    fun aReleaseWithNoLoadInFlightLeavesTheNextLoadAlone() {
        val engine: AvPlayerEngine = newEngine()
        releaseFromAnotherThread(engine)
        releaseFromAnotherThread(engine)
        runPumped { engine.load(AudioSource.File(movie.path)) }
        assertTrue(engine.hasPlayer, "an earlier release with nothing loading does not poison the next load")
        engine.release()
        pumpMainSlices(slices = 3) { }
    }

    @Test
    fun aParkedLoadEndedByAReleaseNeverCreatesASessionWhenMainTurnsAndTheNextLoadWorks() {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns = kotlin.concurrent.AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        val scope = CoroutineScope(SupervisorJob())
        try {
            val parked: Deferred<Result<Unit>> = scope.async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                runCatching { engine.load(AudioSource.File(movie.path)) }
            }
            assertFalse(parked.isCompleted, "control: the load is parked on its hop to main, which does not turn")
            releaseFromAnotherThread(engine)
            val ended: Result<Unit>? = runBlocking { withTimeoutOrNull(2_000L) { parked.await() } }
            assertTrue(ended != null && ended.isFailure, "the release ended the parked load with a failure without main")

            pumpMainSlices(slices = 5) { }
            assertFalse(engine.hasPlayer, "the ended load never created a session once main turned")
            assertEquals(0, tearDowns.value, "no session existed, so nothing was torn down")

            runPumped { engine.load(AudioSource.File(movie.path)) }
            assertTrue(engine.hasPlayer, "control: the engine loads normally afterwards")
        } finally {
            engine.release()
            scope.cancel()
            pumpMainSlices(slices = 3) { }
        }
    }
}
