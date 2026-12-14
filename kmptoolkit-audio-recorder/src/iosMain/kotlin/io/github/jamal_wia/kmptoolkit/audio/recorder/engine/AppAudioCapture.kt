@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioSources
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceAudioScope
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingFeature
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderOperation
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.SupportReport
import io.github.jamal_wia.kmptoolkit.audio.recorder.Toggle
import io.github.jamal_wia.kmptoolkit.audio.recorder.Unsupported
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AppAudioFrames
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineClient
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineClientKind
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineHost
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineInstance
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineLease
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionCoordinator
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionEvent
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionHold
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionMode
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionNeed
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

private const val NANOS_PER_SECOND: Long = 1_000_000_000L

/**
 * Records what the suite itself plays: the live player and the monitor, read from the shared engine's mixer, and the
 * file and video players, whose `AVPlayer` audio is added to the mixer's as it arrives, without aligning clocks. A
 * streamed (HLS) item cannot be tapped and is not heard.
 *
 * With [managesAudioSession] `false` no session hold is taken and the app's own category applies.
 */
internal class AppAudioCapture(
    private val session: AudioSessionCoordinator,
    private val host: AudioEngineHost,
    private val platform: IosMixerTapPlatform,
    private val players: IosPlayerAudioPlatform,
    private val managesAudioSession: Boolean,
    private val eventDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : AudioInputEngine {

    private val lock: StateMachineLock = StateMachineLock()

    // Guarded by `lock`.
    private var current: Capture? = null

    override val devices: StateFlow<List<AudioDeviceInfo>> =
        MutableStateFlow<List<AudioDeviceInfo>>(emptyList()).asStateFlow()

    // The app's own audio needs no permission.
    override fun permission(): PermissionState = PermissionState.Granted

    override suspend fun support(request: RecordingRequest): SupportReport {
        val none = Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
        return SupportReport(
            format = Support.Unknown,
            sources = if (request.sources.isThisApp()) Support.Supported else none,
            processing = ProcessingFeature.entries.associateWith { none },
            codecs = emptyMap(),
            input = Support.Unknown,
            monitoring = none,
            pauseKeepInput = Support.Supported,
            silenceReporting = none,
            captureTimestamps = Support.Supported,
        )
    }

    override suspend fun open(spec: EngineOpenSpec, sink: EngineSink): EngineOpenResult {
        close()
        val request: RecordingRequest = spec.request
        if (!request.sources.isThisApp()) {
            return refused(RecorderError.UnsupportedSource(Unsupported(UnsupportedCode.PLATFORM_CANNOT)))
        }
        request.processing.firstAsked()?.let {
            return refused(RecorderError.UnsupportedProcessing(it, Unsupported(UnsupportedCode.PLATFORM_CANNOT)))
        }
        val capture = Capture(spec, sink)
        lock.exclusive { current = capture }
        capture.observeSession()
        return try {
            if (managesAudioSession) {
                capture.hold = session.acquire(
                    AudioSessionNeed(input = false, mode = AudioSessionMode.DEFAULT, owner = "audio-recorder-app"),
                )
            }
            capture.lease = host.attach(capture)
            capture.unsubscribe = players.subscribe(capture::addPlayerAudio)
            EngineOpenResult.Opened(
                format = ActualFormat(
                    requested = request.format,
                    deviceSampleRate = capture.tap?.deviceSampleRate,
                    deviceChannelCount = capture.tap?.deviceChannelCount,
                    capturePrecision = CapturePrecision.FLOAT32,
                    resampledFrom = null,
                ),
                input = ActualInput(null, InputKind.DEVICE_AUDIO, capture.tap?.deviceSampleRate),
                processing = iosAppliedProcessing(voiceProcessing = false, gainControl = false, microphoneMode = null),
            )
        } catch (@Suppress("TooGenericExceptionCaught") broken: Throwable) {
            close()
            refused(RecorderError.EngineFailure(RecorderOperation.PREPARE, broken))
        }
    }

    override fun start(): EngineCallResult = run(RecorderOperation.START)

    override fun resume(): EngineCallResult = run(RecorderOperation.RESUME)

    override fun pause(): EngineCallResult {
        // A pause the app asked for loses nothing.
        lock.exclusive {
            current?.let {
                it.delivering = false
                it.forgetGap()
            }
        }
        return EngineCallResult.Success
    }

    override fun stop() {
        val capture: Capture = lock.exclusive {
            current?.also {
                it.delivering = false
                it.stopped = true
            }
        } ?: return
        capture.observer?.cancel()
        capture.unsubscribe()
        runCatching { capture.lease?.release() }
        capture.lease = null
        capture.hold?.release()
        capture.hold = null
    }

    override fun close() {
        stop()
        lock.exclusive { current = null }
    }

    private fun run(operation: RecorderOperation): EngineCallResult {
        val capture: Capture = lock.exclusive { current }
            ?: return EngineCallResult.Failure(RecorderError.EngineFailure(operation))
        return try {
            val lease: AudioEngineLease = checkNotNull(capture.lease)
            val interrupted: Boolean = lock.exclusive {
                capture.delivering = true
                if (operation == RecorderOperation.START) capture.forgetGap()
                if (operation == RecorderOperation.RESUME && capture.interrupted) capture.afterInterruption = true
                capture.interrupted
            }
            if (interrupted) {
                // The system left the session inactive and stopped the engine behind the lease's back.
                capture.hold?.reactivate()
                lease.stop()
            }
            lease.start()
            lock.exclusive { capture.interrupted = false }
            EngineCallResult.Success
        } catch (@Suppress("TooGenericExceptionCaught") broken: Throwable) {
            lock.exclusive { capture.delivering = false }
            EngineCallResult.Failure(RecorderError.EngineFailure(operation, broken))
        }
    }

    private fun refused(error: RecorderError): EngineOpenResult = EngineOpenResult.Refused(error)

    /** [lease] and [hold] belong to the caller's thread, [tap] to the engine queue. */
    private inner class Capture(private val spec: EngineOpenSpec, private val sink: EngineSink) : AudioEngineClient {

        var hold: AudioSessionHold? = null
        var lease: AudioEngineLease? = null
        var tap: InputTap? = null
            private set

        var observer: Job? = null
            private set
        var unsubscribe: () -> Unit = {}

        // Guarded by `lock`.
        var delivering: Boolean = false
        var stopped: Boolean = false
        var interrupted: Boolean = false
        var afterInterruption: Boolean = false
        private var lastEndNanos: Long? = null
        private var first: Boolean = true

        /** Converters and frames of each player not mixed in yet. */
        private val converters: MutableMap<Any, InterleavedConverter> = mutableMapOf()
        private val playing: MutableMap<Any, FloatArray> = mutableMapOf()

        fun addPlayerAudio(source: Any, audio: AppAudioFrames) {
            if (audio.channelCount !in 1..2 || audio.sampleRate <= 0) return
            val format = spec.request.format
            lock.exclusive {
                if (current !== this || !delivering) return@exclusive
                val known: InterleavedConverter? = converters[source]
                val converter: InterleavedConverter = if (
                    known != null && known.sourceSampleRate == audio.sampleRate &&
                    known.sourceChannelCount == audio.channelCount
                ) {
                    known
                } else {
                    InterleavedConverter(audio.sampleRate, audio.channelCount, format.sampleRate, format.channelCount)
                        .also { converters[source] = it }
                }
                var pending: FloatArray = (playing[source] ?: FloatArray(0)) + converter.convert(audio.samples)
                // At most a second is held back; what a stalled mixer tap cannot take is dropped.
                val limit: Int = format.sampleRate * format.channelCount
                if (pending.size > limit) pending = pending.copyOfRange(pending.size - limit, pending.size)
                playing[source] = pending
            }
        }

        // Called with `lock` held.
        private fun mixPlayers(samples: FloatArray) {
            val entries = playing.entries.iterator()
            while (entries.hasNext()) {
                val entry = entries.next()
                val held: Int = minOf(samples.size, entry.value.size)
                for (index in 0 until held) samples[index] = (samples[index] + entry.value[index]).coerceIn(-1f, 1f)
                if (held == entry.value.size) entries.remove() else {
                    entry.setValue(entry.value.copyOfRange(held, entry.value.size))
                }
            }
        }

        // Called with `lock` held.
        fun forgetGap() {
            playing.clear()
            lastEndNanos = null
            afterInterruption = false
        }

        fun observeSession() {
            // Undispatched: the flow has no replay, so it must be collected before the session is acquired.
            observer = CoroutineScope(eventDispatcher).launch(start = CoroutineStart.UNDISPATCHED) {
                session.events.collect { onSessionEvent(it) }
            }
        }

        private fun onSessionEvent(event: AudioSessionEvent) {
            lock.exclusive {
                if (current !== this || stopped) return@exclusive
                val reported: EngineEvent = when (event) {
                    is AudioSessionEvent.InterruptionBegan -> {
                        interrupted = true
                        first = true
                        EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(event.wasSuspended))
                    }
                    is AudioSessionEvent.InterruptionEnded -> EngineEvent.InterruptionEnded(event.shouldResume)
                    // The dead engine lease reports a reset; this app's audio has no input route.
                    is AudioSessionEvent.RouteChanged, AudioSessionEvent.MediaServicesReset -> return@exclusive
                }
                sink.onEvent(spec.generation, 0, reported)
            }
        }

        override val kind: AudioEngineClientKind = AudioEngineClientKind.MONITOR

        override fun onAttach(engine: AudioEngineInstance) {
            val format = spec.request.format
            tap = platform.installMixerTap(engine, format.sampleRate, format.channelCount, ::deliver)
        }

        override fun onDetach(engine: AudioEngineInstance) {
            tap?.remove()
            tap = null
        }

        override fun onConfigurationChange(engine: AudioEngineInstance) {
            onDetach(engine)
            onAttach(engine)
        }

        override fun onEngineFailed(error: Throwable) {
            lock.exclusive {
                if (current !== this) return@exclusive
                if (stopped) return@exclusive
                delivering = false
                sink.onEvent(spec.generation, 0, EngineEvent.Died(null))
            }
        }

        private fun deliver(block: CaptureBlock) {
            if (block.frames <= 0) return
            lock.exclusive {
                if (current !== this || !delivering) return@exclusive
                if (first) {
                    first = false
                    sink.onEvent(spec.generation, 0, EngineEvent.FirstAudio)
                }
                val rate: Int = spec.request.format.sampleRate
                val time: Long? = block.hostTimeNanos
                val previousEnd: Long? = lastEndNanos
                var platformGap: Long = block.lostFrames
                if (afterInterruption) {
                    if (time != null && previousEnd != null) {
                        val gap: Long = (time - previousEnd) * rate / NANOS_PER_SECOND
                        if (gap >= block.frames) platformGap = maxOf(gap, platformGap)
                    }
                    afterInterruption = false
                }
                lastEndNanos = time?.plus(block.frames * NANOS_PER_SECOND / rate)
                mixPlayers(block.samples)
                sink.onAudio(
                    generation = spec.generation,
                    track = 0,
                    buffer = block.samples,
                    offset = 0,
                    frames = block.frames,
                    channelCount = spec.request.format.channelCount,
                    precision = CapturePrecision.FLOAT32,
                    captureTimeNanos = block.hostTimeNanos,
                    platformGapFrames = platformGap,
                )
            }
        }
    }
}

private fun AudioSources.isThisApp(): Boolean =
    microphoneInput == null && deviceAudioScope == DeviceAudioScope.ThisApp

private fun ProcessingRequest.firstAsked(): ProcessingFeature? = when {
    noiseSuppression == Toggle.On -> ProcessingFeature.NOISE_SUPPRESSION
    echoCancellation == Toggle.On -> ProcessingFeature.ECHO_CANCELLATION
    gainControl == Toggle.On -> ProcessingFeature.GAIN_CONTROL
    voiceIsolation == Toggle.On -> ProcessingFeature.VOICE_ISOLATION
    else -> null
}
