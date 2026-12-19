package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import platform.AVFoundation.AVPlayer

/**
 * Unit I, round 5 (concurrency-storm on the reworked load and release fencing). Sentences: docs 05 (iOS) "A `release()` or
 * `unload()` during a load ends it at once and frees the `AVPlayer`"; `PlaybackEngine` "release takes the loaded source out
 * of service before it returns and keeps the engine reusable", "Never call the listener after release returns",
 * "load after release must work", "[durationMs], [positionMs] ... return 0 when unknown, never a negative value".
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineStaleLoadsAdvI5Test {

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
     * Six loads in a row, each ended by a release from another thread while the main queue does not turn (the test
     * thread is main and never pumps), the seventh left parked. Every ended load fails at once; when main turns, the six
     * stale bodies tear down what they created once each, the seventh load (not stale) succeeds and nothing of a stale
     * body takes its session.
     */
    @Test
    fun sixLoadsEndedByReleaseWhileMainStandsStillNeverTouchTheSeventhThatFollows() {
        val engine: AvPlayerEngine = newEngine()
        val tearDowns = AtomicInt(0)
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
        val scope = CoroutineScope(SupervisorJob())
        try {
            repeat(STALE_LOADS) { index: Int ->
                val parked: Deferred<Result<Unit>> =
                    scope.async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                        runCatching { engine.load(AudioSource.File(movie.path)) }
                    }
                assertFalse(parked.isCompleted, "control: load $index is parked on its hop to main")
                releaseFromAnotherThread(engine)
                val ended: Result<Unit>? = runBlocking { withTimeoutOrNull(3_000L) { parked.await() } }
                assertTrue(ended != null && ended.isFailure, "load $index was not ended by the release while main stood still")
            }
            assertEquals(0, tearDowns.value, "control: main has not turned, nothing was torn down yet")
            val last: Deferred<Result<Unit>> =
                scope.async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    runCatching { engine.load(AudioSource.File(movie.path)) }
                }
            assertFalse(last.isCompleted, "control: the last load is parked")
            pumpMainUntil("the last load to succeed") { last.isCompleted }
            val outcome: Result<Unit> = runBlocking { last.await() }
            assertTrue(outcome.isSuccess, "the load that follows stale ones failed: ${outcome.exceptionOrNull()}")
            pumpMainSlices(slices = 5) { }
            assertTrue(engine.hasPlayer, "a stale body took the session of the load that followed it")
            assertEquals(STALE_LOADS, tearDowns.value, "each stale body tears down what it created exactly once")
            engine.release()
            pumpMainSlices(slices = 3) { }
            assertEquals(STALE_LOADS + 1, tearDowns.value, "control: the counter counts the last session too")
        } finally {
            engine.release()
            scope.cancel()
            pumpMainSlices(slices = 3) { }
        }
    }

    private companion object {
        const val STALE_LOADS: Int = 6
    }
}
