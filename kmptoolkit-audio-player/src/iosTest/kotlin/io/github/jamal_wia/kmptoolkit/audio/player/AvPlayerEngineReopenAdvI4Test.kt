package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemStatusUnknown
import platform.AVFoundation.currentItem

/**
 * Unit I, round 4: the fixes of rounds 1 to 3 attacked from the sides their own tests did not use. Sentences:
 * `PlaybackEngine` "[load] honors cancellation and returns promptly after it ... Cancelled, it leaves nothing loaded";
 * docs 05 (iOS) "Every teardown (`release()`, a failed or a cancelled load) also detaches the item from its `AVPlayer`";
 * docs 05 (iOS) "the asset's own loading is cancelled" and `PlaybackEngine` "[load] after [release] must work".
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineReopenAdvI4Test {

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
    fun aLoadCancelledWhileItsBodyWaitsForTheStatusLeavesNothingAtOnceEvenThoughMainDoesNotTurn() {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        engine.itemStatusOf = { _: AVPlayerItem -> AVPlayerItemStatusUnknown }
        val outcome = kotlinx.coroutines.flow.MutableStateFlow<Result<Unit>?>(null)
        val scope = CoroutineScope(SupervisorJob())
        try {
            val load: Deferred<Unit> = scope.async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                outcome.value = runCatching { engine.load(AudioSource.File(movie.path)) }
            }
            pumpMainUntil("the body to publish its session and start waiting for the status") { engine.hasPlayer }
            assertFalse(load.isCompleted, "control: the load waits for a status that never comes")
            assertEquals(0, tearDowns.value, "control: nothing torn down yet")

            // From here on the test thread (main) does not pump: the body's next poll cannot run.
            load.cancel()
            val result: Result<Unit> = checkNotNull(outcome.value) { "the cancelled load did not return while main was not turning" }
            assertTrue(result.isFailure, "a cancelled load does not succeed")
            assertFalse(engine.hasPlayer, "a cancelled load leaves nothing loaded the moment it returns")

            pumpMainSlices(slices = 5) { }
            assertEquals(1, tearDowns.value, "the session is torn down exactly once, whoever got to it")
            engine.itemStatusOf = { item: AVPlayerItem -> item.status }
            runPumped { engine.load(AudioSource.File(movie.path)) }
            assertTrue(engine.hasPlayer, "control: the engine loads again after the cancelled one")
            engine.release()
            pumpMainSlices(slices = 3) { }
            assertEquals(2, tearDowns.value)
        } finally {
            engine.release()
            scope.cancel()
            pumpMainSlices(slices = 3) { }
        }
    }

    @Test
    fun aFailureInTheWindowDetachesTheItemFromItsPlayerAfterTheTeardown() {
        val engine: AvPlayerEngine = newEngine()
        val rig = DoneWindowRig(engine, movie.path)
        try {
            rig.runLoadToTheDoneWindow()
            val player: AVPlayer = assertNotNull(engine.loadedPlayer)
            assertNotNull(player.currentItem, "control: a live session's player holds its item")
            postFailure(assertNotNull(engine.loadedItem), "adv.i4.detach", 3L)
            pumpMainSlices(slices = 3) { }

            rig.dispatcher.drain()
            val result: Result<Unit> = checkNotNull(rig.outcome.value) { "the load never returned" }
            assertTrue(result.isFailure, "the window's failure is thrown by load")
            pumpMainSlices(slices = 3) { }
            assertEquals(1, rig.tearDowns.value, "one teardown")
            assertNull(player.currentItem, "the failed session's player still holds its item after the teardown")
        } finally {
            rig.finish()
        }
    }

    @Test
    fun manyImmediateReleasesOfTheSameFileNeverSpoilTheNextLoadOfIt() {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        repeat(15) { round: Int ->
            runPumped { engine.load(AudioSource.File(movie.path)) }
            engine.start()
            if (round % 2 == 0) pumpMainSlices(slices = 1) { }
            engine.release()
        }
        pumpMainSlices(slices = 3) { }
        runPumped { engine.load(AudioSource.File(movie.path)) }
        assertTrue(engine.hasPlayer, "control: the last load succeeded")
        assertTrue(
            kotlin.math.abs(engine.durationMs() - movie.durationMs) <= SilentMovieFixture.FRAME_MS,
            "the duration of the reloaded file is read (${engine.durationMs()} ms against ${movie.durationMs} ms)",
        )
        engine.seekTo(movie.durationMs - 300L)
        engine.start()
        pumpMainUntil("the last load to play to its end after 15 releases of the same file") { log.outcomes.isNotEmpty() }
        assertEquals(listOf("completed"), log.outcomes, "exactly one completion, no failure")
        engine.release()
        pumpMainSlices(slices = 3) { }
    }
}
