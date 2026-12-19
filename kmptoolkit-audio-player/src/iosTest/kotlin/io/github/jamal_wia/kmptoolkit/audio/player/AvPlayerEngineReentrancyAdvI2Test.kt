package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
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
class AvPlayerEngineReentrancyAdvI2Test {

    private lateinit var movie: SilentMovieFixture

    @BeforeTest
    fun setUp() {
        movie = SilentMovieFixture.create()
    }

    @AfterTest
    fun tearDown() {
        movie.delete()
    }

    private suspend fun drainMain() {
        repeat(5) { withContext(Dispatchers.Main) { } }
    }

    private fun countTearDowns(engine: AvPlayerEngine): AtomicInt {
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        return tearDowns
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
        const val SLOW_CALL_SECONDS: Double = 0.03
    }
}
