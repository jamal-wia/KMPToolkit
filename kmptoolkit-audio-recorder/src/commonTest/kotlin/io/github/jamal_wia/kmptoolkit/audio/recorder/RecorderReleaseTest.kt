package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/** `release()` in every phase, and what of the caller's context the recorder takes. */
@OptIn(ExperimentalCoroutinesApi::class, ToolkitInternalApi::class)
class RecorderReleaseTest {

    // Unique per test: the path registry is shared by the whole process.
    private fun explicit(name: String): RecordingRequest =
        request(files = listOf(WavOutput(path = "/release-test/$name.wav")))

    private fun assertNothingLeft(harness: Harness, name: String) {
        assertEquals(RecorderState.Released, harness.state, name)
        assertEquals(1, harness.engine.calls.count { it == "close" }, name)
        assertEquals(null, harness.owners.current, name)
        assertTrue(harness.sinks.opened.all { it.finished }, name)
        assertFalse(harness.monitor.running, name)
        assertFalse(OutputPathOwners.isClaimed("/release-test/$name.wav"), name)
    }

    private suspend fun TestScope.releaseWhilePreparing(
        name: String,
        park: Harness.(CompletableDeferred<Unit>) -> Unit,
    ): Harness {
        val harness = Harness(this)
        val hold = CompletableDeferred<Unit>()
        harness.park(hold)
        val prepare = async { harness.recorder.prepare(explicit(name)) }
        harness.settle()
        harness.recorder.release()
        hold.complete(Unit)
        assertEquals(RecorderError.AlreadyReleased(RecorderOperation.PREPARE), prepare.await().errorOrNull(), name)
        harness.settle()
        assertNothingLeft(harness, name)
        return harness
    }

    @Test
    fun whilePreparingBeforeTheInputIsOpened() = runTest {
        val harness = releaseWhilePreparing("support") { engine.supportHold = it }
        assertFalse("open" in harness.engine.calls)
    }

    @Test
    fun whilePreparingInsideTheOpeningOfTheInput() = runTest {
        val harness = releaseWhilePreparing("open") { engine.openHold = it }
        assertTrue(harness.sinks.opened.isEmpty())
    }

    @Test
    fun whilePreparingInsideTheOpeningOfAnOutput() = runTest {
        val harness = releaseWhilePreparing("sink") { sinks.openHold = it }
        assertEquals(listOf("/release-test/sink.wav"), harness.fileSystem.deletedPaths)
    }

    @Test
    fun whilePreparingInsideTheStartOfAnArmedInput() = runTest {
        val harness = Harness(this)
        harness.engine.onStart = { harness.recorder.release() }
        val prepare = harness.recorder.prepare(
            request(files = listOf(WavOutput(path = "/release-test/armed-start.wav")), preRollFrames = 16),
        )
        harness.settle()

        assertEquals(RecorderError.AlreadyReleased(RecorderOperation.PREPARE), prepare.errorOrNull())
        assertNothingLeft(harness, "armed-start")
    }

    @Test
    fun whilePreparedRecordingOrPaused() = runTest {
        val cases: Map<String, suspend (Harness) -> Unit> = mapOf(
            "ready" to { harness -> harness.recorder.prepare(explicit("ready")) },
            "armed" to { harness ->
                harness.recorder.prepare(
                    request(files = listOf(WavOutput(path = "/release-test/armed.wav")), preRollFrames = 16),
                )
            },
            "recording" to { harness ->
                harness.recorder.prepare(explicit("recording"))
                harness.recorder.start()
            },
            "paused" to { harness ->
                harness.recorder.prepare(explicit("paused"))
                harness.recorder.start()
                harness.recorder.pause()
            },
        )
        for ((name, reach) in cases) {
            val harness = Harness(this)
            reach(harness)
            harness.settle()
            harness.recorder.release()
            harness.recorder.release()
            harness.settle()

            assertNothingLeft(harness, name)
            val discarded: Boolean = name == "ready" || name == "armed"
            assertEquals(discarded, harness.fileSystem.deletedPaths.isNotEmpty(), name)
        }
    }

