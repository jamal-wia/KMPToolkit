package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * The seek hold (PLAN 5.5, 6.3): `positionMs()` is the target right after `seekTo` and through monitor ticks taken
 * before the main-thread seek has run. The seek is issued from a background thread while the main thread is not
 * turning its queue (it is in `runBlocking`), so the seek block is still queued when the main thread refreshes.
 */
class AvPlayerEngineSeekHoldTest {

    private lateinit var wav: WavFixture

    @BeforeTest
    fun setUp() {
        wav = WavFixture.create()
    }

    @AfterTest
    fun tearDown() {
        wav.delete()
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

    @Test
    fun theTargetIsTheNewPositionAtOnceAndSurvivesTicksBeforeTheSeekRuns() {
        if (!mediaAvailable()) return
        val engine: AvPlayerEngine = newEngine()
        runPumped { engine.load(AudioSource.File(wav.path)) }

        val right: Long = onBackgroundWhileMainIsBlocked {
            engine.seekTo(1_500L)
            engine.positionMs()
        }

        assertEquals(1_500L, right)
        // Monitor ticks on the main thread while the seek block is still queued behind them.
        repeat(5) {
            engine.refreshNow()
            assertEquals(1_500L, engine.positionMs(), "a tick before the seek ran put the old playhead back")
        }
        // Let the seek run, complete and the monitor tick for real: the playhead stays at the target.
        pumpMainSlices(slices = 15) {
            val position: Long = engine.positionMs()
            assertTrue(position in 1_490L..1_600L, "position drifted from the target: $position")
        }
        engine.release()
    }

    @Test
    fun pauseRightAfterSeekToPublishesTheTarget() {
        if (!mediaAvailable()) return
        val engine: AvPlayerEngine = newEngine()
        runPumped { engine.load(AudioSource.File(wav.path)) }

        val afterPause: Long = onBackgroundWhileMainIsBlocked {
            engine.seekTo(1_000L)
            engine.pause()
            engine.positionMs()
        }

        assertEquals(1_000L, afterPause)
        pumpMainSlices(slices = 10) {
            val position: Long = engine.positionMs()
            assertTrue(position in 990L..1_100L, "position drifted from the target: $position")
        }
        engine.release()
    }

    @Test
    fun theLaterOfTwoQuickSeeksWins() {
        if (!mediaAvailable()) return
        val engine: AvPlayerEngine = newEngine()
        runPumped { engine.load(AudioSource.File(wav.path)) }

        val right: Long = onBackgroundWhileMainIsBlocked {
            engine.seekTo(300L)
            engine.seekTo(1_200L)
            engine.positionMs()
        }

        assertEquals(1_200L, right)
        pumpMainSlices(slices = 15) {
            val position: Long = engine.positionMs()
            assertTrue(position in 1_190L..1_300L, "position drifted from the later target: $position")
        }
        engine.release()
    }

    @Test
    fun aSeekBeyondTheEndNeverGivesANegativeOrWrappedPosition() {
        if (!mediaAvailable()) return
        val engine: AvPlayerEngine = newEngine()
        runPumped { engine.load(AudioSource.File(wav.path)) }

        onBackgroundWhileMainIsBlocked { engine.seekTo(Long.MAX_VALUE) }

        assertTrue(engine.positionMs() > 0L)
        pumpMainSlices(slices = 5) { assertTrue(engine.positionMs() >= 0L) }
        engine.release()
    }
}
