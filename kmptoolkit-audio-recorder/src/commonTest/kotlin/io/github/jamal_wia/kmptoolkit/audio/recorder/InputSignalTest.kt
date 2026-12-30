@file:OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineOpenSpec
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineSink
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp.CombinedInputEngine
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest

internal object NoSink : EngineSink {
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
    ) = Unit

    override fun onEvent(generation: Long, track: Int, event: EngineEvent) = Unit
}

/** The choice of the input signal and what is told about the one that opens, from the contract of [InputSignal]. */
class InputSignalTest {

    private fun asked(signal: InputSignal, processing: ProcessingRequest = ProcessingRequest.Off): RecordingRequest =
        request().let {
            RecordingRequest(
                outputs = it.outputs,
                format = it.format,
                storage = it.storage,
                processing = processing,
                inputSignal = signal,
            )
        }

    private val supported: Map<InputSignal, Support> =
        signalSupport(Support.Supported, Support.Supported, Support.Supported)

    @Test
    fun theDefaultIsAutomaticAndNeverRefused() = runTest {
        val harness = Harness(this)

        assertEquals(InputSignal.AUTO, request().inputSignal)
        // A platform that offers no explicit signal still records with the automatic one.
        assertTrue(harness.recorder.prepare(asked(InputSignal.AUTO)).isSuccess)
        harness.recorder.release()
    }

    @Test
    fun anExplicitSignalThePlatformCannotOpenIsRefusedByNameAndNothingIsOpened() = runTest {
        val harness = Harness(this)
        val missing = Support.No(Unsupported(UnsupportedCode.HARDWARE_ABSENT))
        harness.engine.supportAnswer = {
            ScriptedEngine.report(inputSignals = signalSupport(raw = missing, speech = Support.Supported, standard = Support.Supported))
        }

        assertEquals(
            RecorderError.UnsupportedCaptureOption(CaptureOption.INPUT_SIGNAL, missing.reason),
            harness.recorder.prepare(asked(InputSignal.RAW)).errorOrNull(),
        )
        assertTrue(harness.engine.calls.none { it == "open" })
        // The other signal of the same platform is not affected.
        assertTrue(harness.recorder.prepare(asked(InputSignal.SPEECH)).isSuccess)
        harness.recorder.release()
    }

    @Test
    fun theDefaultReportOffersNoExplicitSignal() = runTest {
        val harness = Harness(this)

        for (signal in listOf(InputSignal.RAW, InputSignal.SPEECH, InputSignal.STANDARD)) {
            assertEquals(
                RecorderError.UnsupportedCaptureOption(
                    CaptureOption.INPUT_SIGNAL,
                    Unsupported(UnsupportedCode.PLATFORM_CANNOT),
                ),
                harness.recorder.prepare(asked(signal)).errorOrNull(),
            )
        }
        assertEquals(Support.Supported, harness.engine.support(asked(InputSignal.AUTO)).inputSignals[InputSignal.AUTO])
    }

    @Test
    fun theSignalThatOpensIsToldNextToTheInput() = runTest {
        val harness = Harness(this)
        harness.engine.supportAnswer = { ScriptedEngine.report(inputSignals = supported) }
        harness.engine.openedSignal = ActualSignal.RAW

        val prepared = harness.recorder.prepare(asked(InputSignal.RAW)).getOrNull()!!

        assertEquals(ActualSignal.RAW, prepared.input?.signal)
        assertEquals(InputSignal.RAW, harness.engine.openedRequest?.inputSignal)
        harness.recorder.release()
    }

    @Test
    fun anExplicitSignalWithARequiredFeatureIsRefusedAsAFeatureCombination() = runTest {
        val harness = Harness(this)
        val notOffered = Support.No(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
        harness.engine.supportAnswer = {
            ScriptedEngine.report(processing = notOffered, inputSignals = supported)
        }

        val error = harness.recorder.prepare(
            asked(InputSignal.RAW, ProcessingRequest(echoCancellation = Toggle.ON)),
        ).errorOrNull()

        assertEquals(RecorderError.UnsupportedProcessing(ProcessingFeature.ECHO_CANCELLATION, notOffered.reason), error)
        assertTrue(harness.engine.calls.none { it == "open" })
    }

    @Test
    fun bestEffortFeaturesNextToAnExplicitSignalAreLeftOffAndNeverRefuse() = runTest {
        val harness = Harness(this)
        val notOffered = Support.No(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
        // As an engine answers: a feature next to an explicit signal is a combination it does not offer.
        harness.engine.supportAnswer = { request ->
            ScriptedEngine.report(
                processing = if (request.inputSignal == InputSignal.AUTO) Support.Supported else notOffered,
                inputSignals = supported,
            )
        }

        val prepared = harness.recorder.prepare(asked(InputSignal.RAW, ProcessingRequest.VoiceCommunication))

        assertTrue(prepared.isSuccess)
        assertEquals(ProcessingRequest.Off, harness.engine.openedRequest?.processing)
        assertEquals(InputSignal.RAW, harness.engine.openedRequest?.inputSignal)
        harness.recorder.release()
    }

    @Test
    fun theSupportQueryKeepsTheSignalsWhenItFoldsInTheRecordersOwnDecisions() = runTest {
        val harness = Harness(this)
        val refusal = Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
        // A best-effort feature the platform lacks makes the report be rebuilt; the signals must survive that.
        harness.engine.supportAnswer = {
            ScriptedEngine.report(processing = refusal, inputSignals = supported)
        }
        val inputs: AudioInputs = DefaultAudioInputs(harness.engine)

        val report: SupportReport = inputs.support(
            asked(InputSignal.AUTO, ProcessingRequest.VoiceCommunication),
        )

        assertEquals(supported, report.inputSignals)
    }

    @Test
    fun aCombinedRequestAsksOnlyTheMicrophoneForASignalAndAnswersWithItsReport() = runTest {
        val microphone = ScriptedEngine()
        val device = ScriptedEngine()
        microphone.supportAnswer = { ScriptedEngine.report(inputSignals = supported) }
        val combined = CombinedInputEngine(microphone, device)
        val policy = PlaybackPolicy(otherApps = OtherAppsAudio.MIX)
        val request = RecordingRequest(
            outputs = RecordingOutputs(stream = StreamOutput()),
            sources = AudioSources.combined(
                AudioSources.microphone(),
                AudioSources.deviceAudio(DeviceAudioScope.System),
                TrackLayout.Separate,
            ),
            inputSignal = InputSignal.RAW,
            playback = policy,
            privacySensitive = true,
        )

        assertEquals(supported, combined.support(request).inputSignals)
        combined.open(EngineOpenSpec(request, generation = 1), NoSink)

        assertEquals(InputSignal.RAW, microphone.openedRequest?.inputSignal)
        assertEquals(InputSignal.AUTO, device.openedRequest?.inputSignal)
        // The playback policy and the privacy flag belong to the microphone engine alone.
        assertEquals(policy, microphone.openedRequest?.playback)
        assertEquals(true, microphone.openedRequest?.privacySensitive)
        assertNull(device.openedRequest?.playback)
        assertEquals(false, device.openedRequest?.privacySensitive)
        assertNull(device.openedRequest?.sources?.microphoneInput)
    }
}
