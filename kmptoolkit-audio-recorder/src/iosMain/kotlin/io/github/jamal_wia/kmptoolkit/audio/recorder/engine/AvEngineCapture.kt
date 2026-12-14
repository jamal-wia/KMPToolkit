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
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineResetException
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
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private const val NANOS_PER_SECOND: Long = 1_000_000_000L
private const val SESSION_OWNER: String = "audio-recorder-capture"

/** Wait before the one retry of a restart the system refused. */
private val RESTART_RETRY: Duration = 1.seconds

/** How often the system's microphone mode is read: the change is key-value observable only, which Kotlin cannot do. */
private val MODE_POLL: Duration = 1.seconds

/**
 * Microphone capture over the suite's shared `AVAudioEngine`. Decides no policy: what the platform reports goes to
 * the sink.
 *
 * [devices] is read at construction and by [support], and follows route changes while it is collected. Bluetooth
 * hands-free ports are listed only while the session allows them.
 *
 * A second capture in the process is refused as `MicrophoneBusy` with a `null` owner: the engine does not know which
 * recording holds the input.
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

    /**
     * Held around every attach and release of a lease, so that the retry's re-attach cannot interleave with a pause or
     * a resume. The engine's callbacks never take it.
     */
    private val attachments: StateMachineLock = StateMachineLock()

    private val deviceList: MutableStateFlow<List<AudioDeviceInfo>> = MutableStateFlow(platform.inputs())

    // The route is watched by the collector itself: the engine owns no coroutine that could outlive the recorder.
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    override val devices: StateFlow<List<AudioDeviceInfo>> =
        object : StateFlow<List<AudioDeviceInfo>> by deviceList {
            override suspend fun collect(collector: FlowCollector<List<AudioDeviceInfo>>): Nothing = coroutineScope {
                // Collecting before reading: a change in between is not lost.
                launch(start = CoroutineStart.UNDISPATCHED) {
                    session.events.collect { event: AudioSessionEvent ->
                        if (event is AudioSessionEvent.RouteChanged) deviceList.value = platform.inputs()
                    }
                }
                deviceList.value = platform.inputs()
                deviceList.collect(collector)
            }
        }

    /** Opens the system's microphone-mode picker, where only the user can switch voice isolation. */
    fun showSystemMicrophoneModePicker(): Support = platform.showMicrophoneModePicker()

    override fun permission(): PermissionState = platform.permission()

    override suspend fun support(request: RecordingRequest): SupportReport {
        val plan: IosProcessingPlan = iosProcessingPlan(request.processing)
        val selection: InputSelection? = request.sources.microphoneInput
        val inputs: List<AudioDeviceInfo> = platform.inputs()
        deviceList.value = inputs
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
                !managesAudioSession && selection != InputSelection.SystemDefault ->
                    Support.No(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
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
        // An interruption before the start left the session inactive, and nothing recorded yet can have a gap.
        val interrupted: Boolean = lock.exclusive {
            capture.delivering = true
            capture.awaitingFirstAudio = true
            capture.forgetGap()
            capture.interrupted
        }
        var failure: RecorderError? = if (interrupted) capture.reactivate() else null
        if (failure == null) failure = capture.startInput(RecorderOperation.START)
        return if (failure == null) {
            lock.exclusive { capture.interrupted = false }
            EngineCallResult.Success
        } else {
            lock.exclusive { capture.delivering = false }
            EngineCallResult.Failure(failure)
        }
    }

    override fun pause(): EngineCallResult {
        // A pause the app asked for loses nothing, whatever happened before or during it.
        val capture: Capture = lock.exclusive {
            current?.also {
                it.delivering = false
                it.forgetGap()
            }
        } ?: return EngineCallResult.Failure(RecorderError.EngineFailure(RecorderOperation.PAUSE))
        if (capture.request.pause == PauseBehavior.ReleaseInput) capture.releaseInput()
        return EngineCallResult.Success
    }

    override fun resume(): EngineCallResult {
        val capture: Capture = lock.exclusive { current }
            ?: return EngineCallResult.Failure(RecorderError.EngineFailure(RecorderOperation.RESUME))
        val released: Boolean = capture.lease == null
        val interrupted: Boolean = lock.exclusive { capture.interrupted }
        lock.exclusive {
            capture.afterInterruption = interrupted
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
        if (failure == null && (released || interrupted || lock.exclusive { capture.untapped })) {
            failure = capture.startInput(RecorderOperation.RESUME)
        }
        if (failure != null) {
            lock.exclusive { capture.delivering = false }
            return EngineCallResult.Failure(failure)
        }
        lock.exclusive { capture.interrupted = false }
        return EngineCallResult.Success
    }

    override fun stop() {
        val capture: Capture = lock.exclusive {
            current?.also {
                it.delivering = false
                it.stopped = true
            }
        } ?: return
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
        capture.dispose()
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
        private val scope: CoroutineScope = CoroutineScope(eventDispatcher)
        private var observer: Job? = null
        private var modePoll: Job? = null

        // Guarded by `lock`.
        private var retry: Job? = null

        /** The lease is to be running: the engine was started and not released since. */
        private var started: Boolean = false

        /** A configuration change left the input without a tap. */
        var untapped: Boolean = false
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
        var stopped: Boolean = false
        private var restarted: Boolean = false
        var afterInterruption: Boolean = false
        var interrupted: Boolean = false
        var lastEndNanos: Long? = null
        var inputId: String? = null
        private var preferredId: String? = null
        private var dead: Boolean = false

        override val kind: AudioEngineClientKind = AudioEngineClientKind.INPUT
        override val voiceProcessing: Boolean = plan.voiceProcessing

        fun observeSession() {
            // Undispatched: the flow has no replay, so it must be collected before the session is acquired.
            observer = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                session.events.collect { onSessionEvent(it) }
            }
            // null where the system has no microphone modes.
            if (platform.microphoneMode() == null) return
            modePoll = scope.launch {
                while (isActive) {
                    delay(MODE_POLL)
                    microphoneModeChanged()
                }
            }
        }

        fun dispose() {
            observer?.cancel()
            lock.exclusive { retry?.cancel() }
            modePoll?.cancel()
        }

        // Called with `lock` held.
        fun forgetGap() {
            lastEndNanos = null
            restarted = false
            afterInterruption = false
        }

        /** Session, port and engine; on failure everything taken here is given back. */
        fun acquire(operation: RecorderOperation): RecorderError? {
            val failure: RecorderError? = try {
                val refusal: RecorderError? = if (managesAudioSession) takeSession() else null
                if (refusal == null) {
                    attachments.exclusive {
                        val attached: AudioEngineLease = host.attach(this)
                        lock.exclusive { lease = attached }
                    }
                }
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
            // A hold left from a lease the retry lost is given up only now, so the session stays active.
            hold?.release()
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

        /** Starts the input, installing the tap first where a configuration change left it without one. */
        fun startInput(operation: RecorderOperation): RecorderError? {
            if (!lock.exclusive { untapped }) return startLease(operation)
            val failure: RecorderError? = try {
                attachments.exclusive { lease?.let { reattach(it) } }
                null
            } catch (channels: UnsupportedChannelCount) {
                RecorderError.UnsupportedFormat(request.format, Unsupported(UnsupportedCode.HARDWARE_ABSENT))
            } catch (@Suppress("TooGenericExceptionCaught") broken: Throwable) {
                RecorderError.EngineFailure(operation, broken)
            }
            if (failure == null) return startLease(operation)
            // No lease is left; the session hold goes with it.
            releaseInput()
            return failure
        }

        private fun startLease(operation: RecorderOperation): RecorderError? {
            val running: AudioEngineLease = lease ?: return RecorderError.EngineFailure(operation)
            return try {
                // An interrupted engine stops by itself; the lease is asked again from a stopped state.
                running.stop()
                running.start()
                lock.exclusive { started = true }
                null
            } catch (@Suppress("TooGenericExceptionCaught") broken: Throwable) {
                RecorderError.EngineFailure(operation, broken)
            }
        }

        fun releaseInput() {
            attachments.exclusive {
                val running: AudioEngineLease? = lock.exclusive {
                    started = false
                    lease.also { lease = null }
                }
                runCatching { running?.stop() }
                runCatching { running?.release() }
            }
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
            val before: AppliedProcessing? = lock.exclusive {
                restarted = true
                awaitingFirstAudio = true
                applied
            }
            try {
                install(engine)
            } catch (channels: UnsupportedChannelCount) {
                // The input that is left cannot deliver the recording's channels; trying again changes nothing.
                // During an interruption the input is not the one that will be there afterwards.
                lock.exclusive { if (interrupted) untapped = true else died() }
                return
            } catch (@Suppress("TooGenericExceptionCaught") broken: Throwable) {
                // The input can be away for a moment while the route settles.
                lock.exclusive {
                    untapped = true
                    scheduleRetry()
                }
                return
            }
            lock.exclusive { reportProcessingSince(before) }
        }

        override fun onEngineFailed(error: Throwable) {
            lock.exclusive {
                if (error is AudioEngineResetException) died() else scheduleRetry()
            }
        }

        // Called with `lock` held.
        private fun scheduleRetry() {
            // An interrupted session refuses every start; resuming restarts the input.
            if (current !== this || stopped || dead || interrupted || retry?.isActive == true) return
            retry = scope.launch {
                delay(RESTART_RETRY)
                restartOnce()
            }
        }

        // Called with `lock` held.
        private fun reportProcessingSince(before: AppliedProcessing?) {
            val now: AppliedProcessing = applied ?: return
            if (now != before) report(EngineEvent.ProcessingChanged(now))
        }

        /** The one retry of a refused restart or a failed tap; a second failure ends the input. */
        private fun restartOnce() {
            attachments.exclusive {
                val running: AudioEngineLease = lock.exclusive {
                    lease.takeIf { current === this && !stopped && !dead && !interrupted }
                } ?: return@exclusive
                try {
                    if (lock.exclusive { untapped }) reattach(running) else running.start()
                } catch (@Suppress("TooGenericExceptionCaught") broken: Throwable) {
                    // An interruption that began meanwhile explains the refusal: resuming starts the input again.
                    lock.exclusive { if (!interrupted) died() }
                }
            }
        }

        // Called with `attachments` held. The tap belongs to the engine queue, which only an attach reaches from here.
        private fun reattach(old: AudioEngineLease) {
            val before: AppliedProcessing? = lock.exclusive {
                lease = null
                applied
            }
            old.release()
            val attached: AudioEngineLease = host.attach(this)
            val running: Boolean = lock.exclusive {
                lease = attached
                started
            }
            if (running) attached.start()
            lock.exclusive { reportProcessingSince(before) }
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
            val voice: Boolean = platform.voiceProcessingActive(engine)
            val now: AppliedProcessing = iosAppliedProcessing(
                voiceProcessing = voice,
                gainControl = voice && platform.gainControlActive(engine),
                microphoneMode = platform.microphoneMode(),
            )
            lock.exclusive {
                untapped = false
                deviceRate = installed.deviceSampleRate
                deviceChannels = installed.deviceChannelCount
                applied = now
            }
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
                var platformGap: Long = block.lostFrames
                if (restarted || afterInterruption) {
                    if (time != null && previousEnd != null) {
                        val gap: Long = (time - previousEnd) * rate / NANOS_PER_SECOND
                        // Jitter below one tap buffer is not lost audio. The measured time covers what the tap lost.
                        if (gap >= block.frames) {
                            if (afterInterruption) {
                                platformGap = maxOf(gap, platformGap)
                            } else {
                                platformGap = 0
                                report(EngineEvent.Restarted(gap))
                            }
                        }
                    }
                    restarted = false
                    afterInterruption = false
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
                    platformGapFrames = platformGap,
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
            }
            microphoneModeChanged()
        }

        private fun microphoneModeChanged() {
            val mode: SystemMicrophoneMode? = platform.microphoneMode()
            lock.exclusive {
                if (current !== this) return@exclusive
                val before: AppliedProcessing = applied ?: return@exclusive
                if (before.systemMicrophoneMode == mode) return@exclusive
                val now: AppliedProcessing = iosAppliedProcessing(
                    voiceProcessing = before.echoCancellation == Applied.On,
                    gainControl = before.gainControl == Applied.On,
                    microphoneMode = mode,
                )
                applied = now
                report(EngineEvent.ProcessingChanged(now))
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
            if (stopped) return
            // One input, so every event is of track 0.
            sink.onEvent(generation, 0, event)
        }
    }
}
