package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.PermissionState
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest

/** The remaining rows of the plan's state-machine matrix. */
@OptIn(ExperimentalCoroutinesApi::class, ToolkitInternalApi::class)
class RecorderRowsTest {

    private suspend fun Harness.record(request: RecordingRequest = request()) {
        assertTrue(recorder.prepare(request).isSuccess)
        assertTrue(recorder.start().isSuccess)
        settle()
    }

    @Test
    fun aPauseWhileWaitingForSoundGoesBackToWaiting() = runTest {
        val harness = Harness(this)
        harness.record(request(trigger = StartTrigger.OnSound(thresholdDbfs = -6f, hold = 1.seconds)))
        assertTrue(harness.recorder.pause().isSuccess)
        harness.engine.audio(200, 1f)
        harness.settle()
        assertEquals(0f, harness.recorder.level.value)
        assertTrue(harness.recorder.resume().isSuccess)
        harness.settle()

        assertTrue(harness.state is RecorderState.WaitingForSound)
        assertTrue(harness.chunks.isEmpty())
        harness.recorder.cancel()
    }

    @Test
    fun aPauseDuringAnInterruptionIsNotResumedForTheApp() = runTest {
        val harness = Harness(this)
        harness.record(request(interruption = InterruptionPolicy.Continue))
        harness.engine.event(EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(false)))
        assertTrue(harness.recorder.pause().isSuccess)
        harness.engine.event(EngineEvent.InterruptionEnded(shouldResume = true))
        harness.settle()

        assertTrue(harness.state is RecorderState.Paused)
        assertTrue("resume" !in harness.engine.calls)
        assertEquals(listOf(false), harness.events<RecordingEvent.InterruptionEnded>().map { it.resumed })
        assertTrue(harness.recorder.resume().isSuccess)
        harness.recorder.cancel()
    }

    @Test
    fun separateTracksKeepTheirOwnPositions() = runTest {
        val harness = Harness(this)
        val sources = AudioSources.combined(
            AudioSources.microphone(),
            AudioSources.deviceAudio(DeviceAudioScope.ThisApp),
            TrackLayout.Separate,
        )
        harness.record(request(sources = sources))
        harness.engine.audio(FloatArray(200) { 0.25f })
        harness.engine.audio(FloatArray(100) { 0.5f }, track = 1)
        harness.recorder.stop()
        harness.settle()

        val tracks = harness.chunks.groupBy { it.track }
        assertEquals(listOf(0L, 100L), tracks.getValue(0).map { it.startFrame })
        assertEquals(listOf(0L), tracks.getValue(1).map { it.startFrame })
        assertEquals(300, harness.sinks.opened.single().written.size)
    }

    @Test
    fun aSlowEventCollectorIsToldHowManyEventsItLost() = runTest {
        val harness = Harness(this)
        val gate = CompletableDeferred<Unit>()
        val slow = mutableListOf<RecordingEvent>()
        backgroundScope.launchEager(testScheduler) {
            harness.recorder.events.collect {
                slow += it
                gate.await()
            }
        }
        harness.record()
        repeat(300) { harness.engine.event(EngineEvent.Silenced(it % 2 == 0)) }
        harness.settle()
        gate.complete(Unit)
        harness.settle()

        val lost: Long = slow.filterIsInstance<RecordingEvent.EventsLost>().single().count
        assertEquals(300L, lost + slow.count { it is RecordingEvent.InputSilenced })
        harness.recorder.cancel()
    }

    @Test
    fun levelReadingsCarryTheirPositions() = runTest {
        val harness = Harness(this)
        val readings = mutableListOf<LevelReading>()
        backgroundScope.launchEager(testScheduler) { harness.recorder.levelReadings.collect { readings += it } }
        harness.record()
        harness.engine.audio(300, 1f)
        harness.settle()

        assertEquals(listOf(0L, 100L, 200L), readings.map { it.position })
        harness.recorder.cancel()
    }

    @Test
    fun anInputWithoutTimestampsGivesChunksWithoutThem() = runTest {
        val harness = Harness(this)
        harness.record()
        harness.engine.audio(250)
        harness.recorder.stop()
        harness.settle()

        assertEquals(listOf<Long?>(null, null, null), harness.chunks.map { it.captureTimeNanos })
    }

    @Test
    fun aRecorderIsUsedAgainAfterFailureInterruptionAndCancel() = runTest {
        val ways: Map<String, suspend Harness.() -> Unit> = mapOf(
            "failed" to {
                engine.openRefusal = RecorderError.StartRefused(StartRefusal.BUSY)
                recorder.prepare(request())
                engine.openRefusal = null
            },
            "interrupted" to {
                record()
                engine.audio(150)
                engine.event(EngineEvent.Died(1))
                settle()
            },
            "cancelled" to {
                record()
                engine.audio(150)
                recorder.cancel()
            },
        )
        for ((name, way) in ways) {
            val harness = Harness(this)
            way(harness)
            harness.chunks.clear()
            harness.record()
            harness.engine.audio(100)
            val result = harness.recorder.stop().getOrNull()!!
            harness.settle()

            assertEquals(100L, result.frames, name)
            assertEquals(0L, harness.chunks.single().startFrame, name)
            assertNull(harness.owners.current, name)
        }
    }

    @Test
    fun aDebounceThatWasCalledOffDoesNotShortenTheNextOne() = runTest {
        val harness = Harness(this)
        harness.record()
        harness.engine.event(EngineEvent.Silenced(true))
        advanceTimeBy(300.milliseconds)
        harness.engine.event(EngineEvent.Silenced(false))
        advanceTimeBy(50.milliseconds)
        harness.engine.event(EngineEvent.Silenced(true))
        advanceTimeBy(399.milliseconds)
        assertTrue(harness.state is RecorderState.Recording)
        advanceTimeBy(2.milliseconds)
        harness.settle()
        assertTrue(harness.state is RecorderState.Interrupted)
    }

    @Test
    fun pausingOftenDoesNotPutTheFreeSpaceCheckOff() = runTest {
        val harness = Harness(this)
        harness.record()
        harness.fileSystem.freeSpace = 1_000
        repeat(5) {
            advanceTimeBy(500.milliseconds)
            harness.recorder.pause()
            harness.recorder.resume()
        }
        harness.settle()

        assertEquals(
            listOf<OutputError>(OutputError.StorageLow),
            harness.events<RecordingEvent.OutputFailed>().map { it.error },
        )
        harness.recorder.cancel()
    }

    @Test
    fun fileNamesStayDifferentWhenTheClockRepeats() = runTest {
        val first = Harness(this, fileNameToken = FileNameToken.Random)
        val second = Harness(this, fileNameToken = FileNameToken.Random)
        first.record()
        first.recorder.stop()
        second.record()
        second.recorder.stop()

        assertNotEquals(first.sinks.opened.single().path, second.sinks.opened.single().path)
    }

    @Test
    fun aPermissionWithdrawnWhileRecordingChangesNothing() = runTest {
        val harness = Harness(this)
        harness.record()
        harness.engine.permissionState = PermissionState.Denied
        harness.engine.audio(100)
        assertTrue(harness.recorder.pause().isSuccess)
        assertTrue(harness.recorder.resume().isSuccess)
        assertEquals(100L, harness.recorder.stop().getOrNull()!!.frames)
    }
}
