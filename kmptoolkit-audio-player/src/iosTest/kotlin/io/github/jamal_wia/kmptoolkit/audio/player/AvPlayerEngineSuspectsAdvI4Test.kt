package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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
 * Unit I, round 4 suspects. Needs the committed AvPlayerEngineAdvI4Support.kt (ManualDispatcher, DoneWindowRig,
 * releaseFromAnotherThread).
 *
 * r4-S1: `release()` after the load's main-thread work finished but before the caller resumed (a window whose length the
 * caller's dispatcher decides) must not let `load` return normally; at 57be4132 the same test is green because the old
 * engine's last step ran on the caller's side. Sentences: docs 05 (iOS) "A `release()` or `unload()` during a load ends
 * it at once"; docs 05 (Android) "`load` never returns normally for a source `release()` already freed".
 *
 * (r4-S2 of the same file is not committed: rejected, see the fixer report; its contract is pinned in AvPlayerEngineBufferingDuringLoadAdvI4FixTest.)
 *
 * r4-S3: docs 05 (iOS) "A `release()` or `unload()` during a load ends it at once and frees the `AVPlayer`", with a main
 * queue that is not turning (the harness of round 3's r3-S1).
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineSuspectsAdvI4Test {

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
    fun r4S1aReleaseFromAnotherThreadInTheWindowDoesNotLetLoadReturnNormally() {
        val rig = DoneWindowRig(newEngine(), movie.path)
        try {
            rig.runLoadToTheDoneWindow()
            assertEquals(0, rig.tearDowns.value, "control: nothing was torn down yet")

            releaseFromAnotherThread(rig.engine)
            assertFalse(rig.engine.hasPlayer, "the release took the session out of service")
            pumpMainSlices(slices = 3) { }
            assertEquals(1, rig.tearDowns.value, "the released session is torn down exactly once")

            rig.dispatcher.drain()
            val result: Result<Unit> = checkNotNull(rig.outcome.value) { "the load never returned after its resumption ran" }
            assertTrue(
                result.isFailure,
                "load returned normally for a source release() had already freed (nothing is loaded: ${!rig.engine.hasPlayer})",
            )
        } finally {
            rig.finish()
        }
    }

    @Test
    fun r4S1bAReleaseFromInsideAListenerCallInTheWindowDoesNotLetLoadReturnNormally() {
        val engine: AvPlayerEngine = newEngine()
        val stalled = AtomicInt(0)
        engine.stalledOf = { _ -> stalled.value == 1 }
        val heard = AtomicInt(0)
        engine.setListener(object : PlaybackEngineListener {
            override fun onCompleted() = Unit
            override fun onFailed(cause: Throwable) = Unit
            override fun onBufferingChanged(isBuffering: Boolean) {
                heard.addAndGet(1)
                engine.release()
            }
        })
        val rig = DoneWindowRig(engine, movie.path)
        try {
            rig.runLoadToTheDoneWindow()
            assertEquals(0, heard.value, "control: nothing was reported before the stall began")
            stalled.value = 1
            pumpMainUntil("a monitor tick to report the stall to the listener, which releases") { heard.value > 0 }
            assertFalse(engine.hasPlayer, "the listener's release took the session out of service")

            rig.dispatcher.drain()
            val result: Result<Unit> = checkNotNull(rig.outcome.value) { "the load never returned" }
            assertTrue(result.isFailure, "load returned normally for a source the listener's release() had already freed")
        } finally {
            rig.finish()
        }
    }

    @Test
    fun r4S3AReleaseFromAnotherThreadEndsAParkedLoadWithoutTheMainQueueTurning() {
        val engine: AvPlayerEngine = newEngine()
        val scope = CoroutineScope(SupervisorJob())
        try {
            val load: Deferred<Result<Unit>> = scope.async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                runCatching { engine.load(AudioSource.File(movie.path)) }
            }
            assertFalse(load.isCompleted, "control: the load is parked on its hop to main, which does not turn")
            assertFalse(engine.hasPlayer, "control: no session exists before the hop ran")
            releaseFromAnotherThread(engine)

            val ended: Result<Unit>? = runBlocking { withTimeoutOrNull(2_000L) { load.await() } }
            val settledWithoutMain: Boolean = ended != null
            if (!settledWithoutMain) pumpMainUntil("the parked load to settle once main turns") { load.isCompleted }
            assertTrue(settledWithoutMain, "a release() during a load did not end it while the main queue was not turning")
            assertTrue(assertNotNull(ended).isFailure, "a load ended by release() does not succeed")
            assertFalse(engine.hasPlayer)
        } finally {
            engine.release()
            scope.cancel()
            pumpMainSlices(slices = 3) { }
        }
    }
}
