package io.github.jamal_wia.kmptoolkit.audio.recorder.testing

import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderState
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingOutputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.WavOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.testing.FakeFileAccess
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource

private const val SEED: Int = 11
private const val CYCLES: Int = 400

/** Paths are used again after this many cycles, so a claim a cycle leaves behind refuses a later one. */
private const val PATHS: Int = 7

/**
 * One long-lived recorder over many recordings, and what is left of it after [AudioRecorder.release]: no input open,
 * no claim on a path, no work waiting on the dispatcher that would keep it reachable. Nothing here depends on a
 * garbage collector or on time passing for real.
 */
@OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)
class RecorderSoakTest {

    @Test
    fun manyRecordingsLeaveNothingOpenClaimedOrWaiting() = runTest {
        val files = FakeFileAccess()
        val input = ScriptedAudioInput(
            listOf(
                ScriptStep.Audio(FloatArray(160) { 0.5f }),
                ScriptStep.Hold,
                ScriptStep.Event(
                    EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(wasSuspended = false)),
                ),
            ),
        )
        val recorder: AudioRecorder = recorder(input, files)
        val random = Random(SEED)
        repeat(CYCLES) { cycle: Int ->
            val path = "/recordings/soak-${cycle % PATHS}.wav"
            files.delete(path)
            assertIs<RecorderResult.Success<*>>(recorder.prepare(request(path)), "seed $SEED cycle $cycle")
            assertIs<RecorderResult.Success<*>>(recorder.start(), "seed $SEED cycle $cycle")
            input.play()
            runCurrent()
            when (random.nextInt(4)) {
                0 -> {
                    recorder.cancel()
                    assertEquals(null, files.metadata(path), "seed $SEED cycle $cycle: a cancelled file stays")
                }

                1 -> {
                    recorder.pause()
                    recorder.resume()
                    assertIs<RecorderResult.Success<*>>(recorder.stop(), "seed $SEED cycle $cycle")
                }

                2 -> {
                    // The second part of the script: the system takes the input away.
                    input.play()
                    runCurrent()
                    assertIs<RecorderState.Interrupted>(recorder.state.value, "seed $SEED cycle $cycle")
                }

                else -> assertIs<RecorderResult.Success<*>>(recorder.stop(), "seed $SEED cycle $cycle")
            }
            runCurrent()
            assertEquals(input.openCount, input.closeCount, "seed $SEED cycle $cycle: an input stays open")
        }
        assertNothingWaits()
        recorder.release()
        assertNothingWaits()
    }

    @Test
    fun aRecorderReleasedInAnyStateKeepsNoInputClaimOrWork() = runTest {
        val files = FakeFileAccess()
        val path = "/recordings/released.wav"
        val steps: List<suspend (AudioRecorder) -> Unit> = listOf(
            {},
            { it.prepare(request(path)) },
            { it.prepare(request(path)); it.start() },
            { it.prepare(request(path)); it.start(); it.pause() },
            { it.prepare(request(path)); it.start(); it.stop() },
        )
        steps.forEachIndexed { index: Int, reach: suspend (AudioRecorder) -> Unit ->
            files.delete(path)
            val input = ScriptedAudioInput(emptyList())
            val recorder: AudioRecorder = recorder(input, files)
            reach(recorder)
            recorder.release()
            runCurrent()

            assertNothingWaits()
            assertEquals(input.openCount, input.closeCount, "state $index: the input stays open")
            // The next owner of the path is not refused: the claim ended with the recorder.
            files.delete(path)
            val next: AudioRecorder = recorder(ScriptedAudioInput(emptyList()), files)
            assertIs<RecorderResult.Success<*>>(next.prepare(request(path)), "state $index")
            next.release()
            runCurrent()
        }
    }

    /** Work left with a delay would keep the recorder reachable from the dispatcher. */
    private fun TestScope.assertNothingWaits() {
        runCurrent()
        val before: Long = currentTime
        advanceUntilIdle()
        assertEquals(before, currentTime, "work was still waiting")
    }

    private fun TestScope.recorder(input: ScriptedAudioInput, files: FakeFileAccess): AudioRecorder =
        createTestAudioRecorder(input, testTimeSource, StandardTestDispatcher(testScheduler), files)

    private fun request(path: String): RecordingRequest = RecordingRequest(
        outputs = RecordingOutputs(files = listOf(WavOutput(path = path))),
        minimumFreeSpaceBytes = 0,
    )
}
