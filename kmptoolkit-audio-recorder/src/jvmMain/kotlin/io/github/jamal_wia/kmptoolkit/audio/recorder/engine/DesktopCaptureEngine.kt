@file:OptIn(ToolkitInternalApi::class, ExperimentalForInheritanceCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.Applied
import io.github.jamal_wia.kmptoolkit.audio.recorder.AppliedProcessing
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceId
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.CaptureFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceAudioScope
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceLossPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.EncodedOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.Monitoring
import io.github.jamal_wia.kmptoolkit.audio.recorder.PauseBehavior
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingFeature
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderOperation
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.StartRefusal
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.SupportReport
import io.github.jamal_wia.kmptoolkit.audio.recorder.Toggle
import io.github.jamal_wia.kmptoolkit.audio.recorder.Unsupported
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioHost
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioRuntime
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureSink
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDevice
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioTarget
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopSampleFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamRequest
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** A microphone that has delivered nothing but exact zeros for this long is reported as silenced. */
internal const val SILENCE_HEURISTIC_SECONDS: Int = 2

/**
 * The desktop input over a [DesktopAudioHost].
 *
 * On the Java Sound host only microphone capture exists: processing, device audio and device kinds are answered as
 * unsupported. The host tells no permission and no silencing, so a denied microphone shows as exact zeros: after
 * [SILENCE_HEURISTIC_SECONDS] of them from the start the engine reports [EngineEvent.Silenced], and takes it back when
 * sound arrives. A muted or idle virtual input looks the same, so this never ends a recording.
 *
 * A lost input is reopened on the system default under [DeviceLossPolicy.FollowSystem], but only when the lost stream
 * had delivered sound, so that a broken device cannot be reopened for ever.
 *
 * [open] talks to the platform on [openContext]. `pause` with a released input, `stop` and `close` wait for the stream
 * thread to leave the platform, so they may block the caller for about one read period.
 */
internal class DesktopCaptureEngine(
    private val host: DesktopAudioHost,
    private val encoders: EncoderPort,
    private val monitor: MonitorPort,
    private val openContext: CoroutineContext = Dispatchers.IO,
) : AudioInputEngine {

    private val session: MutableStateFlow<Session?> = MutableStateFlow(null)

    override val devices: StateFlow<List<AudioDeviceInfo>> = object : StateFlow<List<AudioDeviceInfo>> {
        override val value: List<AudioDeviceInfo> get() = host.devices.value.map { it.toInfo() }

        override val replayCache: List<List<AudioDeviceInfo>> get() = listOf(value)

        override suspend fun collect(collector: FlowCollector<List<AudioDeviceInfo>>): Nothing {
            host.devices.map { list -> list.map { it.toInfo() } }.distinctUntilChanged().collect(collector)
            awaitCancellation()
        }
    }

    override fun permission(): PermissionState = PermissionState.Unknown

    override val silenceEndsRecording: Boolean get() = false

    private val javaSoundOnly: Boolean get() = host.runtime == DesktopAudioRuntime.JAVA_SOUND_ONLY

    override suspend fun support(request: RecordingRequest): SupportReport {
        val microphone: InputSelection? = request.sources.microphoneInput
        val format: CaptureFormat = request.format
        val pcm = PcmFormat(format.sampleRate, format.channelCount, format.sampleFormat)
        return SupportReport(
            // Java Sound answers only by opening a line.
            format = Support.Unknown,
            sources = sourcesSupport(request),
            processing = ProcessingFeature.entries.associateWith { no(UnsupportedCode.UNSUPPORTED_RUNTIME) },
            codecs = request.outputs.files.filterIsInstance<EncodedOutput>()
                .associate { it.id to encoders.support(it.codec, pcm) },
            input = if (microphone == null) Support.Supported else inputSupport(microphone),
            monitoring = if (microphone == null) {
                no(UnsupportedCode.COMBINATION_NOT_OFFERED)
            } else {
                monitor.support(request.monitoring ?: Monitoring(), pcm)
            },
            pauseKeepInput = Support.Supported,
            silenceReporting = Support.Unknown,
            captureTimestamps = if (javaSoundOnly) no(UnsupportedCode.UNSUPPORTED_RUNTIME) else Support.Unknown,
        )
    }

    private fun sourcesSupport(request: RecordingRequest): Support = when {
        request.sources.microphoneInput != null && request.sources.layout == null -> Support.Supported
        javaSoundOnly -> no(UnsupportedCode.UNSUPPORTED_RUNTIME)
        request.sources.deviceAudioScope == null -> no(UnsupportedCode.PLATFORM_CANNOT)
        else -> Support.Unknown
    }

    // Java Sound names devices but not their kind, so a choice by kind cannot be made.
    private fun inputSupport(selection: InputSelection): Support = when (selection) {
        InputSelection.SystemDefault -> Support.Supported
        // The list is refreshed only while watched, so a missing id is not yet a "no"; opening tells.
        is InputSelection.Device ->
            if (inputDevice(selection.id) != null) Support.Supported else Support.Unknown
        else -> no(UnsupportedCode.UNSUPPORTED_RUNTIME)
    }

    private fun inputDevice(id: AudioDeviceId): DesktopDevice? =
        host.devices.value.firstOrNull { it.isInput && it.id == id.value }

    override suspend fun open(spec: EngineOpenSpec, sink: EngineSink): EngineOpenResult {
        close()
        val request: RecordingRequest = spec.request
        refusal(request)?.let { return EngineOpenResult.Refused(it) }
        val opening = Session(spec, sink)
        var opened = false
        try {
            withContext(openContext) { opening.build() }?.let { return EngineOpenResult.Refused(it) }
            session.value = opening
            opened = true
            return EngineOpenResult.Opened(opening.format(), opening.input(), NOT_TOLD)
        } finally {
            if (!opened) opening.dispose()
        }
    }

    private fun refusal(request: RecordingRequest): RecorderError? {
        val processing: ProcessingFeature? = with(request.processing) {
            listOf(
                ProcessingFeature.NOISE_SUPPRESSION to noiseSuppression,
                ProcessingFeature.ECHO_CANCELLATION to echoCancellation,
                ProcessingFeature.GAIN_CONTROL to gainControl,
                ProcessingFeature.VOICE_ISOLATION to voiceIsolation,
            ).firstOrNull { it.second == Toggle.On }?.first
        }
        if (processing != null) {
            return RecorderError.UnsupportedProcessing(processing, Unsupported(UnsupportedCode.UNSUPPORTED_RUNTIME))
        }
        (sourcesSupport(request) as? Support.No)?.let { return RecorderError.UnsupportedSource(it.reason) }
        val microphone: InputSelection = request.sources.microphoneInput ?: return null
        return (inputSupport(microphone) as? Support.No)?.let { RecorderError.InputUnavailable(it.reason) }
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

    /** Everything of one open. Calls arrive from one caller at a time; stream threads deliver and recover. */
    private inner class Session(private val spec: EngineOpenSpec, private val sink: EngineSink) {
        private val request: RecordingRequest = spec.request
        private val tracks: List<Track> = buildList {
            val selection: InputSelection? = request.sources.microphoneInput
            if (selection != null) add(Track(index = 0, selection = selection, scope = null))
            val scope: DeviceAudioScope? = request.sources.deviceAudioScope
            if (scope != null) add(Track(index = size, selection = null, scope = scope))
        }
        private val started: MutableStateFlow<Boolean> = MutableStateFlow(false)
        private val paused: MutableStateFlow<Boolean> = MutableStateFlow(false)
        private val disposed: MutableStateFlow<Boolean> = MutableStateFlow(false)

        // Set by stop(): nothing reaches the sink afterwards, whatever thread a late callback comes from.
        private val stopped: MutableStateFlow<Boolean> = MutableStateFlow(false)

        /** Opens every track; the reason of the first one that cannot be opened, or `null`. */
        fun build(): RecorderError? = tracks.firstNotNullOfOrNull { it.open(RecorderOperation.PREPARE) }

        fun format(): ActualFormat = ActualFormat(
            requested = request.format,
            deviceSampleRate = null,
            deviceChannelCount = null,
            capturePrecision = when (tracks.first().sampleFormat) {
                DesktopSampleFormat.INT16 -> CapturePrecision.INT16
                DesktopSampleFormat.FLOAT32 -> CapturePrecision.FLOAT32
            },
            resampledFrom = null,
        )

        fun input(): ActualInput = tracks.first().input()

        fun start(): EngineCallResult {
            paused.value = false
            started.value = true
            val failure: RecorderError? = startTracks(RecorderOperation.START)
            return if (failure == null) EngineCallResult.Success else EngineCallResult.Failure(failure)
        }

        fun pause(): EngineCallResult {
            paused.value = true
            if (request.pause == PauseBehavior.ReleaseInput) tracks.forEach { it.release() }
            return EngineCallResult.Success
        }

        fun resume(): EngineCallResult {
            if (request.pause == PauseBehavior.KeepInput) {
                tracks.forEach { it.announceNextAudio() }
                paused.value = false
                return EngineCallResult.Success
            }
            val refused: RecorderError? = tracks.firstNotNullOfOrNull { it.open(RecorderOperation.RESUME) }
            if (refused != null) {
                tracks.forEach { it.release() }
                return EngineCallResult.Failure(refused)
            }
            paused.value = false
            val failure: RecorderError = startTracks(RecorderOperation.RESUME) ?: return EngineCallResult.Success
            paused.value = true
            tracks.forEach { it.release() }
            return EngineCallResult.Failure(failure)
        }

        private fun startTracks(operation: RecorderOperation): RecorderError? {
            val failure: RecorderError = tracks.firstNotNullOfOrNull { it.start(operation) } ?: return null
            tracks.forEach { it.halt() }
            return failure
        }

        fun stop() {
            stopped.value = true
            tracks.forEach { it.halt() }
        }

        fun dispose() {
            if (!disposed.compareAndSet(expect = false, update = true)) return
            stop()
            tracks.forEach { it.release() }
        }

        private fun emit(track: Int, event: EngineEvent) {
            if (!disposed.value && !stopped.value) sink.onEvent(spec.generation, track, event)
        }

        /** One stream. A pause that releases the input, and a lost device, replace it. */
        private inner class Track(
            private val index: Int,
            private val selection: InputSelection?,
            private val scope: DeviceAudioScope?,
        ) {
            private val stream: MutableStateFlow<DesktopCaptureStream?> = MutableStateFlow(null)

            /** The device the track asks for; cleared for good once a lost one was replaced by the default. */
            private val deviceId: MutableStateFlow<String?> =
                MutableStateFlow((selection as? InputSelection.Device)?.id?.value)

            var sampleFormat: DesktopSampleFormat = DesktopSampleFormat.INT16
                private set

            /** Set by a resume of a kept input: its next buffer is the first one again. */
            private val announce: MutableStateFlow<Boolean> = MutableStateFlow(false)

            fun announceNextAudio() {
                announce.value = true
            }

            // The silence heuristic. Touched by one stream thread at a time; thread start and join order them.
            private var heard: Boolean = false
            private var zeroFrames: Long = 0
            private var silenced: Boolean = false

            fun input(): ActualInput = if (selection == null) {
                ActualInput(null, InputKind.DEVICE_AUDIO, null)
            } else {
                val chosen: DesktopDevice? = deviceId.value?.let { inputDevice(AudioDeviceId(it)) }
                ActualInput(chosen?.toInfo(), InputKind.OTHER, null)
            }

            fun open(operation: RecorderOperation): RecorderError? = try {
                val reader = Reader()
                val opened: DesktopCaptureStream = openStream(reader)
                reader.stream = opened
                val wanted: CaptureFormat = request.format
                if (opened.format.sampleRate != wanted.sampleRate ||
                    opened.format.channelCount != wanted.channelCount
                ) {
                    opened.close()
                    formatRefusal()
                } else {
                    sampleFormat = opened.format.sampleFormat
                    reader.sampleFormat = sampleFormat
                    stream.value = opened
                    null
                }
            } catch (error: DesktopAudioException) {
                errorOf(error, operation)
            }

            private fun openStream(sink: DesktopCaptureSink): DesktopCaptureStream {
                val format: CaptureFormat = request.format
                val wanted = DesktopStreamRequest(
                    DesktopStreamFormat(format.sampleRate, format.channelCount, DesktopSampleFormat.FLOAT32),
                    deviceId = if (scope == null) deviceId.value else null,
                )
                return if (scope == null) {
                    host.openCapture(wanted, sink)
                } else {
                    host.openDeviceAudio(target(scope), wanted, sink)
                }
            }

            private fun target(scope: DeviceAudioScope): DesktopDeviceAudioTarget = when (scope) {
                DeviceAudioScope.System -> DesktopDeviceAudioTarget.WholeSystem
                DeviceAudioScope.ThisApp -> DesktopDeviceAudioTarget.OwnProcess
                is DeviceAudioScope.Process -> DesktopDeviceAudioTarget.OtherProcess(scope.processId)
                else -> error("unknown device audio scope $scope")
            }

            fun start(operation: RecorderOperation): RecorderError? = try {
                stream.value?.start()
                null
            } catch (error: DesktopAudioException) {
                errorOf(error, operation)
            }

            /** Ends delivery of the current stream; it stays open. */
            fun halt() {
                stream.value?.stop()
            }

            fun release() {
                stream.getAndUpdate { null }?.close()
            }

            private fun formatRefusal(): RecorderError = RecorderError.UnsupportedFormat(
                request.format,
                Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED),
            )

            private fun errorOf(error: DesktopAudioException, operation: RecorderOperation): RecorderError =
                when (error.error) {
                    DesktopAudioError.UNSUPPORTED_RUNTIME ->
                        RecorderError.UnsupportedSource(Unsupported(UnsupportedCode.UNSUPPORTED_RUNTIME))
                    DesktopAudioError.DEVICE_NOT_FOUND ->
                        RecorderError.InputUnavailable(Unsupported(UnsupportedCode.HARDWARE_ABSENT))
                    DesktopAudioError.UNSUPPORTED_FORMAT -> formatRefusal()
                    DesktopAudioError.BUSY -> RecorderError.StartRefused(StartRefusal.BUSY)
                    DesktopAudioError.PERMISSION_DENIED -> RecorderError.PermissionDenied
                    DesktopAudioError.DEVICE_LOST -> RecorderError.InputUnavailable(reason = null)
                    DesktopAudioError.FAILED -> RecorderError.EngineFailure(operation, error)
                }

            /** Runs on the thread of the stream that died. */
            private fun lost(reader: Reader, error: DesktopAudioException) {
                val dead: DesktopCaptureStream = reader.stream ?: return
                if (stopped.value || disposed.value || stream.value !== dead) return
                val gone: Boolean = error.error == DesktopAudioError.DEVICE_LOST
                if (gone && request.deviceLoss == DeviceLossPolicy.Stop) {
                    emit(index, EngineEvent.DeviceLost)
                } else if (!gone || scope != null || !reader.delivered || !followDefault(dead)) {
                    emit(index, EngineEvent.Died(null))
                }
            }

            private fun followDefault(dead: DesktopCaptureStream): Boolean {
                val before: String? = deviceId.value
                deviceId.value = null
                val reader = Reader()
                val fresh: DesktopCaptureStream = try {
                    openStream(reader)
                } catch (_: DesktopAudioException) {
                    deviceId.value = before
                    return false
                }
                reader.stream = fresh
                reader.sampleFormat = fresh.format.sampleFormat
                val format: DesktopStreamFormat = fresh.format
                if (format.sampleRate != request.format.sampleRate ||
                    format.channelCount != request.format.channelCount ||
                    // A pause or a release took the dead one meanwhile: whoever did it opens its own.
                    !stream.compareAndSet(dead, fresh)
                ) {
                    fresh.close()
                    return stream.value !== dead
                }
                dead.close()
                emit(index, EngineEvent.InputChanged(input()))
                emit(index, EngineEvent.Restarted(gapFrames = 0))
                if (started.value) {
                    try {
                        fresh.start()
                    } catch (_: DesktopAudioException) {
                        return false
                    }
                    // stop() may have run between the check and the start.
                    if (stopped.value) fresh.stop()
                }
                return true
            }

            private inner class Reader : DesktopCaptureSink {
                /** Set before the stream is started, read by its thread. */
                var stream: DesktopCaptureStream? = null

                /** Set before the stream is started: a replacement may deliver another one. */
                var sampleFormat: DesktopSampleFormat = DesktopSampleFormat.INT16

                var delivered: Boolean = false
                    private set

                override fun onAudio(buffer: FloatArray, frames: Int, captureTimeNanos: Long?, platformGapFrames: Long) {
                    if (stopped.value || disposed.value) return
                    // A kept input is read on; the audio is dropped.
                    if (paused.value) return
                    if (frames <= 0 && platformGapFrames <= 0) return
                    val channels: Int = request.format.channelCount
                    if (frames > 0 && (announce.compareAndSet(expect = true, update = false) || !delivered)) {
                        delivered = true
                        emit(index, EngineEvent.FirstAudio)
                    }
                    if (scope == null) watchSilence(buffer, frames, channels)
                    sink.onAudio(
                        generation = spec.generation,
                        track = index,
                        buffer = buffer,
                        offset = 0,
                        frames = frames,
                        channelCount = channels,
                        precision = if (sampleFormat == DesktopSampleFormat.INT16) {
                            CapturePrecision.INT16
                        } else {
                            CapturePrecision.FLOAT32
                        },
                        captureTimeNanos = captureTimeNanos,
                        platformGapFrames = platformGapFrames,
                    )
                }

                private fun watchSilence(buffer: FloatArray, frames: Int, channels: Int) {
                    if (heard) return
                    if ((0 until frames * channels).any { buffer[it] != 0f }) {
                        heard = true
                        if (silenced) emit(index, EngineEvent.Silenced(false))
                        return
                    }
                    zeroFrames += frames
                    val limit: Long = request.format.sampleRate.toLong() * SILENCE_HEURISTIC_SECONDS
                    if (!silenced && zeroFrames >= limit) {
                        silenced = true
                        emit(index, EngineEvent.Silenced(true))
                    }
                }

                override fun onError(error: DesktopAudioException) = lost(this, error)
            }
        }
    }

    private companion object {
        /** The host applies nothing itself and does not tell what the system does to the signal. */
        val NOT_TOLD: AppliedProcessing = AppliedProcessing(
            noiseSuppression = Applied.Unknown,
            echoCancellation = Applied.Unknown,
            gainControl = Applied.Unknown,
            voiceIsolation = Applied.Unknown,
            systemMicrophoneMode = null,
        )

        fun no(code: UnsupportedCode): Support = Support.No(Unsupported(code))
    }
}

/** Java Sound tells neither the kind nor the formats of a device. */
internal fun DesktopDevice.toInfo(): AudioDeviceInfo = AudioDeviceInfo(
    id = AudioDeviceId(id),
    kind = InputKind.OTHER,
    name = name,
    isInput = isInput,
    isOutput = isOutput,
    sampleRates = emptyList(),
    maxChannelCount = null,
)
