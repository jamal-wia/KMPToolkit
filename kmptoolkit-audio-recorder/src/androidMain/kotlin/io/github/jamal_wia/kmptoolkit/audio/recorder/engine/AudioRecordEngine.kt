@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceId
import io.github.jamal_wia.kmptoolkit.audio.recorder.AppliedProcessing
import io.github.jamal_wia.kmptoolkit.audio.recorder.Applied
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.CaptureFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputId
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.PauseBehavior
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingFeature
import io.github.jamal_wia.kmptoolkit.audio.recorder.RateConversion
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderOperation
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.StartRefusal
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.SupportReport
import io.github.jamal_wia.kmptoolkit.audio.recorder.Unsupported
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate

/** Rates tried, in order, when the requested one is refused and the recorder may resample. */
private val FALLBACK_RATES: List<Int> = listOf(48_000, 44_100)

private const val READ_DURATION_DIVISOR: Int = 100 // a read of 10 ms

/** What a record without a microphone has: no processing at all. */
private val NO_PROCESSING: AppliedProcessing =
    AppliedProcessing(Applied.Off, Applied.Off, Applied.Off, Applied.Off, systemMicrophoneMode = null)

/**
 * Android capture over `AudioRecord`: one record per source, each read by a loop of its own. It reports what the platform
 * does and decides no policy.
 *
 * When the requested rate is refused and [RateConversion.AllowLibraryResampler] is set, audio is delivered at the rate
 * the platform opened and `ActualFormat.resampledFrom` names it; resampling is the recorder's job.
 */
