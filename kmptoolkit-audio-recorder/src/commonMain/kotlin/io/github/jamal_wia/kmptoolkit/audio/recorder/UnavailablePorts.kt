package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AudioEncoder
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AudioInputEngine
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderTarget
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineCallResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineOpenResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineOpenSpec
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineSink
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.MonitorPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.PermissionState
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.FileSinkFactory
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.FileSinkOpening
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// Stand-ins of the platform factories until the platform engines, the encoders and the file writers exist: every
// question is answered as unsupported and nothing is opened or written.

private val UNSUPPORTED: Unsupported = Unsupported(UnsupportedCode.UNSUPPORTED_RUNTIME)
private val NO: Support = Support.No(UNSUPPORTED)
private val REFUSED: RecorderError = RecorderError.InputUnavailable(UNSUPPORTED)

@OptIn(ToolkitInternalApi::class)
internal class UnavailableAudioInputEngine : AudioInputEngine {
    override val devices: StateFlow<List<AudioDeviceInfo>> =
        MutableStateFlow(emptyList<AudioDeviceInfo>()).asStateFlow()

    override fun permission(): PermissionState = PermissionState.Unknown

    override suspend fun support(request: RecordingRequest): SupportReport = SupportReport(
        format = NO,
        sources = NO,
        processing = ProcessingFeature.entries.associateWith { NO },
        codecs = request.outputs.files.filterIsInstance<EncodedOutput>().associate { it.id to NO },
        input = NO,
        monitoring = NO,
        pauseKeepInput = NO,
        silenceReporting = NO,
        captureTimestamps = NO,
    )

    override suspend fun open(spec: EngineOpenSpec, sink: EngineSink): EngineOpenResult =
        EngineOpenResult.Refused(REFUSED)

    override fun start(): EngineCallResult = EngineCallResult.Failure(REFUSED)
    override fun pause(): EngineCallResult = EngineCallResult.Failure(REFUSED)
    override fun resume(): EngineCallResult = EngineCallResult.Failure(REFUSED)
    override fun stop(): Unit = Unit
    override fun close(): Unit = Unit
}

@OptIn(ToolkitInternalApi::class)
internal object UnavailableEncoderPort : EncoderPort {
    override fun support(codec: Codec, format: PcmFormat): Support = NO

    override fun open(codec: Codec, format: PcmFormat, target: EncoderTarget): EncoderResult<AudioEncoder> =
        EncoderResult.Failure(OutputError.Encoder(codec.toString(), platformCode = null))
}

@OptIn(ToolkitInternalApi::class)
internal object UnavailableMonitorPort : MonitorPort {
    override fun support(monitoring: Monitoring, format: PcmFormat): Support = NO
    override fun start(monitoring: Monitoring, format: PcmFormat, onLost: () -> Unit): Support = NO
    override fun write(samples: FloatArray, offset: Int, frames: Int): Unit = Unit
    override fun stop(): Unit = Unit
}

internal val UnavailableFileSinks: FileSinkFactory = FileSinkFactory { spec, _ ->
    FileSinkOpening.Refused(
        RecorderError.OutputOpenFailed(spec.output.id, OutputError.Encoder("unavailable", platformCode = null)),
    )
}
