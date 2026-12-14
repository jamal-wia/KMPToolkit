package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/**
 * The worker is a real executor that is shut down under a recording, so that what kotlinx.coroutines does on a
 * refused dispatch is the library's own and not a copy of it. A wait that never ends fails by `runTest`'s guard.
 */
@OptIn(ExperimentalCoroutinesApi::class, ToolkitInternalApi::class)
class RecorderClosedExecutorTest {

    /** Records 100 frames and returns once the pipeline has nothing left to do and waits for the next message. */
    private suspend fun TestScope.recordOn(executor: ExecutorService): Harness {
        val harness = Harness(this, workerContext = executor.asCoroutineDispatcher())
        // No free-space timer: its delay would be the executor's.
        assertTrue(harness.recorder.prepare(request(minimumFreeSpaceBytes = 0)).isSuccess)
        assertTrue(harness.recorder.start().isSuccess)
        harness.engine.audio(100)
        // One thread, first in first out: everything dispatched so far has run. The bound is a hang guard.
        executor.submit {}.get(60, TimeUnit.SECONDS)
        return harness
    }

    @Test
    fun stopAfterTheExecutorWasClosedClosesTheFiles() = runTest {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val harness = recordOn(executor)
            executor.shutdown()

            val answer = harness.recorder.stop()

            assertIs<RecorderError.EngineFailure>(answer.errorOrNull())
            val partial: RecordingResult = (harness.state as RecorderState.Failed).partial!!
            assertEquals(listOf(100L), partial.files.map { it.frames })
            assertTrue(harness.sinks.opened.single().finished)
            assertEquals(null, harness.owners.current)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun releaseAfterTheExecutorWasClosedClosesTheFiles() = runTest {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val harness = recordOn(executor)
            executor.shutdown()

            harness.recorder.release()
            val sink = harness.sinks.opened.single()
            sink.closed.await()

            assertEquals(100, sink.written.size)
            assertEquals(RecorderState.Released, harness.state)
            assertEquals(null, harness.owners.current)
        } finally {
            executor.shutdownNow()
        }
    }
}
