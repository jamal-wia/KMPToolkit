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
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.currentItem

/**
 * Unit I round 2, fixer's own tests for the invariants behind the breaker's R2-S1..S3 probes: what the engine reports is
 * attributed to the load it belongs to (`PlaybackEngineListener`: "Failures raised while loading are thrown from load
 * instead"), and a torn down session leaves its player empty (05-platform-notes, iOS: a failed load releases its `AVPlayer`
 * and item at once).
 */
@OptIn(ToolkitInternalApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class, ExperimentalForeignApi::class, ExperimentalCoroutinesApi::class)
class AvPlayerEngineHandOverFixAdvI2Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    /**
     * A failure that lands between the load body's end and the caller's resumption is thrown by that `load`; the player
     * is torn down once and empty, the listener hears nothing, and the engine loads again.
     */
    @Test
    fun aFailureBetweenTheBodyAndTheCallersResumptionIsThrownByLoadAndTearsTheSessionDown() {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        val caller = kotlinx.coroutines.newSingleThreadContext("adv-i2-handover-caller")
        val scope = CoroutineScope(SupervisorJob() + caller)
        val gate = AtomicInt(0)
        val blockerRunning = AtomicInt(0)
        var player: AVPlayer? = null
        try {
            val loading: Deferred<Result<Unit>> = scope.async { runCatching { engine.load(AudioSource.File(movie.path)) } }
            scope.launch {
                blockerRunning.value = 1
                var waits = 0
                while (gate.value == 0) {
                    check(waits++ < 5_000) { "Timed out: the gate" }
                    platform.Foundation.NSThread.sleepForTimeInterval(0.002)
                }
            }
            pumpMainUntil("the blocker to hold the caller thread") { blockerRunning.value == 1 }
            pumpMainUntil("the load body to finish") { engine.durationMs() > 0L }
            assertFalse(loading.isCompleted, "control: load() has not returned")
            player = checkNotNull(engine.loadedPlayer)
            postFailure(checkNotNull(engine.loadedItem), "adv.i2.handover", 7)
            pumpMainSlices(slices = 5) { }
            gate.value = 1
            val result: Result<Unit> = kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(10_000) { loading.await() } }
            assertTrue(result.isFailure, "load() throws the failure that arrived before it returned")
            assertEquals(emptyList(), log.outcomes, "the listener hears nothing of a failure load() throws")
            assertFalse(engine.hasPlayer, "the failed load leaves nothing loaded")
            pumpMainUntil("one teardown") { tearDowns.value == 1 }
            pumpMainSlices(slices = 5) { }
            assertEquals(1, tearDowns.value, "exactly one teardown")
            assertNull(player.currentItem, "the torn down session's player holds no item")
        } finally {
            gate.value = 1
            engine.release()
            scope.cancel()
            caller.close()
            pumpMainSlices(slices = 3) { }
        }
    }

    /**
     * Control: once `load` returned, the same notifications are reported (the attribution guards swallow nothing of a
     * loaded session): an end of the source completes it once.
     */
    @Test
    fun anEndNotificationAfterLoadReturnedIsStillReportedOnce() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(movie.path))
        val item: AVPlayerItem = withContext(Dispatchers.Main) { checkNotNull(engine.loadedItem) }
        postPlayedToEnd(item)
        awaitCondition("the completion") { log.outcomes.isNotEmpty() }
        assertEquals(listOf("completed"), log.outcomes)
        engine.release()
    }

    /** Control for the guard: a failure after `load` returned is reported through `onFailed` exactly once. */
    @Test
    fun aFailureAfterLoadReturnedIsStillReportedOnce() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(movie.path))
        val item: AVPlayerItem = withContext(Dispatchers.Main) { checkNotNull(engine.loadedItem) }
        postFailure(item, "adv.i2.after", 3)
        postFailure(item, "adv.i2.after", 4)
        awaitCondition("the failure") { log.outcomes.isNotEmpty() }
        pumpMainSlices(slices = 3) { }
        assertEquals(1, log.outcomes.size, "one failure per session: ${log.outcomes}")
        assertTrue(log.outcomes.single().startsWith("failed"))
        engine.release()
    }

    /** A cancelled load's torn down session also leaves its player empty (the sibling of R2-S3 for the cancel path). */
    @Test
    fun aLoadCancelledAfterItsBodyLeavesAnEmptyPlayer() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        engine.itemStatusOf = { _: AVPlayerItem -> platform.AVFoundation.AVPlayerItemStatusUnknown }
        val waiting: Deferred<Result<Unit>> = async { runCatching { engine.load(AudioSource.File(movie.path)) } }
        awaitCondition("the parked load to hold a session") { engine.hasPlayer }
        val player: AVPlayer = withContext(Dispatchers.Main) { checkNotNull(engine.loadedPlayer) }
        assertNotNull(withContext(Dispatchers.Main) { player.currentItem }, "control: the live session holds its item")
        waiting.cancel()
        waiting.join()
        awaitCondition("the teardown") { tearDowns.value == 1 }
        assertNull(withContext(Dispatchers.Main) { player.currentItem }, "the cancelled load's player holds no item")
        assertFalse(engine.hasPlayer)
    }
}
