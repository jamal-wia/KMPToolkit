package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** [Toggle.IF_AVAILABLE]: what the platform lacks is left off, what it has is asked, [Toggle.ON] still refuses. */
@OptIn(ToolkitInternalApi::class)
class RecorderBestEffortProcessingTest {

    private fun voice(processing: ProcessingRequest) = RecordingRequest(
        outputs = RecordingOutputs(stream = StreamOutput()),
        processing = processing,
    )

    private fun report(refusals: Map<ProcessingFeature, UnsupportedCode>): SupportReport {
        val base: SupportReport = ScriptedEngine.report()
        return SupportReport(
            format = base.format,
            sources = base.sources,
            processing = base.processing + refusals.mapValues { Support.No(Unsupported(it.value)) },
            codecs = base.codecs,
            input = base.input,
            monitoring = base.monitoring,
            pauseKeepInput = base.pauseKeepInput,
            silenceReporting = base.silenceReporting,
            captureTimestamps = base.captureTimestamps,
        )
    }

    /** As iOS: echo cancellation and noise suppression are one switch, gain control exists only inside it. */
    private fun paired(request: RecordingRequest): SupportReport {
        val echo: Boolean = request.processing.echoCancellation == Toggle.ON
        val noise: Boolean = request.processing.noiseSuppression == Toggle.ON
        val refused: MutableList<ProcessingFeature> = mutableListOf()
        if (echo && !noise) refused += ProcessingFeature.ECHO_CANCELLATION
        if (noise && !echo) refused += ProcessingFeature.NOISE_SUPPRESSION
        if (request.processing.gainControl == Toggle.ON && !(echo && noise)) refused += ProcessingFeature.GAIN_CONTROL
        return report(refused.associateWith { UnsupportedCode.COMBINATION_NOT_OFFERED })
    }

    @Test
    fun aPlatformWithoutAnyProcessingStillPreparesVoiceCommunication() = runTest {
        val harness = Harness(this)
        val asked: MutableList<ProcessingRequest> = mutableListOf()
        harness.engine.supportAnswer = { request ->
            asked += request.processing
            report(ProcessingFeature.entries.associateWith { UnsupportedCode.HARDWARE_ABSENT })
        }

        val prepared = harness.recorder.prepare(voice(ProcessingRequest.VoiceCommunication))

        assertTrue(prepared.isSuccess)
        assertEquals(ProcessingRequest.Off, asked.last())
    }

    @Test
    fun theStrictPresetIsStillRefused() = runTest {
        val harness = Harness(this)
        harness.engine.supportAnswer = {
            report(mapOf(ProcessingFeature.GAIN_CONTROL to UnsupportedCode.HARDWARE_ABSENT))
        }

        val error = harness.recorder.prepare(voice(ProcessingRequest.VoiceCommunicationStrict)).errorOrNull()

        assertIs<RecorderError.UnsupportedProcessing>(error)
    }

    @Test
    fun pairedFeaturesAreAskedTogether() = runTest {
        val resolved = resolveProcessing(voice(ProcessingRequest.VoiceCommunication)) { paired(it) }

        assertEquals(ProcessingRequest.VoiceCommunicationStrict, resolved.request.processing)
    }

    @Test
    fun aHalfOfAPairIsLeftOffWhenTheOtherIsOff() = runTest {
        val request = voice(
            ProcessingRequest(echoCancellation = Toggle.IF_AVAILABLE, gainControl = Toggle.IF_AVAILABLE),
        )

        val resolved = resolveProcessing(request) { paired(it) }

        assertEquals(ProcessingRequest.Off, resolved.request.processing)
        assertEquals(
            setOf(ProcessingFeature.ECHO_CANCELLATION, ProcessingFeature.GAIN_CONTROL),
            resolved.refused.keys,
        )
    }
}
