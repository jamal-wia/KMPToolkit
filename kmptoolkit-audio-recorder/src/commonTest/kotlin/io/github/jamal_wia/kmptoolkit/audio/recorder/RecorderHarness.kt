package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.files.Paths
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
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.testTimeSource

/**
 * A worker that can be shut down the way `ExecutorService.asCoroutineDispatcher()` behaves then: the job being
 * resumed is cancelled and its task runs on a fallback dispatcher, here [delegate] as well.
 */
internal class ClosableDispatcher(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
    var closed: Boolean = false

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        if (closed) context[Job]?.cancel(CancellationException("the worker is shut down"))
        delegate.dispatch(context, block)
    }
}

/** An engine the test drives by hand: nothing arrives unless the test pushes it. */
@OptIn(ToolkitInternalApi::class)
internal class ScriptedEngine : AudioInputEngine {
    var permissionState: PermissionState = PermissionState.GRANTED
    var supportAnswer: ((RecordingRequest) -> SupportReport)? = null
    var openRefusal: RecorderError? = null
    var openHold: CompletableDeferred<Unit>? = null

    /** The rate the engine says it delivers, when not the requested one. */
    var resampledFrom: Int? = null
    var supportHold: CompletableDeferred<Unit>? = null
    var onPause: ScriptedEngine.() -> Unit = {}
    var onStop: ScriptedEngine.() -> Unit = {}
    var onClose: () -> Unit = {}
    var startFailure: RecorderError? = null
    var onStart: ScriptedEngine.() -> Unit = {}
    var pauseFailure: RecorderError? = null
    var resumeFailure: RecorderError? = null
    var openedOutput: AudioOutputKind? = null

    /** The signal the engine says it opened. */
    var openedSignal: ActualSignal = ActualSignal.UNKNOWN

    /** The request of the last [open]. */
    var openedRequest: RecordingRequest? = null
    val calls: MutableList<String> = mutableListOf()
    private var sink: EngineSink? = null
    private var generation: Long = 0

    override val devices: StateFlow<List<AudioDeviceInfo>> = MutableStateFlow(emptyList())

    override fun permission(): PermissionState = permissionState

    override suspend fun support(request: RecordingRequest): SupportReport {
        supportHold?.await()
        return supportAnswer?.invoke(request) ?: report()
    }

    override suspend fun open(spec: EngineOpenSpec, sink: EngineSink): EngineOpenResult {
        calls += "open"
        openedRequest = spec.request
        openHold?.await()
        openRefusal?.let { return EngineOpenResult.Refused(it) }
        this.sink = sink
        generation = spec.generation
        return EngineOpenResult.Opened(
            ActualFormat(spec.request.format, null, null, CapturePrecision.FLOAT32, resampledFrom),
            ActualInput(null, InputKind.BUILT_IN, null, openedSignal),
            AppliedProcessing(Applied.OFF, Applied.OFF, Applied.OFF, Applied.OFF, null),
            openedOutput,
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
    override fun pause(): EngineCallResult {
        onPause()
        return call("pause", pauseFailure)
    }
    override fun resume(): EngineCallResult = call("resume", resumeFailure)

    override fun stop() {
        calls += "stop"
        onStop()
    }

    override fun close() {
        calls += "close"
        onClose()
    }

    fun audio(samples: FloatArray, gap: Long = 0, nanos: Long? = null, channels: Int = 1, track: Int = 0) {
        sink!!.onAudio(
            generation, track, samples, 0, samples.size / channels, channels, CapturePrecision.FLOAT32, nanos, gap,
        )
    }

    fun audio(frames: Int, value: Float = 0.5f) = audio(FloatArray(frames) { value })

    fun event(event: EngineEvent) = sink!!.onEvent(generation, 0, event)

    companion object {
        fun report(
            processing: Support = Support.Supported,
            input: Support = Support.Supported,
            playback: Support = Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT)),
            inputSignals: Map<InputSignal, Support> = NO_EXPLICIT_SIGNALS,
        ): SupportReport =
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
                playback = playback,
                inputSignals = inputSignals,
            )
    }
}

internal class FakeSink(val spec: FileSinkSpec, reports: FileSinkListener, val path: String) : FileSink {
    private var reported: OutputError? = null

    /** Like the real sinks, this one marks its open file with the failure it reports. */
    val listener: FileSinkListener = object : FileSinkListener by reports {
        override fun onFailed(error: OutputError) {
            reported = error
            reports.onFailed(error)
        }
    }

    val written: MutableList<Float> = mutableListOf()
    var silence: Long = 0
    var finished: Boolean = false
    var finishHold: CompletableDeferred<Unit>? = null
    var writeFailure: Throwable? = null
    var finishFailure: Throwable? = null

    /** Completed once the sink has been finished, on whichever thread did it. */
    val closed: CompletableDeferred<Unit> = CompletableDeferred()
    override val files: List<PlannedFile> = listOf(PlannedFile(spec.output.id, path, 0))

    override fun write(track: Int, samples: FloatArray) {
        check(!finished)
        writeFailure?.let { throw it }
        written += samples.toList()
    }

    override fun writeSilence(track: Int, frames: Long) {
        silence += frames
    }

