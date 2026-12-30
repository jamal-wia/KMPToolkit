package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest

/** Ways a recording can go wrong around its end, its outputs and its worker. */
@OptIn(ExperimentalCoroutinesApi::class, ToolkitInternalApi::class)
class RecorderRegressionTest {

    private suspend fun Harness.record(request: RecordingRequest = request()) {
        assertTrue(recorder.prepare(request).isSuccess)
        assertTrue(recorder.start().isSuccess)
        settle()
    }

    private val Harness.result: RecordingResult get() = (state as RecorderState.Completed).result

    /** A recorder whose worker the test can shut down; no free-space timer, it would leave the virtual clock. */
    private fun kotlinx.coroutines.test.TestScope.closable(): Pair<Harness, ClosableDispatcher> {
        val worker = ClosableDispatcher(StandardTestDispatcher(testScheduler))
        return Harness(this, workerContext = worker) to worker
    }

    private val noWatchdog: RecordingRequest get() = request(minimumFreeSpaceBytes = 0)

    @Test
    fun aWorkerShutDownBeforeStopStillClosesTheFiles() = runTest {
        val (harness, worker) = closable()
        harness.record(noWatchdog)
        harness.engine.audio(100)
        harness.settle()
        harness.engine.audio(50)
        worker.closed = true

        val answer = harness.recorder.stop()
        harness.settle()

        assertIs<RecorderError.EngineFailure>(answer.errorOrNull())
        val partial: RecordingResult = (harness.state as RecorderState.Failed).partial!!
        assertEquals(150L, partial.frames)
        assertEquals(listOf(150L), partial.files.map { it.frames })
        assertTrue(harness.sinks.opened.single().finished)
        assertEquals(1, harness.engine.calls.count { it == "close" })
        assertEquals(null, harness.owners.current)
    }

    @Test
    fun aWorkerShutDownBeforeCancelStillDeletesTheFiles() = runTest {
        val (harness, worker) = closable()
        harness.record(noWatchdog)
        harness.engine.audio(100)
        worker.closed = true

        assertTrue(harness.recorder.cancel().isSuccess)
        harness.settle()

        assertEquals(RecorderState.Idle, harness.state)
        assertTrue(harness.sinks.opened.single().finished)
        assertEquals(listOf(harness.sinks.opened.single().path), harness.fileSystem.deletedPaths)
    }

    @Test
    fun aWorkerShutDownBeforeReleaseStillClosesTheFiles() = runTest {
        for (armed in listOf(false, true)) {
            val (harness, worker) = closable()
            val request = request(minimumFreeSpaceBytes = 0, preRollFrames = if (armed) 16 else 0)
            assertTrue(harness.recorder.prepare(request).isSuccess)
            if (!armed) harness.recorder.start()
            harness.settle()
            worker.closed = true

            harness.recorder.release()
            harness.settle()

            assertTrue(harness.sinks.opened.single().finished, "armed=$armed")
            assertEquals(if (armed) 1 else 0, harness.fileSystem.deletedPaths.size, "armed=$armed")
            assertEquals(null, harness.owners.current)
        }
    }

    @Test
    fun aWorkerShutDownBeforeTheSystemEndsTheRecordingStillClosesTheFiles() = runTest {
        val (harness, worker) = closable()
        harness.record(noWatchdog)
        harness.engine.audio(100)
        harness.settle()
        worker.closed = true

        harness.engine.event(EngineEvent.Died(1))
        harness.settle()

        assertTrue(harness.sinks.opened.single().finished)
        assertEquals(100L, harness.sinks.opened.single().written.size.toLong())
        assertEquals(1, harness.engine.calls.count { it == "close" })
        assertEquals(null, harness.owners.current)
        assertTrue(harness.state is RecorderState.Failed)
    }

    @Test
    fun aWorkerShutDownBeforePrepareIsATypedFailure() = runTest {
        val (harness, worker) = closable()
        worker.closed = true

        assertIs<RecorderError.EngineFailure>(harness.recorder.prepare(noWatchdog).errorOrNull())
        assertTrue(harness.state is RecorderState.Failed)
        assertEquals(null, harness.owners.current)
    }

    @Test
    fun aSinkThatThrowsFailsItsOutputAndTheRecordingGoesOn() = runTest {
        val harness = Harness(this)
        harness.record(request(files = listOf(WavOutput(), WavOutput(OutputId("second")))))
        val broken = harness.sinks.opened[0]
        broken.writeFailure = IllegalStateException("write")
        harness.engine.audio(100)
        harness.engine.audio(100)
        harness.recorder.stop()
        harness.settle()

        assertEquals(1, harness.events<RecordingEvent.OutputFailed>().size)
        assertEquals(listOf(false, true), harness.result.files.map { it.complete })
        assertEquals(200, harness.sinks.opened[1].written.size)
        assertTrue(broken.finished)
        assertEquals(200, harness.stream.size)
    }

