package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AudioInputEngine
import io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.coroutines.flow.StateFlow

/**
 * [AudioInputs] over an engine.
 *
 * @param picker shows the system microphone-mode picker where the platform has one.
 */
@OptIn(ToolkitInternalApi::class, ToolkitInheritanceApi::class)
internal class DefaultAudioInputs(
    private val engine: AudioInputEngine,
    private val picker: () -> Support = { Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT)) },
) : AudioInputs {
    override val devices: StateFlow<List<AudioDeviceInfo>> get() = engine.devices

    override suspend fun support(request: RecordingRequest): SupportReport = engine.supportReport(request)

    override fun showSystemMicrophoneModePicker(): Support = picker()

    override fun release() {
        engine.close()
    }
}

@OptIn(ToolkitInternalApi::class)
/** The engine's answer with the processing the recorder itself would refuse folded in: what [AudioInputs] tells. */
internal suspend fun AudioInputEngine.supportReport(request: RecordingRequest): SupportReport {
    val resolved: ResolvedProcessing = resolveProcessing(request, ::support)
    val report: SupportReport = resolved.report
    if (resolved.refused.isEmpty()) return report
    return SupportReport(
        format = report.format,
        sources = report.sources,
        processing = report.processing + resolved.refused,
        codecs = report.codecs,
        input = report.input,
        monitoring = report.monitoring,
        pauseKeepInput = report.pauseKeepInput,
        silenceReporting = report.silenceReporting,
        captureTimestamps = report.captureTimestamps,
        playback = report.playback,
        privacySensitive = report.privacySensitive,
        inputSignals = report.inputSignals,
    )
}
