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
import platform.Foundation.NSThread

/**
 * D4 (PLAN 5.5, 6.3): AVPlayer is touched on the main thread only and `release()` never blocks.
 *
 * The test thread is the main thread. While it sits in `runBlocking` it does not turn the main queue, so a block the
 * engine dispatched there provably has not run, and a `release()` that waited for main would never return.
 */
class AvPlayerEngineMainThreadTest {

    private lateinit var wav: WavFixture

    @BeforeTest
    fun setUp() {
        wav = WavFixture.create()
    }

    @AfterTest
    fun tearDown() {
        wav.delete()
    }

    @Test
    fun releaseFromABackgroundThreadReturnsAtOnceAndTearsDownOnMain() {
        if (!mediaAvailable()) return
        val engine: AvPlayerEngine = newEngine()
        val tearDowns: MutableStateFlow<List<Boolean>> = MutableStateFlow(emptyList())
        engine.tearDownObserver = { tearDowns.update { it + NSThread.isMainThread } }
        runPumped { engine.load(AudioSource.File(wav.path)) }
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
        if (!mediaAvailable()) return
        val engine: AvPlayerEngine = newEngine()
        runPumped { engine.load(AudioSource.File(wav.path)) }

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
    fun aCompletionAfterReleaseIsDropped() = runPumpedWithMedia {
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        engine.load(AudioSource.File(wav.path))
        val dropped: AVPlayerItem = withContext(Dispatchers.Main) { checkNotNull(engine.loadedItem) }
        engine.release()
        postPlayedToEnd(dropped)

        engine.load(AudioSource.File(wav.path))
        postFailure(withContext(Dispatchers.Main) { checkNotNull(engine.loadedItem) }, "GrpDTest", 9L) // the marker
        awaitCondition("the marker failure") { log.outcomes.isNotEmpty() }

        val outcomes: List<String> = log.outcomes
        assertEquals(1, outcomes.size, "a completion of the dropped load reached the listener: $outcomes")
        assertTrue(outcomes[0].startsWith("failed:"), outcomes[0])
        engine.release()
    }

    @Test
    fun aMonitorTickAfterReleaseReportsNothing() {
        if (!mediaAvailable()) return
        val engine: AvPlayerEngine = newEngine()
        val log = EventLog()
        engine.setListener(log)
        runPumped { engine.load(AudioSource.File(wav.path)) }
        engine.release()

        engine.refreshNow() // a tick of the dropped session: the session is gone, nothing is read or reported
        pumpMainSlices(slices = 10) {
            assertEquals(emptyList(), log.all)
            assertEquals(0L, engine.positionMs())
        }
    }
}