    @Test
    fun aSinkThatCannotFinishLeavesAnIncompleteFile() = runTest {
        val harness = Harness(this)
        harness.record()
        harness.sinks.opened.single().finishFailure = IllegalStateException("finish")
        harness.engine.audio(100)

        val result = harness.recorder.stop().getOrNull()!!
        harness.settle()

        assertEquals(listOf(false), result.files.map { it.complete })
        assertEquals(100L, result.frames)
        assertEquals(1, harness.events<RecordingEvent.OutputFailed>().size)
    }

    @Test
    fun aFileThatVanishedIsNotComplete() = runTest {
        for (bySystem in listOf(false, true)) {
            val harness = Harness(this)
            harness.record()
            harness.engine.audio(100)
            harness.settle()
            val path: String = harness.sinks.opened.single().path
            harness.fileSystem.existingPaths -= path

            val result: RecordingResult = if (bySystem) {
                harness.engine.event(EngineEvent.Died(1))
                harness.settle()
                (harness.state as RecorderState.Interrupted).result
            } else {
                harness.recorder.stop().getOrNull()!!
            }

            val file: RecordedFile = result.files.single()
            assertEquals(false, file.complete, "bySystem=$bySystem")
            assertEquals(OutputError.File(FileError.NotFound(path)), file.error)
        }
    }

    @Test
    fun whatArrivesWhilePausingIsRecorded() = runTest {
        for (refused in listOf(false, true)) {
            val harness = Harness(this)
            harness.record()
            harness.engine.onPause = { audio(70) }
            harness.engine.pauseFailure = if (refused) RecorderError.StartRefused(StartRefusal.BUSY) else null
            harness.recorder.pause()
            harness.settle()

            val result = harness.recorder.stop().getOrNull()!!

            assertEquals(70L, result.frames, "refused=$refused")
        }
    }

    @Test
    fun aMeterEventFollowsTheChunkThatHoldsItsFrames() = runTest {
        val harness = Harness(this)
        harness.record()
        harness.engine.audio(100, 1f)
        var silentAfterChunks = -1
        backgroundScope.launchEager(testScheduler) {
            harness.recorder.events.collect {
                if (it is RecordingEvent.SilenceChanged) silentAfterChunks = harness.chunks.size
            }
        }
        harness.engine.audio(FloatArray(16_000))
        harness.settle()

        // Silence starts at frame 16 100, which the 161st chunk ends at.
        assertEquals(161, silentAfterChunks)
        harness.recorder.cancel()
    }

    @Test
    fun aSilencedMicrophoneBeforeTheStartIsNotReported() = runTest {
        val harness = Harness(this)
        harness.recorder.prepare(request())
        harness.engine.event(EngineEvent.Interrupted(InterruptionReason.MicrophoneSilenced))
        harness.settle()

        assertTrue(harness.state is RecorderState.Ready)
        assertTrue(harness.events<RecordingEvent.Interrupted>().isEmpty())
    }

    @Test
    fun theLevelFollowsTheInputWhileWaitingForSound() = runTest {
        val harness = Harness(this)
        harness.recorder.prepare(request(trigger = StartTrigger.OnSound(thresholdDbfs = -6f, hold = 1.seconds)))
        harness.engine.audio(200, 1f)
        harness.settle()
        assertEquals(0f, harness.recorder.level.value)

        harness.recorder.start()
        harness.engine.audio(200, 1f)
        harness.settle()

        assertTrue(harness.state is RecorderState.WaitingForSound)
        assertEquals(1f, harness.recorder.level.value)
        assertTrue(harness.chunks.isEmpty())
        harness.recorder.cancel()
        assertEquals(0f, harness.recorder.level.value)
    }

    @Test
    fun aPauseFromInsideThePublicationOfRecordingStopsTheFreeSpaceTimer() = runTest {
        val harness = Harness(this)
        backgroundScope.launchEager(testScheduler) {
            harness.recorder.state.collect { if (it is RecorderState.Recording) harness.recorder.pause() }
        }
        harness.recorder.prepare(request())
        harness.fileSystem.freeSpaceQueries.clear()
        harness.recorder.start()
        assertTrue(harness.state is RecorderState.Paused)

        advanceTimeBy(10.seconds)
        harness.settle()

        assertEquals(emptyList(), harness.fileSystem.freeSpaceQueries)
        harness.recorder.cancel()
    }

    @Test
    fun aPrepareReleasedWhileTheOutputsOpenNeverStartsTheArmedInput() = runTest {
        val harness = Harness(this)
        harness.engine.onStart = { error("started after release") }
        val opened = kotlinx.coroutines.CompletableDeferred<Unit>()
        harness.sinks.openHold = opened
        val prepare = async {
            harness.recorder.prepare(request(preRollFrames = 16))
        }
        harness.settle()
        harness.recorder.release()
        opened.complete(Unit)

        assertEquals(RecorderError.AlreadyReleased(RecorderOperation.PREPARE), prepare.await().errorOrNull())
        assertTrue("start" !in harness.engine.calls)
    }
}
