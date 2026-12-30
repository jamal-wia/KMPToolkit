package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

/** Collectors that misbehave, and two recorders meeting on one explicit path. */
@OptIn(ExperimentalCoroutinesApi::class, ToolkitInternalApi::class)
class RecorderConsumerAndPathTest {

    @Test
    fun aCollectorThatThrowsOrCancelsHurtsNobodyElse() = runTest {
        val harness = Harness(this)
        val thrown = mutableListOf<Throwable>()
        val hostile = CoroutineScope(
            SupervisorJob() + UnconfinedTestDispatcher(testScheduler) +
                CoroutineExceptionHandler { _, failure -> thrown += failure },
        )
        hostile.launch { harness.recorder.audio.collect { error("audio collector") } }
        hostile.launch { harness.recorder.events.collect { throw CancellationException("events collector") } }
        harness.recorder.prepare(request())
        harness.recorder.start()
        harness.engine.event(EngineEvent.FirstAudio)
        harness.engine.audio(200)
        harness.settle()
        harness.engine.audio(100)
        val result = harness.recorder.stop().getOrNull()!!
        harness.settle()
        hostile.cancel()

        assertEquals(1, thrown.size)
        assertEquals(300L, result.frames)
        assertEquals(300, harness.stream.size)
        assertEquals(300, harness.sinks.opened.single().written.size)
    }

    @Test
    fun aStateCollectorMayReleaseFromInsideAPublication() = runTest {
        val harness = Harness(this)
        backgroundScope.launchEager(testScheduler) {
            harness.recorder.state.collect { if (it is RecorderState.Recording) harness.recorder.release() }
        }
        harness.recorder.prepare(request())
        harness.recorder.start()
        harness.settle()

        assertEquals(RecorderState.Released, harness.state)
        assertEquals(null, harness.owners.current)
        assertTrue(harness.sinks.opened.single().finished)
        assertEquals(1, harness.engine.calls.count { it == "close" })
    }

    private fun on(path: String): RecordingRequest = request(files = listOf(WavOutput(path = path)))

    /** Ends by the system, which keeps the file the recorder's to delete. */
    private suspend fun Harness.interrupted(path: String) {
        assertTrue(recorder.prepare(on(path)).isSuccess)
        recorder.start()
        engine.event(EngineEvent.Died(1))
        settle()
        assertTrue(state is RecorderState.Interrupted)
    }

    @Test
    fun theNextRecorderWaitsUntilAReleasedOneHasClosedTheFile() = runTest {
        val path = "/handoff/released.wav"
        val first = Harness(this)
        val second = Harness(this)
        val hold = CompletableDeferred<Unit>()
        first.sinks.finishHold = hold
        first.recorder.prepare(on(path))
        first.recorder.start()
        first.recorder.release()

        val prepare = async { second.recorder.prepare(on(path)) }
        second.settle()
        assertFalse(prepare.isCompleted)
        assertTrue(second.sinks.opened.isEmpty())
        hold.complete(Unit)
        assertTrue(prepare.await().isSuccess)
        assertTrue(first.sinks.opened.single().finished)
        second.recorder.release()
        second.settle()
        assertFalse(OutputPathOwners.isClaimed(path))
    }

    @Test
    fun theNextRecorderWaitsWhileAStopOrASystemEndIsStillWriting() = runTest {
        for (bySystem in listOf(false, true)) {
            val path = "/handoff/writing-$bySystem.wav"
            val first = Harness(this)
            val second = Harness(this)
            val hold = CompletableDeferred<Unit>()
            first.sinks.finishHold = hold
            first.recorder.prepare(on(path))
            first.recorder.start()
            val stop = async {
                if (bySystem) first.engine.event(EngineEvent.Died(1)) else first.recorder.stop()
            }
            first.settle()

            val prepare = async { second.recorder.prepare(on(path)) }
            second.settle()
            assertFalse(prepare.isCompleted, "bySystem=$bySystem")
            assertTrue(second.sinks.opened.isEmpty(), "bySystem=$bySystem")
            hold.complete(Unit)
            assertTrue(prepare.await().isSuccess, "bySystem=$bySystem")
            stop.await()
            first.recorder.release()
            second.recorder.release()
            second.settle()
            assertFalse(OutputPathOwners.isClaimed(path), "bySystem=$bySystem")
        }
    }

    @Test
    fun aFailedPrepareHandsThePathBack() = runTest {
        val path = "/handoff/failed.wav"
        val first = Harness(this)
        val second = Harness(this)
        first.interrupted(path)
        second.fileSystem.existingPaths += path
        second.engine.openRefusal = RecorderError.StartRefused(StartRefusal.BUSY)
        assertTrue(second.recorder.prepare(on(path)) is RecorderResult.Failure)
        assertTrue(second.fileSystem.deletedPaths.isEmpty())

        first.recorder.cancel()

        assertEquals(listOf(path), first.fileSystem.deletedPaths)
    }

    @Test
    fun anOlderRecorderNeverDeletesWhatANewerOneRecordedThere() = runTest {
        for (alias in listOf("/handoff/newer.wav", "/handoff/./NEWER.wav")) {
            val path = "/handoff/newer.wav"
            val first = Harness(this)
            val second = Harness(this)
            val third = Harness(this)
            first.interrupted(path)
            second.interrupted(alias)
            third.engine.openRefusal = RecorderError.StartRefused(StartRefusal.BUSY)
            third.recorder.prepare(on(path))

            first.recorder.cancel()
            assertTrue(first.fileSystem.deletedPaths.isEmpty(), alias)
            second.recorder.cancel()
            assertEquals(listOf(alias), second.fileSystem.deletedPaths)
            first.recorder.release()
            second.recorder.release()
            third.recorder.release()
        }
    }
}
