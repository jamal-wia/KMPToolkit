package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/** Every cell of the transition table of [AudioRecorder]. */
@OptIn(ExperimentalCoroutinesApi::class, ToolkitInternalApi::class)
class RecorderTransitionTest {

    private enum class From {
        IDLE, PREPARING, READY, ARMED, RECORDING, WAITING, PAUSED, COMPLETED, INTERRUPTED, FAILED, FAILED_PARTIAL,
        RELEASED,
    }

    private val waiting: StartTrigger = StartTrigger.OnSound(thresholdDbfs = -6f, hold = 1.seconds)

    private suspend fun TestScope.reach(from: From, hold: CompletableDeferred<Unit>): Harness {
        val harness = Harness(this)
        val recorder = harness.recorder
        suspend fun record() {
            recorder.prepare(request())
            recorder.start()
            harness.engine.audio(100)
            harness.settle()
        }
        when (from) {
            From.IDLE -> Unit
            From.PREPARING -> {
                harness.engine.openHold = hold
                backgroundScope.launch { recorder.prepare(request()) }
            }
            From.READY -> recorder.prepare(request())
            From.ARMED -> recorder.prepare(request(preRollFrames = 16))
            From.RECORDING -> record()
            From.WAITING -> {
                recorder.prepare(request(trigger = waiting))
                recorder.start()
            }
            From.PAUSED -> {
                record()
                recorder.pause()
            }
            From.COMPLETED -> {
                record()
                recorder.stop()
            }
            From.INTERRUPTED -> {
                record()
                harness.engine.event(EngineEvent.Died(1))
            }
            From.FAILED -> {
                harness.engine.openRefusal = RecorderError.StartRefused(StartRefusal.BUSY)
                recorder.prepare(request())
                harness.engine.openRefusal = null
            }
            From.FAILED_PARTIAL -> {
                record()
                harness.engine.onStop = { error("stop failed") }
                recorder.stop()
                harness.engine.onStop = {}
            }
            From.RELEASED -> recorder.release()
        }
        harness.settle()
        return harness
    }

    private val Harness.stateName: String get() = state::class.simpleName!!

    /** The answer of [operation] as the table writes it, and the state it leaves. */
    private suspend fun TestScope.cell(from: From, operation: RecorderOperation): String {
        val hold = CompletableDeferred<Unit>()
        val harness = reach(from, hold)
        val recorder = harness.recorder
        val before = harness.state
        val answer: RecorderResult<*> = when (operation) {
            RecorderOperation.PREPARE -> recorder.prepare(request())
            RecorderOperation.START -> recorder.start()
            RecorderOperation.PAUSE -> recorder.pause()
            RecorderOperation.RESUME -> recorder.resume()
            RecorderOperation.STOP -> recorder.stop()
            RecorderOperation.CANCEL -> recorder.cancel()
        }
        harness.settle()
        val error: RecorderError? = answer.errorOrNull()
        val text: String = when {
            error is RecorderError.IllegalState && harness.state == before -> "no"
            error is RecorderError.AlreadyReleased && harness.state == before -> "released"
            error == null -> "yes ${harness.stateName}"
            else -> "unexpected $error"
        }
        hold.complete(Unit)
        harness.settle()
        recorder.release()
        harness.settle()
        return text
    }

    private suspend fun TestScope.row(from: From): List<String> = listOf(
        RecorderOperation.PREPARE, RecorderOperation.START, RecorderOperation.PAUSE, RecorderOperation.RESUME,
        RecorderOperation.STOP, RecorderOperation.CANCEL,
    ).map { cell(from, it) }

    @Test
    fun everyCellOfTheTable() = runTest {
        val no = "no"
        val ready = "yes Ready"
        val table: Map<From, List<String>> = mapOf(
            From.IDLE to listOf(ready, no, no, no, no, no),
            From.PREPARING to listOf(no, no, no, no, no, no),
            From.READY to listOf(ready, "yes Recording", no, no, no, "yes Idle"),
            From.ARMED to listOf(ready, "yes Recording", no, no, no, "yes Idle"),
            From.RECORDING to listOf(no, no, "yes Paused", no, "yes Completed", "yes Idle"),
            From.WAITING to listOf(no, no, "yes Paused", no, "yes Completed", "yes Idle"),
            From.PAUSED to listOf(no, no, no, "yes Recording", "yes Completed", "yes Idle"),
            From.COMPLETED to listOf(ready, no, no, no, no, no),
            From.INTERRUPTED to listOf(ready, no, no, no, "yes Interrupted", "yes Idle"),
            From.FAILED to listOf(ready, no, no, no, no, no),
            From.FAILED_PARTIAL to listOf(ready, no, no, no, no, "yes Idle"),
            From.RELEASED to List(6) { "released" },
        )
        assertEquals(From.entries.toSet(), table.keys)
        for ((from, expected) in table) assertEquals(expected, row(from), from.name)
    }

    @Test
    fun releaseIsAllowedFromEveryStateAndIsFinal() = runTest {
        for (from in From.entries) {
            val hold = CompletableDeferred<Unit>()
            val harness = reach(from, hold)
            harness.recorder.release()
            hold.complete(Unit)
            harness.settle()

            assertTrue(harness.state is RecorderState.Released, from.name)
            assertEquals(null, harness.owners.current, from.name)
            assertTrue(harness.sinks.opened.all { it.finished }, from.name)
        }
    }
}
