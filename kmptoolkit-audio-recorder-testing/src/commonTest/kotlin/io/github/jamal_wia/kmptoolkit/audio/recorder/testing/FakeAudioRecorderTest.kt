@file:OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.testing

import kotlinx.coroutines.flow.toList
import io.github.jamal_wia.kmptoolkit.audio.recorder.getOrNull
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioChunk
import io.github.jamal_wia.kmptoolkit.audio.recorder.CaptureOption
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.SupportReport
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.CaptureFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputError
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputId
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderOperation
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderState
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingOutputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.StreamOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.WavOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineOpenResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineOpenSpec
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineSink
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

private fun request(): RecordingRequest = RecordingRequest(
    outputs = RecordingOutputs(stream = StreamOutput(), files = listOf(WavOutput())),
    format = CaptureFormat(sampleRate = 16_000),
)

class FakeAudioRecorderTest {
    private fun asking(signal: InputSignal): RecordingRequest = RecordingRequest(
        outputs = RecordingOutputs(stream = StreamOutput(), files = listOf(WavOutput())),
        format = CaptureFormat(sampleRate = 16_000),
        inputSignal = signal,
    )

    @Test
    fun anExplicitSignalIsRefusedWhereTheScriptedReportSaysNoAndTheScriptedInputIsReported() = runTest {
        val recorder = FakeAudioRecorder()
        val missing = Support.No(Unsupported(UnsupportedCode.HARDWARE_ABSENT))
        recorder.supportReport = SupportReport(
            format = Support.Supported, sources = Support.Supported, processing = emptyMap(), codecs = emptyMap(),
            input = Support.Supported, monitoring = Support.Supported, pauseKeepInput = Support.Supported,
            silenceReporting = Support.Supported, captureTimestamps = Support.Supported,
            inputSignals = mapOf(InputSignal.RAW to missing, InputSignal.SPEECH to Support.Supported),
        )
        recorder.actualInput = ActualInput(null, InputKind.BUILT_IN, 16_000, ActualSignal.SPEECH)

        assertEquals(
            RecorderError.UnsupportedCaptureOption(CaptureOption.INPUT_SIGNAL, missing.reason),
            (recorder.prepare(asking(InputSignal.RAW)) as RecorderResult.Failure).error,
        )
        val refusal = RecorderError.UnsupportedCaptureOption(CaptureOption.INPUT_SIGNAL, missing.reason)
        assertEquals(RecorderState.Failed(refusal), recorder.state.value)

        val prepared = recorder.prepare(asking(InputSignal.SPEECH)).getOrNull()!!
        assertEquals(ActualSignal.SPEECH, prepared.input?.signal)
        assertEquals(ActualSignal.SPEECH, recorder.input.value?.signal)
        // The automatic choice is never refused.
        assertTrue(recorder.prepare(asking(InputSignal.AUTO)).getOrNull() != null)
    }

