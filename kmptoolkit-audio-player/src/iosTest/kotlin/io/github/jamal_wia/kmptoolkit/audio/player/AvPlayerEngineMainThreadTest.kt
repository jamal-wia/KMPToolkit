package io.github.jamal_wia.kmptoolkit.audio.player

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
import platform.AVFoundation.AVPlayerItemStatusUnknown
import platform.Foundation.NSThread

/**
 * D4 (PLAN 5.5, 6.3): AVPlayer is touched on the main thread only and `release()` never waits for the
 * main thread (only for a listener call already running there, which returns at once).
 *
 * The test thread is the main thread. While it sits in `runBlocking` it does not turn the main queue, so a block the
 * engine dispatched there provably has not run, and a `release()` that waited for main would never return.
 */
class AvPlayerEngineMainThreadTest {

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
    fun releaseFromABackgroundThreadReturnsAtOnceAndTearsDownOnMain() {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns: MutableStateFlow<List<Boolean>> = MutableStateFlow(emptyList())
        engine.tearDownObserver = { tearDowns.update { it + NSThread.isMainThread } }
        runPumped { engine.load(AudioSource.File(movie.path)) }
        assertTrue(engine.hasPlayer)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val released: Deferred<Unit> = scope.async { engine.release() }
            // Blocks the main thread without turning its queue: a release that waited for main would time out here.
            runBlocking { withTimeout(5_000L) { released.await() } }
        } finally {
            scope.cancel()
        }

        assertFalse(engine.hasPlayer, "the session is swapped out before release returns")
        assertEquals(emptyList(), tearDowns.value, "the teardown ran although the main queue was not turned")
        pumpMainUntil("the teardown on the main queue") { tearDowns.value.isNotEmpty() }
        assertEquals(listOf(true), tearDowns.value, "the teardown must run once, on the main thread")
    }

    @Test
    fun theGettersAnswerWithoutTheMainThreadWhileItIsBusy() {
        val engine: AvPlayerEngine = newEngine()
        runPumped { engine.load(AudioSource.File(movie.path)) }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val answered: Deferred<Pair<Long, Long>> = scope.async { engine.durationMs() to engine.positionMs() }
            val answer: Pair<Long, Long> = runBlocking { withTimeout(5_000L) { answered.await() } }
            assertTrue(answer.first in 1_900L..2_100L, "the 2 s fixture reports its length from the cache: $answer")
            assertEquals(0L, answer.second)
        } finally {
            scope.cancel()
        }
        engine.release()
    }

    @Test
    fun aCompletionAfterReleaseIsDropped() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(movie.path))
        val dropped: AVPlayerItem = withContext(Dispatchers.Main) { checkNotNull(engine.loadedItem) }
        engine.release()
        postPlayedToEnd(dropped)

        engine.load(AudioSource.File(movie.path))
        postFailure(withContext(Dispatchers.Main) { checkNotNull(engine.loadedItem) }, "GrpDTest", 9L) // the marker
        awaitCondition("the marker failure") { log.outcomes.isNotEmpty() }

        val outcomes: List<String> = log.outcomes
        assertEquals(1, outcomes.size, "a completion of the dropped load reached the listener: $outcomes")
        assertTrue(outcomes[0].startsWith("failed:"), outcomes[0])
        engine.release()
    }

    @Test
    fun aReleasedEngineStaysQuietAcrossSeveralMonitorIntervals() {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        runPumped { engine.load(AudioSource.File(movie.path)) }
        engine.release()

        // The pumped slices below span several 50 ms monitor intervals of the dropped session, had it kept running.
        pumpMainSlices(slices = 10) {
            assertEquals(emptyList(), log.all)
            assertEquals(0L, engine.positionMs())
        }
    }

    @Test
    fun releaseFromABackgroundThreadDuringALoadEndsTheLoadAndTearsDownOnceOnMain() = runPumped {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns: MutableStateFlow<List<Boolean>> = MutableStateFlow(emptyList())
        engine.tearDownObserver = { tearDowns.update { it + NSThread.isMainThread } }
        engine.itemStatusOf = { AVPlayerItemStatusUnknown } // the item never becomes ready: the load stays in flight
        val loading: Deferred<Result<Unit>> = async { runCatching { engine.load(AudioSource.File(movie.path)) } }
        awaitCondition("the load to hold its session") { engine.hasPlayer }

        withContext(Dispatchers.Default) { engine.release() }
        val outcome: Result<Unit> = loading.await()

        assertTrue(outcome.isFailure, "a load released while in flight must not succeed")
        assertFalse(engine.hasPlayer, "the released load left its session behind")
        awaitCondition("the teardown on the main queue") { tearDowns.value.isNotEmpty() }
        repeat(5) { withContext(Dispatchers.Main) { } }
        assertEquals(listOf(true), tearDowns.value, "the session must be torn down exactly once, on the main thread")
    }
}
