package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.concurrent.AtomicInt
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem

/**
 * Unit I, round 5 (concurrency-storm on the reworked load and release fencing). Sentences: docs 05 (iOS) "A `release()` or
 * `unload()` during a load ends it at once and frees the `AVPlayer`"; `PlaybackEngine` "release takes the loaded source out
 * of service before it returns and keeps the engine reusable", "Never call the listener after release returns",
 * "load after release must work", "[durationMs], [positionMs] ... return 0 when unknown, never a negative value".
 */
@OptIn(ToolkitInternalApi::class)
class AvPlayerEngineStormAdvI5Test {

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

    /**
     * One loader plus three hammering threads (release, seek, transport and settings calls, getters), main turning.
     * After the last release nothing is loaded, nothing polls any more, the listener hears nothing more, and the engine
     * loads again. Seed in every message.
     */
    @Test
    fun aSeededStormOfReleasesAndCallsAroundLoadsLeavesNothingPollingAndTheEngineReusable() = runPumpedLong {
        val seed = 20_271_205
        val random = Random(seed)
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        val polls = AtomicInt(0)
        engine.itemStatusOf = { item: AVPlayerItem ->
            polls.addAndGet(1)
            item.status
        }
        engine.stalledOf = { _: AVPlayer ->
            polls.addAndGet(1)
            false
        }
        val releasing = AtomicInt(0)
        val negative = AtomicInt(0)
        var succeeded = 0
        var failed = 0
        repeat(LOADS) { cycle: Int ->
            val calm: Boolean = random.nextBoolean()
            releasing.value = if (calm) 0 else 1
            val cancelEarly: Boolean = !calm && random.nextBoolean()
            // A bounded script per hammer and cycle (an unbounded loop would flood the main queue with dispatched blocks).
            val hammers: List<Deferred<Unit>> = List(HAMMERS) {
                val own = Random(random.nextInt())
                async(Dispatchers.Default) {
                    repeat(OPS_PER_CYCLE) {
                        when (own.nextInt(9)) {
                            0, 1 -> if (releasing.value == 1) engine.release()
                            2 -> engine.seekTo(own.nextLong(0L, 2_000L))
                            3 -> engine.start()
                            4 -> engine.pause()
                            5 -> engine.setSpeed(0.5f + own.nextInt(4) * 0.5f)
                            6 -> engine.setVolume(own.nextFloat())
                            7 -> engine.setLooping(own.nextBoolean())
                            else -> if (engine.positionMs() < 0L || engine.durationMs() < 0L) negative.addAndGet(1)
                        }
                        kotlinx.coroutines.yield()
                    }
                }
            }
            val load: Deferred<Result<Unit>> = async { runCatching { engine.load(AudioSource.File(movie.path)) } }
            if (cancelEarly) load.cancel()
            // Never getCompleted() a cancelled Deferred; the outcome is awaited as a Result of the inner runCatching.
            val settled: Result<Result<Unit>>? = withTimeoutOrNull(8_000L) { runCatching { load.await() } }
            assertNotNull(settled, "seed $seed cycle $cycle (calm $calm, early cancel $cancelEarly): the load never ended")
            val outcome: Result<Unit>? = settled.getOrNull()
            if (outcome == null || outcome.isFailure) failed++ else succeeded++
            assertNotNull(withTimeoutOrNull(8_000L) { hammers.awaitAll() }, "seed $seed cycle $cycle: a hammer never returned")
            if (calm) {
                // Nobody released or cancelled it: the transport and settings calls around it must not end a load.
                assertTrue(outcome != null && outcome.isSuccess, "seed $seed cycle $cycle: a calm load failed: ${outcome?.exceptionOrNull()}")
            }
        }
        assertEquals(0, negative.value, "seed $seed: a getter returned a negative value during the storm")
        assertEquals(LOADS, succeeded + failed, "seed $seed: every load ended")
        assertTrue(succeeded > 0 && failed > 0, "control: the storm produced both outcomes (ok $succeeded, failed $failed)")
        engine.release()
        val heard: Int = log.all.size
        assertFalse(engine.hasPlayer, "seed $seed: nothing may stay loaded after the last release")
        awaitMonitorIntervals(movie.path)
        val frozen: Int = polls.value
        awaitMonitorIntervals(movie.path)
        assertEquals(frozen, polls.value, "seed $seed: a session of the storm kept polling after the last release")
        assertEquals(heard, log.all.size, "seed $seed: the listener heard something after the last release returned")
        assertEquals(0L, engine.positionMs())
        engine.load(AudioSource.File(movie.path))
        assertNotNull(engine.loadedPlayer, "seed $seed: the engine loads again after the storm")
        engine.release()
    }

    private companion object {
        const val STALE_LOADS: Int = 6
        const val HAMMERS: Int = 3
        const val LOADS: Int = 24
        const val OPS_PER_CYCLE: Int = 40
    }
}