internal class AudioRecordEngine(
    private val records: RecordFactory,
    private val loops: ReaderLoops,
    private val processing: CaptureProcessing,
    private val routing: CaptureRouting,
    private val deviceAudio: DeviceTrackSource,
    private val catalog: () -> List<AudioDeviceInfo>,
    private val observeDevices: (onChange: () -> Unit) -> AutoCloseable,
    private val encoderSupport: (RecordingRequest) -> Map<OutputId, Support> =
        { emptyMap() },
    private val monitoringSupport: (RecordingRequest) -> Support = { Support.Unknown },
) : AudioInputEngine {

    private val session: MutableStateFlow<Session?> = MutableStateFlow(null)
    private val deviceList: MutableStateFlow<List<AudioDeviceInfo>> = MutableStateFlow(catalog())

    override val devices: StateFlow<List<AudioDeviceInfo>> = deviceList

    override fun permission(): PermissionState =
        if (records.hasRecordPermission()) PermissionState.Granted else PermissionState.Denied

    override suspend fun support(request: RecordingRequest): SupportReport {
        val microphone: InputSelection? = request.sources.microphoneInput
        val format: CaptureFormat = request.format
        val opens: Boolean = rates(format).any { rate ->
            ladder(format.sampleFormat).any { records.supports(rate, format.channelCount, it) }
        }
        val needsDevice: Boolean = microphone == null || request.sources.layout != null
        return SupportReport(
            format = if (opens) Support.Supported else no(UnsupportedCode.COMBINATION_NOT_OFFERED),
            sources = if (needsDevice) deviceAudio.support(request.sources) else Support.Supported,
            processing = ProcessingFeature.entries.associateWith { processing.support(it) },
            codecs = encoderSupport(request),
            input = if (microphone == null) Support.Supported else routing.support(microphone),
            monitoring = monitoringSupport(request),
            pauseKeepInput = Support.Supported,
            silenceReporting = if (records.sdk >= 29) Support.Supported else Support.Unknown,
            captureTimestamps = Support.Supported,
        )
    }

    override suspend fun open(spec: EngineOpenSpec, sink: EngineSink): EngineOpenResult {
        close()
        if (!records.hasRecordPermission()) return EngineOpenResult.Refused(RecorderError.PermissionDenied)
        val request: RecordingRequest = spec.request
        if (request.sources.microphoneInput != null) {
            processing.refusal(request.processing)?.let { return EngineOpenResult.Refused(it) }
        }
        val opening = Session(spec, sink)
        var opened = false
        try {
            val input: ActualInput? = opening.build()
            session.value = opening
            opened = true
            val closer: AutoCloseable = observeDevices { deviceList.value = catalog() }
            opening.devicesCloser = closer
            deviceList.value = catalog()
            return EngineOpenResult.Opened(opening.format(), input, opening.applied())
        } catch (refused: CaptureRefusedException) {
            return EngineOpenResult.Refused(refused.error)
        } finally {
            // Also on cancellation: a refused or abandoned open leaves nothing open.
            if (!opened) opening.dispose()
        }
    }

    override fun start(): EngineCallResult = session.value?.start()
        ?: EngineCallResult.Failure(RecorderError.EngineFailure(RecorderOperation.START))

    override fun pause(): EngineCallResult = session.value?.pause()
        ?: EngineCallResult.Failure(RecorderError.EngineFailure(RecorderOperation.PAUSE))

    override fun resume(): EngineCallResult = session.value?.resume()
        ?: EngineCallResult.Failure(RecorderError.EngineFailure(RecorderOperation.RESUME))

    override fun stop() {
        session.value?.stop()
    }

    override fun close() {
        session.getAndUpdate { null }?.dispose()
    }

    private fun rates(format: CaptureFormat): List<Int> = when (format.rateConversion) {
        RateConversion.PlatformOnly -> listOf(format.sampleRate)
        RateConversion.AllowLibraryResampler -> (listOf(format.sampleRate) + FALLBACK_RATES).distinct()
    }

    /** Float first; a high-precision request prefers 32 and 24 bit over 16 bit when float is refused. */
    private fun ladder(requested: SampleFormat): List<PcmEncoding> {
        val encodings: List<PcmEncoding> = when (requested) {
            SampleFormat.INT16 -> listOf(PcmEncoding.FLOAT32, PcmEncoding.INT16)
            SampleFormat.INT24, SampleFormat.FLOAT32 ->
                listOf(PcmEncoding.FLOAT32, PcmEncoding.INT32, PcmEncoding.INT24_PACKED, PcmEncoding.INT16)
        }
        return encodings.filter { records.sdk >= it.minimumSdk }
    }

    private fun no(code: UnsupportedCode): Support = Support.No(Unsupported(code))

    /** Everything of one open. Calls arrive from one caller at a time; platform callbacks only report. */
    private inner class Session(private val spec: EngineOpenSpec, private val sink: EngineSink) {
        private val request: RecordingRequest = spec.request
        private val tracks: MutableList<Track> = mutableListOf()
        private var route: MicrophoneRoute? = null
        private var deviceTrack: DeviceTrack? = null
        private var sampleRate: Int = request.format.sampleRate
        private val paused: MutableStateFlow<Boolean> = MutableStateFlow(false)
        private val disposed: MutableStateFlow<Boolean> = MutableStateFlow(false)

        // Set by stop(): nothing reaches the sink afterwards, whatever thread a late callback comes from.
        private val stopped: MutableStateFlow<Boolean> = MutableStateFlow(false)
        var devicesCloser: AutoCloseable? = null

        suspend fun build(): ActualInput? {
            val selection: InputSelection? = request.sources.microphoneInput
            var input: ActualInput? = null
            if (selection != null) {
                val opened: MicrophoneRoute = routing.open(selection, request.deviceLoss)
                route = opened
                val microphone = Track(index = 0, isMicrophone = true, rateCandidates = rates(request.format))
                tracks.add(microphone)
                microphone.create()
                sampleRate = microphone.rate
                input = opened.actualInput(microphone.record())
            }
            // A platform source has no scope, so the shape of the sources decides.
            if (selection == null || request.sources.layout != null) {
                val index: Int = tracks.size
                deviceTrack = deviceAudio.open(request.sources) { emit(index, EngineEvent.Interrupted(PROJECTION)) }
                val rates: List<Int> = if (tracks.isEmpty()) rates(request.format) else listOf(sampleRate)
                val device = Track(index = index, isMicrophone = false, rateCandidates = rates)
                tracks.add(device)
                device.create()
                sampleRate = device.rate
                if (input == null) input = ActualInput(null, InputKind.DEVICE_AUDIO, device.record().deviceSampleRate)
            }
            return input
        }

        fun format(): ActualFormat {
            val first: Track = tracks.first()
            return ActualFormat(
                requested = request.format,
                deviceSampleRate = first.record().deviceSampleRate,
                deviceChannelCount = null,
                capturePrecision = first.encoding.precision,
                resampledFrom = sampleRate.takeIf { it != request.format.sampleRate },
            )
        }

        fun applied(): AppliedProcessing = tracks.first().effects?.applied ?: NO_PROCESSING

        fun start(): EngineCallResult {
            paused.value = false
            val failure: RecorderError? = tracks.firstNotNullOfOrNull { it.start(RecorderOperation.START) }
            if (failure != null) {
                tracks.forEach { it.halt() }
                return EngineCallResult.Failure(failure)
            }
            return EngineCallResult.Success
        }

        fun pause(): EngineCallResult {
            paused.value = true
            if (request.pause == PauseBehavior.ReleaseInput) {
                tracks.forEach { it.halt() }
                tracks.forEach { it.release() }
            }
            return EngineCallResult.Success
        }

        fun resume(): EngineCallResult {
            if (request.pause == PauseBehavior.KeepInput) {
                paused.value = false
                return EngineCallResult.Success
            }
            try {
                tracks.forEach { it.create() }
            } catch (refused: CaptureRefusedException) {
                tracks.forEach { it.release() }
                return EngineCallResult.Failure(refused.error)
            }
            paused.value = false
            val failure: RecorderError? = tracks.firstNotNullOfOrNull { it.start(RecorderOperation.RESUME) }
            if (failure != null) {
                tracks.forEach { it.halt() }
                tracks.forEach { it.release() }
                paused.value = true
                return EngineCallResult.Failure(failure)
            }
            return EngineCallResult.Success
        }

        fun stop() {
            stopped.value = true
            tracks.forEach { it.halt() }
        }

        fun dispose() {
            if (!disposed.compareAndSet(expect = false, update = true)) return
            stop()
            tracks.forEach { it.release() }
            route?.close()
            deviceTrack?.close()
            devicesCloser?.close()
        }

        private fun emit(track: Int, event: EngineEvent) {
            if (!disposed.value && !stopped.value) sink.onEvent(spec.generation, track, event)
        }

        /** One record with its reading loop. [create] and [release] repeat over a pause that releases the input. */
        private inner class Track(
            private val index: Int,
            private val isMicrophone: Boolean,
            private val rateCandidates: List<Int>,
        ) {
            private var current: AudioRecordPort? = null
            private var loop: ReaderLoop? = null
            private var built: Boolean = false
            private var halting: MutableStateFlow<Boolean> = MutableStateFlow(false) // replaced by every start
            var effects: AttachedProcessing? = null
                private set
            var rate: Int = rateCandidates.first()
                private set
            var encoding: PcmEncoding = PcmEncoding.INT16
                private set

            fun record(): AudioRecordPort = checkNotNull(current)

            fun create() {
                val channels: Int = request.format.channelCount
                val source: Int? = if (isMicrophone) processing.source(request.processing) else null
                val playback: PlaybackCaptureSpec? = if (isMicrophone) null else deviceTrack?.spec
                // A record rebuilt after a pause keeps the rate the format was reported with.
                for (candidate in if (built) listOf(rate) else rateCandidates) {
                    for (tried in ladder(request.format.sampleFormat)) {
                        val record: AudioRecordPort =
                            records.create(RecordSpec(candidate, channels, tried, source, playback)) ?: continue
                        current = record
                        built = true
                        rate = candidate
                        encoding = tried
                        if (isMicrophone) {
                            effects = processing.attach(record.sessionId, request.processing)
                            route?.bind(record) { emit(index, it) }
                        }
                        return
                    }
                }
                throw CaptureRefusedException(
                    RecorderError.UnsupportedFormat(
                        request.format,
                        Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED),
                    ),
                )
            }

            fun start(operation: RecorderOperation): RecorderError? {
                val record: AudioRecordPort = record()
                if (isMicrophone) record.setSilenceListener { emit(index, EngineEvent.Silenced(it)) }
                try {
                    record.start()
                } catch (error: IllegalStateException) {
                    return RecorderError.EngineFailure(operation, error)
                }
                if (!record.isRecording) return RecorderError.StartRefused(StartRefusal.UNKNOWN)
                // A silenced start has no configuration change to wait for.
                if (isMicrophone && record.isSilenced == true) emit(index, EngineEvent.Silenced(true))
                val stopping = MutableStateFlow(false)
                halting = stopping
                val reader = Reader(record, stopping)
                loop = loops.start("kmptoolkit-capture-$index", reader::step)
                return null
            }

            /** Ends delivery: after it returns, nothing more of this record reaches the sink. */
            fun halt() {
                val running: ReaderLoop = loop ?: return
                loop = null
                halting.value = true
                // Unblocks a read in progress; the record is released only once the loop has ended.
                current?.stop()
                running.join()
            }

            fun release() {
                val record: AudioRecordPort = current ?: return
                current = null
                if (isMicrophone) {
                    route?.unbind()
                    record.setSilenceListener(null)
                }
                effects?.release()
                effects = null
                record.release()
            }

            private inner class Reader(
                private val record: AudioRecordPort,
                private val stopping: MutableStateFlow<Boolean>,
            ) {
                private val channels: Int = request.format.channelCount
                private val frameCapacity: Int = maxOf(1, rate / READ_DURATION_DIVISOR)
                private val samples: FloatArray = FloatArray(frameCapacity * channels)
                private val shorts: ShortArray =
                    ShortArray(if (encoding == PcmEncoding.INT16) samples.size else 0)
                private val bytes: ByteArray = ByteArray(
                    if (encoding == PcmEncoding.INT24_PACKED || encoding == PcmEncoding.INT32) {
                        samples.size * encoding.bytesPerSample
                    } else {
                        0
                    },
                )
                private var framesRead: Long = 0
                private var awaitingFirst: Boolean = true

                fun step(): Boolean {
                    if (stopping.value) return false
                    val values: Int = readValues()
                    if (stopping.value) return false
                    if (values < 0) {
                        emit(index, EngineEvent.Died(values))
                        return false
                    }
                    val frames: Int = values / channels
                    if (frames == 0) return true
                    val firstFrame: Long = framesRead
                    framesRead += frames
                    // A kept input is read on so that its buffer does not overflow; the audio is dropped.
                    if (paused.value) return true
                    if (awaitingFirst && record.isRecording) {
                        awaitingFirst = false
                        emit(index, EngineEvent.FirstAudio)
                    }
                    sink.onAudio(
                        generation = spec.generation,
                        track = index,
                        buffer = samples,
                        offset = 0,
                        frames = frames,
                        channelCount = channels,
                        precision = encoding.precision,
                        captureTimeNanos = captureTime(firstFrame),
                        platformGapFrames = 0,
                    )
                    return true
                }

                /** Reads into [samples] and returns the number of values, or the platform's negative error code. */
                private fun readValues(): Int = when (encoding) {
                    PcmEncoding.FLOAT32 -> record.readFloats(samples, samples.size)
                    PcmEncoding.INT16 -> record.readShorts(shorts, shorts.size).also { read ->
                        for (i in 0 until read) samples[i] = shorts[i] / 32_768f
                    }
                    PcmEncoding.INT24_PACKED, PcmEncoding.INT32 -> {
                        val read: Int = record.readBytes(bytes, bytes.size)
                        if (read < 0) read else decode(read / encoding.bytesPerSample)
                    }
                }

                private fun decode(values: Int): Int {
                    val width: Int = encoding.bytesPerSample
                    for (i in 0 until values) {
                        var word = 0
                        // Little-endian, shifted to the top of the word so that the sign comes out right.
                        for (b in 0 until width) {
                            word = word or ((bytes[i * width + b].toInt() and 0xFF) shl (8 * (b + 4 - width)))
                        }
                        samples[i] = word / 2_147_483_648f
                    }
                    return values
                }

                private fun captureTime(firstFrame: Long): Long? {
                    val timestamp: RecordTimestamp = record.timestamp() ?: return null
                    return timestamp.nanoTime - (timestamp.framePosition - firstFrame) * 1_000_000_000L / rate
                }
            }
        }
    }

    private companion object {
        val PROJECTION: InterruptionReason = InterruptionReason.ProjectionStopped
    }
}

/** The public identity of a platform device id. */
internal fun deviceIdOf(platformId: Int): AudioDeviceId = AudioDeviceId(platformId.toString())
