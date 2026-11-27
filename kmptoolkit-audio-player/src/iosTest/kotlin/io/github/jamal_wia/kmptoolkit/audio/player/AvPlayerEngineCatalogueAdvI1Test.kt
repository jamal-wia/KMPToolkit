package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.volume
import platform.Foundation.NSThread

/**
 * Unit I, round 1 (attack character catalogue): the PLAN 6.6 phone-group attack list for the iOS engine, one test per
 * item, each worded after the contract sentence it checks (`PlaybackEngine` KDoc and `AvPlayerEngine` KDoc).
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineCatalogueAdvI1Test {

    private lateinit var movie: SilentMovieFixture
    private lateinit var longMovie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
        longMovie = SilentMovieFixture.create(durationMs = 4_000)
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
        longMovie.delete()
    }

    private suspend fun AvPlayerEngine.itemOnMain(): AVPlayerItem =
        withContext(Dispatchers.Main) { checkNotNull(loadedItem) { "no item loaded" } }

    private suspend fun drainMain() {
        repeat(5) { withContext(Dispatchers.Main) { } }
    }

    private fun <T> onBackgroundWhileMainIsBlocked(block: () -> T): T {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val result: Deferred<T> = scope.async { block() }
            return runBlocking { withTimeout(5_000L) { result.await() } }
        } finally {
            scope.cancel()
        }
    }

    private fun tearDownLog(engine: AvPlayerEngine): MutableStateFlow<List<Boolean>> {
        val tearDowns: MutableStateFlow<List<Boolean>> = MutableStateFlow(emptyList())
        engine.tearDownObserver = { tearDowns.update { it + NSThread.isMainThread } }
        return tearDowns
    }

    /**
     * Attack 1: "Never call the listener after release returns" and a stale session: notifications of items that
     * earlier loads replaced never reach the listener; the control proves the current item's still do.
     */
    @Test
    fun notificationsOfItemsReplacedByLaterLoadsNeverReachTheListenerWhileTheCurrentOnesDo() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        val stale: MutableList<AVPlayerItem> = mutableListOf()
        repeat(3) {
            engine.load(AudioSource.File(movie.path))
            stale += engine.itemOnMain()
        }
        val current: AVPlayerItem = stale.removeLast()
        stale.forEach { item: AVPlayerItem ->
            postFailure(item, "adv.i1", 1)
            postPlayedToEnd(item)
            postFailureWithoutError(item)
        }
        drainMain()
        awaitMonitorIntervals(movie.path)
        assertEquals(emptyList(), log.outcomes, "an item replaced by a later load reached the listener")

        postPlayedToEnd(current)
        awaitCondition("the control completion of the current item") { log.outcomes.isNotEmpty() }
        drainMain()
        assertEquals(listOf("completed"), log.outcomes, "control: the current item must report exactly one completion")
        engine.release()
    }

    /** Attack 1b: a failure posted after release for the released item, and a reload, report nothing. */
    @Test
    fun aFailureForTheReleasedItemAndThenAReloadReportsNothingButTheReloadsOwnFailureIsReported() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(movie.path))
        val released: AVPlayerItem = engine.itemOnMain()
        engine.release()
        postFailure(released, "adv.i1", 2)
        engine.load(AudioSource.File(movie.path))
        val next: AVPlayerItem = engine.itemOnMain()
        postFailure(released, "adv.i1", 3)
        drainMain()
        awaitMonitorIntervals(movie.path)
        assertEquals(emptyList(), log.outcomes, "a failure of the released item reached the listener")

        postFailure(next, "adv.i1", 4)
        awaitCondition("the control failure of the reloaded item") { log.outcomes.isNotEmpty() }
        drainMain()
        assertEquals(1, log.outcomes.size, "control: the reloaded item reports its failure once")
        engine.release()
    }

    /**
     * Attack 2 variant: a load B started while load A is still waiting (an unroutable Remote) ends A, succeeds itself,
     * and A's session is torn down exactly once, on main ("load ... discarding anything loaded before").
     */
    @Test
    fun aSecondLoadWhileAnUnroutableOneWaitsEndsTheFirstAndTearsItDownOnce() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns: MutableStateFlow<List<Boolean>> = tearDownLog(engine)
        val first: Deferred<Result<Unit>> =
            async { runCatching { engine.load(AudioSource.Remote("http://10.255.255.1/never.m4a")) } }
        awaitCondition("the first load to hold its session") { engine.hasPlayer }

        engine.load(AudioSource.File(movie.path))
        val firstOutcome: Result<Unit> = withTimeout(10_000L) { first.await() }
        awaitCondition("the teardown of the replaced session") { tearDowns.value.isNotEmpty() }
        drainMain()

        assertTrue(firstOutcome.isFailure, "the replaced load must not succeed")
        assertTrue(engine.hasPlayer, "the second load must hold its session")
        assertTrue(engine.durationMs() > 0L, "the second load must report its length")
        assertEquals(listOf(true), tearDowns.value, "the replaced session must be torn down exactly once, on main")
        engine.release()
        awaitCondition("the teardown of the second session") { tearDowns.value.size == 2 }
    }

    /**
     * Attack 4: "While a seek is pending the position reported is the target" and the target is dropped when the seek
     * completes: after a seek the playhead moves on once playing, it does not stay at the target.
     */
    @Test
    fun theSeekHoldEndsWhenTheSeekCompletesSoAPlayingPlayheadMovesPastTheTarget() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        engine.load(AudioSource.File(longMovie.path))
        engine.seekTo(1_000L)
        assertEquals(1_000L, engine.positionMs(), "the target must be reported at once")
        engine.start()
        awaitCondition("the playhead to pass 1500 ms (position now ${engine.positionMs()})") { engine.positionMs() > 1_500L }
        engine.release()
    }

    /** Attack 4: a pending target of a released session never colours the next session of the same engine. */
    @Test
    fun aSeekThenReleaseThenReloadStartsTheNewSessionAtZero() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        engine.load(AudioSource.File(movie.path))
        engine.seekTo(1_500L)
        assertEquals(1_500L, engine.positionMs(), "control: the target is reported before the release")
        engine.release()
        assertEquals(0L, engine.positionMs(), "a released engine answers 0")
        engine.load(AudioSource.File(movie.path))
        repeat(5) { withContext(Dispatchers.Main) { engine.refreshNow() } }
        assertEquals(0L, engine.positionMs(), "the new session inherited the old session's seek target")
        engine.release()
    }

    /**
     * Attack 5: "setVolume and setLooping apply to the loaded source and to every later one": values set from a
     * background thread while the load is parked on its hop to main are applied by that load.
     */
    @Test
    fun aVolumeAndLoopingSetFromABackgroundThreadBeforeTheLoadReachesMainAreAppliedAndKept() {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val loading: Deferred<Result<Unit>> =
                scope.async { runCatching { engine.load(AudioSource.File(movie.path)) } }
            assertFalse(loading.isCompleted, "control: the load is parked on its hop to main")
            onBackgroundWhileMainIsBlocked {
                engine.setVolume(0.25f)
                engine.setLooping(true)
            }
            pumpMainUntil("the load to finish") { loading.isCompleted }
            assertTrue(loading.getCompleted().isSuccess, "the load failed: ${loading.getCompleted()}")
            val player = checkNotNull(engine.loadedPlayer)
            assertTrue(abs(player.volume - 0.25f) < 0.001f, "the load did not apply the volume: ${player.volume}")

            val item: AVPlayerItem = checkNotNull(engine.loadedItem)
            postPlayedToEnd(item)
            pumpMainSlices(slices = 10) { }
            assertEquals(emptyList(), log.outcomes, "a looping source completed")

            engine.setLooping(false)
            postPlayedToEnd(item)
            pumpMainUntil("the control completion after looping was switched off") { log.outcomes.isNotEmpty() }
            assertEquals(listOf("completed"), log.outcomes)
        } finally {
            engine.release()
            scope.cancel()
            pumpMainSlices(slices = 3) { }
        }
    }

    /** "Failed load leaves nothing": a failing load tears its session down exactly once and a later release adds none. */
    @Test
    fun aFailedLoadTearsDownExactlyOnceOnMainAndALaterReleaseAddsNone() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns: MutableStateFlow<List<Boolean>> = tearDownLog(engine)
        engine.itemStatusOf = { AVPlayerItemStatusFailed }
        val outcome: Result<Unit> = runCatching { engine.load(AudioSource.File(movie.path)) }
        assertTrue(outcome.isFailure, "a load whose item failed must throw")
        assertFalse(engine.hasPlayer, "the failed load left its session behind")
        awaitCondition("the teardown of the failed load") { tearDowns.value.isNotEmpty() }
        engine.release()
        engine.release()
        drainMain()
        assertEquals(listOf(true), tearDowns.value, "a failed load must be torn down exactly once, on main")

        // Control: the counter does count a teardown of a healthy session.
        engine.itemStatusOf = { item: AVPlayerItem -> item.status }
        engine.load(AudioSource.File(movie.path))
        engine.release()
        awaitCondition("the control teardown") { tearDowns.value.size == 2 }
    }

    /** One engine's items never reach another engine's listener. */
    @Test
    fun twoEnginesDoNotHearEachOthersNotifications() = runPumped {
        val one: AvPlayerEngine = newEngine()
        val two: AvPlayerEngine = newEngine()
        val logOne = EventLog()
        val logTwo = EventLog()
        one.setListener(logOne)
        two.setListener(logTwo)
        one.load(AudioSource.File(movie.path))
        two.load(AudioSource.File(movie.path))
        postPlayedToEnd(one.itemOnMain())
        awaitCondition("the control completion of the first engine") { logOne.outcomes.isNotEmpty() }
        drainMain()
        assertEquals(listOf("completed"), logOne.outcomes)
        assertEquals(emptyList(), logTwo.outcomes, "the second engine heard the first engine's item")
        one.release()
        two.release()
    }

    /** A listener replacing itself from inside a report: the next report goes to the new listener only. */
    @Test
    fun aListenerReplacedFromInsideAReportGetsTheNextReportsToTheNewOneOnly() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val later = EventLog()
        val firstCalls = MutableStateFlow(0)
        engine.setListener(
            object : PlaybackEngineListener {
                override fun onCompleted() {
                    firstCalls.update { it + 1 }
                    engine.setListener(later)
                }

                override fun onFailed(cause: Throwable) = Unit
                override fun onBufferingChanged(isBuffering: Boolean) = Unit
            },
        )
        engine.load(AudioSource.File(movie.path))
        val item: AVPlayerItem = engine.itemOnMain()
        postPlayedToEnd(item)
        awaitCondition("the first completion") { firstCalls.value == 1 }
        drainMain()
        postPlayedToEnd(item)
        awaitCondition("the second completion at the new listener") { later.outcomes.isNotEmpty() }
        drainMain()
        assertEquals(1, firstCalls.value, "the replaced listener heard the second completion")
        assertEquals(listOf("completed"), later.outcomes)
        engine.release()
    }

    /**
     * Seeded storm: a sequence (never two at once, alternating threads) of transport and settings calls, then a
     * release from a background thread. After release returns the listener hears nothing more, the session is torn
     * down exactly once on main, and the engine loads again.
     */
    @Test
    fun aSeededSequenceOfCallsFromAlternatingThreadsEndsInOneCleanRelease() = runPumped {
        val seed = 20_261_127
        val random = Random(seed)
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        val tearDowns: MutableStateFlow<List<Boolean>> = tearDownLog(engine)
        engine.load(AudioSource.File(longMovie.path))
        val item: AVPlayerItem = engine.itemOnMain()
        repeat(300) { step: Int ->
            val onMain: Boolean = random.nextBoolean()
            val dispatcher = if (onMain) Dispatchers.Main else Dispatchers.Default
            val op: Int = random.nextInt(7)
            val argument: Long = random.nextLong(0L, 5_000L)
            withContext(dispatcher) {
                when (op) {
                    0 -> engine.seekTo(argument)
                    1 -> engine.start()
                    2 -> engine.pause()
                    3 -> engine.setSpeed(0.5f + (argument % 4) * 0.5f)
                    4 -> engine.setVolume((argument % 11) / 10f)
                    5 -> engine.setLooping(argument % 2L == 0L)
                    else -> check(engine.positionMs() >= 0L && engine.durationMs() >= 0L) {
                        "negative getter (seed $seed, step $step)"
                    }
                }
            }
        }
        withContext(Dispatchers.Default) { engine.release() }
        val atRelease: List<String> = log.all
        postPlayedToEnd(item)
        postFailure(item, "adv.i1", 7)
        awaitMonitorIntervals(movie.path)
        drainMain()
        assertEquals(atRelease, log.all, "the listener was called after release() returned (seed $seed)")
        assertFalse(engine.hasPlayer, "seed $seed: a session survived the release")
        assertEquals(listOf(true), tearDowns.value, "seed $seed: the session must be torn down exactly once, on main")
        assertEquals(0L, engine.positionMs())

        engine.load(AudioSource.File(movie.path))
        assertTrue(engine.durationMs() > 0L, "the engine must load again after the storm")
        engine.release()
    }
}
