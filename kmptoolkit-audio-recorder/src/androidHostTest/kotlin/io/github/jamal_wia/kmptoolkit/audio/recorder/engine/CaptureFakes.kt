@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.Applied
import io.github.jamal_wia.kmptoolkit.audio.recorder.AppliedProcessing
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceLossPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputStart
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionAction
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputId
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingFeature
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingOutputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.StreamOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi

/** What the fakes did, in order. */
internal class CallLog {
    val calls: MutableList<String> = mutableListOf()

    fun add(call: String) {
        calls.add(call)
    }

    fun indexOf(call: String): Int = calls.indexOf(call)
}

internal class FakeRecord(
    val spec: RecordSpec,
    val number: Int,
    private val log: CallLog,
) : AudioRecordPort {
    /** Each entry fills the destination and answers the number of values read. */
    val floatReads: ArrayDeque<(FloatArray) -> Int> = ArrayDeque()
    val shortReads: ArrayDeque<(ShortArray) -> Int> = ArrayDeque()
    val byteReads: ArrayDeque<(ByteArray) -> Int> = ArrayDeque()
    var startFails: Boolean = false
    var stays: Boolean = false
    var recording: Boolean = false
    var silenced: Boolean? = null
    var silence: ((Boolean) -> Unit)? = null
    var routing: (() -> Unit)? = null
    var preferred: Int? = null
    var routed: Int? = null
    var time: RecordTimestamp? = null
    var released: Boolean = false

    /** What registering or removing the silencing callback throws, as an OEM or old device may. */
    var silenceRegisterThrows: Throwable? = null
    var silenceUnregisterThrows: Throwable? = null

    override val sessionId: Int get() = 100 + number
    override var bufferFrames: Int = 24_000
    override val isRecording: Boolean get() = recording
    override val routedDeviceId: Int? get() = routed
    override var deviceSampleRate: Int? = null
    /** Runs once, after the next read of [isSilenced] took its value: what another thread does right then. */
    var afterSilencedRead: (() -> Unit)? = null

    override val isSilenced: Boolean?
        get() = silenced.also { afterSilencedRead.also { afterSilencedRead = null }?.invoke() }
    override var activeEffects: Set<ProcessingFeature> = emptySet()

    override fun setRoutingListener(listener: (() -> Unit)?) {
        routing = listener
    }

    override fun setSilenceListener(listener: ((silenced: Boolean) -> Unit)?) {
        (if (listener != null) silenceRegisterThrows else silenceUnregisterThrows)?.let { throw it }
        silence = listener
        log.add("record$number.silenceListener(${listener != null})")
    }

    var refusesPreferred: Boolean = false

    override fun setPreferredDevice(deviceId: Int?): Boolean {
        preferred = deviceId
        log.add("record$number.preferred($deviceId)")
        return !refusesPreferred
    }

    override fun start() {
        log.add("record$number.start")
        check(!startFails) { "refused" }
        recording = !stays
    }

    override fun stop() {
        log.add("record$number.stop")
        recording = false
    }

    override fun release() {
        log.add("record$number.release")
        released = true
    }

    override fun readFloats(destination: FloatArray, length: Int): Int =
        floatReads.removeFirstOrNull()?.invoke(destination) ?: 0

    override fun readShorts(destination: ShortArray, length: Int): Int =
        shortReads.removeFirstOrNull()?.invoke(destination) ?: 0

    override fun readBytes(destination: ByteArray, length: Int): Int =
        byteReads.removeFirstOrNull()?.invoke(destination) ?: 0

    override fun timestamp(): RecordTimestamp? = time
}

internal class FakeRecordFactory(private val log: CallLog) : RecordFactory {
    override var sdk: Int = 34
    var permitted: Boolean = true
    var unprocessed: Boolean = false
    var refused: (RecordSpec) -> Boolean = { false }
    val built: MutableList<FakeRecord> = mutableListOf()
    var onBuild: (FakeRecord) -> Unit = {}

    override fun hasRecordPermission(): Boolean = permitted

    var inCall: Boolean = false

