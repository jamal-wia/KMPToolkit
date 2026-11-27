package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemStatusUnknown
import platform.Foundation.NSThread

/**
 * Unit I, round 2 (attack characters lifecycle-chaos and concurrency-storm): tries to reopen round 1's three fixes
 * (value-equal listener, value-equal teardown hook, cancelled load) and attacks the lifecycle from several threads.
 * Every test names the `PlaybackEngine` / `PlaybackEngineListener` / `AvPlayerEngine` KDoc sentence it checks.
 */
@OptIn(ToolkitInternalApi::class, DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class, ExperimentalForeignApi::class)
class AvPlayerEngineLifecycleChaosAdvI2Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    private suspend fun AvPlayerEngine.itemOnMain(): AVPlayerItem =
        withContext(Dispatchers.Main) { checkNotNull(loadedItem) { "no item loaded" } }

    private suspend fun AvPlayerEngine.playerOnMain(): AVPlayer =
        withContext(Dispatchers.Main) { checkNotNull(loadedPlayer) { "no player loaded" } }

    private suspend fun drainMain() {
        repeat(5) { withContext(Dispatchers.Main) { } }
    }

    private fun countTearDowns(engine: AvPlayerEngine): AtomicInt {
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        return tearDowns
    }

    /** A listener that is `equals()` to every other [ValueListener]; [tag] says which instance heard. */
    private class ValueListener(
        private val tag: String,
        private val log: MutableStateFlow<List<String>>,
        private val onCompletedHook: () -> Unit = {},
    ) : PlaybackEngineListener {
        override fun equals(other: Any?): Boolean = other is ValueListener
        override fun hashCode(): Int = 7

        override fun onCompleted() {
            log.update { it + "completed:$tag" }
            onCompletedHook()
        }

        override fun onFailed(cause: Throwable) {
            log.update { it + "failed:$tag" }
        }

        override fun onBufferingChanged(isBuffering: Boolean) {
            log.update { it + "buffering:$tag:$isBuffering" }
        }
    }

    // ---- 1. reopen S1: value-equal listeners in every install shape -----------------------------------------------

    /**
     * `PlaybackEngine.setListener`: "Installs the callback sink for asynchronous events, replacing any previous one."
     * Value-equal listeners are installed from inside the old one's own callback, from a background thread, around a
     * detach, and the same instance twice: each completion is heard by exactly the newest listener, once.
     */
    @Test
    fun valueEqualListenersAreReplacedInEveryInstallShapeAndTheNewestAloneHearsOnce() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log: MutableStateFlow<List<String>> = MutableStateFlow(emptyList())
        engine.load(AudioSource.File(movie.path))
        val item: AVPlayerItem = engine.itemOnMain()

        suspend fun postAndExpect(expected: List<String>, why: String) {
            postPlayedToEnd(item)
            awaitCondition("the completion for: $why") { log.value.size >= expected.size }
            drainMain()
            assertEquals(expected, log.value, why)
        }

        val third = ValueListener("third", log)
        val second = ValueListener("second", log, onCompletedHook = { engine.setListener(third) })
        engine.setListener(ValueListener("first", log))
        engine.setListener(second)
        postAndExpect(listOf("completed:second"), "an equal replacement must hear alone")
        postAndExpect(listOf("completed:second", "completed:third"), "an equal listener installed from inside a report")

        withContext(Dispatchers.Default) { engine.setListener(ValueListener("fourth", log)) }
        postAndExpect(
            listOf("completed:second", "completed:third", "completed:fourth"),
            "an equal listener installed from a background thread",
        )

        val fifth = ValueListener("fifth", log)
        engine.setListener(fifth)
        engine.setListener(fifth)
        postAndExpect(
            listOf("completed:second", "completed:third", "completed:fourth", "completed:fifth"),
            "the same listener installed twice hears once",
        )

        engine.setListener(null)
        engine.setListener(ValueListener("sixth", log))
        postAndExpect(
            listOf("completed:second", "completed:third", "completed:fourth", "completed:fifth", "completed:sixth"),
            "an equal listener installed after a detach",
        )
        engine.release()
    }

    // ---- 2. reopen S2: the teardown hook cell, from a background thread -------------------------------------------

    /**
     * The hook cells share the shape of the listener cell: value-equal function objects installed second from a
     * background thread replace the first, so exactly the installed one counts the teardown.
     */
    @Test
    fun aValueEqualTeardownHookInstalledFromABackgroundThreadReplacesTheFirst() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val firstRan = AtomicInt(0)
        val secondRan = AtomicInt(0)
        engine.tearDownObserver = EqualHook(firstRan)
        withContext(Dispatchers.Default) { engine.tearDownObserver = EqualHook(secondRan) }
        engine.load(AudioSource.File(movie.path))
        engine.release()
        awaitCondition("the teardown hook") { firstRan.value + secondRan.value >= 1 }
        drainMain()
        assertEquals(0, firstRan.value, "the replaced teardown hook ran")
        assertEquals(1, secondRan.value, "control: the installed teardown hook runs once")
    }

    private class EqualHook(private val ran: AtomicInt) : () -> Unit {
        override fun invoke() {
            ran.addAndGet(1)
        }

        override fun equals(other: Any?): Boolean = other is EqualHook
        override fun hashCode(): Int = 3
    }

    // ---- 3. reopen S3: cancelled loads in the window --------------------------------------------------------------

    /**
     * Runs [body] with a load of the fixture whose main-thread body has finished while its caller is still held back,
     * the shape of round 1's S3. The load is `loading`; the last argument lets the held-back caller go.
     */
    private fun withLoadFinishedButCallerBusy(
        engine: AvPlayerEngine,
        body: (loading: Job, extra: CoroutineScope, letGo: () -> Unit) -> Unit,
    ) {
        val caller = newSingleThreadContext("adv-i2-caller")
        val scope = CoroutineScope(SupervisorJob() + caller)
        val extra = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val gate = AtomicInt(0)
        val blockerRunning = AtomicInt(0)
        try {
            val loading: Job = scope.launch { engine.load(AudioSource.File(movie.path)) }
            val blocker: Job = scope.launch {
                blockerRunning.value = 1
                var waits = 0
                while (gate.value == 0) {
                    check(waits++ < BLOCK_WAITS) { "Timed out: the gate" }
                    NSThread.sleepForTimeInterval(BLOCK_WAIT_SECONDS)
                }
            }
            pumpMainUntil("the blocker to hold the caller thread") { blockerRunning.value == 1 }
            pumpMainUntil("the load's main-thread body to finish") { engine.durationMs() > 0L }
            body(loading, extra) {
                gate.value = 1
                pumpMainUntil("the held-back caller to settle") { loading.isCompleted && blocker.isCompleted }
            }
        } finally {
            gate.value = 1
            engine.release()
            extra.cancel()
            scope.cancel()
            caller.close()
            pumpMainSlices(slices = 3) { }
        }
    }

    /**
     * "Cancelled, it leaves nothing loaded" and "load ... discarding anything loaded before": a second load starts
     * while the cancelled first one is still held back after its body; the first is torn down exactly once and the
     * second stays loaded (the cancelled load's cleanup must not take the newer session).
     */
    @Test
    fun aCancelledLoadsCleanupNeverTakesTheSessionOfALaterLoad() {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns: AtomicInt = countTearDowns(engine)
        withLoadFinishedButCallerBusy(engine) { loading: Job, extra: CoroutineScope, letGo: () -> Unit ->
            loading.cancel()
            val second: Deferred<Unit> = extra.async { engine.load(AudioSource.File(movie.path)) }
            pumpMainUntil("the second load to finish") { second.isCompleted }
            second.getCompleted()
            letGo()
            pumpMainUntil("the first session's teardown") { tearDowns.value >= 1 }
            pumpMainSlices(slices = 3) { }
            assertEquals(1, tearDowns.value, "the first (cancelled) session is torn down exactly once")
            assertTrue(engine.hasPlayer, "the second load's session was taken by the first load's cancellation cleanup")
            assertTrue(engine.durationMs() > 0L, "control: the second session still answers its length")
        }
        pumpMainUntil("the final teardown") { tearDowns.value >= 2 }
        assertEquals(2, tearDowns.value, "control: the final release tears the second session down")
    }

    /** A cancellation and a `release()` from another thread at the same time tear the session down exactly once. */
    @Test
    fun aCancellationRacingAReleaseTearsTheSessionDownExactlyOnce() {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns: AtomicInt = countTearDowns(engine)
        withLoadFinishedButCallerBusy(engine) { loading: Job, extra: CoroutineScope, letGo: () -> Unit ->
            val releasing: Deferred<Unit> = extra.async { engine.release() }
            loading.cancel()
            pumpMainUntil("the release") { releasing.isCompleted }
            letGo()
            pumpMainUntil("the teardown") { tearDowns.value >= 1 }
            pumpMainSlices(slices = 3) { }
            assertEquals(1, tearDowns.value, "one session, one teardown, however cancel and release interleave")
            assertFalse(engine.hasPlayer)
        }
        assertEquals(1, tearDowns.value, "control: nothing more to tear down at the end")
    }

    // ---- 4. monitor of a released session --------------------------------------------------------------------------

    /**
     * "Never call the listener after release returns" at the root: the released session's monitor stops. After the
     * teardown ran, no tick polls the released player (the stall hook sees only the new session's player), and the
     * getters answer the new session, not stale values.
     */
    @Test
    fun theMonitorOfAReleasedSessionNeverPollsItsPlayerAgain() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns: AtomicInt = countTearDowns(engine)
        val polled: MutableStateFlow<List<AVPlayer>> = MutableStateFlow(emptyList())
        engine.stalledOf = { player: AVPlayer ->
            polled.update { it + player }
            false
        }
        engine.load(AudioSource.File(movie.path))
        val first: AVPlayer = engine.playerOnMain()
        awaitCondition("three monitor ticks of the first player") { polled.value.count { it === first } >= 3 }

        withContext(Dispatchers.Default) { engine.release() }
        awaitCondition("the teardown") { tearDowns.value == 1 }
        drainMain()
        val afterTeardown: Int = polled.value.count { it === first }
        assertEquals(0L, engine.positionMs(), "a released engine answers 0")
        assertEquals(0L, engine.durationMs(), "a released engine answers 0")

        engine.load(AudioSource.File(movie.path))
        val second: AVPlayer = engine.playerOnMain()
        awaitCondition("three monitor ticks of the second player") { polled.value.count { it === second } >= 3 }
        awaitMonitorIntervals(movie.path)
        assertEquals(afterTeardown, polled.value.count { it === first }, "the released session's monitor kept polling")
        assertTrue(afterTeardown >= 3, "control: the first session was polled while it lived")
        engine.release()
    }

    // ---- 5. release storm from background threads during playback --------------------------------------------------

    /**
     * "release ... must be idempotent" and the release swap is atomic: four threads call `release()` at the same
     * instant on a playing engine. One teardown, nothing loaded, the listener quiet for the dropped item's late
     * notifications, and the engine loads again (control: the listener then hears the next session).
     */
    @Test
    fun fourThreadsReleasingAPlayingEngineAtOnceTearDownOnceAndLeaveItReusable() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns: AtomicInt = countTearDowns(engine)
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(movie.path))
        engine.start()
        val dropped: AVPlayerItem = engine.itemOnMain()
        assertEquals(0, tearDowns.value, "control: nothing is torn down before the storm")

        val ready = AtomicInt(0)
        val go = AtomicInt(0)
        val releasers: List<Deferred<Unit>> = List(RELEASERS) {
            async(Dispatchers.Default) {
                ready.addAndGet(1)
                var spins = 0
                while (go.value == 0) {
                    check(spins++ < SPIN_BOUND) { "Timed out: the start signal" }
                    NSThread.sleepForTimeInterval(BLOCK_WAIT_SECONDS / 4)
                }
                engine.release()
            }
        }
        awaitCondition("every releaser to be parked") { ready.value == RELEASERS }
        go.value = 1
        releasers.awaitAll()
        awaitCondition("the teardown") { tearDowns.value >= 1 }
        drainMain()
        assertEquals(1, tearDowns.value, "$RELEASERS concurrent releases must tear the one session down once")
        assertFalse(engine.hasPlayer)

        postPlayedToEnd(dropped)
        postFailure(dropped, "adv.i2", 1)
        drainMain()
        awaitMonitorIntervals(movie.path)
        assertEquals(emptyList(), log.outcomes, "a notification of the released item reached the listener")

        engine.load(AudioSource.File(movie.path))
        postPlayedToEnd(engine.itemOnMain())
        awaitCondition("the control completion of the reloaded engine") { log.outcomes.isNotEmpty() }
        drainMain()
        assertEquals(listOf("completed"), log.outcomes, "control: the reloaded session reports exactly one completion")
        engine.release()
    }

    // ---- 6. release racing a running listener call: the real monitor, many rounds ----------------------------------

    /**
     * "A call already running on another thread has returned before [release] returns" and "Never call the listener
     * after [release] returns": a real engine whose stall hook flips on every monitor tick reports a buffering change
     * per tick to a slow listener. A background `release()` arrives either while a call is running or after a seeded
     * number of calls; when it returns, no call may be running and none may begin later.
     */
    @Test
    fun aReleaseNeverReturnsInsideAListenerCallAndNoCallBeginsAfterIt() = runPumped {
        val random = Random(SEED)
        repeat(ROUNDS) { round: Int ->
            val engine: AvPlayerEngine = newEngine()
            val flips = AtomicInt(0)
            engine.stalledOf = { _: AVPlayer -> flips.addAndGet(1) % 2 == 0 }
            val calls = AtomicInt(0)
            val inFlight = AtomicInt(0)
            val returned = AtomicInt(0)
            val late = AtomicInt(0)
            engine.setListener(object : PlaybackEngineListener {
                private fun call() {
                    calls.addAndGet(1)
                    inFlight.addAndGet(1)
                    if (returned.value == 1) late.addAndGet(1)
                    NSThread.sleepForTimeInterval(SLOW_CALL_SECONDS)
                    inFlight.addAndGet(-1)
                }

                override fun onCompleted() = call()
                override fun onFailed(cause: Throwable) = call()
                override fun onBufferingChanged(isBuffering: Boolean) = call()
            })
            engine.load(AudioSource.File(movie.path))
            val inCallMode: Boolean = round % 2 == 0
            val wantedCalls: Int = 2 + random.nextInt(3)
            awaitCondition("round $round (seed $SEED): the listener to be called") {
                if (inCallMode) inFlight.value == 1 else calls.value >= wantedCalls
            }
            withContext(Dispatchers.Default) { engine.release() }
            returned.value = 1
            val stillRunning: Int = inFlight.value
            assertEquals(0, stillRunning, "round $round (seed $SEED): release() returned inside a running listener call")
            awaitMonitorIntervals(movie.path)
            assertEquals(0, late.value, "round $round (seed $SEED): a listener call began after release() returned")
            assertTrue(calls.value >= 1, "control: round $round reported something while it lived")
        }
    }

    // ---- 7. the other methods do not wait for a release that waits for a listener call -----------------------------

    /**
     * "Every method except [load] returns without waiting for native work" and `release()` waits only for a listener
     * call already running: while main is held inside a listener call and a background `release()` waits for it,
     * every other method still returns at once (none of them takes the callback lock).
     */
    @Test
    fun everyOtherMethodReturnsWhileAReleaseWaitsForARunningListenerCall() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val flips = AtomicInt(0)
        engine.stalledOf = { _: AVPlayer -> flips.addAndGet(1) % 2 == 0 }
        val inCall = AtomicInt(0)
        val gate = AtomicInt(0)
        val calls = AtomicInt(0)
        engine.setListener(object : PlaybackEngineListener {
            override fun onCompleted() = Unit
            override fun onFailed(cause: Throwable) = Unit
            override fun onBufferingChanged(isBuffering: Boolean) {
                if (calls.addAndGet(1) != 1) return
                inCall.value = 1
                var spins = 0
                while (gate.value == 0) {
                    check(spins++ < SPIN_BOUND) { "Timed out: the listener gate" }
                    NSThread.sleepForTimeInterval(BLOCK_WAIT_SECONDS)
                }
            }
        })
        engine.load(AudioSource.File(movie.path))
        awaitCondition("main to sit inside a listener call") { inCall.value == 1 }

        val releaseDone = AtomicInt(0)
        val releasing: Deferred<Unit> = async(Dispatchers.Default) {
            engine.release()
            releaseDone.value = 1
        }
        val others: Deferred<Unit> = async(Dispatchers.Default) {
            withTimeout(OTHERS_BOUND_MS) {
                engine.start()
                engine.pause()
                engine.seekTo(500)
                engine.setSpeed(1.5f)
                engine.setVolume(0.5f)
                engine.setLooping(true)
                engine.setListener(null)
                engine.positionMs()
                engine.durationMs()
            }
        }
        others.await()
        assertEquals(0, releaseDone.value, "control: release() is still waiting for the running call")
        gate.value = 1
        releasing.await()
        assertFalse(engine.hasPlayer)
        assertEquals(1, calls.value, "the held call is the only call that was made")
    }

    // ---- 8. reentrant release from inside a report -----------------------------------------------------------------

    /**
     * "The listener may be called ... from inside one of these calls": a listener that releases the engine from inside
     * `onBufferingChanged(true)` ends the session: the next tick reports nothing, one teardown, and a later load is
     * heard by a new listener (control).
     */
    @Test
    fun aReleaseFromInsideAReportEndsTheReportsOfThatSession() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns: AtomicInt = countTearDowns(engine)
        val flips = AtomicInt(0)
        engine.stalledOf = { _: AVPlayer -> flips.addAndGet(1) % 2 == 0 }
        val log = EventLog()
        engine.setListener(object : PlaybackEngineListener {
            override fun onCompleted() = log.onCompleted()
            override fun onFailed(cause: Throwable) = log.onFailed(cause)
            override fun onBufferingChanged(isBuffering: Boolean) {
                log.onBufferingChanged(isBuffering)
                engine.release()
            }
        })
        engine.load(AudioSource.File(movie.path))
        awaitCondition("the first report") { log.all.isNotEmpty() }
        awaitCondition("the teardown") { tearDowns.value >= 1 }
        awaitMonitorIntervals(movie.path)
        assertEquals(listOf("buffering:true"), log.all, "a released session reported again")
        assertEquals(1, tearDowns.value, "one teardown for the session released from inside its report")
        assertFalse(engine.hasPlayer)

        val next = EventLog()
        engine.setListener(next)
        engine.load(AudioSource.File(movie.path))
        awaitCondition("control: the new session is reported to the new listener") { next.all.isNotEmpty() }
        assertEquals(listOf("buffering:true"), log.all, "the old listener heard the new session")
        engine.release()
    }

    // ---- 9. seeks then release then reload -------------------------------------------------------------------------

    /**
     * "release frees the loaded source": a burst of seeks followed by a release (same thread, so the seeks belong to
     * the first session) leaves the next session at 0, not at the old seek target, and no completion of the old
     * seeks touches it.
     */
    @Test
    fun seeksOfAReleasedSessionNeverMoveTheNextSession() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns: AtomicInt = countTearDowns(engine)
        engine.load(AudioSource.File(movie.path))
        assertEquals(0L, engine.positionMs(), "control: a fresh session starts at 0")
        withContext(Dispatchers.Default) {
            repeat(SEEKS) { engine.seekTo(1_500L) }
            assertEquals(1_500L, engine.positionMs(), "control: the seek hold shows the target")
            engine.release()
        }
        awaitCondition("the teardown") { tearDowns.value == 1 }
        engine.load(AudioSource.File(movie.path))
        drainMain()
        awaitMonitorIntervals(movie.path)
        assertEquals(0L, engine.positionMs(), "the old session's seek target leaked into the next session")
        engine.release()
    }

    // ---- 10. many cycles of mixed outcomes with counted teardowns --------------------------------------------------

    /**
     * Re-initialisation after release, many times, with every way a load can end (success then replaced, success then
     * released from another thread, cancelled while waiting, released from another thread while waiting, failed). Each
     * cycle creates exactly one session, so exactly one teardown per cycle must have happened at the end; nothing is
     * loaded; no player of any cycle is polled any more.
     */
    @Test
    fun manyMixedCyclesTearDownExactlyOncePerSessionAndLeaveNothingPolling() = runPumped {
        val random = Random(SEED)
        val engine: AvPlayerEngine = newEngine()
        val tearDowns: AtomicInt = countTearDowns(engine)
        val parked = AtomicInt(0)
        val polled = AtomicInt(0)
        engine.itemStatusOf = { item: AVPlayerItem ->
            if (parked.value == 1) AVPlayerItemStatusUnknown else item.status
        }
        engine.stalledOf = { _: AVPlayer ->
            polled.addAndGet(1)
            false
        }
        val log = EventLog()
        engine.setListener(log)
        val missing = "/nonexistent-adv-i2/none.mov"
        val plan: MutableList<Int> = mutableListOf()
        repeat(CYCLES) { cycle: Int ->
            val kind: Int = random.nextInt(5)
            plan += kind
            when (kind) {
                0 -> engine.load(AudioSource.File(movie.path))
                1 -> {
                    engine.load(AudioSource.File(movie.path))
                    withContext(Dispatchers.Default) { engine.release() }
                }
                2 -> {
                    // Nothing else may be loaded, or "hasPlayer" below could be the previous cycle's session.
                    withContext(Dispatchers.Default) { engine.release() }
                    parked.value = 1
                    val parkedLoad: Deferred<Result<Unit>> =
                        async { runCatching { engine.load(AudioSource.File(movie.path)) } }
                    awaitCondition("cycle $cycle (seed $SEED, plan $plan): the parked load holds its session") { engine.hasPlayer }
                    parkedLoad.cancel()
                    parkedLoad.join()
                    parked.value = 0
                    awaitCondition("cycle $cycle (seed $SEED, plan $plan): the cancelled load leaves nothing") { !engine.hasPlayer }
                }
                3 -> {
                    withContext(Dispatchers.Default) { engine.release() }
                    parked.value = 1
                    val parkedLoad: Deferred<Result<Unit>> =
                        async { runCatching { engine.load(AudioSource.File(movie.path)) } }
                    awaitCondition("cycle $cycle (seed $SEED, plan $plan): the parked load holds its session") { engine.hasPlayer }
                    withContext(Dispatchers.Default) { engine.release() }
                    val outcome: Result<Unit> = parkedLoad.await()
                    parked.value = 0
                    assertTrue(outcome.isFailure, "cycle $cycle (seed $SEED, plan $plan): a released load must fail")
                }
                else -> assertTrue(
                    runCatching { engine.load(AudioSource.File(missing)) }.isFailure,
                    "cycle $cycle (seed $SEED, plan $plan): a missing file must fail the load",
                )
            }
            drainMain()
        }
        engine.release()
        awaitCondition("the final teardown (plan $plan)") { tearDowns.value >= CYCLES }
        drainMain()
        assertFalse(engine.hasPlayer, "plan $plan: nothing may stay loaded")
        assertEquals(CYCLES, tearDowns.value, "seed $SEED, plan $plan: one teardown per session")
        val frozen: Int = polled.value
        awaitMonitorIntervals(movie.path)
        assertEquals(frozen, polled.value, "seed $SEED, plan $plan: a session's monitor kept running")
        assertEquals(emptyList(), log.outcomes, "seed $SEED, plan $plan: a cycle reported to the listener")
    }

    private companion object {
        const val SEED: Int = 20_271_127
        const val RELEASERS: Int = 4
        const val ROUNDS: Int = 6
        const val CYCLES: Int = 14
        const val SEEKS: Int = 40
        const val SPIN_BOUND: Int = 20_000
        const val BLOCK_WAITS: Int = 5_000
        const val BLOCK_WAIT_SECONDS: Double = 0.002
        const val SLOW_CALL_SECONDS: Double = 0.02
        const val OTHERS_BOUND_MS: Long = 5_000L
    }
}
