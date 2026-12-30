@file:OptIn(ExperimentalCoroutinesApi::class, ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.testing

import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.HeadsetKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputStart
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionAction
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionRules
import io.github.jamal_wia.kmptoolkit.audio.recorder.PreparedRecording
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderState
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingOutputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.StreamOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.getOrNull
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource

class InputStartTest {

    private val headset = InputSelection.ConnectedHeadset()

    private fun TestScope.input(link: Duration, vararg connected: HeadsetKind): ScriptedAudioInput {
        val input = ScriptedAudioInput(emptyList())
        input.bluetoothLinkDelay = link
        connected.forEach(input::connectHeadset)
        // A headset connected before the open still has its link to bring up.
        input.bluetoothLinkDelay = link
        return input
    }

    private fun TestScope.recorderOver(input: ScriptedAudioInput): AudioRecorder =
        createTestAudioRecorder(input, testTimeSource, StandardTestDispatcher(testScheduler))

    private fun asking(sources: AudioSources): RecordingRequest =
        RecordingRequest(outputs = RecordingOutputs(stream = StreamOutput()), sources = sources)

    private fun sources(selection: InputSelection, start: InputStart?): AudioSources =
        if (start == null) AudioSources.microphone(selection) else AudioSources.microphone(selection, start)

    /** What `prepare` answered and how much virtual time it took. */
    private suspend fun TestScope.prepare(
        selection: InputSelection,
        start: InputStart?,
        link: Duration,
        vararg connected: HeadsetKind,
    ): Pair<RecorderResult<PreparedRecording>, Long> {
        val recorder: AudioRecorder = recorderOver(input(link, *connected))
        val began: Long = currentTime
        val result = recorder.prepare(asking(sources(selection, start)))
        val took: Long = currentTime - began
        recorder.release()
        return result to took
    }

    private fun RecorderResult<PreparedRecording>.kind(): InputKind? = getOrNull()?.input?.kind

    @Test
    fun aFollowedHeadsetIsNotWaitedForUnlessAsked() = runTest {
        for (start in listOf(null, InputStart.Immediate)) {
            val (result, took) = prepare(headset, start, 3.seconds, HeadsetKind.BLUETOOTH)

            assertEquals(InputKind.BUILT_IN, result.kind(), "$start")
            assertEquals(0, took, "$start")
        }
    }

    @Test
    fun aWaitEndsWhenTheLinkIsUpOrWhenItsTimeIsOver() = runTest {
        val (up, waited) = prepare(headset, InputStart.WaitOrFallBack(10.seconds), 3.seconds, HeadsetKind.BLUETOOTH)
        assertEquals(InputKind.BLUETOOTH_SCO, up.kind())
        assertEquals(3_000, waited)

        val (late, gaveUp) = prepare(headset, InputStart.WaitOrFallBack(2.seconds), 3.seconds, HeadsetKind.BLUETOOTH)
        assertEquals(InputKind.BUILT_IN, late.kind())
        assertEquals(2_000, gaveUp)
    }

    @Test
    fun aStartThatMustHaveItsHeadsetFailsWithoutIt() = runTest {
        val (up, _) = prepare(headset, InputStart.WaitOrFail(10.seconds), 3.seconds, HeadsetKind.BLUETOOTH)
        assertEquals(InputKind.BLUETOOTH_SCO, up.kind())

        val (late, gaveUp) = prepare(headset, InputStart.WaitOrFail(2.seconds), Duration.INFINITE, HeadsetKind.BLUETOOTH)
        assertIs<RecorderError.InputUnavailable>(assertIs<RecorderResult.Failure>(late).error)
        assertEquals(2_000, gaveUp)

        val (none, took) = prepare(headset, InputStart.WaitOrFail(), Duration.ZERO)
        assertIs<RecorderError.InputUnavailable>(assertIs<RecorderResult.Failure>(none).error)
        assertEquals(0, took)
    }

    @Test
    fun noHeadsetMeansNoWaiting() = runTest {
        val (result, took) = prepare(headset, InputStart.WaitOrFallBack(30.seconds), 3.seconds)

        assertEquals(InputKind.BUILT_IN, result.kind())
        assertEquals(0, took)
    }

    @Test
    fun aCableWinsOverALinkThatWouldHaveToBeWaitedFor() = runTest {
        val (result, took) =
            prepare(headset, InputStart.WaitOrFallBack(), 3.seconds, HeadsetKind.WIRED, HeadsetKind.BLUETOOTH)

        assertEquals(InputKind.WIRED_HEADSET, result.kind())
        assertEquals(0, took)
    }

    @Test
    fun aBluetoothSelectionThatMayFallBackRecordsWithoutItsHeadset() = runTest {
        val (result, took) = prepare(
            InputSelection.BluetoothHeadset(),
            InputStart.WaitOrFallBack(2.seconds),
            Duration.INFINITE,
            HeadsetKind.BLUETOOTH,
        )

        assertEquals(InputKind.BUILT_IN, result.kind())
        assertEquals(2_000, took)
    }

    @Test
    fun aBluetoothSelectionThatMustHaveItsHeadsetWaitsFourSecondsByDefault() = runTest {
        val (up, waited) = prepare(InputSelection.BluetoothHeadset(), null, 3.seconds, HeadsetKind.BLUETOOTH)
        assertTrue(up is RecorderResult.Success)
        assertEquals(3_000, waited)

        val (late, gaveUp) = prepare(InputSelection.BluetoothHeadset(), null, 6.seconds, HeadsetKind.BLUETOOTH)
        assertIs<RecorderError.InputUnavailable>(assertIs<RecorderResult.Failure>(late).error)
        assertEquals(4_000, gaveUp)
    }

    @Test
    fun aHeadsetThatComesUpAfterTheWaitIsStillSwitchedTo() = runTest {
        val input: ScriptedAudioInput = input(Duration.INFINITE, HeadsetKind.BLUETOOTH)
        val recorder: AudioRecorder = recorderOver(input)
        recorder.prepare(asking(sources(headset, InputStart.WaitOrFallBack(2.seconds))))
        recorder.start()

        input.connectHeadset(HeadsetKind.BLUETOOTH)
        runCurrent()

        assertEquals(InputKind.BLUETOOTH_SCO, recorder.input.value?.kind)
        recorder.release()
    }

    @Test
    fun aReleaseOrACancellationCutsTheWaitShort() = runTest {
        for (release in listOf(true, false)) {
            val input: ScriptedAudioInput = input(Duration.INFINITE, HeadsetKind.BLUETOOTH)
            val recorder: AudioRecorder = recorderOver(input)
            val began: Long = currentTime
            val preparing = async {
                recorder.prepare(asking(sources(headset, InputStart.WaitOrFallBack(30.seconds))))
            }
            advanceTimeBy(1.seconds)
            runCurrent()

            if (release) recorder.release() else preparing.cancel()
            runCurrent()

            assertTrue(preparing.isCompleted, "release=$release")
            assertEquals(1_000, currentTime - began, "release=$release")
            if (release) {
                val failure = assertIs<RecorderResult.Failure>(preparing.await())
                assertIs<RecorderError.AlreadyReleased>(failure.error)
            } else {
                assertFailsWith<CancellationException> { preparing.await() }
                assertEquals(RecorderState.Idle, recorder.state.value)
                recorder.release()
            }
        }
    }

    @Test
    fun aDisconnectedHeadsetThatRecordsIsALostInput() = runTest {
        for (action in InterruptionAction.entries) {
            val input: ScriptedAudioInput = input(Duration.ZERO, HeadsetKind.WIRED)
            val recorder: AudioRecorder = recorderOver(input)
            val request = RecordingRequest(
                outputs = RecordingOutputs(stream = StreamOutput()),
                sources = AudioSources.microphone(headset),
                interruptions = InterruptionRules(inputLost = action),
            )
            recorder.prepare(request)
            recorder.start()

            input.disconnectHeadset(HeadsetKind.WIRED)
            runCurrent()

            val state: RecorderState = recorder.state.value
            when (action) {
                InterruptionAction.STOP -> assertEquals(
                    InterruptionReason.InputDeviceLost,
                    assertIs<RecorderState.Interrupted>(state).reason,
                )
                InterruptionAction.PAUSE -> assertIs<RecorderState.Paused>(state)
                else -> assertIs<RecorderState.Recording>(state)
            }
            recorder.release()
        }
    }

    @Test
    fun theTimeoutOfAStartHasBounds() {
        for (bad in listOf(99.milliseconds, 31.seconds, Duration.ZERO, Duration.INFINITE)) {
            assertFailsWith<IllegalArgumentException>("$bad") { InputStart.WaitOrFail(bad) }
            assertFailsWith<IllegalArgumentException>("$bad") { InputStart.WaitOrFallBack(bad) }
        }
        InputStart.WaitOrFail(100.milliseconds)
        InputStart.WaitOrFallBack(30.seconds)
    }
    @Test
    fun aHeadsetNobodyConnectedIsNotWaitedForAndFailsAtOnce() = runTest {
        val cases: List<Triple<InputSelection, InputStart?, Duration>> = listOf(
            Triple(InputSelection.BluetoothHeadset(), InputStart.WaitOrFail(), Duration.ZERO),
            Triple(InputSelection.BluetoothHeadset(), InputStart.WaitOrFail(), 3.seconds),
            Triple(InputSelection.BluetoothHeadset(), null, 3.seconds),
            Triple(InputSelection.PreferWired, InputStart.WaitOrFail(), Duration.ZERO),
        )
        for ((selection, start, link) in cases) {
            val (result, took) = prepare(selection, start, link)

            val failure = assertIs<RecorderResult.Failure>(result, "$selection $start $link")
            assertIs<RecorderError.InputUnavailable>(failure.error, "$selection $start $link")
            assertEquals(0, took, "$selection $start $link")
        }
    }

    @Test
    fun aScriptWithoutAStartNeedsNoBluetoothHeadset() = runTest {
        val (result, _) = prepare(InputSelection.BluetoothHeadset(), null, Duration.ZERO)

        assertIs<RecorderResult.Success<PreparedRecording>>(result)
    }

}
