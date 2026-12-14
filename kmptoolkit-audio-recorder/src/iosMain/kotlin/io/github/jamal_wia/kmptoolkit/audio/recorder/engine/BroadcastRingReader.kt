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
import io.github.jamal_wia.kmptoolkit.audio.recorder.RingFile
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

/** Polls without new audio after which a running track no longer holds the mix back: 200 ms. */
private const val STALE_POLLS: Int = 10

/** Polls without new audio on any running track after which the broadcast is taken for dead: 3 s. */
private const val DEAD_POLLS: Int = 150

/**
 * The app side of a broadcast extension: reads the rings the `BroadcastAudioForwarder` fills, converted to the
 * requested format. A broadcast that ends is reported as `ProjectionStopped`.
 *
 * With [BroadcastTrack.MIXED] the tracks are added frame by frame as they arrive, without aligning their clocks. A
 * track that stops arriving is mixed as silence after 200 ms; when every running track has been silent for 3 s, the
 * extension is taken for dead. A ring is deleted once its broadcast has ended and was read.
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
            reading.skipToNow()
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
            reading.skipToNow()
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
        lock.exclusive {
            current?.rings?.forEach { it.close() }
            current = null
        }
    }

    private fun refused(error: RecorderError): EngineOpenResult = EngineOpenResult.Refused(error)

    /** One track's ring as this reading follows it. Used with `lock` held. */
    private class Ring(path: String, private val request: RecordingRequest) {
        private val file: RingFile = RingFile(path)
        private var sessionId: Long? = null
        private var position: Long = 0
        private var converter: PcmConverter? = null
        private var from: AVAudioFormat? = null

        /** Most converted frames held back: what the ring itself holds. */
        private var limit: Long = Long.MAX_VALUE

        /** Converted frames not delivered yet. */
        var pending: FloatArray = FloatArray(0)
        var lost: Long = 0

        /** New audio was seen on this ring, so its broadcast runs: a leftover file never gets this far. */
        var live: Boolean = false
        var ended: Boolean = false

        /** Polls since the last new audio. */
        var idlePolls: Int = 0

        val stale: Boolean get() = !ended && idlePolls >= STALE_POLLS

        /** Audio written before now is not part of the recording. */
        fun skipToNow() {
            pending = FloatArray(0)
            lost = 0
            idlePolls = 0
            val header = file.header() ?: return
            if (header.finished) {
                // Over before now: a leftover, or a broadcast that ended during the pause.
                if (live) ended = true
                file.delete()
                return
            }
            sessionId = header.sessionId
            position = header.writtenFrames
            open(header.sampleRate, header.channelCount)
            limit = header.capacityFrames * request.format.sampleRate / header.sampleRate
        }

        fun read() {
            idlePolls++
            var found = file.read(position) ?: return
            if (found.header.sessionId != sessionId) {
                sessionId = found.header.sessionId
                open(found.header.sampleRate, found.header.channelCount)
                limit = found.header.capacityFrames * request.format.sampleRate / found.header.sampleRate
                position = 0
                found = file.read(0) ?: return
            }
            val fresh: Boolean = found.nextPosition > position || found.lostFrames > 0
            position = found.nextPosition
            if (fresh) {
                live = true
                idlePolls = 0
            }
            ended = live && found.header.finished
            lost += found.lostFrames * request.format.sampleRate / found.header.sampleRate
            if (found.samples.isNotEmpty()) pending += convert(found.samples, found.header.channelCount)
            val excess: Long = pending.size / request.format.channelCount - limit
            if (excess > 0) {
                pending = pending.copyOfRange(excess.toInt() * request.format.channelCount, pending.size)
                lost += excess
            }
            // Everything of an ended broadcast has been read: none of the user's audio stays in the App Group.
            if (found.header.finished) file.delete()
        }

        fun close() {
            file.close()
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
        fun skipToNow() {
            rings.forEach { it.skipToNow() }
        }

        /** Called with `lock` held. */
        fun poll() {
            if (!delivering) return
            rings.forEach { it.read() }
            deliver()
            // Over once every track that ran has finished.
            val ran: List<Ring> = rings.filter { it.live }
            val over: Boolean = ran.isNotEmpty() && ran.all { it.ended || it.idlePolls >= DEAD_POLLS }
            if (!reportedEnd && over) {
                reportedEnd = true
                sink.onEvent(generation, 0, EngineEvent.Interrupted(InterruptionReason.ProjectionStopped))
            }
        }

        private fun deliver() {
            // A track the broadcast never fed, such as a switched-off microphone, does not hold the others back.
            val feeding: List<Ring> = rings.filter { it.live && (!it.ended || it.pending.isNotEmpty()) }
            // The arriving tracks set the pace; a stale one is silence where it has nothing.
            val arriving: List<Ring> = feeding.filter { !it.stale }
            val count: Int = if (arriving.isEmpty()) {
                feeding.maxOfOrNull { it.pending.size } ?: 0
            } else {
                arriving.minOf { it.pending.size }
            }
            if (count == 0) return
            val mixed = FloatArray(count)
            feeding.forEach { ring: Ring ->
                val held: Int = minOf(count, ring.pending.size)
                for (index in 0 until held) mixed[index] = (mixed[index] + ring.pending[index]).coerceIn(-1f, 1f)
                ring.pending = ring.pending.copyOfRange(held, ring.pending.size)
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
