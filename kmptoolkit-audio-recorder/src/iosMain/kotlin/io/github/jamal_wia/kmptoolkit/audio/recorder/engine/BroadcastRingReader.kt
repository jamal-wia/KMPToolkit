@file:OptIn(ToolkitInternalApi::class, ExperimentalForeignApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.BroadcastDeviceSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.BroadcastTrack
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingFeature
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderOperation
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.SupportReport
import io.github.jamal_wia.kmptoolkit.audio.recorder.Toggle
import io.github.jamal_wia.kmptoolkit.audio.recorder.Unsupported
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.readRing
import io.github.jamal_wia.kmptoolkit.audio.recorder.readRingHeader
import io.github.jamal_wia.kmptoolkit.audio.recorder.ringPath
import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.get
import kotlinx.cinterop.set
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPCMFormatFloat32
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

private val POLL: Duration = 20.milliseconds

/**
 * The app side of a broadcast extension: reads the rings the `BroadcastAudioForwarder` fills, converted to the
 * requested format. A broadcast that ends is reported as `ProjectionStopped`.
 *
 * With [BroadcastTrack.MIXED] the tracks are added frame by frame as they arrive, without aligning their clocks.
 */
internal class BroadcastRingReader(
    private val directory: (appGroup: String) -> String?,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : AudioInputEngine {

    private val lock: StateMachineLock = StateMachineLock()

    // Guarded by `lock`.
    private var current: Reading? = null

    override val devices: StateFlow<List<AudioDeviceInfo>> =
        MutableStateFlow<List<AudioDeviceInfo>>(emptyList()).asStateFlow()

    // The user grants the broadcast itself, through the system picker.
    override fun permission(): PermissionState = PermissionState.Granted

    override suspend fun support(request: RecordingRequest): SupportReport {
        val none = Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
        return SupportReport(
            format = Support.Unknown,
            sources = if (request.sources is BroadcastDeviceSources) Support.Supported else none,
            processing = ProcessingFeature.entries.associateWith { none },
            codecs = emptyMap(),
            input = Support.Unknown,
            monitoring = Support.Unknown,
            pauseKeepInput = Support.Supported,
            silenceReporting = none,
            captureTimestamps = none,
        )
    }

    override suspend fun open(spec: EngineOpenSpec, sink: EngineSink): EngineOpenResult {
        close()
        val request: RecordingRequest = spec.request
        val source: BroadcastDeviceSources = request.sources as? BroadcastDeviceSources
            ?: return refused(RecorderError.UnsupportedSource(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED)))
        val processing = request.processing
        val asked: ProcessingFeature? = when {
            processing.noiseSuppression == Toggle.On -> ProcessingFeature.NOISE_SUPPRESSION
            processing.echoCancellation == Toggle.On -> ProcessingFeature.ECHO_CANCELLATION
            processing.gainControl == Toggle.On -> ProcessingFeature.GAIN_CONTROL
            processing.voiceIsolation == Toggle.On -> ProcessingFeature.VOICE_ISOLATION
            else -> null
        }
        if (asked != null) {
            val reason = Unsupported(UnsupportedCode.PLATFORM_CANNOT)
            return refused(RecorderError.UnsupportedProcessing(asked, reason))
        }
        val folder: String = directory(source.channel.appGroupIdentifier)
            ?: return refused(RecorderError.EngineFailure(RecorderOperation.PREPARE))
        val tracks: List<BroadcastTrack> = if (source.track == BroadcastTrack.MIXED) {
            listOf(BroadcastTrack.APP_AUDIO, BroadcastTrack.MICROPHONE)
        } else {
            listOf(source.track)
        }
        val paths: List<String> = tracks.map { ringPath(folder, source.channel.channelName, it) }
        lock.exclusive { current = Reading(spec, sink, paths.map { Ring(it, request) }) }
        return EngineOpenResult.Opened(
            format = ActualFormat(request.format, null, null, CapturePrecision.UNKNOWN, null),
            input = ActualInput(null, InputKind.BROADCAST, null),
            processing = iosAppliedProcessing(voiceProcessing = false, gainControl = false, microphoneMode = null),
        )
    }

    override fun start(): EngineCallResult {
        val reading: Reading = lock.exclusive { current }
            ?: return EngineCallResult.Failure(RecorderError.EngineFailure(RecorderOperation.START))
        lock.exclusive {
            reading.rings.forEach { it.skipToNow() }
            reading.delivering = true
        }
        reading.job = CoroutineScope(dispatcher).launch {
            while (isActive) {
                lock.exclusive { if (current === reading) reading.poll() }
                delay(POLL)
            }
        }
        return EngineCallResult.Success
    }

    override fun pause(): EngineCallResult {
        lock.exclusive { current?.delivering = false }
        return EngineCallResult.Success
    }

    override fun resume(): EngineCallResult {
        val reading: Reading = lock.exclusive { current }
            ?: return EngineCallResult.Failure(RecorderError.EngineFailure(RecorderOperation.RESUME))
        lock.exclusive {
            reading.rings.forEach { it.skipToNow() }
            reading.delivering = true
        }
        return EngineCallResult.Success
    }

    override fun stop() {
        val reading: Reading = lock.exclusive { current?.also { it.delivering = false } } ?: return
        reading.job?.cancel()
    }

    override fun close() {
        stop()
        lock.exclusive { current = null }
    }

    private fun refused(error: RecorderError): EngineOpenResult = EngineOpenResult.Refused(error)

    /** One track's ring as this reading follows it. Used with `lock` held. */
    private class Ring(private val path: String, private val request: RecordingRequest) {
        private var sessionId: Long? = null
        private var position: Long = 0
        private var converter: PcmConverter? = null
        private var from: AVAudioFormat? = null

        /** Converted frames not delivered yet. */
        var pending: FloatArray = FloatArray(0)
        var lost: Long = 0

        /** A broadcast was seen running on this ring. */
        var live: Boolean = false
        var ended: Boolean = false

        /** Audio written before now is not part of the recording. */
        fun skipToNow() {
            pending = FloatArray(0)
            lost = 0
            val header = readRingHeader(path) ?: return
            sessionId = header.sessionId
            position = header.writtenFrames
            live = !header.finished
            open(header.sampleRate, header.channelCount)
        }

        fun read() {
            var found = readRing(path, position) ?: return
            if (found.header.sessionId != sessionId) {
                sessionId = found.header.sessionId
                open(found.header.sampleRate, found.header.channelCount)
                found = readRing(path, 0) ?: return
            }
            position = found.nextPosition
            // A finished ring that was never seen running is left over from an earlier broadcast.
            if (!found.header.finished) live = true
            ended = live && found.header.finished
            lost += found.lostFrames * request.format.sampleRate / found.header.sampleRate
            if (found.samples.isNotEmpty()) pending += convert(found.samples, found.header.channelCount)
        }

        private fun open(sampleRate: Int, channelCount: Int) {
            val format = AVAudioFormat(
                commonFormat = AVAudioPCMFormatFloat32,
                sampleRate = sampleRate.toDouble(),
                channels = channelCount.toUInt(),
                interleaved = false,
            )
            from = format
            converter = PcmConverter(format, request.format.sampleRate, request.format.channelCount)
        }

        private fun convert(samples: FloatArray, channelCount: Int): FloatArray {
            val format: AVAudioFormat = from ?: return FloatArray(0)
            val frames: Int = samples.size / channelCount
            val buffer = AVAudioPCMBuffer(pCMFormat = format, frameCapacity = frames.toUInt())
            val channels = buffer.floatChannelData ?: return FloatArray(0)
            for (channel in 0 until channelCount) {
                val data = channels[channel] ?: return FloatArray(0)
                for (frame in 0 until frames) data[frame] = samples[frame * channelCount + channel]
            }
            buffer.frameLength = frames.toUInt()
            return converter?.convert(buffer) ?: FloatArray(0)
        }
    }

    private class Reading(spec: EngineOpenSpec, val sink: EngineSink, val rings: List<Ring>) {
        private val generation: Long = spec.generation
        private val channelCount: Int = spec.request.format.channelCount
        var job: Job? = null
        var delivering: Boolean = false
        private var first: Boolean = true
        private var reportedEnd: Boolean = false

        /** Called with `lock` held. */
        fun poll() {
            if (!delivering) return
            rings.forEach { it.read() }
            deliver()
            // Over once every track that ran has finished.
            val ran: List<Ring> = rings.filter { it.live }
            if (!reportedEnd && ran.isNotEmpty() && ran.all { it.ended }) {
                reportedEnd = true
                sink.onEvent(generation, 0, EngineEvent.Interrupted(InterruptionReason.ProjectionStopped))
            }
        }

        private fun deliver() {
            // A track the broadcast never fed, such as a switched-off microphone, does not hold the others back.
            val feeding: List<Ring> = rings.filter { it.live && (!it.ended || it.pending.isNotEmpty()) }
            if (feeding.isEmpty()) return
            val count: Int = feeding.minOf { it.pending.size }
            if (count == 0) return
            val mixed = FloatArray(count)
            feeding.forEach { ring: Ring ->
                for (index in 0 until count) mixed[index] = (mixed[index] + ring.pending[index]).coerceIn(-1f, 1f)
                ring.pending = ring.pending.copyOfRange(count, ring.pending.size)
            }
            val lost: Long = feeding.maxOf { it.lost }
            feeding.forEach { it.lost = 0 }
            if (first) {
                first = false
                sink.onEvent(generation, 0, EngineEvent.FirstAudio)
            }
            sink.onAudio(
                generation,
                0,
                mixed,
                0,
                count / channelCount,
                channelCount,
                CapturePrecision.FLOAT32,
                null,
                lost,
            )
        }
    }
}
