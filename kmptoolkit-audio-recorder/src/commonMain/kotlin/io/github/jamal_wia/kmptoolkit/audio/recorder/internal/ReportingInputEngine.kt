@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.internal

import io.github.jamal_wia.kmptoolkit.audio.recorder.EncodedOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.Monitoring
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.SupportReport
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AudioInputEngine
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.MonitorPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp.PerTrackRates
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi

/**
 * [engine] with the part of a support report that only the recorder's other ports know: its codecs and whether it can
 * monitor. For engines that do not take those ports themselves.
 */
internal class ReportingInputEngine(
    private val engine: AudioInputEngine,
    private val encoders: EncoderPort,
    private val monitor: MonitorPort,
) : AudioInputEngine by engine, PerTrackRates {
    override val trackRates: List<Int?>? get() = (engine as? PerTrackRates)?.trackRates

    override suspend fun support(request: RecordingRequest): SupportReport {
        val report: SupportReport = engine.support(request)
        val pcm = PcmFormat(request.format.sampleRate, request.format.channelCount, request.format.sampleFormat)
        return SupportReport(
            format = report.format,
            sources = report.sources,
            processing = report.processing,
            codecs = request.outputs.files.filterIsInstance<EncodedOutput>()
                .associate { it.id to encoders.support(it.codec, pcm) },
            input = report.input,
            monitoring = if (request.sources.microphoneInput == null) {
                Support.No(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
            } else {
                monitor.support(request.monitoring ?: Monitoring(), pcm)
            },
            pauseKeepInput = report.pauseKeepInput,
            silenceReporting = report.silenceReporting,
            captureTimestamps = report.captureTimestamps,
            playback = report.playback,
            privacySensitive = report.privacySensitive,
            inputSignals = report.inputSignals,
        )
    }
}
