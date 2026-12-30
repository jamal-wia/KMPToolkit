@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionOptions
import io.github.jamal_wia.kmptoolkit.audio.recorder.playbackOrDefault
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.Applied
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.explicitSignalProcessingRefusal
import io.github.jamal_wia.kmptoolkit.audio.recorder.inputSignalRefusal
import io.github.jamal_wia.kmptoolkit.audio.recorder.signalSupport
import io.github.jamal_wia.kmptoolkit.audio.recorder.AppliedProcessing
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputStart
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionAction
import io.github.jamal_wia.kmptoolkit.audio.recorder.HeadsetKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.openedInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.waitTimeout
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
import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineClient
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineClientKind
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineException
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineHost
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineInstance
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineLease
import io.github.jamal_wia.kmptoolkit.core.audio.AudioEngineResetException
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionCoordinator
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionEvent
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionHold
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionMode
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionNeed
import io.github.jamal_wia.kmptoolkit.audio.recorder.CaptureOption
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private const val NANOS_PER_SECOND: Long = 1_000_000_000L
private const val SESSION_OWNER: String = "audio-recorder-capture"

/** Wait before the one retry of a restart, or of taking the session back, that the system refused. */
internal val RESTART_RETRY: Duration = 1.seconds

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
 * The session and engine calls are never made while [lock] is held, and neither is [EngineSink.onEvent]: the
 * engine's callbacks take the lock on the engine queue.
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
        val selection: InputSelection? = request.openedInput
        val start: InputStart? = request.sources.microphoneStart
        val inputs: List<AudioDeviceInfo> = platform.inputs()
        deviceList.value = inputs
        return SupportReport(
            format = Support.Unknown,
            sources = sourceRefusal(request)?.let { Support.No(it) } ?: Support.Supported,
            processing = ProcessingFeature.entries.associateWith { feature: ProcessingFeature ->
                when {
                    feature == ProcessingFeature.VOICE_ISOLATION ->
                        Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
                    // An explicit signal is chosen exactly: a feature would change the session mode under it.
                    request.inputSignal != InputSignal.AUTO ->
                        Support.No(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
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
                // A Bluetooth port may be listed only later, so its absence proves nothing yet.
                selection is InputSelection.ConnectedHeadset -> Support.Supported
                inputs.isEmpty() -> Support.Unknown
                iosStartRoute(selection, start, inputs) is IosRoute.Unavailable ->
                    Support.No(Unsupported(UnsupportedCode.HARDWARE_ABSENT))
                else -> Support.Supported
            },
            monitoring = Support.Unknown,
            // The measurement mode keeps the system's processing away from the signal, which is the raw one. No mode
            // is tuned for speech recognition instead of it, so that one is not offered.
            inputSignals = signalSupport(
                raw = if (selection != null && managesAudioSession) {
                    Support.Supported
                } else {
                    Support.No(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
                },
                speech = Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT)),
                // The session's default mode, which only the holder of the session can set.
                standard = if (selection != null && managesAudioSession) {
                    Support.Supported
                } else {
                    Support.No(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
                },
            ),
            pauseKeepInput = Support.Supported,
            silenceReporting = Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT)),
            captureTimestamps = Support.Supported,
            // No other application records beside this one on iOS, so the promise holds by design.
            privacySensitive = if (selection != null) {
                Support.Supported
            } else {
                Support.No(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
            },
            // Where the app manages the session, these options are the app's too.
            playback = if (managesAudioSession) {
                Support.Supported
            } else {
                Support.No(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
            },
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
        signalRefusal(request)?.let { return refused(it) }
        // The preference is the session's, which is the app's where it manages it.
        if (request.preferNoSystemAlertInterruptions && !managesAudioSession) {
            return refused(
                RecorderError.UnsupportedCaptureOption(
                    CaptureOption.NO_SYSTEM_ALERT_INTERRUPTIONS,
                    Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED),
                ),
            )
        }
        if (platform.permission() != PermissionState.GRANTED) return refused(RecorderError.PermissionDenied)
        val selection: InputSelection = checkNotNull(request.openedInput)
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
        // As on a resume: a route change waits, so a followed headset is not chosen over a newer list of ports.
        val timeout: Duration? = request.sources.microphoneStart.waitTimeout
        val failure: RecorderError? = if (timeout == null) {
            attachments.exclusive { capture.acquire(RecorderOperation.PREPARE) }
        } else {
            var done = false
            try {
                // The engine attaches to the input that records, once the wait for it is over.
                val error: RecorderError? = attachments.exclusive { capture.take(RecorderOperation.PREPARE) }
                    ?: capture.awaitInput(timeout)
                    ?: attachments.exclusive { capture.attach(RecorderOperation.PREPARE) }
                done = true
                error
            } finally {
                // Cancelled while waiting: the session is given back.
                if (!done) close()
            }
        }
        if (failure != null) {
            close()
            return refused(failure)
        }
        val input: ActualInput? = actualInput(capture.deviceRate, capture.signal)
        val output: AudioOutputKind? = platform.currentOutput()
        lock.exclusive {
            capture.inputId = input?.device?.id?.value
            capture.outputKind = output
        }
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
            output = output,
            otherApps = OtherAppsAudio.MIX.takeIf { capture.othersMixed },
        )
    }

    override fun start(): EngineCallResult {
        val capture: Capture = lock.exclusive { current }
            ?: return EngineCallResult.Failure(RecorderError.EngineFailure(RecorderOperation.START))
        // An interruption before the start left the session inactive, and nothing recorded yet can have a gap.
        val failure: RecorderError? = attachments.exclusive {
            val interrupted: Boolean = lock.exclusive {
                capture.delivering = true
                capture.awaitingFirstAudio = true
                capture.forgetGap()
                capture.inactive
            }
            ((if (interrupted) capture.reactivate() else null) ?: capture.startInput(RecorderOperation.START))
                .also { if (it == null) capture.preferQuietAlerts(true) }
        }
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
        if (capture.request.pause == PauseBehavior.RELEASE_INPUT) {
            capture.releaseInput()
        } else {
            attachments.exclusive { capture.preferQuietAlerts(false) }
        }
        return EngineCallResult.Success
    }

    override fun resume(): EngineCallResult {
        val capture: Capture = lock.exclusive { current }
            ?: return EngineCallResult.Failure(RecorderError.EngineFailure(RecorderOperation.RESUME))
        val failure: RecorderError? = attachments.exclusive {
            resumeAttached(capture).also { if (it == null) capture.preferQuietAlerts(true) }
        }
        if (failure != null) {
            lock.exclusive { capture.delivering = false }
            return EngineCallResult.Failure(failure)
        }
        lock.exclusive { capture.interrupted = false }
        // What the route did while the session was not held is looked at now.
        capture.routeChanged()
        return EngineCallResult.Success
    }

    // Called with `attachments` held: what it reads of the lease stays true until it is done.
    private fun resumeAttached(capture: Capture): RecorderError? {
        var released = false
        var interrupted = false
        lock.exclusive {
            released = capture.lease == null
            interrupted = capture.inactive
            capture.afterInterruption = capture.interrupted
            capture.awaitingFirstAudio = released || interrupted
            capture.delivering = true
        }
        val failure: RecorderError? = when {
            released -> capture.acquire(RecorderOperation.RESUME)
            interrupted -> capture.reactivate()
            else -> null
        }
        if (failure != null || !(released || interrupted || lock.exclusive { capture.untapped })) return failure
        return capture.startInput(RecorderOperation.RESUME)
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

    private fun actualInput(deviceRate: Int?, signal: ActualSignal): ActualInput? {
        val port: AudioDeviceInfo = platform.currentInput() ?: return null
        return ActualInput(device = port, kind = port.kind, sampleRate = deviceRate, signal = signal)
    }

    /** Only the raw and default signals can be chosen here, and only where the library holds the session. */
    private fun signalRefusal(request: RecordingRequest): RecorderError? = when (request.inputSignal) {
        InputSignal.AUTO -> null
        InputSignal.SPEECH -> inputSignalRefusal(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
        InputSignal.RAW, InputSignal.STANDARD -> if (managesAudioSession) {
            explicitSignalProcessingRefusal(request)
        } else {
            inputSignalRefusal(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
        }
    }

    /** One opened input. [lease] belongs to the caller's thread, [tap] to the engine queue; [hold] is under `lock`. */
    private inner class Capture(
        spec: EngineOpenSpec,
        val sink: EngineSink,
        val plan: IosProcessingPlan,
        val selection: InputSelection,
    ) : AudioEngineClient {
        /**
         * The signal in force: the library's session runs in the measurement mode (raw) or, with voice processing, in
         * the voice-chat mode; with the app's own session the mode is the app's and unknown.
         */
        val signal: ActualSignal = when {
            !managesAudioSession -> ActualSignal.UNKNOWN
            plan.voiceProcessing -> ActualSignal.COMMUNICATION
            spec.request.inputSignal == InputSignal.STANDARD -> ActualSignal.STANDARD
            else -> ActualSignal.RAW
        }

        /** A best-effort wish about other apps gave way to mixing when the session was last taken. */
        var othersMixed: Boolean = false
            private set


        val request: RecordingRequest = spec.request
        private val generation: Long = spec.generation

        // Guarded by `lock`: the engine queue reads it to reconfigure the session.
        private var hold: AudioSessionHold? = null
        private var stereo: Boolean = false

        /** Whether voice processing was on at the last install; the engine queue's. */
        private var voiceWasOn: Boolean = plan.voiceProcessing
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
        var outputKind: AudioOutputKind? = null
        private var preferredId: String? = null

        /** A chosen device left: a resume takes the system's choice where it is still gone. */
        private var pinnedLost: Boolean = false

        /** The wanted and the then current port of the last repeated wish of a followed headset. */
        private var repeated: Pair<String, String>? = null

        /** A headset is followed: the preference moves with the devices, and no device is ever lost. */
        private val follows: Boolean = selection is InputSelection.ConnectedHeadset
        private var dead: Boolean = false

        // Guarded by `lock`: a route disconnection deactivated the session and it is not back yet, the second
        // attempt to take it back, and whether the end of that interruption, if it comes, is to be swallowed.
        private var sessionAway: Boolean = false
        private var regaining: Job? = null
        private var absorbedDisconnect: Boolean = false

        // Guarded by `lock`: the followed headset the session would not prefer is not waited for.
        private var preferenceRefused: Boolean = false

        /** Counts the session events handled, for a wait that looks at the route again after each. */
        private val routeRevision: MutableStateFlow<Int> = MutableStateFlow(0)

        /** Whether losing what the followed headset or the system chose is a matter for the recorder. */
        private val reportsUnpinnedLoss: Boolean = request.interruptions.inputLost != InterruptionAction.CONTINUE &&
            (selection is InputSelection.ConnectedHeadset || request.reportsEveryLoss)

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
            lock.exclusive {
                retry?.cancel()
                regaining?.cancel()
            }
            modePoll?.cancel()
        }

        // Called with `lock` held.
        fun forgetGap() {
            lastEndNanos = null
            restarted = false
            afterInterruption = false
        }

        private fun engineError(operation: RecorderOperation, broken: Throwable): RecorderError {
            val why: StartRefusal? = iosStartRefusal((broken as? AudioEngineException)?.errorCode)
            return if (why != null) {
                RecorderError.StartRefused(why)
            } else {
                RecorderError.EngineFailure(operation, broken)
            }
        }

        /** Session, port and engine; on failure everything taken here is given back. */
        fun acquire(operation: RecorderOperation): RecorderError? = take(operation) ?: attach(operation)

        /** Session and port only. */
        fun take(operation: RecorderOperation): RecorderError? =
            releasingOnFailure(operation) { if (managesAudioSession) takeSession(operation) else null }

        fun attach(operation: RecorderOperation): RecorderError? = releasingOnFailure(operation) {
            attachments.exclusive {
                val attached: AudioEngineLease = host.attach(this)
                lock.exclusive { lease = attached }
            }
            null
        }

        /**
         * Waits for the preferred Bluetooth port to record, or for there to be nothing to wait for any more; then says
         * whether a start that must not fall back got its input.
         */
        suspend fun awaitInput(timeout: Duration): RecorderError? {
            withTimeoutOrNull(timeout) { routeRevision.first { linkSettled() } }
            if (request.sources.microphoneStart !is InputStart.WaitOrFail) return null
            val recording: AudioDeviceInfo? = platform.currentInput()
            val current: InputKind? = recording?.kind
            val got: Boolean = when (val wanted: InputSelection = selection) {
                is InputSelection.ConnectedHeadset -> wanted.priority.any { kind: HeadsetKind ->
                    // A cable that is there records, whatever the link does.
                    current in kind.ports() ||
                        kind != HeadsetKind.BLUETOOTH && platform.inputs().any { it.kind in kind.ports() }
                }

                is InputSelection.BluetoothHeadset -> current in HeadsetKind.BLUETOOTH.ports()
                is InputSelection.Device -> platform.inputs().firstOrNull { it.id == wanted.id }
                    .let { it != null && (it.kind !in HeadsetKind.BLUETOOTH.ports() || recording?.id == it.id) }

                else -> true
            }
            if (got) return null
            return RecorderError.InputUnavailable(Unsupported(UnsupportedCode.HARDWARE_ABSENT))
        }

        private fun linkSettled(): Boolean {
            var given = false
            var preferred: String? = null
            lock.exclusive {
                given = interrupted || preferenceRefused
                preferred = preferredId
            }
            if (given) return true
            val port: AudioDeviceInfo = platform.inputs().firstOrNull { it.id.value == preferred } ?: return true
            return port.kind !in HeadsetKind.BLUETOOTH.ports() || platform.currentInput()?.id == port.id
        }

        private fun releasingOnFailure(operation: RecorderOperation, call: () -> RecorderError?): RecorderError? {
            val failure: RecorderError? = try {
                call()
            } catch (refused: AudioSessionRefusedException) {
                val why: StartRefusal? = iosStartRefusal(refused.errorCode)
                when {
                    refused.errorDomain == "kmptoolkit" -> RecorderError.MicrophoneBusy(null)
                    why != null -> RecorderError.StartRefused(why)
                    // A port the session will not prefer is no refusal of the session itself.
                    operation == RecorderOperation.PREPARE &&
                        refused.stage == AudioSessionRefusedException.Stage.PREFERRED_INPUT ->
                        RecorderError.EngineFailure(operation, refused)
                    else -> RecorderError.StartRefused(StartRefusal.SESSION_REFUSED)
                }
            } catch (@Suppress("TooGenericExceptionCaught") broken: Throwable) {
                engineError(operation, broken)
            }
            if (failure != null) releaseInput()
            return failure
        }

        /** While recording only, where the request asks for it; the hold's release withdraws it too. */
        fun preferQuietAlerts(recording: Boolean) {
            if (!request.preferNoSystemAlertInterruptions) return
            lock.exclusive { hold }?.setPrefersNoSystemAlertInterruptions(recording)
        }

        /**
         * Looks for a loss that happened while the input was released, when the port list could not be trusted. Only a
         * stopping rule hears of it: a pausing one does not pause again what the app resumes.
         */
        private fun lostWhileReleased() {
            val lost: Boolean = lock.exclusive { takeLoss(deviceList.value) }
            if (lost && request.interruptions.inputLost == InterruptionAction.STOP) report(EngineEvent.DeviceLost)
        }

        private fun takeSession(operation: RecorderOperation): RecorderError? {
            val taken: AudioSessionHold = acquireSession()
            // A hold left from a lease the retry lost is given up only now, so the session stays active.
            lock.exclusive { hold.also { hold = taken } }?.release()
            deviceList.value = platform.inputs()
            if (operation == RecorderOperation.RESUME) lostWhileReleased()
            val inUse: String? = lock.exclusive { preferredId }
            val chosen: IosRoute =
                iosStartRoute(selection, request.sources.microphoneStart, deviceList.value, inUse)
            val gone: Boolean = chosen is IosRoute.Unavailable && selection is InputSelection.Device &&
                lock.exclusive { pinnedLost }
            return when (val route: IosRoute = if (gone) IosRoute.Port(null) else chosen) {
                is IosRoute.Unavailable -> route.error
                is IosRoute.Port -> {
                    val port: String? = route.port?.id?.value
                    if (port != null) {
                        // A followed headset the session refuses leaves the system's choice; nothing fails for it.
                        if (follows) {
                            val refused: Boolean = runCatching { taken.setPreferredInput(port) }.isFailure
                            lock.exclusive { preferenceRefused = refused }
                        } else {
                            taken.setPreferredInput(port)
                        }
                    }
                    lock.exclusive { preferredId = port }
                    if (port == null && plan.voiceProcessing) keepOffBluetoothMicrophone(taken)
                    takeStereo(route.port)
                    platform.preferInputChannels(request.format.channelCount)
                    null
                }
            }
        }

        /**
         * A session that does not mix can be refused where a mixing one is not (from the background, during another
         * app's call): a best-effort wish then gives way.
         */
        private fun acquireSession(): AudioSessionHold {
            val options: AudioSessionOptions = iosRouteOptions(selection, request.playback)
            val others: OtherAppsAudio = request.playbackOrDefault.otherApps
            fun need(asked: AudioSessionOptions, stops: Boolean) = AudioSessionNeed(
                input = true,
                // Measurement keeps the system's own processing away from the signal.
                mode = when {
                    plan.voiceProcessing -> AudioSessionMode.VOICE_CHAT
                    request.inputSignal == InputSignal.STANDARD -> AudioSessionMode.DEFAULT
                    else -> AudioSessionMode.MEASUREMENT
                },
                options = asked,
                owner = SESSION_OWNER,
                resumesOthers = others == OtherAppsAudio.PAUSE || others == OtherAppsAudio.DUCK,
                leavesOthersStopped = stops,
            )
            val stops: Boolean = request.playback?.otherApps == OtherAppsAudio.STOP
            return try {
                session.acquire(need(options, stops)).also { othersMixed = false }
            } catch (refused: AudioSessionRefusedException) {
                val bestEffort: Boolean = !request.playbackOrDefault.otherAppsRequired && !options.mixWithOthers
                // The coordinator's own refusal (the microphone is taken) is none of the other apps' business.
                if (!bestEffort || refused.errorDomain == "kmptoolkit") throw refused
                session.acquire(need(options.copy(mixWithOthers = true, duckOthers = false), stops = false))
                    .also { othersMixed = true }
            }
        }

        // Voice processing allows Bluetooth hands-free by itself, and the system would then take a headset's
        // microphone that was never asked for. Not a preference of the request, so losing it is no device loss.
        private fun keepOffBluetoothMicrophone(taken: AudioSessionHold) {
            val inputs: List<AudioDeviceInfo> = deviceList.value
            if (inputs.any { it.kind == InputKind.WIRED_HEADSET || it.kind == InputKind.USB }) return
            val builtIn: AudioDeviceInfo = inputs.firstOrNull { it.kind == InputKind.BUILT_IN } ?: return
            val _ = runCatching { taken.setPreferredInput(builtIn.id.value) }
        }

        // Stereo from the built-in microphones has to be asked for; the tap reports what the input then gives.
        private fun takeStereo(preferred: AudioDeviceInfo?) {
            if (request.format.channelCount != 2 || plan.voiceProcessing) return
            val input: AudioDeviceInfo = preferred ?: platform.currentInput() ?: return
            if (input.kind != InputKind.BUILT_IN) return
            stereo = platform.requestStereo(input.id) || stereo
        }

        /** The session was deactivated behind the hold's back: by an interruption, or a route that went away. */
        val inactive: Boolean get() = lock.exclusive { interrupted || sessionAway }

        fun reactivate(): RecorderError? = try {
            lock.exclusive { hold }?.reactivate()
            forgetDisconnect()
            null
        } catch (refused: AudioSessionRefusedException) {
            // A refused port preference leaves the session active and the system's choice of input in force.
            if (refused.stage == AudioSessionRefusedException.Stage.PREFERRED_INPUT) {
                forgetDisconnect()
                null
            } else {
                RecorderError.StartRefused(iosStartRefusal(refused.errorCode) ?: StartRefusal.SESSION_REFUSED)
            }
        }

        /** Starts the input, installing the tap first where a configuration change left it without one. */
        fun startInput(operation: RecorderOperation): RecorderError? {
            if (!lock.exclusive { untapped }) return startLease(operation)
            val failure: RecorderError? = try {
                attachments.exclusive { lease?.let { reattach(it) } }
                null
            } catch (@Suppress("TooGenericExceptionCaught") broken: Throwable) {
                RecorderError.EngineFailure(operation, broken)
            }
            if (failure == null) return startLease(operation)
            // No lease is left; the session hold goes with it.
            releaseInput()
            return failure
        }

        private fun startLease(operation: RecorderOperation): RecorderError? {
            val running: AudioEngineLease = lock.exclusive { lease }
                ?: return RecorderError.EngineFailure(operation)
            return try {
                // An interrupted engine stops by itself; the lease is asked again from a stopped state.
                running.stop()
                running.start()
                lock.exclusive { started = true }
                null
            } catch (@Suppress("TooGenericExceptionCaught") broken: Throwable) {
                engineError(operation, broken)
            }
        }

        /** The session is taken anew, or given up: nothing of a disconnection is waited for. */
        private fun forgetDisconnect() {
            lock.exclusive {
                sessionAway = false
                regaining?.cancel()
            }
        }

        fun releaseInput() {
            forgetDisconnect()
            // All under attachments: a route change must not ask for channels again once they were taken back.
            val released: AudioSessionHold? = attachments.exclusive {
                val running: AudioEngineLease? = lock.exclusive {
                    started = false
                    lease.also { lease = null }
                }
                val _ = runCatching { running?.stop() }
                val _ = runCatching { running?.release() }
                // Before the stereo pattern goes: the route's maximum still counts two channels then.
                if (managesAudioSession) platform.resetInputChannels()
                if (stereo) {
                    stereo = false
                    platform.resetStereo()
                }
                lock.exclusive { hold.also { hold = null } }
            }
            released?.release()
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
            } catch (@Suppress("TooGenericExceptionCaught") broken: Throwable) {
                // The input can be away for a moment while the route settles.
                lock.exclusive {
                    untapped = true
                    scheduleRetry()
                }
                return
            }
            report(lock.exclusive { processingChangeSince(before) })
        }

        override fun onEngineFailed(error: Throwable) {
            report(
                lock.exclusive {
                    if (error is AudioEngineResetException) return@exclusive died()
                    scheduleRetry()
                    null
                },
            )
        }

        // Called with `lock` held.
        private fun scheduleRetry() {
            // An interrupted session refuses every start; resuming restarts the input.
            if (current !== this || stopped || dead || interrupted || sessionAway || retry?.isActive == true) return
            retry = scope.launch {
                delay(RESTART_RETRY)
                restartOnce()
            }
        }

        // Called with `lock` held.
        private fun processingChangeSince(before: AppliedProcessing?): EngineEvent? {
            val now: AppliedProcessing = applied ?: return null
            return if (now != before) EngineEvent.ProcessingChanged(now) else null
        }

        /** The one retry of a refused restart or a failed tap; a second failure ends the input. */
        private fun restartOnce() {
            attachments.exclusive {
                val running: AudioEngineLease = lock.exclusive {
                    lease.takeIf { current === this && !stopped && !dead && !interrupted && !sessionAway }
                } ?: return@exclusive
                try {
                    if (lock.exclusive { untapped }) reattach(running) else running.start()
                } catch (@Suppress("TooGenericExceptionCaught") broken: Throwable) {
                    // An interruption that began meanwhile explains the refusal: resuming starts the input again.
                    report(lock.exclusive { if (interrupted || sessionAway) null else died() })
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
            report(lock.exclusive { processingChangeSince(before) })
        }

        private fun install(engine: AudioEngineInstance) {
            if (platform.voiceProcessingActive(engine)) platform.setGainControl(engine, plan.gainControl)
            val installed: InputTap = platform.installTap(
                engine,
                request.format.sampleRate,
                ::deliver,
            )
            tap = installed
            val voice: Boolean = platform.voiceProcessingActive(engine)
            val now: AppliedProcessing = iosAppliedProcessing(
                voiceProcessing = voice,
                gainControl = voice && platform.gainControlActive(engine),
                microphoneMode = platform.microphoneMode(),
            )
            val interruptedNow: Boolean = lock.exclusive {
                untapped = false
                deviceRate = installed.deviceSampleRate
                deviceChannels = installed.deviceChannelCount
                applied = now
                interrupted
            }
            if (voice) platform.setDucking(engine, request.playback?.otherApps == OtherAppsAudio.DUCK)
            // Voice processing switches the session to voice chat behind the coordinator's back, and switching it
            // off leaves it there: a raw recording would go on with the system's voice equalisation.
            if (voiceWasOn && !voice && !interruptedNow) { val _ = runCatching { lock.exclusive { hold }?.reconfigure() } }
            voiceWasOn = voice
        }

        private fun deliver(block: CaptureBlock) {
            if (block.frames <= 0) return
            val rate: Int = request.format.sampleRate
            val time: Long? = block.hostTimeNanos
            var first = false
            var restart: Long? = null
            var platformGap: Long = block.lostFrames
            val taken: Boolean = lock.exclusive {
                if (current !== this || !delivering) return@exclusive false
                if (awaitingFirstAudio) {
                    awaitingFirstAudio = false
                    first = true
                }
                val previousEnd: Long? = lastEndNanos
                if (restarted || afterInterruption) {
                    if (time != null && previousEnd != null) {
                        val gap: Long = (time - previousEnd) * rate / NANOS_PER_SECOND
                        // Jitter below one tap buffer is not lost audio. The measured time covers what the tap lost.
                        if (gap >= block.frames) {
                            if (afterInterruption) {
                                platformGap = maxOf(gap, platformGap)
                            } else {
                                platformGap = 0
                                restart = gap
                            }
                        }
                    }
                    restarted = false
                    afterInterruption = false
                }
                lastEndNanos = time?.plus(block.frames * NANOS_PER_SECOND / rate)
                true
            }
            if (!taken) return
            // Reported before the audio they are about, and outside the lock.
            if (first) report(EngineEvent.FirstAudio)
            restart?.let { report(EngineEvent.Restarted(it)) }
            // Held over the call: once stop() or pause() has returned, no audio is in flight.
            lock.exclusive {
                if (current !== this || !delivering) return@exclusive
                sink.onAudio(
                    generation = generation,
                    track = 0,
                    buffer = block.samples,
                    offset = 0,
                    frames = block.frames,
                    channelCount = block.channelCount,
                    precision = CapturePrecision.FLOAT32,
                    captureTimeNanos = time,
                    platformGapFrames = platformGap,
                )
            }
        }

        private fun onSessionEvent(event: AudioSessionEvent) {
            when (event) {
                // Losing the route is no interruption of a recording, unless the session is the app's: only the
                // app can activate that one again.
                is AudioSessionEvent.InterruptionBegan -> if (event.routeDisconnected && managesAudioSession) {
                    regainRoute()
                } else report(
                    lock.exclusive {
                        if (current !== this) return@exclusive null
                        interrupted = true
                        absorbedDisconnect = false
                        sessionAway = false
                        regaining?.cancel()
                        EngineEvent.Interrupted(
                            if (event.builtInMicMuted) {
                                InterruptionReason.BuiltInMicrophoneMuted
                            } else {
                                InterruptionReason.AudioSessionInterrupted(event.wasSuspended)
                            },
                        )
                    },
                )
                is AudioSessionEvent.InterruptionEnded -> report(
                    lock.exclusive {
                        // The end of a disconnection that was never reported as an interruption.
                        val swallowed: Boolean = absorbedDisconnect
                        absorbedDisconnect = false
                        if (current === this && !swallowed) {
                            EngineEvent.InterruptionEnded(event.shouldResume)
                        } else {
                            null
                        }
                    },
                )
                is AudioSessionEvent.RouteChanged -> routeChanged()
                AudioSessionEvent.MediaServicesReset -> report(lock.exclusive { died() })
            }
            routeRevision.update { it + 1 }
        }

        /**
         * Takes the session back after the route went away and restarts the input on what is left; a pinned device
         * that went with the route is a device loss. A refusal is tried once more, then it is an interruption: a
         * call that came at the same moment is not posted again for a session that is already inactive.
         */
        private fun regainRoute() {
            attachments.exclusive {
                // Nothing to take back after a pause that released the input: resume takes it anew.
                val concerned: Boolean = lock.exclusive {
                    if (current !== this || stopped || dead || interrupted) return@exclusive false
                    absorbedDisconnect = true
                    (hold != null).also { if (it) sessionAway = true }
                }
                if (!concerned) return@exclusive
                val refused: Boolean = reactivate() != null
                if (lostInput()) return@exclusive
                if (!refused) {
                    restartInput()
                    return@exclusive
                }
                lock.exclusive {
                    regaining?.cancel()
                    regaining = scope.launch {
                        delay(RESTART_RETRY)
                        regainAgain()
                    }
                }
            }
            // Also where no route change follows, or it came while the session was inactive.
            routeChanged()
        }

        private fun regainAgain() {
            var interruption: EngineEvent? = null
            var gaveUp = false
            var regained = false
            attachments.exclusive {
                val wanted: Boolean = lock.exclusive {
                    sessionAway && current === this && !stopped && !dead && !interrupted && hold != null
                }
                if (!wanted) return@exclusive
                // Not through reactivate(), which would cancel the job this runs in.
                if (takeSessionBack()) {
                    regained = true
                    restartInput()
                } else {
                    interruption = lock.exclusive {
                        sessionAway = false
                        interrupted = true
                        absorbedDisconnect = false
                        // Nothing will say this interruption is over: a recording that captures is told so here.
                        gaveUp = delivering
                        EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(wasSuspended = false))
                    }
                }
            }
            report(interruption)
            if (gaveUp) report(EngineEvent.InterruptionEnded(shouldResume = false))
            if (regained) routeChanged()
        }

        // Called with `attachments` held.
        private fun takeSessionBack(): Boolean = try {
            lock.exclusive { hold }?.reactivate()
            lock.exclusive { sessionAway = false }
            true
        } catch (refused: AudioSessionRefusedException) {
            (refused.stage == AudioSessionRefusedException.Stage.PREFERRED_INPUT)
                .also { if (it) lock.exclusive { sessionAway = false } }
        }

        // Called with `lock` held. True when the device that records, or the pinned one, is not among [inputs].
        private fun takeLoss(inputs: List<AudioDeviceInfo>): Boolean {
            // Without the session the system lists what the app's own category allows, which says nothing.
            if (managesAudioSession && hold == null) return false
            val preferred: String? = preferredId
            if (!follows && preferred != null && inputs.none { it.id.value == preferred }) {
                preferredId = null
                pinnedLost = true
                if (inputId == preferred) inputId = null
                return true
            }
            // A device that only played leaves what records where it is.
            val recorded: String? = inputId
            if (!reportsUnpinnedLoss || recorded == null || inputs.none() || inputs.any { it.id.value == recorded }) {
                return false
            }
            inputId = null
            return true
        }

        // Called with `attachments` held. True when the loss ends the recording: nothing is restarted then.
        private fun lostInput(): Boolean {
            val inputs: List<AudioDeviceInfo> = platform.inputs()
            if (!lock.exclusive { takeLoss(inputs) }) return false
            // A pausing rule pauses only a recording that captures, which the engine cannot tell: it goes on until
            // the recorder pauses it.
            val ends: Boolean = request.interruptions.inputLost == InterruptionAction.STOP
            // No retry of the engine may report it dead, or restart it, while the recorder acts on the loss.
            if (ends) lock.exclusive { interrupted = true }
            report(EngineEvent.DeviceLost)
            return ends
        }

        /**
         * Restarts a running engine on the route that is left; the time without input is measured as a restart gap.
         * Called with `attachments` held. An input that was not started yet is left to [startInput].
         */
        private fun restartInput() {
            val running: AudioEngineLease = lock.exclusive { lease.takeIf { started } } ?: return
            if (lock.exclusive { untapped }) {
                lock.exclusive {
                    restarted = true
                    awaitingFirstAudio = true
                    scheduleRetry()
                }
                return
            }
            try {
                running.stop()
                lock.exclusive {
                    restarted = true
                    awaitingFirstAudio = true
                }
                running.start()
            } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") broken: Throwable) {
                lock.exclusive { scheduleRetry() }
            }
        }

        /**
         * Moves the preference to the headset that now wins, and repeats it once where the system records from another
         * port: once per pair of ports, or a system that insists would be asked for ever.
         */
        private fun followHeadset() {
            if (!follows) return
            attachments.exclusive {
                val held: AudioSessionHold = lock.exclusive { hold.takeIf { current === this && !stopped } }
                    ?: return@exclusive
                val inputs: List<AudioDeviceInfo> = platform.inputs()
                val inUse: String? = lock.exclusive { preferredId }
                val wanted: AudioDeviceInfo =
                    (iosRoute(selection, inputs, inUse) as? IosRoute.Port)?.port ?: return@exclusive
                val id: String = wanted.id.value
                val now: String? = platform.currentInput()?.id?.value
                var moved = false
                val ask: Boolean = lock.exclusive {
                    moved = preferredId != id
                    if (now == id) repeated = null
                    val again: Boolean = now != null && now != id && repeated != id to now
                    if (again) repeated = id to now.orEmpty()
                    preferredId = id
                    moved || again
                }
                if (!ask) return@exclusive
                val _ = runCatching { held.setPreferredInput(id) }
                // A stop that came in from within the call released the input: nothing more is asked for it.
                if (moved && lock.exclusive { hold === held }) takeStereo(wanted)
            }
        }

        fun routeChanged() {
            followHeadset()
            val inputs: List<AudioDeviceInfo> = platform.inputs()
            val port: AudioDeviceInfo? = platform.currentInput()
            val output: AudioOutputKind? = platform.currentOutput()
            deviceList.value = inputs
            val changes: List<EngineEvent> = lock.exclusive {
                if (current !== this) return@exclusive emptyList()
                val found: MutableList<EngineEvent> = mutableListOf()
                if (takeLoss(inputs)) found.add(EngineEvent.DeviceLost)
                // A released input records from nowhere.
                if (port != null && port.id.value != inputId && (!managesAudioSession || hold != null)) {
                    inputId = port.id.value
                    found.add(EngineEvent.InputChanged(ActualInput(port, port.kind, deviceRate, signal)))
                }
                if (output != null && output != outputKind) {
                    outputKind = output
                    found.add(EngineEvent.OutputChanged(output))
                }
                found
            }
            changes.forEach { report(it) }
            if (changes.any { it is EngineEvent.InputChanged }) preferChannelsAgain()
            microphoneModeChanged()
        }

        // The count was held to what the former route had.
        private fun preferChannelsAgain() {
            if (!managesAudioSession) return
            attachments.exclusive {
                if (lock.exclusive { hold != null }) platform.preferInputChannels(request.format.channelCount)
            }
        }

        private fun microphoneModeChanged() {
            val mode: SystemMicrophoneMode? = platform.microphoneMode()
            report(
                lock.exclusive {
                    if (current !== this) return@exclusive null
                    val before: AppliedProcessing = applied ?: return@exclusive null
                    if (before.systemMicrophoneMode == mode) return@exclusive null
                    val now: AppliedProcessing = iosAppliedProcessing(
                        voiceProcessing = before.echoCancellation == Applied.ON,
                        gainControl = before.gainControl == Applied.ON,
                        microphoneMode = mode,
                    )
                    applied = now
                    EngineEvent.ProcessingChanged(now)
                },
            )
        }

        // Called with `lock` held; the caller reports what it returns.
        private fun died(): EngineEvent? {
            if (current !== this || dead) return null
            dead = true
            delivering = false
            return EngineEvent.Died(null)
        }

        /** Never called with `lock` held: the sink may run work that waits for another thread. */
        private fun report(event: EngineEvent?) {
            if (event == null || lock.exclusive { stopped }) return
            // One input, so every event is of track 0.
            sink.onEvent(generation, 0, event)
        }
    }
}
