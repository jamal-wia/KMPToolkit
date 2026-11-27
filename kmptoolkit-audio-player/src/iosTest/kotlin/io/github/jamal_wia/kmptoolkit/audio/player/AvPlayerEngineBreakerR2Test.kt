package io.github.jamal_wia.kmptoolkit.audio.player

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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemStatus
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusReadyToPlay
import platform.AVFoundation.AVPlayerItemStatusUnknown
import platform.AVFoundation.rate
import platform.Foundation.NSNotification
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSUUID

/**
 * Breaker review, round 2, group grp-d (ticket 7.0.0, iOS audio engine). Attacks the round-1 fixes of
 * [AvPlayerEngine]: the release epoch (D-1), `wantsToPlay` (D-2), the load-time failure capture (D-3) and the
 * `callbackLock` release fence (advice-2, D-5). Derived from the `PlaybackEngine` / `PlaybackEngineListener` contract
 * (PLAN 3.2.2) and PLAN 5.5. Real AVFoundation over the generated silent movie; the internal hooks only where no local
 * item can produce the value.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AvPlayerEngineBreakerR2Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    private suspend fun AvPlayerEngine.rateOnMain(): Float =
        withContext(Dispatchers.Main) { checkNotNull(loadedPlayer) { "no player loaded" }.rate }

    private suspend fun AvPlayerEngine.itemOnMain(): AVPlayerItem =
        withContext(Dispatchers.Main) { checkNotNull(loadedItem) { "no item loaded" } }

    /** Returns once every notification block already queued on the main operation queue has run (FIFO marker). */
    private suspend fun drainMainNotifications() {
        val delivered = AtomicInt(0)
        val name = "kmptoolkit.breaker.r2.marker." + NSUUID().UUIDString
        val center: NSNotificationCenter = NSNotificationCenter.defaultCenter
        val observer = center.addObserverForName(name, `object` = null, queue = NSOperationQueue.mainQueue) { _: NSNotification? ->
            delivered.value = 1
        }
        try {
            center.postNotificationName(name, `object` = null)
            awaitCondition("the marker notification") { delivered.value == 1 }
        } finally {
            center.removeObserver(observer)
        }
        repeat(3) { withContext(Dispatchers.Main) { } }
    }

    // --- D-3 fix: the failure captured while loading ---------------------------------------------------------------

    /**
     * The load's own last refresh (after the item turned ready, before `isLoaded`) can read a Failed status. The fix
     * records it as a load failure there, but `awaitReadyToPlay` has already returned, so nothing throws it; `hasFailed`
     * is set, so the monitor never reports it either. The load returns as a success and the failure is lost for good.
     */
    @Test
    fun aFailedStatusSeenByTheLoadsLastRefreshIsThrownOrReportedNotLost() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        val reads = AtomicInt(0)
        // First read (awaitReadyToPlay): ready. Every later read (the load's refresh, then the monitor): failed.
        engine.itemStatusOf = { _: AVPlayerItem ->
            val status: AVPlayerItemStatus =
                if (reads.addAndGet(1) == 1) AVPlayerItemStatusReadyToPlay else AVPlayerItemStatusFailed
            status
        }

        val outcome: Result<Unit> = runCatching { engine.load(AudioSource.File(movie.path)) }
        if (outcome.isSuccess) awaitMonitorIntervals(movie.path) // the monitor's chance to report it

        assertTrue(reads.value >= 2, "control: the status was read again after the ready read (${reads.value} reads)")
        assertTrue(
            outcome.isFailure || log.outcomes.any { it.startsWith("failed:") },
            "a Failed status read during the load was lost: load returned and nothing was reported " +
                "(reads ${reads.value}, events ${log.all})",
        )
        engine.release()
    }

    /** A failure captured during the load is thrown once and never reported through the listener afterwards. */
    @Test
    fun aFailureCapturedDuringTheLoadIsThrownAndNeverReportedLater() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.itemStatusOf = { AVPlayerItemStatusUnknown } // the load stays in flight
        val loading: Deferred<Result<Unit>> = async { runCatching { engine.load(AudioSource.File(movie.path)) } }
        awaitCondition("the load to hold its session") { engine.hasPlayer }
        val item: AVPlayerItem = engine.itemOnMain()

        postFailure(item, "GrpDBreakerR2", 41L)
        postFailure(item, "GrpDBreakerR2", 42L)
        val outcome: Result<Unit> = loading.await()
        awaitMonitorIntervals(movie.path)

        assertTrue(outcome.isFailure, "the failure seen during the load must be thrown by load()")
        val message: String = outcome.exceptionOrNull()?.message.orEmpty()
        assertTrue(message.contains("GrpDBreakerR2 41"), "load must throw the first failure: $message")
        assertEquals(emptyList(), log.all, "the listener heard about a failure the load threw")
        assertFalse(engine.hasPlayer, "the failed load left its session behind")
    }

    // --- D-1 fix: the release epoch --------------------------------------------------------------------------------

    /** A release from the main thread itself in the window ends the load too, and the engine loads again afterwards. */
    @Test
    fun aMainThreadReleaseInTheLoadWindowEndsTheLoadAndTheNextLoadWorks() {
        val engine: AvPlayerEngine = newEngine()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val loading: Deferred<Result<Unit>> =
                scope.async { runCatching { engine.load(AudioSource.File(movie.path)) } }
            assertFalse(loading.isCompleted, "control: the load is parked on its hop to main")
            assertFalse(engine.hasPlayer, "control: no session yet")

            engine.release() // on main, no session to swap out
            pumpMainUntil("the released load to settle") { loading.isCompleted }
            assertTrue(loading.getCompleted().isFailure, "a load released in its window succeeded")
            assertFalse(engine.hasPlayer, "the released load left its session behind")

            runPumped { engine.load(AudioSource.File(movie.path)) }
            assertTrue(engine.hasPlayer, "the engine must load again after a release ended a load")
            assertTrue(engine.durationMs() > 0L, "the reload reports its length")
        } finally {
            engine.release()
            scope.cancel()
            pumpMainSlices(slices = 3) { }
        }
    }

    // --- D-2 fix: wantsToPlay ---------------------------------------------------------------------------------------

    /** A paused looping source that met its end is at 0 and plays from there on the next start. */
    @Test
    fun aPausedLoopingSourceThatEndedRestartsFromZeroOnTheNextStart() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.setLooping(true)
        engine.setSpeed(1.25f)
        engine.load(AudioSource.File(movie.path))
        val item: AVPlayerItem = engine.itemOnMain()
        engine.start()
        engine.seekTo(1_500L)
        engine.pause()
        assertEquals(0f, engine.rateOnMain(), "control: paused")
        // The seek is over before the end arrives: an end behind a seek still under way is superseded (PlaybackEngine).
        awaitCondition("the seek to finish") { !engine.hasPendingSeek }

        postPlayedToEnd(item)
        drainMainNotifications()
        assertEquals(0f, engine.rateOnMain(), "the paused source resumed at its looping end")
        assertTrue(engine.positionMs() < 1_000L, "the looping end must still rewind: ${engine.positionMs()}")

        engine.start()
        assertEquals(1.25f, engine.rateOnMain(), "the next start plays at the remembered speed")
        assertEquals(emptyList(), log.outcomes)
        engine.release()
    }

    /** `wantsToPlay` belongs to one session: a source loaded after a playing one does not inherit it. */
    @Test
    fun aNewSourceDoesNotInheritThePlayIntentOfThePreviousOne() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        engine.setLooping(true)
        engine.load(AudioSource.File(movie.path))
        engine.start()
        assertTrue(engine.rateOnMain() > 0f, "control: the first source plays")

        engine.load(AudioSource.File(movie.path)) // never started
        postPlayedToEnd(engine.itemOnMain())
        drainMainNotifications()

        assertEquals(0f, engine.rateOnMain(), "a never-started source began playing at a looping end")
        engine.release()
    }

    // --- D-5: the callback lock under re-entrancy ---------------------------------------------------------------------

    /**
     * A listener that calls back into the engine from inside a report (pause inline on main, which refreshes and may
     * report again under the same reentrant lock) neither deadlocks nor duplicates a report; the tick reports a stall
     * and a Failed status together.
     */
    @Test
    fun aListenerCallingBackIntoTheEngineFromInsideReportsGetsEachReportOnce() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val calls: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
        engine.setListener(
            object : PlaybackEngineListener {
                override fun onCompleted() {
                    calls.update { it + "completed" }
                }

                override fun onFailed(cause: Throwable) {
                    calls.update { it + "failed" }
                    engine.pause()
                    engine.seekTo(100L)
                }

                override fun onBufferingChanged(isBuffering: Boolean) {
                    calls.update { it + "buffering:$isBuffering" }
                    engine.pause()
                    engine.start()
                }
            },
        )
        engine.load(AudioSource.File(movie.path))
        engine.start()
        drainMainNotifications()
        val mark: Int = calls.value.size

        val broken = AtomicInt(0)
        engine.itemStatusOf = { _: AVPlayerItem -> if (broken.value == 1) AVPlayerItemStatusFailed else AVPlayerItemStatusReadyToPlay }
        engine.stalledOf = { _: AVPlayer -> broken.value == 1 }
        broken.value = 1
        awaitCondition("the failure report") { "failed" in calls.value }
        awaitMonitorIntervals(movie.path)

        assertEquals(listOf("buffering:true", "failed"), calls.value.drop(mark), "a report was lost or repeated")
        engine.release()
    }

    /**
     * A listener on main that releases inline while a background `release()` is already on its way: the reentrant
     * lock lets main's nested release through, the background one then finds nothing, and the session is torn down
     * exactly once. Bounded: a deadlock fails the test instead of hanging the run.
     */
    @Test
    fun anInlineReleaseInsideAReportRacingABackgroundReleaseTearsDownOnceWithoutDeadlock() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        val backgroundRelease: CompletableReleaseLatch = CompletableReleaseLatch()
        engine.setListener(
            object : PlaybackEngineListener {
                override fun onCompleted() {
                    backgroundRelease.start(engine) // a background release() races this call for the lock
                    engine.release() // reentrant on main, inside the locked call
                }

                override fun onFailed(cause: Throwable) = Unit

                override fun onBufferingChanged(isBuffering: Boolean) = Unit
            },
        )
        engine.load(AudioSource.File(movie.path))
        postPlayedToEnd(engine.itemOnMain())
        awaitCondition("the background release to return") { backgroundRelease.returned }
        awaitCondition("the teardown") { tearDowns.value > 0 }
        repeat(5) { withContext(Dispatchers.Main) { } }

        assertEquals(1, tearDowns.value, "the session must be torn down exactly once")
        assertFalse(engine.hasPlayer)
        backgroundRelease.close()
    }

    /** Starts one background `release()` and records when it returned. */
    private class CompletableReleaseLatch {
        private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val done = AtomicInt(0)
        val returned: Boolean get() = done.value == 1

        fun start(engine: AvPlayerEngine) {
            scope.async {
                engine.release()
                done.value = 1
            }
        }

        fun close() {
            scope.cancel()
        }
    }
}