    @Test
    fun whileStopIsFinishingTheFiles() = runTest {
        val harness = Harness(this)
        val hold = CompletableDeferred<Unit>()
        harness.sinks.finishHold = hold
        harness.recorder.prepare(explicit("stop"))
        harness.recorder.start()
        val stop = async { harness.recorder.stop() }
        harness.settle()
        harness.recorder.release()
        assertTrue(OutputPathOwners.isClaimed("/release-test/stop.wav"))
        hold.complete(Unit)
        assertTrue(stop.await().isSuccess)
        harness.settle()

        assertNothingLeft(harness, "stop")
        assertTrue(harness.fileSystem.deletedPaths.isEmpty())
    }

    @Test
    fun whileTheSystemEndIsFinishingTheFiles() = runTest {
        val harness = Harness(this)
        val hold = CompletableDeferred<Unit>()
        harness.sinks.finishHold = hold
        harness.recorder.prepare(explicit("system"))
        harness.recorder.start()
        harness.engine.event(EngineEvent.Died(1))
        harness.settle()
        harness.recorder.release()
        hold.complete(Unit)
        harness.settle()

        assertNothingLeft(harness, "system")
        assertTrue(harness.fileSystem.deletedPaths.isEmpty())
    }

    @Test
    fun whileCancelIsDiscarding() = runTest {
        val harness = Harness(this)
        val hold = CompletableDeferred<Unit>()
        harness.sinks.finishHold = hold
        harness.recorder.prepare(explicit("cancel"))
        harness.recorder.start()
        val cancel = async { harness.recorder.cancel() }
        harness.settle()
        harness.recorder.release()
        hold.complete(Unit)
        assertTrue(cancel.await().isSuccess)
        harness.settle()

        assertNothingLeft(harness, "cancel")
        assertEquals(listOf("/release-test/cancel.wav"), harness.fileSystem.deletedPaths)
    }

    @Test
    fun aSystemEndFinishingWhenStopCancelAndPrepareArriveEndsOnce() = runTest {
        for (operation in listOf("stop", "cancel", "prepare")) {
            val harness = Harness(this)
            val hold = CompletableDeferred<Unit>()
            harness.sinks.finishHold = hold
            harness.recorder.prepare(request())
            harness.recorder.start()
            harness.engine.audio(100)
            harness.engine.event(EngineEvent.Died(1))
            harness.settle()
            harness.sinks.finishHold = null
            val answer = async {
                when (operation) {
                    "stop" -> harness.recorder.stop()
                    "cancel" -> harness.recorder.cancel()
                    else -> harness.recorder.prepare(request())
                }
            }
            harness.settle()
            assertFalse(answer.isCompleted, operation)
            hold.complete(Unit)
            assertTrue(answer.await().isSuccess, operation)
            harness.settle()

            assertEquals(1, harness.events<RecordingEvent.Interrupted>().size, operation)
            assertEquals(operation == "cancel", harness.fileSystem.deletedPaths.isNotEmpty(), operation)
            harness.recorder.release()
        }
    }

    @Test
    fun theCallersJobIsIgnoredAndReleaseLeavesItAlone() = runTest {
        val job = Job()
        val harness = Harness(this, workerContext = StandardTestDispatcher(testScheduler) + job)
        job.cancel()
        assertTrue(harness.recorder.prepare(request()).isSuccess)
        assertTrue(harness.recorder.start().isSuccess)
        harness.engine.audio(100)
        assertTrue(harness.recorder.stop().isSuccess)

        val alive = Job()
        val other = Harness(this, workerContext = StandardTestDispatcher(testScheduler) + alive)
        other.recorder.prepare(request())
        other.recorder.release()
        other.settle()
        assertTrue(alive.isActive)
    }

    private class MarkingDispatcher(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
        var running: Boolean = false

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            delegate.dispatch(
                context,
                Runnable {
                    running = true
                    try {
                        block.run()
                    } finally {
                        running = false
                    }
                },
            )
        }
    }

    @Test
    fun fileWorkRunsOnTheWorker() = runTest {
        val worker = MarkingDispatcher(StandardTestDispatcher(testScheduler))
        val harness = Harness(this, workerContext = worker)
        val seen = mutableListOf<Boolean>()
        harness.fileSystem.onEnsureWritableDirectory = { seen += worker.running }
        harness.recorder.prepare(request(minimumFreeSpaceBytes = 0))
        harness.recorder.start()
        harness.engine.onClose = { seen += worker.running }
        val stop = launch { harness.recorder.stop() }
        stop.join()

        assertEquals(listOf(true, true), seen)
    }
}
