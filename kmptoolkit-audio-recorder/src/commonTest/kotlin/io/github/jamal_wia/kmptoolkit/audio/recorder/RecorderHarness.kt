package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AudioEncoder
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AudioInputEngine
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderTarget
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineCallResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineOpenResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineOpenSpec
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineSink
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.MonitorPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.PermissionState
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.MicrophoneOwners
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.FileSink
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.FileSinkFactory
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.FileSinkListener
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.FileSinkOpening
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.FileSinkSpec
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.testTimeSource

/** An engine the test drives by hand: nothing arrives unless the test pushes it. */
@OptIn(ToolkitInternalApi::class)
internal class ScriptedEngine : AudioInputEngine {
    var permissionState: PermissionState = PermissionState.Granted
    var supportAnswer: ((RecordingRequest) -> SupportReport)? = null
    var openRefusal: RecorderError? = null
    var openHold: CompletableDeferred<Unit>? = null

    /** The rate the engine says it delivers, when not the requested one. */
    var resampledFrom: Int? = null
    var startFailure: RecorderError? = null
    var onStart: ScriptedEngine.() -> Unit = {}
    var pauseFailure: RecorderError? = null
    var resumeFailure: RecorderError? = null
    val calls: MutableList<String> = mutableListOf()
    private var sink: EngineSink? = null
    private var generation: Long = 0

    override val devices: StateFlow<List<AudioDeviceInfo>> = MutableStateFlow(emptyList())

    override fun permission(): PermissionState = permissionState

    override suspend fun support(request: RecordingRequest): SupportReport =
        supportAnswer?.invoke(request) ?: report()

    override suspend fun open(spec: EngineOpenSpec, sink: EngineSink): EngineOpenResult {
        calls += "open"
        openHold?.await()
        openRefusal?.let { return EngineOpenResult.Refused(it) }
        this.sink = sink
        generation = spec.generation
        return EngineOpenResult.Opened(
            ActualFormat(spec.request.format, null, null, CapturePrecision.FLOAT32, resampledFrom),
            ActualInput(null, InputKind.BUILT_IN, null),
            AppliedProcessing(Applied.Off, Applied.Off, Applied.Off, Applied.Off, null),
        )
    }

    private fun call(name: String, failure: RecorderError?): EngineCallResult {
        calls += name
        return failure?.let(EngineCallResult::Failure) ?: EngineCallResult.Success
    }

    override fun start(): EngineCallResult {
        onStart()
        return call("start", startFailure)
    }
    override fun pause(): EngineCallResult = call("pause", pauseFailure)
    override fun resume(): EngineCallResult = call("resume", resumeFailure)

    override fun stop() {
        calls += "stop"
    }

    override fun close() {
        calls += "close"
    }

    fun audio(samples: FloatArray, gap: Long = 0, nanos: Long? = null, channels: Int = 1) {
        sink!!.onAudio(
            generation, 0, samples, 0, samples.size / channels, channels, CapturePrecision.FLOAT32, nanos, gap,
        )
    }

    fun audio(frames: Int, value: Float = 0.5f) = audio(FloatArray(frames) { value })

    fun event(event: EngineEvent) = sink!!.onEvent(generation, 0, event)

    companion object {
        fun report(processing: Support = Support.Supported, input: Support = Support.Supported): SupportReport =
            SupportReport(
                format = Support.Supported,
                sources = Support.Supported,
                processing = ProcessingFeature.entries.associateWith { processing },
                codecs = emptyMap(),
                input = input,
                monitoring = Support.Supported,
                pauseKeepInput = Support.Supported,
                silenceReporting = Support.Supported,
                captureTimestamps = Support.Supported,
            )
    }
}

internal class FakeSink(val spec: FileSinkSpec, val listener: FileSinkListener, val path: String) : FileSink {
    val written: MutableList<Float> = mutableListOf()
    var silence: Long = 0
    var finished: Boolean = false
    override val files: List<PlannedFile> = listOf(PlannedFile(spec.output.id, path, 0))

    override fun write(track: Int, samples: FloatArray) {
        check(!finished)
        written += samples.toList()
    }

    override fun writeSilence(track: Int, frames: Long) {
        silence += frames
    }

    override suspend fun finish(): List<RecordedFile> {
        check(!finished) { "finished twice" }
        finished = true
        return listOf(RecordedFile(spec.output.id, path, 1, 0, 0, written.size + silence, true, null))
    }
}

/** Opens [FakeSink]s and "creates" their files in [files]. */
internal class FakeSinks(private val files: FakeRecordingFileSystem) : FileSinkFactory {
    val opened: MutableList<FakeSink> = mutableListOf()
    var refusal: RecorderError? = null

