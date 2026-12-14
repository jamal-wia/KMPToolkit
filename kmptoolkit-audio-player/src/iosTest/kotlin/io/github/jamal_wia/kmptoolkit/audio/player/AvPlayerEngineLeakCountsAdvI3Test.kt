package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.WeakReference
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusUnknown
import platform.Foundation.NSHashTable

/**
 * Unit I, round 3 (resource-starvation): counted resources across hundreds of load/release/cancel cycles.
 * Contract sentences: docs/kmptoolkit-audio-player/05-platform-notes.md (iOS) "A load that fails or is cancelled releases
 * its AVPlayer, item and end-of-item observer at once" and "A `release()` or `unload()` during a load ends it at once and
 * frees the AVPlayer"; `PlaybackEngine` "release frees the loaded source", "Never call the listener after release returns".
 * The native counts are Objective-C weak hash tables (zeroing weak references), so they see the AVFoundation objects
 * themselves, not only their Kotlin wrappers; every count has a control that keeps one session alive.
 */
@OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class, ExperimentalNativeApi::class)
class AvPlayerEngineLeakCountsAdvI3Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    /** Native, zeroing-weak tables of every player and item the cycling engines created. */
    private class Counts {
        val players: NSHashTable = NSHashTable.weakObjectsHashTable()
        val items: NSHashTable = NSHashTable.weakObjectsHashTable()
    }

    private suspend fun drainMain() {
        repeat(5) { withContext(Dispatchers.Main) { } }
    }

    /** Collects until the native tables hold exactly the expected number of live objects, returns the last counts. */
    private suspend fun collectUntil(counts: Counts, players: Int, items: Int): Pair<Int, Int> {
        var alivePlayers = -1
        var aliveItems = -1
        collectGarbageUntil {
            alivePlayers = liveObjects(counts.players)
            aliveItems = liveObjects(counts.items)
            alivePlayers == players && aliveItems == items
        }
        return alivePlayers to aliveItems
    }

    /** Records, on the main thread, the session's player and item of every poll of the engine under test. */
    private fun track(engine: AvPlayerEngine, counts: Counts, parked: AtomicInt? = null, forceFail: AtomicInt? = null) {
        engine.itemStatusOf = { item: AVPlayerItem ->
            counts.items.addObject(item)
            engine.loadedPlayer?.let { player: AVPlayer -> counts.players.addObject(player) }
            when {
                forceFail?.value == 1 -> AVPlayerItemStatusFailed
                parked?.value == 1 -> AVPlayerItemStatusUnknown
                else -> item.status
            }
        }
    }

    /** The control: one live session whose native objects must still be counted after the same collections. */
    private suspend fun keepOneSessionAlive(counts: Counts): AvPlayerEngine {
        val kept: AvPlayerEngine = newEngine()
        kept.load(AudioSource.File(movie.path))
        withContext(Dispatchers.Main) {
            counts.players.addObject(checkNotNull(kept.loadedPlayer))
            counts.items.addObject(checkNotNull(kept.loadedItem))
        }
        return kept
    }

    /**
     * 400 cycles of load, start, seek and a release of one of three kinds (main thread, another thread, replaced by the
     * next load): nothing of any session but the control's survives, every session is torn down exactly once and no
     * monitor of a released session polls again.
     */
    @Test
    fun hundredsOfLoadAndReleaseCyclesLeaveNoPlayerItemOrPollingMonitorBehind() = runPumpedLong {
        val seed = 20261127
        val random = Random(seed)
        val counts = Counts()
        val kept: AvPlayerEngine = keepOneSessionAlive(counts)

        val engine: AvPlayerEngine = newEngine()
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        val polled = AtomicInt(0)
        track(engine, counts)
        engine.stalledOf = { _: AVPlayer ->
            polled.addAndGet(1)
            false
        }
        val kinds = StringBuilder()
        repeat(CYCLES) { cycle: Int ->
            engine.load(AudioSource.File(movie.path))
            engine.start()
            if (random.nextBoolean()) engine.seekTo(random.nextLong(0L, movie.durationMs))
            val kind: Int = random.nextInt(3)
            kinds.append(kind)
            when (kind) {
                0 -> withContext(Dispatchers.Main) { engine.release() }
                1 -> withContext(Dispatchers.Default) { engine.release() }
                else -> Unit // the next load's own release() replaces this session
            }
            check(cycle >= 0)
        }
        // Control for the polling count: a live session is polled while it lives.
        engine.load(AudioSource.File(movie.path))
        val beforeLive: Int = polled.value
        awaitCondition("a live session's monitor ticks") { polled.value >= beforeLive + 3 }
        engine.release()
        awaitCondition("every session torn down (seed $seed, kinds $kinds)") { tearDowns.value >= CYCLES + 1 }
        drainMain()
        assertEquals(CYCLES + 1, tearDowns.value, "each session is torn down exactly once (seed $seed, kinds $kinds)")

        val polledAtRelease: Int = polled.value
        awaitMonitorIntervals(movie.path, intervals = 6)
        assertEquals(polledAtRelease, polled.value, "a released session's monitor polled again (seed $seed)")

        val (alivePlayers: Int, aliveItems: Int) = collectUntil(counts, players = 1, items = 1)
        assertEquals(1, alivePlayers, "native AVPlayers alive after $CYCLES cycles: only the control may live (seed $seed, kinds $kinds)")
        assertEquals(1, aliveItems, "native AVPlayerItems alive after $CYCLES cycles: only the control may live (seed $seed, kinds $kinds)")
        kept.release()
    }

    /**
     * The same for abandoned loads: 400 cycles of a seeded mix of a load cancelled while it waits, a load whose item
     * fails, a load of a missing file and a load released from another thread while it waits.
     */
    @Test
    fun hundredsOfCancelledAndFailedLoadsLeaveNoPlayerOrItemBehind() = runPumpedLong {
        val seed = 20261128
        val random = Random(seed)
        val counts = Counts()
        val kept: AvPlayerEngine = keepOneSessionAlive(counts)

        val engine: AvPlayerEngine = newEngine()
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        val parked = AtomicInt(0)
        val forceFail = AtomicInt(0)
        track(engine, counts, parked, forceFail)
        val plan = StringBuilder()
        repeat(CYCLES) { cycle: Int ->
            val kind: Int = random.nextInt(4)
            plan.append(kind)
            when (kind) {
                0 -> {
                    parked.value = 1
                    val waiting: Deferred<Result<Unit>> = async { runCatching { engine.load(AudioSource.File(movie.path)) } }
                    awaitCondition("cycle $cycle (seed $seed, plan $plan): the parked load holds its session") { engine.hasPlayer }
                    waiting.cancel()
                    waiting.join()
                    parked.value = 0
                }
                1 -> {
                    forceFail.value = 1
                    val outcome: Result<Unit> = runCatching { engine.load(AudioSource.File(movie.path)) }
                    forceFail.value = 0
                    assertTrue(outcome.isFailure, "cycle $cycle (seed $seed, plan $plan): a failed item must fail the load")
                }
                2 -> {
                    val outcome: Result<Unit> = runCatching { engine.load(AudioSource.File("/nonexistent-adv-i3/none.mov")) }
                    assertTrue(outcome.isFailure, "cycle $cycle (seed $seed, plan $plan): a missing file must fail the load")
                }
                else -> {
                    parked.value = 1
                    val waiting: Deferred<Result<Unit>> = async { runCatching { engine.load(AudioSource.File(movie.path)) } }
                    awaitCondition("cycle $cycle (seed $seed, plan $plan): the parked load holds its session") { engine.hasPlayer }
                    withContext(Dispatchers.Default) { engine.release() }
                    val outcome: Result<Unit> = waiting.await()
                    parked.value = 0
                    assertTrue(outcome.isFailure, "cycle $cycle (seed $seed, plan $plan): a released load must not succeed")
                }
            }
            awaitCondition("cycle $cycle (seed $seed, plan $plan): nothing loaded") { !engine.hasPlayer }
        }
        awaitCondition("every session torn down (seed $seed, plan $plan)") { tearDowns.value >= CYCLES }
        drainMain()
        assertEquals(CYCLES, tearDowns.value, "each abandoned or failed load is torn down exactly once (seed $seed, plan $plan)")
        val (alivePlayers: Int, aliveItems: Int) = collectUntil(counts, players = 1, items = 1)
        assertEquals(1, alivePlayers, "native AVPlayers alive after $CYCLES abandoned loads (seed $seed, plan $plan)")
        assertEquals(1, aliveItems, "native AVPlayerItems alive after $CYCLES abandoned loads (seed $seed, plan $plan)")
        kept.release()
    }

    /**
     * 300 engines, each loaded, played, seeked and released, then dropped: none stays reachable (no engine is held by a
     * dispatched block, an observer or a job of its own). Control: the three engines the test keeps are still alive.
     */
    @Test
    fun droppedEnginesBecomeCollectableAfterTheirRelease() = runPumpedLong {
        val weak: MutableList<WeakReference<AvPlayerEngine>> = mutableListOf()
        val keep: MutableList<AvPlayerEngine> = mutableListOf()
        val tearDowns = AtomicInt(0)
        repeat(ENGINES) { index: Int ->
            val engine: AvPlayerEngine = cycleOneEngine(tearDowns)
            weak += WeakReference(engine)
            if (index < 3) keep += engine
        }
        awaitCondition("every engine's session torn down") { tearDowns.value >= ENGINES }
        drainMain()
        collectGarbageUntil { weak.count { ref: WeakReference<AvPlayerEngine> -> ref.value != null } == 3 }
        val alive: Int = weak.count { ref: WeakReference<AvPlayerEngine> -> ref.value != null }
        assertEquals(3, alive, "engines still reachable after release and GC: only the 3 kept ones may be (control)")
        assertEquals(3, keep.size)
    }

    private suspend fun cycleOneEngine(tearDowns: AtomicInt): AvPlayerEngine {
        val engine: AvPlayerEngine = newEngine()
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        engine.setListener(EventLog())
        engine.load(AudioSource.File(movie.path))
        engine.start()
        engine.seekTo(100L)
        engine.release()
        return engine
    }

    /**
     * Observers: after 300 cycles, an end, a failure and a failure without an error posted for every dropped item reach
     * nobody. Control: the same three notifications for the item that is loaded now are heard (one completion, one failure).
     */
    @Test
    fun notificationsOfHundredsOfDroppedItemsReachNobodyWhileTheCurrentOnesAreHeard() = runPumpedLong {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        val seen: MutableStateFlow<List<AVPlayerItem>> = MutableStateFlow(emptyList())
        engine.itemStatusOf = { item: AVPlayerItem ->
            if (seen.value.none { known: AVPlayerItem -> known == item }) seen.update { it + item }
            item.status
        }
        repeat(OBSERVER_CYCLES) {
            engine.load(AudioSource.File(movie.path))
            engine.release()
        }
        awaitCondition("the last teardown") { !engine.hasPlayer }
        drainMain()
        val dropped: List<AVPlayerItem> = seen.value
        assertEquals(OBSERVER_CYCLES, dropped.size, "control: every session's item was recorded")
        dropped.forEach { item: AVPlayerItem ->
            postPlayedToEnd(item)
            postFailure(item, "adv.i3", 7L)
            postFailureWithoutError(item)
        }
        drainMain()
        assertEquals(emptyList(), log.all, "a dropped item's notification reached the listener")

        engine.load(AudioSource.File(movie.path))
        val current: AVPlayerItem = withContext(Dispatchers.Main) { checkNotNull(engine.loadedItem) }
        postPlayedToEnd(current)
        awaitCondition("the current item's completion") { log.outcomes.size == 1 }
        postFailure(current, "adv.i3", 8L)
        awaitCondition("the current item's failure") { log.outcomes.size == 2 }
        drainMain()
        assertEquals(2, log.outcomes.size, "control: exactly one completion and one failure (${log.outcomes})")
        engine.release()
    }

    /**
     * `seekTo` bursts with the seek completions still in flight when the session is released: 60 cycles of 40 seeks (some
     * from another thread) followed at once by a release, the last seek and the release in one main-thread turn, so that
     * at least that completion is outstanding in every cycle. The seek completion blocks hold their session, so a block
     * that AVFoundation never finishes would keep the player and item alive; none may survive (control: the kept session does).
     */
    @Test
    fun seekBurstsReleasedWithTheirCompletionsInFlightLeaveNoPlayerOrItemBehind() = runPumpedLong {
        val seed = 20261129
        val random = Random(seed)
        val counts = Counts()
        val kept: AvPlayerEngine = keepOneSessionAlive(counts)
        val engine: AvPlayerEngine = newEngine()
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        track(engine, counts)
        repeat(SEEK_CYCLES) { cycle: Int ->
            engine.load(AudioSource.File(movie.path))
            engine.start()
            repeat(SEEKS_PER_CYCLE) {
                val target: Long = random.nextLong(0L, movie.durationMs)
                if (random.nextInt(4) == 0) withContext(Dispatchers.Default) { engine.seekTo(target) } else engine.seekTo(target)
            }
            check(engine.positionMs() >= 0L) { "cycle $cycle (seed $seed)" }
            // Every seek queued above has run when this block does, so this one reaches AVPlayer at once, and its
            // completion cannot be delivered on main before the release below.
            withContext(Dispatchers.Main) {
                engine.seekTo(movie.durationMs / 2)
                engine.release()
            }
        }
        awaitCondition("every session torn down (seed $seed)") { tearDowns.value >= SEEK_CYCLES }
        drainMain()
        assertEquals(SEEK_CYCLES, tearDowns.value, "each session torn down exactly once (seed $seed)")
        val (alivePlayers: Int, aliveItems: Int) = collectUntil(counts, players = 1, items = 1)
        assertEquals(1, alivePlayers, "native AVPlayers alive after the seek bursts (seed $seed)")
        assertEquals(1, aliveItems, "native AVPlayerItems alive after the seek bursts (seed $seed)")
        kept.release()
    }

    private companion object {
        const val CYCLES: Int = 400
        const val ENGINES: Int = 300
        const val OBSERVER_CYCLES: Int = 300
        const val SEEK_CYCLES: Int = 60
        const val SEEKS_PER_CYCLE: Int = 40
    }
}
