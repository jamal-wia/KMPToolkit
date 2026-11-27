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
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemStatusUnknown
import platform.Foundation.NSThread

/**
 * Unit I, round 2 (lifecycle-chaos, concurrency-storm), second class: notifications of dropped items hammered from a
 * background thread while the engine cycles sessions, a listener swapped from several threads while completions arrive,
 * and releases and loads started from inside the engine's own main-thread callbacks.
 */
@OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class, ExperimentalForeignApi::class)
class AvPlayerEngineReentrancyStormAdvI2Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    private suspend fun AvPlayerEngine.itemOnMain(): AVPlayerItem =
        withContext(Dispatchers.Main) { checkNotNull(loadedItem) { "no item loaded" } }

    private suspend fun drainMain() {
        repeat(5) { withContext(Dispatchers.Main) { } }
    }

    private fun countTearDowns(engine: AvPlayerEngine): AtomicInt {
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        return tearDowns
    }

    /**
     * "Never call the listener after [release] returns, including callbacks queued on a platform thread": a thread posts
     * end and failure notifications for every item the engine has already dropped, without pause, while the engine
     * loads, replaces and releases sessions (seeded mix). Nothing is heard (only dropped items are ever posted); the
     * control is the current item's own completion afterwards, heard exactly once.
     */
    @Test
    fun notificationsOfDroppedItemsHammeredFromAThreadNeverReachTheListener() = runPumped {
        val random = Random(SEED)
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        val dropped: MutableStateFlow<List<AVPlayerItem>> = MutableStateFlow(emptyList())
        val stop = AtomicInt(0)
        val posted = AtomicInt(0)
        val poster: Deferred<Unit> = async(Dispatchers.Default) {
            var next = 0
            while (stop.value == 0) {
                val items: List<AVPlayerItem> = dropped.value
                if (items.isNotEmpty()) {
                    val item: AVPlayerItem = items[next++ % items.size]
                    postPlayedToEnd(item)
                    postFailure(item, "adv.i2", next.toLong())
                    postFailureWithoutError(item)
                    posted.addAndGet(1)
                }
                NSThread.sleepForTimeInterval(POST_PAUSE_SECONDS)
            }
        }
        val plan: MutableList<Boolean> = mutableListOf()
        var live: AVPlayerItem? = null
        repeat(CYCLES) { cycle: Int ->
            engine.load(AudioSource.File(movie.path))
            // The load returned: the item it replaced has been dropped.
            live?.let { replaced: AVPlayerItem -> dropped.update { it + replaced } }
            live = engine.itemOnMain()
            val releaseExplicitly: Boolean = random.nextBoolean()
            plan += releaseExplicitly
            if (releaseExplicitly) {
                withContext(Dispatchers.Default) { engine.release() }
                dropped.update { it + checkNotNull(live) }
                live = null
            }
            if (dropped.value.isNotEmpty()) {
                val before: Int = posted.value
                awaitCondition("cycle $cycle (seed $SEED, plan $plan): the poster to post") { posted.value >= before + 2 }
            }
        }
        engine.load(AudioSource.File(movie.path))
        live?.let { replaced: AVPlayerItem -> dropped.update { it + replaced } }
        val current: AVPlayerItem = engine.itemOnMain()
        stop.value = 1
        poster.await()
        drainMain()
        awaitMonitorIntervals(movie.path)
        assertTrue(posted.value >= CYCLES, "control: the poster posted for dropped items (${posted.value})")
        assertEquals(emptyList(), log.outcomes, "seed $SEED, plan $plan: a notification of a dropped item was heard")

        postPlayedToEnd(current)
        awaitCondition("the control completion") { log.outcomes.isNotEmpty() }
        drainMain()
        assertEquals(listOf("completed"), log.outcomes, "control: the live item completes exactly once")
        engine.release()
    }

    /**
     * `setListener` replaces the sink atomically: three threads keep installing value-equal listeners while a fourth
     * posts completions of the loaded item. Every completion is heard by exactly one listener: none lost, none doubled.
     */
    @Test
    fun listenersSwappedFromThreeThreadsHearEveryCompletionExactlyOnce() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        engine.load(AudioSource.File(movie.path))
        val item: AVPlayerItem = engine.itemOnMain()
        val heard = AtomicInt(0)
        val perListener: MutableStateFlow<Int> = MutableStateFlow(0)

        class Counting : PlaybackEngineListener {
            override fun equals(other: Any?): Boolean = other is Counting
            override fun hashCode(): Int = 11
            override fun onCompleted() {
                heard.addAndGet(1)
            }

            override fun onFailed(cause: Throwable) {
                heard.addAndGet(1000)
            }

            override fun onBufferingChanged(isBuffering: Boolean) {
                heard.addAndGet(1000)
            }
        }
        engine.setListener(Counting())
        val stop = AtomicInt(0)
        val swappers: List<Deferred<Unit>> = List(3) {
            async(Dispatchers.Default) {
                while (stop.value == 0) {
                    engine.setListener(Counting())
                    perListener.update { it + 1 }
                    NSThread.sleepForTimeInterval(POST_PAUSE_SECONDS / 4)
                }
            }
        }
        val posts: Deferred<Unit> = async(Dispatchers.Default) {
            repeat(COMPLETIONS) {
                postPlayedToEnd(item)
                NSThread.sleepForTimeInterval(POST_PAUSE_SECONDS)
            }
        }
        posts.await()
        awaitCondition("every posted completion to be heard (heard ${heard.value} of $COMPLETIONS)") {
            heard.value >= COMPLETIONS
        }
        stop.value = 1
        swappers.awaitAll()
        drainMain()
        awaitMonitorIntervals(movie.path)
        assertEquals(COMPLETIONS, heard.value, "a completion was lost or heard twice while the listener was swapped")
        assertTrue(perListener.value > COMPLETIONS, "control: many listeners were installed meanwhile (${perListener.value})")
        engine.release()
    }

    /**
     * "release ... safe after a failed [load]" and a release from the main thread itself: the status hook (it runs on
     * main, inside the load's poll) releases the engine. The load fails, exactly one teardown, nothing loaded, and the
     * same engine loads again (control).
     */
    @Test
    fun aReleaseFromTheMainThreadInsideTheLoadPollEndsTheLoadWithOneTeardown() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns: AtomicInt = countTearDowns(engine)
        val releasedOnMain = AtomicInt(0)
        val onMainThread = AtomicInt(0)
        engine.itemStatusOf = { _: AVPlayerItem ->
            if (NSThread.isMainThread) onMainThread.addAndGet(1)
            if (releasedOnMain.addAndGet(1) == 1) engine.release()
            AVPlayerItemStatusUnknown
        }
        val outcome: Result<Unit> = runCatching { engine.load(AudioSource.File(movie.path)) }
        assertTrue(outcome.isFailure, "a load released from inside its own poll must fail")
        assertTrue(onMainThread.value >= 1, "control: the hook ran on the main thread")
        drainMain()
        assertEquals(1, tearDowns.value, "exactly one teardown for the session released on main")
        assertFalse(engine.hasPlayer)

        engine.itemStatusOf = { item: AVPlayerItem -> item.status }
        engine.load(AudioSource.File(movie.path))
        assertTrue(engine.hasPlayer, "control: the engine loads again")
        assertTrue(engine.durationMs() > 0L)
        engine.release()
        awaitCondition("the control teardown") { tearDowns.value == 2 }
    }

    /**
     * "The listener may be called ... from inside one of these calls": a listener that starts a new `load` from inside
     * `onBufferingChanged` (inline on main, so the load's first `release()` runs inside the report) ends the old
     * session with one teardown and the new load succeeds.
     */
    @Test
    fun aLoadStartedFromInsideAReportReplacesTheReportingSessionAndSucceeds() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns: AtomicInt = countTearDowns(engine)
        val flips = AtomicInt(0)
        engine.stalledOf = { _: AVPlayer -> flips.addAndGet(1) % 2 == 0 }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val started = AtomicInt(0)
        val reload: MutableStateFlow<Job?> = MutableStateFlow(null)
        engine.setListener(object : PlaybackEngineListener {
            override fun onCompleted() = Unit
            override fun onFailed(cause: Throwable) = Unit
            override fun onBufferingChanged(isBuffering: Boolean) {
                if (started.addAndGet(1) != 1) return
                // Once, from the first report: the stall hook stops flipping so the new session stays quiet.
                engine.stalledOf = { _: AVPlayer -> false }
                reload.value = scope.launch { engine.load(AudioSource.File(movie.path)) }
            }
        })
        try {
            engine.load(AudioSource.File(movie.path))
            awaitCondition("the report that starts the reload") { started.value >= 1 }
            awaitCondition("the reload job to exist") { reload.value != null }
            val loading: Job = checkNotNull(reload.value)
            loading.join()
            assertFalse(loading.isCancelled, "the reload started from inside a report failed")
            drainMain()
            assertEquals(1, tearDowns.value, "the replaced session is torn down once")
            assertTrue(engine.hasPlayer, "the reload's session is loaded")
            assertTrue(engine.durationMs() > 0L, "control: the reloaded session knows its length")
            assertEquals(1, started.value, "control: the listener was told only once")
        } finally {
            engine.release()
            scope.cancel()
        }
    }

    /**
     * "A call already running on another thread has returned before [release] returns" with a REAL completion: the
     * natural end of a short item reaches a slow listener; a background `release()` that arrives while that call runs
     * waits for it, the completion is reported once, and nothing is reported afterwards.
     */
    @Test
    fun aNaturalCompletionRunningInTheListenerHoldsAReleaseUntilItReturns() = runPumped {
        val shortMovie: SilentMovieFixture = withContext(Dispatchers.Main) { SilentMovieFixture.create(durationMs = 500) }
        try {
            val engine: AvPlayerEngine = newEngine()
            val inFlight = AtomicInt(0)
            val completions = AtomicInt(0)
            val returned = AtomicInt(0)
            val late = AtomicInt(0)
            engine.setListener(object : PlaybackEngineListener {
                override fun onCompleted() {
                    completions.addAndGet(1)
                    inFlight.addAndGet(1)
                    if (returned.value == 1) late.addAndGet(1)
                    NSThread.sleepForTimeInterval(SLOW_CALL_SECONDS)
                    inFlight.addAndGet(-1)
                }

                override fun onFailed(cause: Throwable) = Unit
                override fun onBufferingChanged(isBuffering: Boolean) = Unit
            })
            engine.load(AudioSource.File(shortMovie.path))
            engine.start()
            awaitCondition("the natural completion to reach the listener") { inFlight.value == 1 }
            withContext(Dispatchers.Default) { engine.release() }
            returned.value = 1
            assertEquals(0, inFlight.value, "release() returned inside the running completion call")
            awaitMonitorIntervals(shortMovie.path)
            assertEquals(1, completions.value, "the natural end must be reported exactly once")
            assertEquals(0, late.value, "a call began after release() returned")
        } finally {
            withContext(Dispatchers.Main) { shortMovie.delete() }
        }
    }

    private companion object {
        const val SEED: Int = 20_271_128
        const val CYCLES: Int = 8
        const val COMPLETIONS: Int = 60
        const val POST_PAUSE_SECONDS: Double = 0.001
        const val SLOW_CALL_SECONDS: Double = 0.03
    }
}
