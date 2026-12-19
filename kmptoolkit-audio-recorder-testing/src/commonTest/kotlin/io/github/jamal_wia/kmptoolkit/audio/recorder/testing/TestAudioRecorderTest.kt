@file:OptIn(ExperimentalCoroutinesApi::class, ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.testing

import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioChunk
import io.github.jamal_wia.kmptoolkit.audio.recorder.CaptureOption
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.HeadsetKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.HeadsetSwitching
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceLossPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.SupportReport
import io.github.jamal_wia.kmptoolkit.audio.recorder.getOrNull
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.LossCause
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingId
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderState
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingOutputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.StreamOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.WavOutput
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.testing.FakeFileAccess
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource

class TestAudioRecorderTest {

    @Test
    fun theScriptedInputReportsItsSignalAndRefusesWhatItsReportRefuses() = runTest {
        val input = ScriptedAudioInput(emptyList())
        input.actualInput = ActualInput(null, InputKind.BUILT_IN, null, ActualSignal.RAW)
        val recorder: AudioRecorder = createTestAudioRecorder(
            input,
            testTimeSource,
            StandardTestDispatcher(testScheduler),
        )
        fun asking(signal: InputSignal) = RecordingRequest(
            outputs = RecordingOutputs(stream = StreamOutput(), files = listOf(WavOutput())),
            inputSignal = signal,
        )

        val prepared = recorder.prepare(asking(InputSignal.RAW)).getOrNull()!!
        assertEquals(ActualSignal.RAW, prepared.input?.signal)
        recorder.cancel()

        val refusal = Support.No(Unsupported(UnsupportedCode.HARDWARE_ABSENT))
        input.supportAnswer = {
            SupportReport(
                format = Support.Supported, sources = Support.Supported, processing = emptyMap(), codecs = emptyMap(),
                input = Support.Supported, monitoring = Support.Supported, pauseKeepInput = Support.Supported,
                silenceReporting = Support.Supported, captureTimestamps = Support.Supported,
                inputSignals = mapOf(InputSignal.RAW to refusal, InputSignal.SPEECH to Support.Supported),
            )
        }
        assertEquals(
            RecorderError.UnsupportedCaptureOption(CaptureOption.INPUT_SIGNAL, refusal.reason),
            (recorder.prepare(asking(InputSignal.RAW)) as RecorderResult.Failure).error,
        )
        recorder.release()
    }

    @Test
    fun theScriptedInputStaysWithItsHeadsetWhereTheSelectionAsks() = runTest {
        val input = ScriptedAudioInput(emptyList())
        input.connectHeadset(HeadsetKind.BLUETOOTH)
        val recorder: AudioRecorder = createTestAudioRecorder(input, testTimeSource, StandardTestDispatcher(testScheduler))
        recorder.prepare(
            RecordingRequest(
                outputs = RecordingOutputs(stream = StreamOutput()),
                sources = AudioSources.microphone(
                    InputSelection.ConnectedHeadset(switching = HeadsetSwitching.STAY_WITH_CURRENT),
                ),
            ),
        )

        input.connectHeadset(HeadsetKind.WIRED)
        runCurrent()
        assertEquals(InputKind.BLUETOOTH_SCO, recorder.input.value?.kind)
        input.disconnectHeadset(HeadsetKind.BLUETOOTH)
        runCurrent()

        assertEquals(InputKind.WIRED_HEADSET, recorder.input.value?.kind)
        recorder.release()
    }

    @Test
    fun theScriptedInputFollowsHeadsetsForTheFollowingSelectionOnly() = runTest {
        val input = ScriptedAudioInput(
            listOf(ScriptStep.HeadsetConnected(HeadsetKind.WIRED), ScriptStep.HeadsetDisconnected(HeadsetKind.WIRED)),
        )
        input.connectHeadset(HeadsetKind.BLUETOOTH)
        val recorder: AudioRecorder = createTestAudioRecorder(
            input,
            testTimeSource,
            StandardTestDispatcher(testScheduler),
        )
        val following = RecordingRequest(
            outputs = RecordingOutputs(stream = StreamOutput()),
            sources = AudioSources.microphone(
                InputSelection.ConnectedHeadset(listOf(HeadsetKind.WIRED, HeadsetKind.BLUETOOTH)),
            ),
            deviceLoss = DeviceLossPolicy.STOP,
        )
        fun kind(): InputKind? = recorder.input.value?.kind

        recorder.prepare(following)
        assertEquals(InputKind.BLUETOOTH_SCO, kind())
        recorder.start()
        input.play()
        runCurrent()
        assertEquals(InputKind.BLUETOOTH_SCO, kind())

        recorder.pause()
        input.disconnectHeadset(HeadsetKind.BLUETOOTH)
        runCurrent()
        assertEquals(InputKind.BUILT_IN, kind())
        input.connectHeadset(HeadsetKind.USB)
        runCurrent()
        // USB is not in this selection's list.
        assertEquals(InputKind.BUILT_IN, kind())
        assertIs<RecorderState.Paused>(recorder.state.value)
        recorder.cancel()

        recorder.prepare(request())
        input.connectHeadset(HeadsetKind.WIRED)
        runCurrent()
        assertNull(recorder.input.value)
        recorder.release()
    }

    private fun request(): RecordingRequest =
        RecordingRequest(outputs = RecordingOutputs(stream = StreamOutput(), files = listOf(WavOutput())))

    private fun TestScope.states(recorder: AudioRecorder): List<RecorderState> {
        val states: MutableList<RecorderState> = mutableListOf()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recorder.state.toList(states) }
        return states
    }

    /** prepare, start, pause, resume, stop; returns the states passed through. */
    private suspend fun TestScope.drive(recorder: AudioRecorder, audio: () -> Unit): List<KClass<out RecorderState>> {
        val states: List<RecorderState> = states(recorder)
        assertIs<RecorderResult.Success<*>>(recorder.prepare(request()))
        assertIs<RecorderResult.Success<*>>(recorder.start())
        audio()
        testScheduler.runCurrent()
        assertIs<RecorderResult.Success<*>>(recorder.pause())
        assertIs<RecorderResult.Success<*>>(recorder.resume())
        audio()
        testScheduler.runCurrent()
        assertIs<RecorderResult.Success<*>>(recorder.stop())
        testScheduler.runCurrent()
        return states.map { it::class }
    }

    @Test
    fun theFakeGoesThroughTheStatesOfTheRealRecorder() = runTest {
        val input = ScriptedAudioInput(
            listOf(
                ScriptStep.Audio(FloatArray(1_600)),
                ScriptStep.Hold,
                ScriptStep.Audio(FloatArray(1_600)),
            ),
        )
        val real: List<KClass<out RecorderState>> = drive(
            createTestAudioRecorder(input, testTimeSource, StandardTestDispatcher(testScheduler)),
        ) { input.play() }
        val fake: List<KClass<out RecorderState>> = drive(FakeAudioRecorder()) {}
        assertEquals(real, fake)
    }

    private class Told(
        val states: List<KClass<out RecorderState>>,
        /** Track, start, frames and dropped frames of each chunk. */
        val chunks: List<List<Long>>,
        val events: List<Pair<KClass<out RecordingEvent>, Long>>,
    )

    private suspend fun TestScope.record(recorder: AudioRecorder, audio: () -> Unit): Told {
        val states: List<RecorderState> = states(recorder)
        val chunks: MutableList<AudioChunk> = mutableListOf()
        val events: MutableList<RecordingEvent> = mutableListOf()
        val eager = UnconfinedTestDispatcher(testScheduler)
        backgroundScope.launch(eager) { recorder.audio.collect { chunks += it } }
        backgroundScope.launch(eager) { recorder.events.collect { events += it } }
        assertIs<RecorderResult.Success<*>>(recorder.prepare(request()))
        assertIs<RecorderResult.Success<*>>(recorder.start())
        audio()
        testScheduler.runCurrent()
        return Told(
            states.map { it::class },
            chunks.map { listOf(it.track.toLong(), it.startFrame, it.frameCount.toLong(), it.droppedFrames) },
            events.map { it::class to it.position },
        )
    }

    /** One script: a chunk, a chunk lost by the platform, a chunk, and a call that ends the recording. */
    @Test
    fun theFakeTellsWhatTheRealRecorderTellsForOneScript() = runTest {
        val frames = 4_800
        val reason = InterruptionReason.AudioSessionInterrupted(wasSuspended = false)
        val input = ScriptedAudioInput(
            listOf(
                ScriptStep.Audio(FloatArray(frames) { 0.5f }),
                ScriptStep.Gap(frames.toLong()),
                ScriptStep.Audio(FloatArray(frames) { 0.5f }),
                ScriptStep.Event(EngineEvent.Interrupted(reason)),
            ),
        )
        val real: Told = record(
            createTestAudioRecorder(input, testTimeSource, StandardTestDispatcher(testScheduler)),
        ) { input.play() }
        val fakeRecorder = FakeAudioRecorder()
        val fake: Told = record(fakeRecorder) {
            val id: RecordingId = fakeRecorder.requests.single().id
            fakeRecorder.emitChunk(FloatArray(frames) { 0.5f })
            fakeRecorder.emitEvent(
                RecordingEvent.AudioLost(id, frames.toLong(), 0, frames.toLong(), LossCause.PLATFORM_OVERRUN),
            )
            fakeRecorder.emitChunk(FloatArray(frames) { 0.5f }, droppedFrames = frames.toLong())
            fakeRecorder.simulateInterruption(reason)
        }
        assertEquals(real.states, fake.states)
        assertEquals(real.chunks, fake.chunks)
        assertEquals(real.events, fake.events)
        assertEquals(2, real.chunks.size)
    }

    @Test
    fun aScriptBecomesAFileWithItsGapInIt() = runTest {
        val files: FakeFileAccess = FakeFileAccess()
        val input = ScriptedAudioInput(
            listOf(
                ScriptStep.Audio(FloatArray(160) { 0.5f }),
                ScriptStep.Gap(40),
                ScriptStep.Audio(FloatArray(160) { 0.5f }),
            ),
        )
        val recorder: AudioRecorder =
            createTestAudioRecorder(input, testTimeSource, StandardTestDispatcher(testScheduler), files)
        recorder.prepare(request())
        recorder.start()
        input.play()
        testScheduler.runCurrent()
        val result: RecordingResult = assertIs<RecorderResult.Success<RecordingResult>>(recorder.stop()).value
        assertEquals(360L, result.frames)
        assertEquals(40L, result.lostFrames)
        val file = result.files.single()
        assertEquals(360L, file.frames)
        // A float WAV header is 80 bytes.
        assertEquals(80L + 4 * 360, files.metadata(file.path)?.sizeBytes)
    }
}