    override suspend fun finish(): List<RecordedFile> {
        check(!finished) { "finished twice" }
        finishHold?.await()
        finishFailure?.let { throw it }
        finished = true
        closed.complete(Unit)
        val frames: Long = written.size + silence
        return listOf(RecordedFile(spec.output.id, path, 1, 0, 0, frames, reported == null, reported))
    }
}

/** Opens [FakeSink]s and "creates" their files in [files]. */
internal class FakeSinks(private val files: FakeRecordingFileSystem) : FileSinkFactory {
    val opened: MutableList<FakeSink> = mutableListOf()
    var refusal: RecorderError? = null
    var openHold: CompletableDeferred<Unit>? = null
    var finishHold: CompletableDeferred<Unit>? = null

    override suspend fun open(spec: FileSinkSpec, listener: FileSinkListener): FileSinkOpening {
        openHold?.await()
        refusal?.let { return FileSinkOpening.Refused(it) }
        // path-hygiene-ignore: PH4 logical names of the in-memory file system, never a host path
        val path: String = spec.output.path ?: "${spec.directory}/${spec.baseName}_${spec.output.id.value}"
        files.existingPaths.add(path)
        val sink = FakeSink(spec, listener, path)
        sink.finishHold = finishHold
        opened += sink
        return FileSinkOpening.Opened(sink)
    }
}

@OptIn(ToolkitInternalApi::class)
internal class FakeMonitor : MonitorPort {
    var answer: Support = Support.Supported
    val heard: MutableList<Float> = mutableListOf()
    var running: Boolean = false

    override fun support(monitoring: Monitoring, format: PcmFormat): Support = answer

    /** Reports the loss of the running monitor, as a removed headphone does. */
    var lose: () -> Unit = {}
    var starts: Int = 0

    override fun start(monitoring: Monitoring, format: PcmFormat, onLost: () -> Unit): Support {
        lose = onLost
        starts++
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
    val fileSystem: FakeRecordingFileSystem = FakeRecordingFileSystem(),
    workerContext: CoroutineContext = StandardTestDispatcher(scope.testScheduler),
    fileNameToken: FileNameToken = FileNameToken { "token" },
    /** Instead of [engine], for tests of an engine made of engines. */
    input: AudioInputEngine? = null,
    requestPermission: (suspend (ScriptedEngine) -> Unit)? = null,
) {
    val engine: ScriptedEngine = ScriptedEngine()
    val sinks: FakeSinks = FakeSinks(fileSystem)
    val monitor: FakeMonitor = FakeMonitor()
    val recorder: DefaultAudioRecorder = DefaultAudioRecorder(
        engine = input ?: engine,
        encoders = AnyEncoder,
        monitor = monitor,
        fileSinks = sinks,
        fileSystem = fileSystem,
        workerContext = workerContext,
        epochClock = EpochClock { 1_000 },
        fileNameToken = fileNameToken,
        timeSource = scope.testTimeSource,
        owners = owners,
        ingestCapacity = ingestCapacity,
        requestPermission = requestPermission?.let { ask -> { ask(engine) } },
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

/** Launches a coroutine that runs inside whatever resumes it, so a collector sees a value as it is published. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun CoroutineScope.launchEager(scheduler: TestCoroutineScheduler, block: suspend CoroutineScope.() -> Unit): Job =
    launch(UnconfinedTestDispatcher(scheduler), block = block)

/**
 * The configured directory of the scripted recorders. [RecordingStorage] takes only a path the host calls
 * absolute, so where "/recordings" is not one (a Windows JVM) it gets a drive; nothing is ever created there.
 */
internal val RECORDINGS: String = if (Paths.isAbsolute("/recordings")) "/recordings" else "C:\\recordings"

/** 16 kHz mono float with 100-sample chunks unless said otherwise. */
internal fun request(
    files: List<FileOutput> = listOf(WavOutput()),
    format: SampleFormat = SampleFormat.FLOAT32,
    processors: List<ProcessorOutput> = emptyList(),
    preRollFrames: Int = 0,
    trigger: StartTrigger = StartTrigger.Immediate,
    interruption: InterruptionPolicy = InterruptionPolicy.STOP,
    deviceLoss: DeviceLossPolicy = DeviceLossPolicy.FOLLOW_SYSTEM,
    pause: PauseBehavior = PauseBehavior.RELEASE_INPUT,
    monitoring: Monitoring? = null,
    sources: AudioSources = AudioSources.microphone(),
    minimumFreeSpaceBytes: Long = 8L * 1024 * 1024,
    silencedGrace: Duration = 400.milliseconds,
): RecordingRequest = RecordingRequest(
    silencedGrace = silencedGrace,
    sources = sources,
    minimumFreeSpaceBytes = minimumFreeSpaceBytes,
    outputs = RecordingOutputs(stream = StreamOutput(1_000), files = files, processors = processors),
    format = CaptureFormat(sampleRate = 16_000, sampleFormat = format, chunkDuration = 100.milliseconds / 16),
    preRoll = (preRollFrames * 1_000_000L / 16_000).microseconds,
    trigger = trigger,
    interruption = interruption,
    deviceLoss = deviceLoss,
    pause = pause,
    monitoring = monitoring,
    level = LevelSettings(window = 100.milliseconds / 16),
    storage = RecordingStorage(directoryPath = RECORDINGS),
)