    override suspend fun open(spec: FileSinkSpec, listener: FileSinkListener): FileSinkOpening {
        refusal?.let { return FileSinkOpening.Refused(it) }
        // path-hygiene-ignore: PH4 logical names of the in-memory file system, never a host path
        val path: String = spec.output.path ?: "${spec.directory}/${spec.baseName}_${spec.output.id.value}"
        files.existingPaths.add(path)
        return FileSinkOpening.Opened(FakeSink(spec, listener, path).also { opened += it })
    }
}

@OptIn(ToolkitInternalApi::class)
internal class FakeMonitor : MonitorPort {
    var answer: Support = Support.Supported
    val heard: MutableList<Float> = mutableListOf()
    var running: Boolean = false

    override fun support(monitoring: Monitoring, format: PcmFormat): Support = answer

    override fun start(monitoring: Monitoring, format: PcmFormat): Support {
        running = answer == Support.Supported
        return answer
    }

    override fun write(samples: FloatArray, offset: Int, frames: Int) {
        heard += samples.copyOfRange(offset, offset + frames).toList()
    }

    override fun stop() {
        running = false
    }
}

@OptIn(ToolkitInternalApi::class)
internal object AnyEncoder : EncoderPort {
    override fun support(codec: Codec, format: PcmFormat): Support = Support.Supported

    override fun open(codec: Codec, format: PcmFormat, target: EncoderTarget): EncoderResult<AudioEncoder> =
        EncoderResult.Failure(OutputError.Encoder("test", null))
}

/** A recorder over scripted stand-ins on the test's own scheduler and clock. */
@OptIn(ExperimentalCoroutinesApi::class, ToolkitInternalApi::class)
internal class Harness(
    private val scope: TestScope,
    val owners: MicrophoneOwners = MicrophoneOwners(),
    ingestCapacity: Int = DEFAULT_INGEST_CAPACITY,
) {
    val engine: ScriptedEngine = ScriptedEngine()
    val fileSystem: FakeRecordingFileSystem = FakeRecordingFileSystem()
    val sinks: FakeSinks = FakeSinks(fileSystem)
    val monitor: FakeMonitor = FakeMonitor()
    val recorder: DefaultAudioRecorder = DefaultAudioRecorder(
        engine = engine,
        encoders = AnyEncoder,
        monitor = monitor,
        fileSinks = sinks,
        fileSystem = fileSystem,
        workerContext = StandardTestDispatcher(scope.testScheduler),
        epochClock = EpochClock { 1_000 },
        fileNameToken = FileNameToken { "token" },
        timeSource = scope.testTimeSource,
        owners = owners,
        ingestCapacity = ingestCapacity,
    )
    val chunks: MutableList<AudioChunk> = mutableListOf()
    val events: MutableList<RecordingEvent> = mutableListOf()

    init {
        val eager = UnconfinedTestDispatcher(scope.testScheduler)
        scope.backgroundScope.launch(eager) { recorder.audio.collect { chunks += it } }
        scope.backgroundScope.launch(eager) { recorder.events.collect { events += it } }
    }

    val state: RecorderState get() = recorder.state.value

    fun settle() = scope.testScheduler.runCurrent()

    inline fun <reified T : RecordingEvent> events(): List<T> = events.filterIsInstance<T>()

    val stream: List<Float> get() = chunks.flatMap { it.samples.toList() }
}

/** 16 kHz mono float with 100-sample chunks unless said otherwise. */
internal fun request(
    files: List<FileOutput> = listOf(WavOutput()),
    format: SampleFormat = SampleFormat.FLOAT32,
    processors: List<ProcessorOutput> = emptyList(),
    preRollFrames: Int = 0,
    trigger: StartTrigger = StartTrigger.Immediate,
    interruption: InterruptionPolicy = InterruptionPolicy.Stop,
    deviceLoss: DeviceLossPolicy = DeviceLossPolicy.FollowSystem,
    pause: PauseBehavior = PauseBehavior.ReleaseInput,
    monitoring: Monitoring? = null,
): RecordingRequest = RecordingRequest(
    outputs = RecordingOutputs(stream = StreamOutput(1_000), files = files, processors = processors),
    format = CaptureFormat(sampleRate = 16_000, sampleFormat = format, chunkDuration = 100.milliseconds / 16),
    preRoll = (preRollFrames * 1_000_000L / 16_000).microseconds,
    trigger = trigger,
    interruption = interruption,
    deviceLoss = deviceLoss,
    pause = pause,
    monitoring = monitoring,
    level = LevelSettings(window = 100.milliseconds / 16),
    storage = RecordingStorage(directoryPath = "/recordings"),
)
