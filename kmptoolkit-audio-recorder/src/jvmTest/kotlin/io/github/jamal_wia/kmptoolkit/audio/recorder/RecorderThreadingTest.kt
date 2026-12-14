package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest

/**
 * Engine threads that report while the app's thread is inside an operation. Each test parks the app's thread in the
 * engine, so it holds the recorder's lock, reports from this thread and only then lets it go.
 */
@OptIn(ExperimentalCoroutinesApi::class, ToolkitInternalApi::class)
class RecorderThreadingTest {

    private class Park {
        private val entered = CountDownLatch(1)
        private val go = CountDownLatch(1)
        private var taken = false

        /** Parks the first caller only; later calls of the same engine method pass. */
        fun park() {
            if (taken) return
            taken = true
            entered.countDown()
            // A hang guard, not a verdict.
            check(go.await(60, TimeUnit.SECONDS)) { "never let go" }
        }

        fun awaitEntered() = check(entered.await(60, TimeUnit.SECONDS)) { "never entered" }

        fun letGo() = go.countDown()
    }

    private fun parked(park: Park, operation: () -> Unit, meanwhile: () -> Unit) {
        val app = thread { operation() }
        park.awaitEntered()
        meanwhile()
        park.letGo()
        app.join()
    }

    private suspend fun Harness.record(request: RecordingRequest = request()) {
        assertTrue(recorder.prepare(request).isSuccess)
        assertTrue(recorder.start().isSuccess)
        settle()
    }

    private fun Harness.closes(): Int = engine.calls.count { it == "close" }

    @Test
    fun aDeathReportedInsideStartEndsTheRecordingAfterIt() = runTest {
        val harness = Harness(this)
        val park = Park()
        harness.recorder.prepare(request())
        harness.engine.onStart = { park.park() }

        parked(park, { harness.recorder.start() }) { harness.engine.event(EngineEvent.Died(3)) }
        harness.settle()

        assertEquals(
            InterruptionReason.EngineDied(3),
            (harness.state as RecorderState.Interrupted).reason,
        )
        assertEquals(1, harness.closes())
    }

    @Test
    fun twoEndsReportedInsidePauseEndTheRecordingOnce() = runTest {
        val harness = Harness(this)
        val park = Park()
        harness.record(request(deviceLoss = DeviceLossPolicy.STOP))
        harness.engine.onPause = { park.park() }

        parked(park, { harness.recorder.pause() }) {
            harness.engine.event(EngineEvent.DeviceLost)
            harness.engine.event(EngineEvent.Died(3))
        }
        harness.settle()

        assertEquals(InterruptionReason.InputDeviceLost, (harness.state as RecorderState.Interrupted).reason)
        assertEquals(1, harness.closes())
        assertTrue(harness.sinks.opened.single().finished)
    }

    @Test
    fun aDeathReportedInsideCancelDoesNotUndoIt() = runTest {
        // The whole cancel runs on the app thread, which the test can then wait for.
        val harness = Harness(this, workerContext = Dispatchers.Unconfined)
        val park = Park()
        harness.record(request(minimumFreeSpaceBytes = 0))
        harness.engine.onStop = { park.park() }
        var cancelled: RecorderResult<Unit>? = null

        parked(park, { runBlocking { cancelled = harness.recorder.cancel() } }) {
            harness.engine.event(EngineEvent.Died(3))
        }

        assertEquals(true, cancelled?.isSuccess)
        assertEquals(RecorderState.Idle, harness.state)
        assertEquals(1, harness.closes())
    }

    @Test
    fun aDeathReportedInsideReleaseAndASecondReleaseChangeNothing() = runTest {
        val harness = Harness(this)
        val park = Park()
        harness.record()
        harness.engine.onStop = { park.park() }
        var second: Thread? = null

        // Whether the second call arrives during the first or after it is up to the scheduler; both end alike.
        parked(park, { harness.recorder.release() }) {
            second = thread { harness.recorder.release() }
            harness.engine.event(EngineEvent.Died(3))
        }
        second!!.join()
        harness.settle()

        assertEquals(RecorderState.Released, harness.state)
        assertEquals(1, harness.closes())
        assertEquals(null, harness.owners.current)
        assertTrue(harness.sinks.opened.single().finished)
    }

    @Test
    fun aDebounceThatExpiredIsIgnoredWhenTheSoundCameBackFirst() = runTest {
        val harness = Harness(this)
        val park = Park()
        harness.record()
        harness.engine.event(EngineEvent.Silenced(true))
        harness.settle()
        // A refused pause leaves the timers running, and parks holding the lock.
        harness.engine.pauseFailure = RecorderError.StartRefused(StartRefusal.BUSY)
        harness.engine.onPause = { park.park() }

        parked(park, { harness.recorder.pause() }) {
            harness.engine.event(EngineEvent.Silenced(false))
            advanceTimeBy(401.milliseconds)
            harness.settle()
        }
        harness.settle()

        assertTrue(harness.state is RecorderState.Recording)
        harness.recorder.cancel()
    }
}