    @Test
    fun theDefaultFakeSupportsEverySignal() = runTest {
        val recorder = FakeAudioRecorder()

        for (signal in InputSignal.entries) {
            assertTrue(recorder.prepare(asking(signal)).getOrNull() != null, "$signal")
        }
        assertEquals(InputSignal.entries.toSet(), recorder.support(asking(InputSignal.RAW)).inputSignals.keys)
    }
    private fun TestScope.chunks(recorder: FakeAudioRecorder): List<AudioChunk> {
        val chunks: MutableList<AudioChunk> = mutableListOf()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recorder.audio.collect { chunks += it } }
        return chunks
    }

    @Test
    fun aRecordingDeliversChunksAndEndsInItsFiles() = runTest {
        val recorder = FakeAudioRecorder()
        val chunks: List<AudioChunk> = chunks(recorder)
        recorder.prepare(request())
        recorder.start()
        assertTrue(recorder.emitChunk(sineSamples(1_600, 16_000, 440.0)))
        assertTrue(recorder.emitChunk(sineSamples(1_600, 16_000, 440.0), droppedFrames = 100))
        assertEquals(listOf(0L, 1_700L), chunks.map { it.startFrame })
        val result = assertIs<RecorderResult.Success<RecordingResult>>(recorder.stop()).value
        assertEquals(3_300, result.frames)
        assertEquals("/fake/recordings/recording_1_wav.wav", result.files.single().path)
        assertEquals(RecorderState.Completed(result), recorder.state.value)
    }

    @Test
    fun everyOperationRefusesTheWrongState() = runTest {
        val recorder = FakeAudioRecorder()
        assertIs<RecorderResult.Failure>(recorder.start())
        assertIs<RecorderResult.Failure>(recorder.pause())
        assertIs<RecorderResult.Failure>(recorder.resume())
        assertIs<RecorderResult.Failure>(recorder.stop())
        assertIs<RecorderResult.Failure>(recorder.cancel())
        recorder.release()
        recorder.release()
        assertEquals(1, recorder.releaseCount)
        assertEquals(
            RecorderResult.Failure(RecorderError.AlreadyReleased(RecorderOperation.PREPARE)),
            recorder.prepare(request()),
        )
    }

    @Test
    fun scriptedFailuresInterruptionsAndOutputFailures() = runTest {
        val recorder = FakeAudioRecorder()
        recorder.permissionGranted = false
        assertEquals(RecorderResult.Failure(RecorderError.PermissionDenied), recorder.prepare(request()))
        recorder.permissionGranted = true
        recorder.failNext(RecorderOperation.START, RecorderError.MicrophoneBusy(null))
        recorder.prepare(request())
        assertEquals(RecorderResult.Failure(RecorderError.MicrophoneBusy(null)), recorder.start())
        assertEquals(1, recorder.deletedPaths.size)
        recorder.prepare(request())
        recorder.start()
        assertTrue(recorder.simulateOutputFailure(OutputId("wav"), OutputError.StorageLow))
        assertTrue(recorder.simulateInterruption(InterruptionReason.InputDeviceLost))
        val state = assertIs<RecorderState.Interrupted>(recorder.state.value)
        assertEquals(OutputError.StorageLow, state.result.files.single().error)
        assertIs<RecorderResult.Success<RecordingResult>>(recorder.stop())
        recorder.cancel()
        assertEquals(RecorderState.Idle, recorder.state.value)
        assertEquals(3, recorder.requests.size - 0)
    }
}

class ScriptedAudioInputTest {
    private class Sink : EngineSink {
        val log: MutableList<String> = mutableListOf()
        override fun onAudio(
            generation: Long,
            track: Int,
            buffer: FloatArray,
            offset: Int,
            frames: Int,
            channelCount: Int,
            precision: CapturePrecision,
            captureTimeNanos: Long?,
            platformGapFrames: Long,
        ) {
            log += "audio $frames gap $platformGapFrames at ${captureTimeNanos?.div(1_000_000)}"
        }

        override fun onEvent(generation: Long, track: Int, event: EngineEvent) {
            log += "event $event"
        }
    }

    @Test
    fun theScriptPlaysUpToEachHoldAndStartsOverOnOpen() = runTest {
        val time = TestTimeSource()
        val input = ScriptedAudioInput(
            listOf(
                ScriptStep.Event(EngineEvent.FirstAudio),
                ScriptStep.Audio(FloatArray(16)),
                ScriptStep.Hold,
                ScriptStep.Gap(5),
                ScriptStep.Audio(FloatArray(8)),
            ),
            time,
        )
        val sink = Sink()
        assertIs<EngineOpenResult.Opened>(input.open(EngineOpenSpec(request(), 1), sink))
        assertEquals(0, input.play())
        input.start()
        assertEquals(3, input.play())
        time += 7.milliseconds
        assertEquals(2, input.play())
        assertEquals(
            listOf("event FirstAudio", "audio 16 gap 0 at 0", "audio 8 gap 5 at 7"),
            sink.log,
        )
        input.open(EngineOpenSpec(request(), 2), sink)
        input.start()
        assertEquals(3, input.play())
    }

    @Test
    fun aScriptedRefusalIsReturned() = runTest {
        val input = ScriptedAudioInput(emptyList())
        input.openFailure = RecorderError.MicrophoneBusy(null)
        assertIs<EngineOpenResult.Refused>(input.open(EngineOpenSpec(request(), 1), Sink()))
    }

    @Test
    fun separateTracksKeepTheirOwnPositions() = runTest {
        val recorder = FakeAudioRecorder()
        val prepared = recorder.prepare(
            RecordingRequest(outputs = RecordingOutputs(stream = StreamOutput())),
        ).getOrNull()!!
        recorder.start()

        recorder.emitChunk(FloatArray(10))
        recorder.emitChunk(FloatArray(4), track = 1)
        recorder.emitChunk(FloatArray(6), track = 1)
        recorder.stop()

        val chunks = prepared.audio!!.toList()
        assertEquals(listOf(0, 1, 1), chunks.map { it.track })
        assertEquals(listOf(0L, 0L, 4L), chunks.map { it.startFrame })
    }
}