    override fun isInCall(): Boolean = inCall

    override fun supportsUnprocessedSource(): Boolean = unprocessed

    var declaredTags: Set<String> = setOf("dictation")

    override fun declaresAttribution(tag: String): Boolean = tag in declaredTags

    override fun supports(sampleRate: Int, channelCount: Int, encoding: PcmEncoding): Boolean =
        !refused(RecordSpec(sampleRate, channelCount, encoding, source = 1, playback = null))

    /** Formats that are offered but whose record never comes up. */
    var broken: (RecordSpec) -> Boolean = { false }

    override fun create(spec: RecordSpec): RecordCreation {
        if (refused(spec)) return RecordCreation.FormatRefused
        if (broken(spec)) return RecordCreation.InitFailed
        val record = FakeRecord(spec, built.size, log)
        built.add(record)
        onBuild(record)
        log.add("record${record.number}.create")
        return RecordCreation.Created(record)
    }
}

/** Loops that only run when the test says so. */
internal class ManualLoops(private val log: CallLog) : ReaderLoops {
    private class Loop(val name: String, val step: () -> Boolean) {
        var ended: Boolean = false
    }

    private val loops: MutableList<Loop> = mutableListOf()

    val running: Int get() = loops.count { !it.ended }

    override fun start(name: String, step: () -> Boolean): ReaderLoop {
        val loop = Loop(name, step)
        loops.add(loop)
        return ReaderLoop {
            loop.ended = true
            log.add("join($name)")
        }
    }

    /** One step of every live loop; a loop whose step answers false ends. */
    fun run(steps: Int = 1) {
        repeat(steps) {
            loops.filter { !it.ended }.forEach { if (!it.step()) it.ended = true }
        }
    }
}

internal class Block(
    val track: Int,
    val samples: List<Float>,
    val precision: CapturePrecision,
    val captureTimeNanos: Long?,
    val generation: Long,
    val gapFrames: Long = 0,
)

internal class RecordingSink : EngineSink {
    val blocks: MutableList<Block> = mutableListOf()
    val events: MutableList<Pair<Int, EngineEvent>> = mutableListOf()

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
        val samples: List<Float> = buffer.copyOfRange(offset, offset + frames * channelCount).toList()
        blocks.add(Block(track, samples, precision, captureTimeNanos, generation, platformGapFrames))
    }

    override fun onEvent(generation: Long, track: Int, event: EngineEvent) {
        events.add(track to event)
    }
}

internal val OFF: AppliedProcessing =
    AppliedProcessing(Applied.OFF, Applied.OFF, Applied.OFF, Applied.OFF, systemMicrophoneMode = null)

internal class FakeProcessing(private val log: CallLog) : CaptureProcessing {
    var refusal: RecorderError? = null
    var source: Int = 6

    /** What [signalSupport] answers for each explicit signal. */
    var signals: Map<InputSignal, Support> =
        mapOf(InputSignal.RAW to Support.Supported, InputSignal.SPEECH to Support.Supported)

    override fun refusal(request: ProcessingRequest, signal: InputSignal): RecorderError? = refusal

    override fun support(feature: ProcessingFeature, signal: InputSignal): Support = Support.Unknown

    override fun signalSupport(signal: InputSignal): Support = signals[signal] ?: Support.Supported

    override fun source(request: ProcessingRequest, signal: InputSignal): Int = source

    override fun attach(
        sessionId: Int,
        request: ProcessingRequest,
        source: Int,
    ): AttachedProcessing = object : AttachedProcessing {
        override val applied: AppliedProcessing = OFF

        override fun release() = log.add("effects($sessionId).release")
    }
}

internal class FakeRouting(private val log: CallLog) : CaptureRouting {
    var gate: (suspend () -> Unit)? = null

    /** What the platform thread of the route reports through; set by the last [MicrophoneRoute.bind]. */
    var emit: ((EngineEvent) -> Unit)? = null

    override fun support(selection: InputSelection, start: InputStart?): Support = Support.Supported

