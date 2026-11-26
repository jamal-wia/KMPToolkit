package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.concurrent.AtomicInt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusUnknown
import platform.AVFoundation.rate
import platform.AVFoundation.status
import platform.Foundation.NSNotification
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSThread
import platform.Foundation.NSUUID

/**
 * Breaker review, round 1, group grp-d (ticket 7.0.0, iOS audio engine). Tests that try to break [AvPlayerEngine]'s
 * session swap, ordered main-thread dispatch, failure and stall reporting, looping restart and speed memory, derived
 * from the `PlaybackEngine` contract (PLAN 3.2.2), PLAN 5.5 (D1, D2, D4, seek hold, looping) and PLAN 6.6 (phone
 * engine attacks). Real AVFoundation over the generated silent movie (advice-1); the two internal hooks only where no
 * local item can produce the value.
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalCoroutinesApi::class)
class AvPlayerEngineBreakerR1Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    /** Runs [block] on a background thread while the main (test) thread waits without turning its queue. */
    private fun <T> onBackgroundWhileMainIsBlocked(block: () -> T): T {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val result: Deferred<T> = scope.async { block() }
            return runBlocking { withTimeout(5_000L) { result.await() } }
        } finally {
            scope.cancel()
        }
    }

    private suspend fun AvPlayerEngine.rateOnMain(): Float =
        withContext(Dispatchers.Main) { checkNotNull(loadedPlayer) { "no player loaded" }.rate }

    private suspend fun AvPlayerEngine.itemOnMain(): AVPlayerItem =
        withContext(Dispatchers.Main) { checkNotNull(loadedItem) { "no item loaded" } }

    /**
     * Returns once every notification block already queued on the main operation queue has run: a marker posted from
     * this thread after them is delivered to the same serial queue, after them.
     */
    private suspend fun drainMainNotifications() {
        val delivered = AtomicInt(0)
        val name = "kmptoolkit.breaker.marker." + NSUUID().UUIDString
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

    // --- D4 / PLAN 6.6: release from a background thread during a load -------------------------------------------

    /**
     * A load parked on its hop to the main queue (after its own `release()`, before it installs its session) is in
     * flight for its caller. A `release()` from another thread in that window must still end it: otherwise the load
     * succeeds after `release()` returned, and its monitor and observers call the listener afterwards.
     */
    @Test
    fun aReleaseFromABackgroundThreadBeforeTheLoadReachesTheMainThreadEndsTheLoad() {
        val engine: AvPlayerEngine = newEngine()
        // Unconfined: the load runs on this (main) thread up to its withContext(Dispatchers.Main), which is dispatched to
        // the main queue; the main queue does not turn until this test pumps it.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val loading: Deferred<Result<Unit>> =
                scope.async { runCatching { engine.load(AudioSource.File(movie.path)) } }
            // Control: the load is in flight and holds no session yet, the window under attack.
            assertFalse(loading.isCompleted, "the load finished synchronously; the window was not reached")
            assertFalse(engine.hasPlayer, "the load installed its session before the main queue turned")

            onBackgroundWhileMainIsBlocked { engine.release() }
            pumpMainUntil("the released load to settle") { loading.isCompleted }

            val outcome: Result<Unit> = loading.getCompleted()
            val leftLoaded: Boolean = engine.hasPlayer
            assertTrue(
                outcome.isFailure && !leftLoaded,
                "a load released from another thread while in flight succeeded anyway " +
                    "(load ${if (outcome.isSuccess) "returned" else "threw"}, session held: $leftLoaded)",
            )
        } finally {
            engine.release()
            scope.cancel()
            pumpMainSlices(slices = 3) { }
        }
    }

    /** Two `release()` calls racing from two threads tear the session down exactly once, on main. */
    @Test
    fun releaseRacingFromTwoThreadsTearsDownExactlyOnceOnMain() {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns: MutableStateFlow<List<Boolean>> = MutableStateFlow(emptyList())
        engine.tearDownObserver = { tearDowns.update { it + NSThread.isMainThread } }
        runPumped { engine.load(AudioSource.File(movie.path)) }
        assertTrue(engine.hasPlayer, "control: a session is held")

        onBackgroundWhileMainIsBlocked { engine.release() }
        engine.release()
        pumpMainUntil("the teardown") { tearDowns.value.isNotEmpty() }
        pumpMainSlices(slices = 5) { }

        assertEquals(listOf(true), tearDowns.value, "the session must be torn down exactly once, on the main thread")
        assertFalse(engine.hasPlayer)
    }

    // --- onMain ordering and the queued counter ----------------------------------------------------------------------

    /** A main-thread `pause()` must not overtake a `start()` another thread queued a moment earlier. */
    @Test
    fun aMainThreadPauseNeverOvertakesAStartQueuedEarlierFromAnotherThread() {
        val engine: AvPlayerEngine = newEngine()
        runPumped { engine.load(AudioSource.File(movie.path)) }

        onBackgroundWhileMainIsBlocked { engine.start() } // queued: the main queue has not turned
        engine.pause() // on main, with the start still queued
        pumpMainSlices(slices = 5) { }

        val rate: Float = checkNotNull(engine.loadedPlayer).rate
        assertEquals(0f, rate, "the pause ran before the earlier start, so the player kept playing")
        engine.release()
    }

    /** A main-thread `start()` must not overtake a `pause()` another thread queued a moment earlier. */
    @Test
    fun aMainThreadStartNeverOvertakesAPauseQueuedEarlierFromAnotherThread() {
        val engine: AvPlayerEngine = newEngine()
        runPumped { engine.load(AudioSource.File(movie.path)) }

        onBackgroundWhileMainIsBlocked { engine.pause() } // queued
        engine.start() // on main, with the pause still queued
        pumpMainSlices(slices = 3) { }

        val rate: Float = checkNotNull(engine.loadedPlayer).rate
        assertTrue(rate > 0f, "the start ran before the earlier pause, so the player is paused: rate $rate")
        engine.release()
    }

    // --- Speed memory of start() --------------------------------------------------------------------------------------

    /** A speed set while paused neither resumes the player nor is lost; the next start plays at it. */
    @Test
    fun aSpeedSetWhilePausedNeitherResumesThePlayerNorIsLost() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        engine.load(AudioSource.File(movie.path))

        engine.start()
        assertTrue(engine.rateOnMain() > 0f, "control: start plays")
        engine.setSpeed(2f)
        assertEquals(2f, engine.rateOnMain(), "a speed set while playing applies at once")
        engine.pause()
        assertEquals(0f, engine.rateOnMain(), "control: pause stops")
        engine.setSpeed(0.5f)
        assertEquals(0f, engine.rateOnMain(), "a speed set while paused resumed the player")
        engine.start()
        assertEquals(0.5f, engine.rateOnMain(), "start must play at the speed remembered while paused")
        engine.release()
    }

    // --- Looping restart ----------------------------------------------------------------------------------------------

    /**
     * The end of a looping source can be queued on the main operation queue when the app pauses (the pause runs
     * first). Restarting must then not resume playback: the player says Paused and stops polling, so audio playing on
     * would be invisible to it. `MediaPlayer.isLooping` (Android) never resumes a paused player either.
     */
    @Test
    fun aLoopingEndThatArrivesAfterAPauseDoesNotResumePlayback() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.setLooping(true)
        engine.load(AudioSource.File(movie.path))
        val item: AVPlayerItem = engine.itemOnMain()

        engine.start()
        assertTrue(engine.rateOnMain() > 0f, "control: start plays")
        engine.pause()
        assertEquals(0f, engine.rateOnMain(), "control: pause stops")

        postPlayedToEnd(item) // the end AVFoundation queued just before the pause ran
        drainMainNotifications()

        assertEquals(0f, engine.rateOnMain(), "the looping restart resumed a player the app had paused")
        assertEquals(emptyList(), log.outcomes, "a looping end must not complete")
        engine.release()
    }

    // --- D1: at most once per session, never while loading ---------------------------------------------------------

    /** The notification path first, then the late status: still exactly one report (the reverse of the executor's order). */
    @Test
    fun aPostedFailureThenALateFailedStatusIsReportedExactlyOnce() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(movie.path))
        val item: AVPlayerItem = engine.itemOnMain()

        postFailure(item, "GrpDBreaker", 21L)
        drainMainNotifications()
        assertEquals(1, log.outcomes.count { it.startsWith("failed:") }, "control: the posted failure was reported")

        val consulted = AtomicInt(0)
        engine.itemStatusOf = { _: AVPlayerItem ->
            consulted.addAndGet(1)
            AVPlayerItemStatusFailed
        }
        awaitCondition("five monitor ticks reading the failed status") { consulted.value >= 5 }

        val failures: List<String> = log.outcomes.filter { it.startsWith("failed:") }
        assertEquals(1, failures.size, "the failure was reported more than once: ${log.outcomes}")
        assertTrue(failures[0].contains("GrpDBreaker 21"), failures[0])
        engine.release()
    }

    /**
     * `PlaybackEngineListener.onFailed`: "An engine must not call it while `load` is still running — a load failure is
     * thrown from `load`." The engine observes the failure notification from the moment the session is installed,
     * before the item is ready. A failure that arrives then must not reach the listener during the load, and must not
     * be lost either: the load throws it, or it is reported after the load returned.
     */
    @Test
    fun aFailureNotificationWhileTheLoadIsRunningIsNotReportedThroughTheListener() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        val ready = AtomicInt(0)
        engine.itemStatusOf = { item: AVPlayerItem -> if (ready.value == 1) item.status else AVPlayerItemStatusUnknown }
        val loading: Deferred<Result<Unit>> = async { runCatching { engine.load(AudioSource.File(movie.path)) } }
        awaitCondition("the load to hold its session") { engine.hasPlayer }
        val item: AVPlayerItem = engine.itemOnMain()

        postFailure(item, "GrpDBreaker", 31L)
        drainMainNotifications()
        val duringLoad: List<String> = log.outcomes
        val stillLoading: Boolean = !loading.isCompleted

        ready.value = 1
        val outcome: Result<Unit> = loading.await()
        drainMainNotifications()

        assertTrue(stillLoading, "control: the load was still running when the failure arrived")
        assertEquals(emptyList(), duringLoad, "onFailed was called while load() was still running")
        assertTrue(
            outcome.isFailure || log.outcomes.any { it.startsWith("failed:") },
            "the failure that arrived during the load was lost: load returned and nothing was reported",
        )
        engine.release()
    }

    // --- D1 / D2 after release: the dropped session's monitor, over many monitor intervals --------------------------

    /**
     * The executor's "after release" checks sample a few main-queue turns, shorter than one 50 ms monitor interval, so
     * a monitor left running would not be caught. Here a second, live engine's monitor proves that at least five
     * monitor intervals passed while the released one read nothing and reported nothing.
     */
    @Test
    fun theReleasedSessionsMonitorReadsAndReportsNothingAcrossFiveMonitorIntervals() = runPumped {
        val released: AvPlayerEngine = newEngine()
        val log = EventLog()
        released.setListener(log)
        released.load(AudioSource.File(movie.path))
        val reads = AtomicInt(0)
        val broken = AtomicInt(0)
        released.stalledOf = { _: AVPlayer ->
            reads.addAndGet(1)
            broken.value == 1
        }
        released.itemStatusOf = { item: AVPlayerItem ->
            reads.addAndGet(1)
            if (broken.value == 1) AVPlayerItemStatusFailed else item.status
        }
        val live: AvPlayerEngine = newEngine()
        live.load(AudioSource.File(movie.path))
        val liveTicks = AtomicInt(0)
        live.stalledOf = { _: AVPlayer ->
            liveTicks.addAndGet(1)
            false
        }
        awaitCondition("control: the monitor of the engine under test reads the hooks") { reads.value >= 4 }
        val mark: Int = log.all.size

        released.release()
        repeat(3) { withContext(Dispatchers.Main) { } }
        val atRelease: Int = reads.value
        broken.value = 1
        val liveAtRelease: Int = liveTicks.value
        awaitCondition("five monitor intervals of the live engine") { liveTicks.value >= liveAtRelease + 5 }

        assertEquals(atRelease, reads.value, "the released session's monitor kept reading the item")
        assertEquals(emptyList(), log.all.drop(mark), "the released session reported after release")
        live.release()
    }

    /**
     * Re-entrancy: a listener that releases the engine from inside a monitor report (on main, inline) stops every
     * later report of the same tick; the tick reports a stall first and a failure second.
     */
    @Test
    fun aListenerReleasingFromInsideABufferingReportStopsTheFailureOfTheSameTick() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        val calls: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
        engine.setListener(
            object : PlaybackEngineListener {
                override fun onCompleted() {
                    calls.update { it + "completed" }
                }

                override fun onFailed(cause: Throwable) {
                    calls.update { it + "failed" }
                }

                override fun onBufferingChanged(isBuffering: Boolean) {
                    calls.update { it + "buffering:$isBuffering" }
                    if (isBuffering) engine.release()
                }
            },
        )
        engine.load(AudioSource.File(movie.path))
        drainMainNotifications()
        val mark: Int = calls.value.size

        // Both in one switch, read by the same tick: the stall is reported first, then the failed status.
        val broken = AtomicInt(0)
        engine.itemStatusOf = { item: AVPlayerItem -> if (broken.value == 1) AVPlayerItemStatusFailed else item.status }
        engine.stalledOf = { _: AVPlayer -> broken.value == 1 }
        broken.value = 1
        awaitCondition("the stall report and the release it triggers") { !engine.hasPlayer }
        repeat(5) { withContext(Dispatchers.Main) { } }

        assertEquals(listOf("buffering:true"), calls.value.drop(mark), "a report reached the listener after it released")
        assertEquals(1, tearDowns.value, "the session must be torn down exactly once")
    }
}
