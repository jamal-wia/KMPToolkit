@file:OptIn(ExperimentalCoroutinesApi::class, ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.testing

import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderOperation
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderState
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingOutputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.StreamOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.WavOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.PermissionState
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource

private const val BLOCK: Int = 4_800

/**
 * The contract [FakeAudioRecorder] shares with the real recorder, as one table of operations. Every row is driven
 * through the fake and through [createTestAudioRecorder], and each step must give the same result, state and elapsed
 * time.
 *
 * Steps: `prepare`, `start`, `pause`, `resume`, `stop`, `cancel`, `release`, `audio` and `interrupt` (only while
 * recording), `deny` and `grant` (the permission), `refuse` (the next prepare fails to open the microphone).
 */
class FakeVersusRealContractTest {

    private val table: List<String> = listOf(
        // Every call from Idle and after release.
        "start pause resume stop cancel release release prepare start pause resume stop cancel",
        // The happy paths.
        "prepare start audio pause resume audio stop",
        "prepare start audio stop cancel prepare start stop",
        "prepare start pause stop",
        // Calls that do not fit Ready, Recording, Paused and Completed.
        "prepare pause resume stop start start resume prepare",
        "prepare start pause pause start prepare cancel",
        "prepare start stop start pause resume stop prepare",
        // Preparing again and cancelling.
        "prepare prepare cancel prepare start audio cancel start",
        "prepare start pause cancel cancel",
        // Permission and a microphone that does not open.
        "deny prepare start grant prepare start stop",
        "refuse prepare start prepare start stop",
        "deny prepare cancel",
        "refuse prepare cancel",
        // Release in every state.
        "prepare release prepare stop",
        "prepare start audio release stop cancel pause",
        "prepare start pause release resume",
        "prepare start stop release prepare cancel",
        // The system ends the recording.
        "prepare start audio interrupt stop start pause resume cancel",
        "prepare start audio interrupt prepare start stop",
        "prepare start interrupt release stop",
    )

    @Test
    fun theFakeAnswersEveryRowAsTheRealRecorderDoes() = runTest {
        for (row: String in table) {
            val steps: List<String> = row.split(' ')
            assertEquals(real(steps), fake(steps), "row: $row")
        }
    }

    private fun request(): RecordingRequest = RecordingRequest(
        outputs = RecordingOutputs(stream = StreamOutput(), files = listOf(WavOutput())),
    )

    private suspend fun TestScope.real(steps: List<String>): List<String> {
        val script: List<ScriptStep> = steps.flatMap { step ->
            when (step) {
                "audio" -> listOf(ScriptStep.Audio(FloatArray(BLOCK)), ScriptStep.Hold)
                "interrupt" -> listOf(
                    ScriptStep.Event(
                        EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(wasSuspended = false)),
                    ),
                    ScriptStep.Hold,
                )
                else -> emptyList()
            }
        }
        val input = ScriptedAudioInput(script)
        val recorder: AudioRecorder =
            createTestAudioRecorder(input, testTimeSource, StandardTestDispatcher(testScheduler))
        return steps.map { step ->
            val outcome: String = when (step) {
                "audio", "interrupt" -> {
                    input.play()
                    "-"
                }
                "deny" -> {
                    input.permissionState = PermissionState.Denied
                    "-"
                }
                "grant" -> {
                    input.permissionState = PermissionState.Granted
                    "-"
                }
                "refuse" -> {
                    input.openFailure = RecorderError.InputUnavailable(reason = null)
                    "-"
                }
                else -> call(recorder, step).also { if (step == "prepare") input.openFailure = null }
            }
            testScheduler.runCurrent()
            line(step, outcome, recorder)
        }.also { recorder.release() }
    }

    private suspend fun fake(steps: List<String>): List<String> {
        val recorder = FakeAudioRecorder()
        return steps.map { step ->
            val outcome: String = when (step) {
                "audio" -> {
                    recorder.emitChunk(FloatArray(BLOCK))
                    "-"
                }
                "interrupt" -> {
                    recorder.simulateInterruption(InterruptionReason.AudioSessionInterrupted(wasSuspended = false))
                    "-"
                }
                "deny" -> {
                    recorder.permissionGranted = false
                    "-"
                }
                "grant" -> {
                    recorder.permissionGranted = true
                    "-"
                }
                "refuse" -> {
                    recorder.failNext(RecorderOperation.PREPARE, RecorderError.InputUnavailable(reason = null))
                    "-"
                }
                else -> call(recorder, step)
            }
            line(step, outcome, recorder)
        }
    }

    private suspend fun call(recorder: AudioRecorder, step: String): String {
        val result: RecorderResult<*> = when (step) {
            "prepare" -> recorder.prepare(request())
            "start" -> recorder.start()
            "pause" -> recorder.pause()
            "resume" -> recorder.resume()
            "stop" -> recorder.stop()
            "cancel" -> recorder.cancel()
            "release" -> {
                recorder.release()
                return "released"
            }
            else -> error("unknown step $step")
        }
        return when (result) {
            is RecorderResult.Success -> "ok"
            is RecorderResult.Failure -> describe(result.error)
        }
    }

    private fun describe(error: RecorderError): String = when (error) {
        is RecorderError.IllegalState -> "IllegalState(${error.state::class.simpleName}, ${error.operation})"
        is RecorderError.AlreadyReleased -> "AlreadyReleased(${error.operation})"
        else -> error::class.simpleName.orEmpty()
    }

    private fun line(step: String, outcome: String, recorder: AudioRecorder): String {
        val state: RecorderState = recorder.state.value
        val detail: String = when (state) {
            is RecorderState.Interrupted -> "Interrupted(${state.reason}, ${state.result.frames})"
            is RecorderState.Completed -> "Completed(${state.result.frames}, ${state.result.files.size})"
            is RecorderState.Failed -> "Failed(${describe(state.error)})"
            else -> state::class.simpleName.orEmpty()
        }
        return "$step => $outcome | $detail | elapsed=${recorder.elapsed.value}"
    }
}