    override suspend fun open(
        selection: InputSelection,
        onLoss: InterruptionAction,
        wish: RouteWish?,
        start: InputStart?,
        reportsEveryLoss: Boolean,
    ): MicrophoneRoute {
        log.add("route.open")
        return object : MicrophoneRoute {
            override fun bind(record: AudioRecordPort, emit: (EngineEvent) -> Unit) {
                this@FakeRouting.emit = emit
                log.add("route.bind")
            }

            override fun refresh(record: AudioRecordPort) = log.add("route.refresh")

            override suspend fun actualInput(record: AudioRecordPort): ActualInput {
                gate?.invoke()
                return ActualInput(null, InputKind.BUILT_IN, record.deviceSampleRate)
            }

            override fun unbind() = log.add("route.unbind")

            override fun close() = log.add("route.close")
        }
    }
}

internal class NoDeviceAudio : DeviceTrackSource {
    override fun support(sources: AudioSources): Support = Support.Unknown

    override fun open(sources: AudioSources, onStopped: () -> Unit): DeviceTrack = error("no device audio expected")
}

internal class CaptureHarness(
    var deviceAudio: DeviceTrackSource = NoDeviceAudio(),
) {
    val log = CallLog()
    val records = FakeRecordFactory(log)
    val loops = ManualLoops(log)
    val processing = FakeProcessing(log)
    val routing = FakeRouting(log)
    val sink = RecordingSink()
    var devicesClosed: Int = 0
    var modeHeld: Int = 0
    var listed: List<io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo> = emptyList()
    var deviceChange: (() -> Unit)? = null
    var playback: PlaybackPort = NoPlaybackPort

    fun engine(
        processing: CaptureProcessing = this.processing,
        routing: CaptureRouting = this.routing,
        encoders: (RecordingRequest) -> Map<OutputId, Support> = { emptyMap() },
        monitoring: (RecordingRequest) -> Support = { Support.Unknown },
        attributionTag: String? = null,
    ): AudioRecordEngine = AudioRecordEngine(
        records = records,
        attributionTag = attributionTag,
        loops = loops,
        processing = processing,
        routing = routing,
        deviceAudio = deviceAudio,
        catalog = { listed },
        observeDevices = { onChange ->
            deviceChange = onChange
            AutoCloseable {
                deviceChange = null
                devicesClosed++
            }
        },
        encoderSupport = encoders,
        monitoringSupport = monitoring,
        communicationMode = {
            modeHeld++
            AutoCloseable { modeHeld-- }
        },
        playback = playback,
    )
}

internal fun request(
    build: RequestBuilder.() -> Unit = {},
): RecordingRequest = RequestBuilder().apply(build).build()

internal class RequestBuilder {
    var selection: InputSelection? = null
    var sources: AudioSources? = null
    var format: io.github.jamal_wia.kmptoolkit.audio.recorder.CaptureFormat =
        io.github.jamal_wia.kmptoolkit.audio.recorder.CaptureFormat()
    var processing: ProcessingRequest = ProcessingRequest.Off
    var pause: io.github.jamal_wia.kmptoolkit.audio.recorder.PauseBehavior =
        io.github.jamal_wia.kmptoolkit.audio.recorder.PauseBehavior.RELEASE_INPUT
    var deviceLoss: DeviceLossPolicy = DeviceLossPolicy.FOLLOW_SYSTEM
    var monitoring: io.github.jamal_wia.kmptoolkit.audio.recorder.Monitoring? = null
    var playback: io.github.jamal_wia.kmptoolkit.audio.recorder.PlaybackPolicy? = null
    var privacySensitive: Boolean = false
    var inputSignal: InputSignal = InputSignal.AUTO

    fun build(): RecordingRequest = RecordingRequest(
        outputs = RecordingOutputs(stream = StreamOutput()),
        sources = sources ?: AudioSources.microphone(selection ?: InputSelection.SystemDefault),
        format = format,
        processing = processing,
        pause = pause,
        deviceLoss = deviceLoss,
        monitoring = monitoring,
        playback = playback,
        privacySensitive = privacySensitive,
        inputSignal = inputSignal,
    )
}
