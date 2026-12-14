@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.Applied
import io.github.jamal_wia.kmptoolkit.audio.recorder.AppliedProcessing
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.PauseBehavior
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingFeature
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderOperation
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.StartRefusal
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.SupportReport
import io.github.jamal_wia.kmptoolkit.audio.recorder.SystemMicrophoneMode
import io.github.jamal_wia.kmptoolkit.audio.recorder.Unsupported
import io.github.jamal_wia.kmptoolkit.audio.recorder.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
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
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionRefusedException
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
private const val SESSION_OWNER: String = "audio-recorder-capture"

/**
 * Microphone capture over the suite's shared `AVAudioEngine`. Decides no policy: what the platform reports goes to
 * the sink.
 *
 * The session and engine calls are never made while [lock] is held: the engine's callbacks take it on the engine
 * queue.
 */
internal class AvEngineCapture(
    private val session: AudioSessionCoordinator,
    private val host: AudioEngineHost,
    private val platform: IosCapturePlatform,
    private val managesAudioSession: Boolean,
    private val eventDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : AudioInputEngine {

    private val lock: StateMachineLock = StateMachineLock()

    // Guarded by `lock`.
    private var current: Capture? = null

    private val deviceList: MutableStateFlow<List<AudioDeviceInfo>> = MutableStateFlow(emptyList())
    override val devices: StateFlow<List<AudioDeviceInfo>> = deviceList.asStateFlow()

    override fun permission(): PermissionState = platform.permission()

    override suspend fun support(request: RecordingRequest): SupportReport {
        val plan: IosProcessingPlan = iosProcessingPlan(request.processing)
        val selection: InputSelection? = request.sources.microphoneInput
        val inputs: List<AudioDeviceInfo> = platform.inputs()
        return SupportReport(
            format = Support.Unknown,
            sources = sourceRefusal(request)?.let { Support.No(it) } ?: Support.Supported,
            processing = ProcessingFeature.entries.associateWith { feature: ProcessingFeature ->
                when {
                    feature == ProcessingFeature.VOICE_ISOLATION ->
                        Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
                    else -> Support.Supported
                }
            } + plan.refusals.mapValues { Support.No(it.value) },
            codecs = emptyMap(),
            // A Bluetooth port is listed only once the session allows it, so its absence proves nothing yet.
            input = when {
                selection == null -> Support.Unknown
                selection is InputSelection.BluetoothHeadset -> Support.Unknown
                inputs.isEmpty() -> Support.Unknown
                iosRoute(selection, inputs) is IosRoute.Unavailable ->
                    Support.No(Unsupported(UnsupportedCode.HARDWARE_ABSENT))
                else -> Support.Supported
            },
            monitoring = Support.Unknown,
            pauseKeepInput = Support.Supported,
            silenceReporting = Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT)),
            captureTimestamps = Support.Supported,
        )
    }

    override suspend fun open(spec: EngineOpenSpec, sink: EngineSink): EngineOpenResult {
        close()
        val request: RecordingRequest = spec.request
        sourceRefusal(request)?.let { return refused(RecorderError.UnsupportedSource(it)) }
        val plan: IosProcessingPlan = iosProcessingPlan(request.processing)
        plan.refusals.entries.firstOrNull()?.let {
            return refused(RecorderError.UnsupportedProcessing(it.key, it.value))
        }
        if (platform.permission() != PermissionState.Granted) return refused(RecorderError.PermissionDenied)
        val selection: InputSelection = checkNotNull(request.sources.microphoneInput)
        if (!managesAudioSession) {
            if (!platform.categoryAllowsRecording()) {
                return refused(RecorderError.EngineFailure(RecorderOperation.PREPARE))
            }
            // Choosing a port is a session call, and the session is the app's here.
            if (selection != InputSelection.SystemDefault) {
                return refused(
                    RecorderError.InputUnavailable(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED)),
                )
            }
        }
        val capture = Capture(spec, sink, plan, selection)
        lock.exclusive { current = capture }
        capture.observeSession()
        val failure: RecorderError? = capture.acquire(RecorderOperation.PREPARE)
        if (failure != null) {
            close()
            return refused(failure)
        }
        val input: ActualInput? = actualInput(capture.deviceRate)
        lock.exclusive { capture.inputId = input?.device?.id?.value }
        return EngineOpenResult.Opened(
            format = ActualFormat(
                requested = request.format,
                deviceSampleRate = capture.deviceRate,
                deviceChannelCount = capture.deviceChannels,
                capturePrecision = CapturePrecision.FLOAT32,
                // AVAudioConverter is the platform converting; the library resamples nothing here.
                resampledFrom = null,
            ),
            input = input,
            processing = capture.applied ?: iosAppliedProcessing(false, false, platform.microphoneMode()),
        )
    }

    override fun start(): EngineCallResult {
        val capture: Capture = lock.exclusive { current }
            ?: return EngineCallResult.Failure(RecorderError.EngineFailure(RecorderOperation.START))
        lock.exclusive {
            capture.delivering = true
            capture.awaitingFirstAudio = true
        }
        val failure: RecorderError? = capture.startLease(RecorderOperation.START)
        return if (failure == null) {
            EngineCallResult.Success
        } else {
            lock.exclusive { capture.delivering = false }
            EngineCallResult.Failure(failure)
        }
    }

    override fun pause(): EngineCallResult {
        val capture: Capture = lock.exclusive { current?.also { it.delivering = false } }
            ?: return EngineCallResult.Failure(RecorderError.EngineFailure(RecorderOperation.PAUSE))
        if (capture.request.pause == PauseBehavior.ReleaseInput) capture.releaseInput()
        return EngineCallResult.Success
    }

    override fun resume(): EngineCallResult {
        val capture: Capture = lock.exclusive { current }
            ?: return EngineCallResult.Failure(RecorderError.EngineFailure(RecorderOperation.RESUME))
        val released: Boolean = capture.lease == null
        val interrupted: Boolean = lock.exclusive { capture.interrupted }
        lock.exclusive {
            // A pause the app asked for loses nothing; only an interruption leaves a gap to measure.
            if (!interrupted) capture.lastEndNanos = null
            capture.restarted = interrupted
            capture.awaitingFirstAudio = released || interrupted
            capture.delivering = true
        }
        var failure: RecorderError? = if (released) {
            capture.acquire(RecorderOperation.RESUME)
        } else if (interrupted) {
            capture.reactivate()
        } else {
            null
        }
        if (failure == null && (released || interrupted)) failure = capture.startLease(RecorderOperation.RESUME)
        if (failure != null) {
            lock.exclusive { capture.delivering = false }
            return EngineCallResult.Failure(failure)
        }
        lock.exclusive { capture.interrupted = false }
        return EngineCallResult.Success
    }

    override fun stop() {
        val capture: Capture = lock.exclusive { current?.also { it.delivering = false } } ?: return
        capture.releaseInput()
    }

    override fun close() {
        val capture: Capture = lock.exclusive {
            current?.also {
                it.delivering = false
                current = null
            }
        } ?: return
        capture.releaseInput()
        capture.observer?.cancel()
    }

    private fun refused(error: RecorderError): EngineOpenResult = EngineOpenResult.Refused(error)

    private fun sourceRefusal(request: RecordingRequest): Unsupported? =
        if (request.sources.microphoneInput == null || request.sources.layout != null) {
            Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED)
        } else {
            null
        }

    private fun actualInput(deviceRate: Int?): ActualInput? {
        val port: AudioDeviceInfo = platform.currentInput() ?: return null
        return ActualInput(device = port, kind = port.kind, sampleRate = deviceRate)
    }

    /** One opened input. [lease] and [hold] belong to the caller's thread, [tap] to the engine queue. */
    private inner class Capture(
        spec: EngineOpenSpec,
        val sink: EngineSink,
        val plan: IosProcessingPlan,
        val selection: InputSelection,
    ) : AudioEngineClient {

        val request: RecordingRequest = spec.request
        private val generation: Long = spec.generation

        private var hold: AudioSessionHold? = null
        var lease: AudioEngineLease? = null
            private set
        private var tap: InputTap? = null
        var observer: Job? = null
            private set

        var deviceRate: Int? = null
            private set
        var deviceChannels: Int? = null
            private set
        var applied: AppliedProcessing? = null
            private set

        // Guarded by `lock`.
        var delivering: Boolean = false
        var awaitingFirstAudio: Boolean = false
        var restarted: Boolean = false
        var interrupted: Boolean = false
        var lastEndNanos: Long? = null
        var inputId: String? = null
        private var preferredId: String? = null
        private var dead: Boolean = false

        override val kind: AudioEngineClientKind = AudioEngineClientKind.INPUT
        override val voiceProcessing: Boolean = plan.voiceProcessing

        fun observeSession() {
            // Undispatched: the flow has no replay, so it must be collected before the session is acquired.
            observer = CoroutineScope(eventDispatcher).launch(start = CoroutineStart.UNDISPATCHED) {
                session.events.collect { onSessionEvent(it) }
            }
        }

        /** Session, port and engine; on failure everything taken here is given back. */
        fun acquire(operation: RecorderOperation): RecorderError? {
            val failure: RecorderError? = try {
                val refusal: RecorderError? = if (managesAudioSession) takeSession() else null
                if (refusal == null) lease = host.attach(this)
                refusal
            } catch (refused: AudioSessionRefusedException) {
                when {
                    refused.errorDomain == "kmptoolkit" -> RecorderError.MicrophoneBusy(null)
                    operation == RecorderOperation.PREPARE -> RecorderError.EngineFailure(operation, refused)
                    else -> RecorderError.StartRefused(StartRefusal.SESSION_REFUSED)
                }
            } catch (channels: UnsupportedChannelCount) {
                RecorderError.UnsupportedFormat(request.format, Unsupported(UnsupportedCode.HARDWARE_ABSENT))
            } catch (@Suppress("TooGenericExceptionCaught") broken: Throwable) {
                RecorderError.EngineFailure(operation, broken)
            }
            if (failure != null) releaseInput()
            return failure
        }

        private fun takeSession(): RecorderError? {
            val taken: AudioSessionHold = session.acquire(
                AudioSessionNeed(
                    input = true,
                    // Measurement keeps the system's own processing away from the signal.
                    mode = if (plan.voiceProcessing) AudioSessionMode.VOICE_CHAT else AudioSessionMode.MEASUREMENT,
                    options = iosRouteOptions(selection),
                    owner = SESSION_OWNER,
                ),
            )
            hold = taken
            deviceList.value = platform.inputs()
            return when (val route: IosRoute = iosRoute(selection, deviceList.value)) {
                is IosRoute.Unavailable -> route.error
                is IosRoute.Port -> {
                    val port: String? = route.port?.id?.value
                    if (port != null) taken.setPreferredInput(port)
                    lock.exclusive { preferredId = port }
                    null
                }
            }
        }

        fun reactivate(): RecorderError? = try {
            hold?.reactivate()
            null
        } catch (refused: AudioSessionRefusedException) {
            // A refused port preference leaves the session active and the system's choice of input in force.
            if (refused.stage == AudioSessionRefusedException.Stage.PREFERRED_INPUT) {
                null
            } else {
                RecorderError.StartRefused(StartRefusal.SESSION_REFUSED)
            }
        }

        fun startLease(operation: RecorderOperation): RecorderError? {
            val running: AudioEngineLease = lease ?: return RecorderError.EngineFailure(operation)
            return try {
                // An interrupted engine stops by itself; the lease is asked again from a stopped state.
                running.stop()
                running.start()
                null
            } catch (@Suppress("TooGenericExceptionCaught") broken: Throwable) {
                RecorderError.EngineFailure(operation, broken)
            }
        }

        fun releaseInput() {
            val running: AudioEngineLease? = lease
            lease = null
            runCatching { running?.stop() }
            runCatching { running?.release() }
            hold?.release()
            hold = null
        }

        override fun onAttach(engine: AudioEngineInstance) {
            install(engine)
        }

        override fun onDetach(engine: AudioEngineInstance) {
            tap?.remove()
            tap = null
        }

        override fun onConfigurationChange(engine: AudioEngineInstance) {
            tap?.remove()
            tap = null
            val before: AppliedProcessing? = applied
            install(engine)
            val now: AppliedProcessing? = applied
            lock.exclusive {
                restarted = true
                if (now != null && now != before) report(EngineEvent.ProcessingChanged(now))
            }
        }

        override fun onEngineFailed(error: Throwable) {
            lock.exclusive { died() }
        }

        private fun install(engine: AudioEngineInstance) {
            if (platform.voiceProcessingActive(engine)) platform.setGainControl(engine, plan.gainControl)
            val installed: InputTap = platform.installTap(
                engine,
                request.format.sampleRate,
                request.format.channelCount,
                ::deliver,
            )
            tap = installed
            deviceRate = installed.deviceSampleRate
            deviceChannels = installed.deviceChannelCount
            applied = iosAppliedProcessing(
                voiceProcessing = platform.voiceProcessingActive(engine),
                gainControl = plan.gainControl,
                microphoneMode = platform.microphoneMode(),
            )
        }

        private fun deliver(block: CaptureBlock) {
            if (block.frames <= 0) return
            val rate: Int = request.format.sampleRate
            lock.exclusive {
                if (current !== this || !delivering) return@exclusive
                if (awaitingFirstAudio) {
                    awaitingFirstAudio = false
                    report(EngineEvent.FirstAudio)
                }
                val time: Long? = block.hostTimeNanos
                val previousEnd: Long? = lastEndNanos
                if (restarted) {
                    restarted = false
                    if (time != null && previousEnd != null) {
                        val gap: Long = (time - previousEnd) * rate / NANOS_PER_SECOND
                        // Jitter below one tap buffer is not lost audio.
                        if (gap >= block.frames) report(EngineEvent.Restarted(gap))
                    }
                }
                lastEndNanos = time?.plus(block.frames * NANOS_PER_SECOND / rate)
                sink.onAudio(
                    generation = generation,
                    track = 0,
                    buffer = block.samples,
                    offset = 0,
                    frames = block.frames,
                    channelCount = request.format.channelCount,
                    precision = CapturePrecision.FLOAT32,
                    captureTimeNanos = time,
                    platformGapFrames = 0,
                )
            }
        }

        private fun onSessionEvent(event: AudioSessionEvent) {
            when (event) {
                is AudioSessionEvent.InterruptionBegan -> lock.exclusive {
                    if (current !== this) return@exclusive
                    interrupted = true
                    report(EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(event.wasSuspended)))
                }
                is AudioSessionEvent.InterruptionEnded -> lock.exclusive {
                    if (current === this) report(EngineEvent.InterruptionEnded(event.shouldResume))
                }
                is AudioSessionEvent.RouteChanged -> routeChanged()
                AudioSessionEvent.MediaServicesReset -> lock.exclusive { died() }
            }
        }

        private fun routeChanged() {
            val inputs: List<AudioDeviceInfo> = platform.inputs()
            val port: AudioDeviceInfo? = platform.currentInput()
            val mode: SystemMicrophoneMode? = platform.microphoneMode()
            deviceList.value = inputs
            lock.exclusive {
                if (current !== this) return@exclusive
                val preferred: String? = preferredId
                if (preferred != null && inputs.none { it.id.value == preferred }) {
                    preferredId = null
                    report(EngineEvent.DeviceLost)
                }
                if (port != null && port.id.value != inputId) {
                    inputId = port.id.value
                    report(EngineEvent.InputChanged(ActualInput(port, port.kind, deviceRate)))
                }
                val before: AppliedProcessing = applied ?: return@exclusive
                if (before.systemMicrophoneMode != mode) {
                    val now: AppliedProcessing = iosAppliedProcessing(
                        voiceProcessing = before.echoCancellation == Applied.On,
                        gainControl = plan.gainControl,
                        microphoneMode = mode,
                    )
                    applied = now
                    report(EngineEvent.ProcessingChanged(now))
                }
            }
        }

        // Called with `lock` held.
        private fun died() {
            if (current !== this || dead) return
            dead = true
            delivering = false
            report(EngineEvent.Died(null))
        }

        // Called with `lock` held.
        private fun report(event: EngineEvent) {
            // One input, so every event is of track 0.
            sink.onEvent(generation, 0, event)
        }
    }
}
