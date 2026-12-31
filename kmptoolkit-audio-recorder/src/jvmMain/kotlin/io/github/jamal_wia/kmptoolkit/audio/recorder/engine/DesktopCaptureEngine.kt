@file:OptIn(ToolkitInternalApi::class, ExperimentalForInheritanceCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.RateConversion
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp.PerTrackRates
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.Applied
import io.github.jamal_wia.kmptoolkit.audio.recorder.AppliedProcessing
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceId
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.CaptureFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.audio.recorder.DeviceAudioScope
import io.github.jamal_wia.kmptoolkit.audio.recorder.EncodedOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.HeadsetKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.HeadsetSwitching
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputStart
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionAction
import io.github.jamal_wia.kmptoolkit.audio.recorder.mayFallBack
import io.github.jamal_wia.kmptoolkit.audio.recorder.openedInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.waitTimeout
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.Monitoring
import io.github.jamal_wia.kmptoolkit.audio.recorder.PauseBehavior
import io.github.jamal_wia.kmptoolkit.audio.recorder.PlaybackPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingFeature
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderOperation
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.StartRefusal
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.signalSupport
import io.github.jamal_wia.kmptoolkit.audio.recorder.SupportReport
import io.github.jamal_wia.kmptoolkit.audio.recorder.Toggle
import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.core.audio.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioError
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioException
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioHost
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopAudioRuntime
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureSink
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopCaptureStream
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDevice
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioSupport
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceAudioTarget
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopDeviceKind
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopPermission
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopSampleFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamFormat
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopStreamRequest
import io.github.jamal_wia.kmptoolkit.core.audio.DesktopVoiceFeature
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A microphone that has delivered nothing but exact zeros for this long is reported as silenced. */
internal const val SILENCE_HEURISTIC_SECONDS: Int = 2

/** A pause in the delivery longer than this is time the computer slept, not a slow thread. */
internal const val SUSPENSION_SECONDS: Int = 5

private const val NANOS_PER_SECOND: Long = 1_000_000_000

/** The two clocks a system suspend is told apart by. */
internal interface DesktopClocks {
    /** Wall time, which goes on while the computer sleeps. */
    fun wallMillis(): Long

    /** `System.nanoTime`: stands still during sleep on macOS and Linux, goes on on Windows. */
    fun monotonicNanos(): Long

    object System : DesktopClocks {
        override fun wallMillis(): Long = java.lang.System.currentTimeMillis()
        override fun monotonicNanos(): Long = java.lang.System.nanoTime()
    }
}

/**
 * The desktop input over a [DesktopAudioHost].
 *
 * What the engine offers is what the host answers. On the Java Sound host only microphone capture exists: processing,
 * device audio and a choice by kind are unsupported, and it tells no permission and no silencing, so a denied microphone shows as exact zeros: after
 * [SILENCE_HEURISTIC_SECONDS] of them from the start the engine reports [EngineEvent.Silenced], and takes it back when
 * sound arrives. A muted or idle virtual input looks the same, so this never ends a recording.
 *
 * A lost input is reopened on the system default under [DeviceLossPolicy.FOLLOW_SYSTEM], but only when the lost stream
 * had delivered sound, so that a broken device cannot be reopened for ever.
 *
 * [open] talks to the platform on [openContext]. `pause` with a released input, `stop` and `close` wait for the stream
 * thread to leave the platform, so they may block the caller for about one read period.
 */
/** Rates tried, in order, when the requested one is refused and the recorder may resample. */
private val FALLBACK_RATES: List<Int> = listOf(48_000, 44_100)

internal class DesktopCaptureEngine(
    private val host: DesktopAudioHost,
    private val encoders: EncoderPort,
    private val monitor: MonitorPort,
    private val openContext: CoroutineContext = Dispatchers.IO,
    /** Where a stream's processing read-back is watched; unconfined reports a change on the thread that made it. */
    private val watchContext: CoroutineContext = Dispatchers.Unconfined,
    private val applicationName: String? = null,
    private val clocks: DesktopClocks = DesktopClocks.System,
) : AudioInputEngine, PerTrackRates {

    private val session: MutableStateFlow<Session?> = MutableStateFlow(null)

    override val devices: StateFlow<List<AudioDeviceInfo>> = object : StateFlow<List<AudioDeviceInfo>> {
        override val value: List<AudioDeviceInfo> get() = host.devices.value.map { it.toInfo() }

        override val replayCache: List<List<AudioDeviceInfo>> get() = listOf(value)

        override suspend fun collect(collector: FlowCollector<List<AudioDeviceInfo>>): Nothing {
            host.devices.map { list -> list.map { it.toInfo() } }.distinctUntilChanged().collect(collector)
            awaitCancellation()
        }
    }

    override val trackRates: List<Int?>? get() = session.value?.rates()

    override fun permission(): PermissionState = when (host.permission()) {
        DesktopPermission.GRANTED -> PermissionState.GRANTED
        DesktopPermission.DENIED -> PermissionState.DENIED
        DesktopPermission.NOT_DETERMINED -> PermissionState.NOT_DETERMINED
        DesktopPermission.UNKNOWN -> PermissionState.UNKNOWN
    }

    override val silenceEndsRecording: Boolean get() = false

    private val javaSoundOnly: Boolean get() = host.runtime == DesktopAudioRuntime.JAVA_SOUND_ONLY

    override suspend fun support(request: RecordingRequest): SupportReport {
        val microphone: InputSelection? = request.openedInput
        val format: CaptureFormat = request.format
        val pcm = PcmFormat(format.sampleRate, format.channelCount, format.sampleFormat)
        return SupportReport(
            // Java Sound answers only by opening a line.
            format = Support.Unknown,
            sources = sourcesSupport(request),
            processing = processingSupport(microphone, request.asked()),
            codecs = request.outputs.files.filterIsInstance<EncodedOutput>()
                .associate { it.id to encoders.support(it.codec, pcm) },
            input = if (microphone == null) {
                Support.Supported
            } else {
                inputSupport(microphone, request.sources.microphoneStart)
            },
            monitoring = if (microphone == null) {
                no(UnsupportedCode.COMBINATION_NOT_OFFERED)
            } else {
                monitor.support(request.monitoring ?: Monitoring(), pcm)
            },
            pauseKeepInput = Support.Supported,
            silenceReporting = Support.Unknown,
            // The default line is the only signal there is, so it is the one that can be asked for.
            inputSignals = signalSupport(
                raw = no(UnsupportedCode.PLATFORM_CANNOT),
                speech = no(UnsupportedCode.PLATFORM_CANNOT),
                standard = if (microphone == null) no(UnsupportedCode.COMBINATION_NOT_OFFERED) else Support.Supported,
            ),
            captureTimestamps = if (javaSoundOnly) no(UnsupportedCode.UNSUPPORTED_RUNTIME) else Support.Unknown,
            playback = playbackSupport(request.playback),
        )
    }

    // A desktop recording leaves playback as it is: the default output, mixed with what other applications play.
    private fun playbackSupport(policy: PlaybackPolicy?): Support = if (
        policy == null || policy.builtInOutput == BuiltInOutput.LOUDSPEAKER && policy.otherApps == OtherAppsAudio.MIX
    ) {
        Support.Supported
    } else {
        no(UnsupportedCode.PLATFORM_CANNOT)
    }

    /** Where playback goes: the default output of the system, `null` where the host does not tell its kind. */
    private fun outputKind(devices: List<DesktopDevice>): AudioOutputKind? =
        when (devices.firstOrNull { it.isDefaultOutput }?.kind) {
            DesktopDeviceKind.BUILT_IN -> AudioOutputKind.LOUDSPEAKER
            DesktopDeviceKind.WIRED -> AudioOutputKind.WIRED
            DesktopDeviceKind.USB -> AudioOutputKind.USB
            DesktopDeviceKind.BLUETOOTH -> AudioOutputKind.BLUETOOTH
            DesktopDeviceKind.LINE_IN, DesktopDeviceKind.VIRTUAL -> AudioOutputKind.OTHER
            DesktopDeviceKind.UNKNOWN, null -> null
        }

    private fun sourcesSupport(request: RecordingRequest): Support {
        if (request.sources.microphoneInput != null && request.sources.layout == null) return Support.Supported
        // Platform sources (a projection, a broadcast) carry no scope and do not exist on a desktop.
        val scope: DeviceAudioScope = request.sources.deviceAudioScope
            ?: return no(if (javaSoundOnly) UnsupportedCode.UNSUPPORTED_RUNTIME else UnsupportedCode.PLATFORM_CANNOT)
        val answer: DesktopDeviceAudioSupport = host.deviceAudioSupport(target(scope))
        return when (answer.status) {
            DesktopDeviceAudioSupport.Status.SUPPORTED -> Support.Supported
            DesktopDeviceAudioSupport.Status.UNKNOWN -> Support.Unknown
            DesktopDeviceAudioSupport.Status.UNSUPPORTED_RUNTIME -> no(UnsupportedCode.UNSUPPORTED_RUNTIME)
            DesktopDeviceAudioSupport.Status.PLATFORM_CANNOT -> no(UnsupportedCode.PLATFORM_CANNOT)
            DesktopDeviceAudioSupport.Status.OS_VERSION_TOO_OLD ->
                Support.No(Unsupported(UnsupportedCode.OS_VERSION_TOO_OLD, answer.minimumOsVersion))
        }
    }

    private fun target(scope: DeviceAudioScope): DesktopDeviceAudioTarget = when (scope) {
        DeviceAudioScope.System -> DesktopDeviceAudioTarget.WholeSystem
        DeviceAudioScope.ThisApp -> DesktopDeviceAudioTarget.OwnProcess
        is DeviceAudioScope.Process -> DesktopDeviceAudioTarget.OtherProcess(scope.processId, scope.includeChildren)
        else -> error("unknown device audio scope $scope")
    }

    private fun processingSupport(
        microphone: InputSelection?,
        asked: List<ProcessingFeature>,
    ): Map<ProcessingFeature, Support> {
        val id: String? = (microphone as? InputSelection.Device)?.id?.value
        val offered: Set<DesktopVoiceFeature> =
            if (microphone == null) emptySet() else host.voiceFeatures(id)
        val together: Set<DesktopVoiceFeature> = asked.map { it.voice() }.filter { it in offered }.toSet()
        val combines: Boolean = together.isEmpty() || host.offersVoiceCombination(id, together)
        val missing: UnsupportedCode =
            if (javaSoundOnly) UnsupportedCode.UNSUPPORTED_RUNTIME else UnsupportedCode.PLATFORM_CANNOT
        return ProcessingFeature.entries.associateWith {
            when {
                it.voice() !in offered -> no(missing)
                !combines && it.voice() in together -> no(UnsupportedCode.COMBINATION_NOT_OFFERED)
                else -> Support.Supported
            }
        }
    }

    // Java Sound names devices but not their kind, so a choice by kind cannot be made there. A native host answers the
    // device list fresh, so a kind that is missing from it is missing.
    private fun inputSupport(selection: InputSelection, start: InputStart?): Support = when {
        selection == InputSelection.SystemDefault -> Support.Supported
        // The list is refreshed only while watched, so a missing id is not yet a "no"; opening tells.
        selection is InputSelection.Device -> when {
            start.mayFallBack || inputDevice(selection.id) != null -> Support.Supported
            else -> Support.Unknown
        }
        javaSoundOnly -> no(UnsupportedCode.UNSUPPORTED_RUNTIME)
        selection is InputSelection.ConnectedHeadset ->
            if (start !is InputStart.WaitOrFail || listed(selection)) {
                Support.Supported
            } else {
                no(UnsupportedCode.HARDWARE_ABSENT)
            }
        // Without a wired microphone this is the system's choice.
        selection == InputSelection.PreferWired && start !is InputStart.WaitOrFail -> Support.Supported
        ofKind(selection.wantedKinds()) != null -> Support.Supported
        else -> no(UnsupportedCode.HARDWARE_ABSENT)
    }

    /** Whether a headset of a listed kind is connected. */
    private fun listed(selection: InputSelection.ConnectedHeadset): Boolean =
        ofKind(selection.priority.map { it.toDesktop() }.toSet()) != null

    /** The input of one of [kinds], the default one when it is among them. */
    private fun ofKind(kinds: Set<DesktopDeviceKind>): DesktopDevice? = host.devices.value
        .filter { it.isInput && it.kind in kinds }
        .let { found -> found.firstOrNull { it.isDefaultInput } ?: found.firstOrNull() }

    private fun InputSelection.wantedKinds(): Set<DesktopDeviceKind> = when (this) {
        // A desktop routes output on its own, so the built-in microphone leaves a Bluetooth output as it is.
        InputSelection.BuiltIn, InputSelection.BuiltInWithBluetoothOutput -> setOf(DesktopDeviceKind.BUILT_IN)
        InputSelection.PreferWired -> setOf(DesktopDeviceKind.WIRED, DesktopDeviceKind.USB)
        is InputSelection.BluetoothHeadset -> setOf(DesktopDeviceKind.BLUETOOTH)
        else -> emptySet()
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
            openWaiting(opening, request)?.let { return EngineOpenResult.Refused(it) }
            session.value = opening
            opened = true
            return EngineOpenResult.Opened(
                opening.format(),
                opening.input(),
                opening.processing(),
                opening.watchOutput(),
            )
        } finally {
            if (!opened) opening.dispose()
        }
    }

    /**
     * Opens [opening]. A device that opens is ready, so there is something to wait for only where the wanted one is
     * connected and refuses: it is tried again at every change of the device list, then the start decides.
     */
    private suspend fun openWaiting(opening: Session, request: RecordingRequest): RecorderError? {
        val timeout: Duration? = request.sources.microphoneStart.waitTimeout
        var seen: List<DesktopDevice> = host.devices.value
        var error: RecorderError? = withContext(openContext) { opening.build(strict = timeout != null) }
        if (error != null && timeout != null && error.mayPass() && opening.wantedConnected()) {
            var ready = false
            withTimeoutOrNull(timeout) {
                host.devices.first { devices ->
                    val changed: Boolean = devices != seen
                    seen = devices
                    when {
                        !changed -> false
                        // It left: nothing to wait for any more.
                        !opening.wantedConnected() -> true
                        else -> {
                            val again: RecorderError? = withContext(openContext) { opening.build(strict = true) }
                            ready = again == null
                            ready || again?.mayPass() == false
                        }
                    }
                }
            }
            if (ready) return opening.missingHeadset()
        }
        if (error != null && timeout != null) error = withContext(openContext) { opening.build(strict = false) }
        return error ?: opening.missingHeadset()
    }

    /** Whether a later try may succeed: not a refused permission or format. */
    private fun RecorderError.mayPass(): Boolean = this is RecorderError.StartRefused ||
        this is RecorderError.InputUnavailable || this is RecorderError.EngineFailure

    private fun refusal(request: RecordingRequest): RecorderError? {
        val support: Map<ProcessingFeature, Support> =
            processingSupport(request.sources.microphoneInput, request.asked())
        for (feature: ProcessingFeature in request.asked()) {
            (support.getValue(feature) as? Support.No)?.let {
                return RecorderError.UnsupportedProcessing(feature, it.reason)
            }
        }
        (sourcesSupport(request) as? Support.No)?.let { return RecorderError.UnsupportedSource(it.reason) }
        val microphone: InputSelection = request.openedInput ?: return null
        return (inputSupport(microphone, request.sources.microphoneStart) as? Support.No)
            ?.let { RecorderError.InputUnavailable(it.reason) }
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
            val selection: InputSelection? = request.openedInput
            if (selection != null) add(Track(index = 0, selection = selection, scope = null))
            val scope: DeviceAudioScope? = request.sources.deviceAudioScope
            if (scope != null) add(Track(index = size, selection = null, scope = scope))
        }
        private val started: MutableStateFlow<Boolean> = MutableStateFlow(false)
        private val paused: MutableStateFlow<Boolean> = MutableStateFlow(false)
        private val disposed: MutableStateFlow<Boolean> = MutableStateFlow(false)

        // Set by stop(): nothing reaches the sink afterwards, whatever thread a late callback comes from.
        private val stopped: MutableStateFlow<Boolean> = MutableStateFlow(false)

        /** Wall time of the last suspension told: one sleep is told once, whatever the number of tracks. */
        private val suspensionToldAt: MutableStateFlow<Long> = MutableStateFlow(Long.MIN_VALUE)

        /** The recording is over after a suspension under [InterruptionPolicy.STOP]: nothing more is delivered. */
        private val over: MutableStateFlow<Boolean> = MutableStateFlow(false)

        /**
         * Orders the moves of a followed headset against the opening and starting of streams. A move stops a stream,
         * which waits for its callbacks, so nothing a callback can reach may wait for this lock: callbacks only submit,
         * and [stop], [pause] and [dispose] stay lock-free, safe by the compare-and-set of the stream.
         */
        private val switching: StateMachineLock = StateMachineLock()

        private val watchers: CoroutineScope = CoroutineScope(SupervisorJob() + watchContext)
        private val processingWatch: MutableStateFlow<Job?> = MutableStateFlow(null)

        // What was last told: by the open result, then by events.
        private val told: MutableStateFlow<AppliedProcessing?> = MutableStateFlow(null)

        /** Reports later changes of what [stream] reads back; many hosts only know it once the stream runs. */
        private fun watchProcessing(stream: DesktopCaptureStream) {
            val watching: Job = watchers.launch {
                stream.applied.collect { read ->
                    val now: AppliedProcessing = read.toProcessing()
                    val before: AppliedProcessing? = told.getAndUpdate { now }
                    if (before != null && before != now) emit(0, EngineEvent.ProcessingChanged(now))
                }
            }
            processingWatch.getAndUpdate { watching }?.cancel()
        }

        /** Where playback goes now; later changes are events. Java Sound tells no kinds, so nothing is watched there. */
        fun watchOutput(): AudioOutputKind? {
            if (javaSoundOnly) return null
            val last: MutableStateFlow<AudioOutputKind?> = MutableStateFlow(outputKind(host.devices.value))
            val opened: AudioOutputKind? = last.value
            watchers.launch {
                host.devices.collect { devices ->
                    val now: AudioOutputKind = outputKind(devices) ?: return@collect
                    if (last.getAndUpdate { now } != now) emit(0, EngineEvent.OutputChanged(now))
                }
            }
            return opened
        }

        /**
         * Opens every track; the reason of the first one that cannot be opened, or `null`. [strict] opens the wanted
         * input or nothing, with no other one in its place.
         */
        fun build(strict: Boolean = false): RecorderError? = switching.exclusive {
            tracks.forEach { it.release() }
            tracks.firstNotNullOfOrNull { it.open(RecorderOperation.PREPARE, strict) }
        }.also { if (it == null) watchHeadsets() }

        /**
         * Whether the device or headset the request names is connected, so that waiting for it makes sense; with the
         * system's choice and the built-in microphone there is nothing to wait for.
         */
        fun wantedConnected(): Boolean = when (val selection: InputSelection? = request.openedInput) {
            null, InputSelection.SystemDefault, InputSelection.BuiltIn, InputSelection.BuiltInWithBluetoothOutput -> false
            is InputSelection.Device -> inputDevice(selection.id) != null
            is InputSelection.ConnectedHeadset -> listed(selection)
            else -> ofKind(selection.wantedKinds()) != null
        }

        /** A wait that must not end without a headset, ended on another microphone. */
        fun missingHeadset(): RecorderError? {
            if (request.sources.microphoneStart !is InputStart.WaitOrFail) return null
            val selection: InputSelection.ConnectedHeadset =
                request.openedInput as? InputSelection.ConnectedHeadset ?: return null
            if (tracks.first().records(selection.priority)) return null
            return RecorderError.InputUnavailable(Unsupported(UnsupportedCode.HARDWARE_ABSENT))
        }

        // A native host keeps its list while it is collected; the collector runs where streams may be opened.
        private fun watchHeadsets() {
            if (request.openedInput !is InputSelection.ConnectedHeadset) return
            val microphone: Track = tracks.first()
            watchers.launch(openContext) { host.devices.collect { switching.submit { microphone.follow() } } }
        }

        fun rates(): List<Int?>? = if (tracks.size < 2) null else tracks.map { it.converted() }

        fun format(): ActualFormat = ActualFormat(
            requested = request.format,
            deviceSampleRate = tracks.first().hardwareRate(),
            deviceChannelCount = tracks.first().sourceChannels(),
            capturePrecision = tracks.first().sampleFormat.precision(),
            resampledFrom = tracks.first().converted(),
        )

        fun input(): ActualInput = tracks.first().input()

        /** What the microphone's stream reads back; a device-audio track is not processed. */
        fun processing(): AppliedProcessing = tracks.first().applied().toProcessing()
            .also { now -> told.compareAndSet(null, now) }

        private fun Map<DesktopVoiceFeature, Boolean>.toProcessing(): AppliedProcessing {
            fun of(feature: DesktopVoiceFeature): Applied = when (this[feature]) {
                true -> Applied.ON
                false -> Applied.OFF
                null -> Applied.UNKNOWN
            }
            return AppliedProcessing(
                noiseSuppression = of(DesktopVoiceFeature.NOISE_SUPPRESSION),
                echoCancellation = of(DesktopVoiceFeature.ECHO_CANCELLATION),
                gainControl = of(DesktopVoiceFeature.GAIN_CONTROL),
                voiceIsolation = of(DesktopVoiceFeature.VOICE_ISOLATION),
                systemMicrophoneMode = null,
            )
        }

        fun start(): EngineCallResult = switching.exclusive { startNow() }

        private fun startNow(): EngineCallResult {
            tracks.forEach { it.forgetDelivery() }
            paused.value = false
            started.value = true
            val failure: RecorderError? = startTracks(RecorderOperation.START)
            return if (failure == null) EngineCallResult.Success else EngineCallResult.Failure(failure)
        }

        fun pause(): EngineCallResult {
            paused.value = true
            if (request.pause == PauseBehavior.RELEASE_INPUT) tracks.forEach { it.release() }
            return EngineCallResult.Success
        }

        fun resume(): EngineCallResult {
            // Also after an interruption that paused nothing, such as a suspension: the streams that run are kept.
            // Looked at before the lock: such a resume may come from a stream callback.
            if (!paused.value) return EngineCallResult.Success
            return switching.exclusive { resumeNow() }
        }

        private fun resumeNow(): EngineCallResult {
            tracks.forEach { it.forgetDelivery() }
            // A kept input that was lost meanwhile is opened anew, like a released one.
            if (request.pause == PauseBehavior.KEEP_INPUT && tracks.all { it.isOpen }) {
                tracks.forEach { it.announceNextAudio() }
                paused.value = false
                return EngineCallResult.Success
            }
            tracks.forEach { it.release() }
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
            watchers.cancel()
            tracks.forEach { it.release() }
        }

        private fun emit(track: Int, event: EngineEvent) {
            if (!disposed.value && !stopped.value) sink.onEvent(spec.generation, track, event)
        }

        /**
         * Tells a suspension that began after [since] (wall time), unless another track already has. Under
         * [InterruptionPolicy.CONTINUE] the recording goes on and the time is the gap of the interruption.
         */
        private fun tellSuspension(since: Long, now: Long) {
            val told: Long = suspensionToldAt.getAndUpdate { if (since >= it) now else it }
            if (since < told) return
            val carriesOn: Boolean = request.interruptions.audioTaken != InterruptionAction.STOP
            // Set first: no other track delivers the sleep as silence into a recording that ends.
            if (!carriesOn) over.value = true
            emit(0, EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(wasSuspended = true)))
            if (carriesOn) emit(0, EngineEvent.InterruptionEnded(shouldResume = true))
        }

        /** When a track last delivered, on both clocks. */
        private inner class Delivery(val wallMillis: Long, val monotonicNanos: Long)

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

            /** The rate of the first stream that opened; every later one of this track has to deliver it too. */
            private val rate: MutableStateFlow<Int?> = MutableStateFlow(null)

            /** The rate the recorder has to convert from, or `null` when the streams run at the requested one. */
            fun converted(): Int? = rate.value?.takeIf { it != request.format.sampleRate }

            /** Set by a resume of a kept input: its next buffer is the first one again. */
            private val announce: MutableStateFlow<Boolean> = MutableStateFlow(false)

            fun announceNextAudio() {
                announce.value = true
            }

            private val delivery: MutableStateFlow<Delivery?> = MutableStateFlow(null)

            private val followed: InputSelection.ConnectedHeadset? = selection as? InputSelection.ConnectedHeadset

            /** Followed devices that would not open or died; forgotten when they leave or the input is taken again. */
            private val failed: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet())

            /** Where the audio before a switch ended, to measure the gap of it; only for a followed headset. */
            private val endNanos: MutableStateFlow<Long?> = MutableStateFlow(null)
            private val switched: MutableStateFlow<Boolean> = MutableStateFlow(false)

            /** The recorder was told the recorded device is lost: a resume takes another one where it is still gone. */
            private val lossTold: MutableStateFlow<Boolean> = MutableStateFlow(false)

            /** The headset that records, where the selection stays with it and it is still there. */
            private fun staying(priority: List<HeadsetKind>): String? {
                if (followed?.switching != HeadsetSwitching.STAY_WITH_CURRENT) return null
                val id: String = deviceId.value ?: return null
                val kinds: List<DesktopDeviceKind> = priority.map { it.toDesktop() }
                return id.takeIf {
                    id !in failed.value && host.devices.value.any { it.id == id && it.isInput && it.kind in kinds }
                }
            }

            /** The first device of the wanted kinds, else the built-in microphone, else `null` for the default. */
            private fun bestOf(priority: List<HeadsetKind>): String? {
                val usable: List<DesktopDevice> = host.devices.value.filter { it.isInput && it.id !in failed.value }
                val kinds: List<DesktopDeviceKind> = priority.map { it.toDesktop() } + DesktopDeviceKind.BUILT_IN
                return kinds.firstNotNullOfOrNull { kind ->
                    val found: List<DesktopDevice> = usable.filter { it.kind == kind }
                    found.firstOrNull { it.isDefaultInput } ?: found.firstOrNull()
                }?.id
            }

            /** Moves to the headset that now wins. A device that cannot be opened leaves the current one in place. */
            fun follow() {
                val priority: List<HeadsetKind> = followed?.priority ?: return
                if (stopped.value || disposed.value) return
                val current: DesktopCaptureStream = stream.value ?: return
                failed.update { it.intersect(host.devices.value.map { device -> device.id }.toSet()) }
                val recorded: String? = deviceId.value
                if (recorded != null && host.devices.value.none { it.id == recorded && it.isInput }) tellLoss()
                while (true) {
                    val best: String? = staying(priority) ?: bestOf(priority)
                    if (best == deviceId.value) return
                    if (switchTo(current, best) || stream.value !== current) return
                    failed.update { it + (best ?: return) }
                }
            }

            /** The device of a followed headset died: the next one that opens records on, else the input is dead. */
            private fun followAway(dead: DesktopCaptureStream, error: DesktopAudioException) {
                val priority: List<HeadsetKind> = followed?.priority ?: return
                if (stopped.value || disposed.value || stream.value !== dead) return
                var lostDevice: String? = deviceId.value
                tellLoss()
                failed.update { set -> lostDevice?.let { set + it } ?: set }
                while (true) {
                    val best: String? = bestOf(priority)
                    // The default is worth one try after a named device died, and none after itself.
                    if (best == null && lostDevice == null) break
                    if (switchTo(dead, best)) return
                    if (stream.value !== dead) return
                    if (best == null) break
                    failed.update { it + best }
                }
                nothingToRecordFrom(dead, error)
            }

            /**
             * No other device opens in the place of [dead]. Under a pausing rule whether the recording can wait for
             * the app is the recorder's to say; under any other the input is dead.
             */
            private fun nothingToRecordFrom(dead: DesktopCaptureStream, error: DesktopAudioException) {
                // A resume opened another one meanwhile: that one records.
                val now: DesktopCaptureStream? = stream.value
                if (now != null && now !== dead) return
                if (request.interruptions.inputLost == InterruptionAction.PAUSE && scope == null) {
                    if (stream.compareAndSet(dead, null)) dead.close()
                    emit(index, EngineEvent.InputGone(error.platformCode?.toInt()))
                } else {
                    emit(index, EngineEvent.Died(error.platformCode?.toInt()))
                }
            }

            private fun tellLoss() {
                if (request.interruptions.inputLost == InterruptionAction.CONTINUE) return
                lossTold.value = true
                emit(index, EngineEvent.DeviceLost)
            }

            /** Frames the host said it lost by restarting, since the last delivery. */
            private val restartFrames: MutableStateFlow<Long> = MutableStateFlow(0)

            fun forgetDelivery() {
                delivery.value = null
                restartFrames.value = 0
            }

            /**
             * The frames of this block missing to a system suspend, 0 when there was none. A microphone delivers all
             * the time, so what the wall clock moved beyond the block is missing; a source that may be silent (device
             * audio) is judged by how far the wall clock ran ahead of the monotonic one instead, which is what a
             * sleep does on macOS and Linux.
             */
            private fun suspended(frames: Int): Long {
                val now = Delivery(clocks.wallMillis(), clocks.monotonicNanos())
                val before: Delivery = delivery.getAndUpdate { now } ?: return 0
                val restarted: Long = restartFrames.getAndUpdate { 0 }
                val hertz: Int = rate.value ?: request.format.sampleRate
                val wall: Long = (now.wallMillis - before.wallMillis) * (NANOS_PER_SECOND / 1_000)
                val missing: Long = wall - if (scope == null) {
                    frames * NANOS_PER_SECOND / hertz
                } else {
                    now.monotonicNanos - before.monotonicNanos
                }
                if (missing <= SUSPENSION_SECONDS * NANOS_PER_SECOND) return 0
                tellSuspension(before.wallMillis, now.wallMillis)
                // A recording that pauses for the sleep loses nothing to it: it was paused.
                if (request.interruptions.audioTaken == InterruptionAction.PAUSE) return 0
                return maxOf(0, missing / (NANOS_PER_SECOND / 1_000) * hertz / 1_000 - restarted)
            }

            // The silence heuristic. Touched by one stream thread at a time; thread start and join order them.
            private var heard: Boolean = false
            private var zeroFrames: Long = 0
            private var silenced: Boolean = false

            fun input(): ActualInput = if (selection == null) {
                ActualInput(null, InputKind.DEVICE_AUDIO, null)
            } else {
                // The system may connect the default choice elsewhere (a device it remembered for the application).
                val id: String? = deviceId.value ?: stream.value?.connectedDeviceId
                val chosen: DesktopDevice? = if (id == null) {
                    host.devices.value.firstOrNull { it.isDefaultInput }
                } else {
                    inputDevice(AudioDeviceId(id))
                }
                val kind: InputKind = chosen?.kind?.toInputKind() ?: InputKind.OTHER
                ActualInput(chosen?.toInfo(), kind, null, ActualSignal.STANDARD)
            }

            fun applied(): Map<DesktopVoiceFeature, Boolean> = stream.value?.applied?.value.orEmpty()

            /** Turns a choice by kind into a device, once per open of the recording. */
            private fun choose(): RecorderError? {
                val chosen: InputSelection = selection ?: return null
                if (chosen is InputSelection.Device) deviceId.value = chosen.id.value
                if (chosen == InputSelection.SystemDefault || chosen is InputSelection.Device) return null
                if (chosen is InputSelection.ConnectedHeadset) {
                    failed.value = emptySet()
                    deviceId.value = staying(chosen.priority) ?: bestOf(chosen.priority)
                    return null
                }
                val device: DesktopDevice? = ofKind(chosen.wantedKinds())
                if (device == null && (chosen != InputSelection.PreferWired ||
                        request.sources.microphoneStart is InputStart.WaitOrFail)
                ) {
                    return RecorderError.InputUnavailable(Unsupported(UnsupportedCode.HARDWARE_ABSENT))
                }
                deviceId.value = device?.id
                return null
            }

            /** Whether this track records a headset of one of [priority]'s kinds. */
            fun records(priority: List<HeadsetKind>): Boolean =
                deviceId.value?.let { listed(it, priority) } ?: false

            private fun listed(id: String, priority: List<HeadsetKind>): Boolean {
                val kinds: List<DesktopDeviceKind> = priority.map { it.toDesktop() }
                return host.devices.value.any { it.id == id && it.isInput && it.kind in kinds }
            }

            fun open(operation: RecorderOperation, strict: Boolean = false): RecorderError? {
                // A followed headset is chosen again after a pause: it may have changed while nothing was open.
                if (operation == RecorderOperation.PREPARE || followed != null) choose()?.let { return it }
                // A followed headset that is waited for is not satisfied with the built-in microphone.
                if (strict && followed != null && !records(followed.priority)) {
                    return RecorderError.InputUnavailable(Unsupported(UnsupportedCode.HARDWARE_ABSENT))
                }
                var error: RecorderError = openChosen(operation) ?: return null
                // The other listed headsets come before the default.
                while (followed != null) {
                    val refused: String = deviceId.value ?: break
                    failed.update { it + refused }
                    val next: String = bestOf(followed.priority)?.takeIf { listed(it, followed.priority) } ?: break
                    deviceId.value = next
                    error = openChosen(operation) ?: return null
                }
                // A headset that will not open must not fail the recording: the default records instead, as it does
                // for a chosen device that may be replaced.
                val replaceable: Boolean = followed != null ||
                    selection is InputSelection.Device &&
                    (request.sources.microphoneStart.mayFallBack || lossTold.value)
                if (strict || !replaceable || deviceId.value == null) return error
                deviceId.value = null
                return openChosen(operation)
            }

            private fun openChosen(operation: RecorderOperation): RecorderError? = try {
                val reader = Reader()
                val opened: DesktopCaptureStream = openAtSomeRate(reader)
                reader.stream = opened
                val delivered: Int = opened.format.sampleRate
                if (!acceptable(delivered)) {
                    opened.close()
                    formatRefusal()
                } else {
                    rate.value = delivered
                    sampleFormat = opened.format.sampleFormat
                    reader.sampleFormat = sampleFormat
                    reader.channels = opened.format.channelCount
                    stream.value = opened
                    // The microphone's stream only: device audio is not processed.
                    if (index == 0 && scope == null) watchProcessing(opened)
                    null
                }
            } catch (error: DesktopAudioException) {
                errorOf(error, operation)
            }

            private val mayResample: Boolean
                get() = request.format.rateConversion == RateConversion.ALLOW_LIBRARY_RESAMPLER

            /** A rate other than the requested one is converted by the recorder; it is chosen once per track. */
            private fun acceptable(delivered: Int): Boolean {
                val chosen: Int? = rate.value
                return if (chosen != null) {
                    delivered == chosen
                } else {
                    delivered == request.format.sampleRate || mayResample
                }
            }

            /**
             * Asks for the rate of the recording, and where a first open is refused and the recorder may resample, for
             * the rates the device is likely to run at.
             */
            private fun openAtSomeRate(reader: Reader): DesktopCaptureStream {
                val first: Int = rate.value ?: request.format.sampleRate
                try {
                    return openAtSomeLayout(reader, first)
                } catch (refused: DesktopAudioException) {
                    if (refused.error != DesktopAudioError.UNSUPPORTED_FORMAT || rate.value != null || !mayResample) {
                        throw refused
                    }
                    for (other in FALLBACK_RATES - first) {
                        try {
                            return openAtSomeLayout(reader, other)
                        } catch (again: DesktopAudioException) {
                            if (again.error != DesktopAudioError.UNSUPPORTED_FORMAT) throw again
                        }
                    }
                    throw refused
                }
            }

            /** The requested channel count, then mono and stereo: the recorder converts what a line delivers. */
            private fun openAtSomeLayout(reader: Reader, sampleRate: Int): DesktopCaptureStream {
                var refused: DesktopAudioException? = null
                for (channels in listOf(request.format.channelCount, 1, 2).distinct()) {
                    try {
                        return openStream(reader, sampleRate, channels)
                    } catch (error: DesktopAudioException) {
                        if (error.error != DesktopAudioError.UNSUPPORTED_FORMAT) throw error
                        if (refused == null) refused = error
                    }
                }
                throw checkNotNull(refused)
            }

            private fun openStream(
                sink: DesktopCaptureSink,
                sampleRate: Int,
                channelCount: Int,
            ): DesktopCaptureStream {
                val format: CaptureFormat = request.format
                val wanted = DesktopStreamRequest(
                    DesktopStreamFormat(sampleRate, channelCount, DesktopSampleFormat.FLOAT32),
                    deviceId = if (scope == null) deviceId.value else null,
                    voice = if (scope == null) request.asked().map { it.voice() }.toSet() else emptySet(),
                    applicationName = applicationName,
                )
                return if (scope == null) {
                    host.openCapture(wanted, sink)
                } else {
                    host.openDeviceAudio(target(scope), wanted, sink)
                }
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

            fun hardwareRate(): Int? = stream.value?.deviceSampleRate

            /** What the hardware has where the host tells, otherwise a count the recorder converts from. */
            fun sourceChannels(): Int? = stream.value?.let { open ->
                open.deviceChannelCount
                    ?: open.format.channelCount.takeIf { it != request.format.channelCount }
            }

            val isOpen: Boolean get() = stream.value != null

            fun release() {
                stream.getAndUpdate { null }?.close()
            }

            private fun formatRefusal(): RecorderError = RecorderError.UnsupportedFormat(
                request.format,
                Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED),
            )

            // Where the host could not say in advance whether the system has the capture, a refusal as unsupported is the
            // system's version, and the host named the one that would do.
            private fun missing(): Unsupported {
                val answer: DesktopDeviceAudioSupport? = scope?.let { host.deviceAudioSupport(target(it)) }
                val version: String? = answer?.minimumOsVersion
                return if (answer?.status == DesktopDeviceAudioSupport.Status.UNKNOWN && version != null) {
                    Unsupported(UnsupportedCode.OS_VERSION_TOO_OLD, version)
                } else {
                    Unsupported(UnsupportedCode.UNSUPPORTED_RUNTIME)
                }
            }

            private fun errorOf(error: DesktopAudioException, operation: RecorderOperation): RecorderError =
                when (error.error) {
                    DesktopAudioError.UNSUPPORTED_RUNTIME ->
                        RecorderError.UnsupportedSource(missing())
                    DesktopAudioError.DEVICE_NOT_FOUND ->
                        RecorderError.InputUnavailable(Unsupported(UnsupportedCode.HARDWARE_ABSENT))
                    DesktopAudioError.UNSUPPORTED_FORMAT -> formatRefusal()
                    DesktopAudioError.BUSY -> RecorderError.StartRefused(StartRefusal.BUSY)
                    DesktopAudioError.PERMISSION_DENIED -> RecorderError.PermissionDenied
                    DesktopAudioError.DEVICE_LOST -> RecorderError.InputUnavailable(reason = null)
                    DesktopAudioError.FAILED -> RecorderError.EngineFailure(operation, error)
                    DesktopAudioError.PLATFORM_CANNOT ->
                        RecorderError.UnsupportedSource(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
                }

            /** Runs on the thread of the stream that died. */
            private fun lost(reader: Reader, error: DesktopAudioException) {
                val dead: DesktopCaptureStream = reader.stream ?: return
                if (stopped.value || disposed.value || stream.value !== dead) return
                val gone: Boolean = error.error == DesktopAudioError.DEVICE_LOST
                val onLoss: InterruptionAction = request.interruptions.inputLost
                if (gone && followed != null) {
                    switching.submit { followAway(dead, error) }
                } else if (gone && onLoss == InterruptionAction.STOP) {
                    tellLoss()
                } else {
                    // Told before the input that replaces it.
                    if (gone && scope == null) tellLoss()
                    if (!gone || scope != null || !reader.delivered) {
                        emit(index, EngineEvent.Died(error.platformCode?.toInt()))
                    } else if (!followDefault(dead)) {
                        nothingToRecordFrom(dead, error)
                    }
                }
            }

            private fun followDefault(dead: DesktopCaptureStream): Boolean = switchTo(dead, null)

            /** Replaces [old] with a stream on [id] at the same rate; false when that cannot be opened or started. */
            private fun switchTo(old: DesktopCaptureStream, id: String?): Boolean {
                val before: String? = deviceId.value
                deviceId.value = id
                val reader = Reader()
                val fresh: DesktopCaptureStream = try {
                    openAtSomeLayout(reader, rate.value ?: request.format.sampleRate)
                } catch (_: DesktopAudioException) {
                    deviceId.value = before
                    return false
                }
                reader.stream = fresh
                reader.sampleFormat = fresh.format.sampleFormat
                reader.channels = fresh.format.channelCount
                val format: DesktopStreamFormat = fresh.format
                if (format.sampleRate != (rate.value ?: request.format.sampleRate)) {
                    fresh.close()
                    deviceId.value = before
                    return false
                }
                // A pause or a release took the old one meanwhile: whoever did it opens its own.
                if (!stream.compareAndSet(old, fresh)) {
                    fresh.close()
                    return stream.value !== old
                }
                // Ended before the new one starts: a track is delivered by one thread at a time.
                if (followed != null) {
                    old.stop()
                    switched.value = true
                }
                old.close()
                if (index == 0) watchProcessing(fresh)
                emit(index, EngineEvent.InputChanged(input()))
                emit(index, EngineEvent.Restarted(gapFrames = 0))
                if (started.value) {
                    try {
                        fresh.start()
                    } catch (error: DesktopAudioException) {
                        if (followed == null) {
                            // Left in place, a resume would take the unstarted stream for a running one.
                            if (stream.compareAndSet(fresh, null)) fresh.close()
                            deviceId.value = before
                            return false
                        }
                        // The old stream is gone: treated as a death of the new one, or nothing would record.
                        followAway(fresh, error)
                        return true
                    }
                    // stop() may have run between the check and the start.
                    if (stopped.value) fresh.stop()
                }
                return true
            }

            /** The frames missing before the first block after a switch, where the capture times tell. */
            private fun switchGap(frames: Int, captureTimeNanos: Long?): Long {
                if (followed == null || frames <= 0) return 0
                val hertz: Int = rate.value ?: request.format.sampleRate
                val previous: Long? = endNanos.value
                endNanos.value = captureTimeNanos?.plus(frames * NANOS_PER_SECOND / hertz)
                if (!switched.compareAndSet(expect = true, update = false)) return 0
                if (previous == null || captureTimeNanos == null) return 0
                val gap: Long = (captureTimeNanos - previous) * hertz / NANOS_PER_SECOND
                // Jitter below one block is not lost audio.
                return if (gap >= frames) gap else 0
            }

            private inner class Reader : DesktopCaptureSink {
                /** Set before the stream is started, read by its thread. */
                var stream: DesktopCaptureStream? = null

                /** Set before the stream is started: a replacement may deliver another one. */
                var sampleFormat: DesktopSampleFormat = DesktopSampleFormat.INT16

                var delivered: Boolean = false
                    private set

                /** Set before the stream is started, like [sampleFormat]. */
                var channels: Int = 1

                override fun onAudio(buffer: FloatArray, frames: Int, captureTimeNanos: Long?, platformGapFrames: Long) {
                    if (stopped.value || disposed.value || over.value) return
                    // A kept input is read on; the audio is dropped.
                    if (paused.value) {
                        endNanos.value = null
                        forgetDelivery()
                        return
                    }
                    if (frames <= 0 && platformGapFrames <= 0) return
                    val asleep: Long = suspended(frames)
                    val switchLoss: Long = switchGap(frames, captureTimeNanos)
                    if (over.value) return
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
                        precision = sampleFormat.precision(),
                        captureTimeNanos = captureTimeNanos,
                        platformGapFrames = maxOf(platformGapFrames, asleep, switchLoss),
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
                    val limit: Long = (rate.value ?: request.format.sampleRate).toLong() * SILENCE_HEURISTIC_SECONDS
                    if (!silenced && zeroFrames >= limit) {
                        silenced = true
                        emit(index, EngineEvent.Silenced(true))
                    }
                }

                override fun onError(error: DesktopAudioException) = lost(this, error)

                override fun onRouteChanged(device: DesktopDevice) {
                    if (current()) {
                        emit(index, EngineEvent.InputChanged(
                            ActualInput(device.toInfo(), device.kind.toInputKind(), null, ActualSignal.STANDARD),
                        ))
                    }
                }

                override fun onRestarted(gapFrames: Long) {
                    if (!current()) return
                    restartFrames.update { it + gapFrames }
                    emit(index, EngineEvent.Restarted(gapFrames))
                }

                private fun current(): Boolean = this@Track.stream.value === stream
            }
        }
    }

    private fun HeadsetKind.toDesktop(): DesktopDeviceKind = when (this) {
        HeadsetKind.WIRED -> DesktopDeviceKind.WIRED
        HeadsetKind.USB -> DesktopDeviceKind.USB
        HeadsetKind.BLUETOOTH -> DesktopDeviceKind.BLUETOOTH
    }

    private companion object {
        fun no(code: UnsupportedCode): Support = Support.No(Unsupported(code))
    }
}

internal fun DesktopDevice.toInfo(): AudioDeviceInfo = AudioDeviceInfo(
    id = AudioDeviceId(id),
    kind = kind.toInputKind(),
    name = name,
    isInput = isInput,
    isOutput = isOutput,
    sampleRates = sampleRates,
    maxChannelCount = maxChannelCount,
)

private fun DesktopSampleFormat.precision(): CapturePrecision = when (this) {
    DesktopSampleFormat.INT16 -> CapturePrecision.INT16
    DesktopSampleFormat.INT24 -> CapturePrecision.INT24
    DesktopSampleFormat.INT32 -> CapturePrecision.INT32
    DesktopSampleFormat.FLOAT32 -> CapturePrecision.FLOAT32
}

private fun DesktopDeviceKind.toInputKind(): InputKind = when (this) {
    DesktopDeviceKind.BUILT_IN -> InputKind.BUILT_IN
    DesktopDeviceKind.WIRED -> InputKind.WIRED_HEADSET
    DesktopDeviceKind.USB -> InputKind.USB
    DesktopDeviceKind.BLUETOOTH -> InputKind.BLUETOOTH_SCO
    DesktopDeviceKind.LINE_IN -> InputKind.LINE_IN
    DesktopDeviceKind.VIRTUAL, DesktopDeviceKind.UNKNOWN -> InputKind.OTHER
}

/** The features the request switches on. */
private fun RecordingRequest.asked(): List<ProcessingFeature> = with(processing) {
    listOf(
        ProcessingFeature.NOISE_SUPPRESSION to noiseSuppression,
        ProcessingFeature.ECHO_CANCELLATION to echoCancellation,
        ProcessingFeature.GAIN_CONTROL to gainControl,
        ProcessingFeature.VOICE_ISOLATION to voiceIsolation,
    ).filter { it.second == Toggle.ON }.map { it.first }
}

private fun ProcessingFeature.voice(): DesktopVoiceFeature = when (this) {
    ProcessingFeature.NOISE_SUPPRESSION -> DesktopVoiceFeature.NOISE_SUPPRESSION
    ProcessingFeature.ECHO_CANCELLATION -> DesktopVoiceFeature.ECHO_CANCELLATION
    ProcessingFeature.GAIN_CONTROL -> DesktopVoiceFeature.GAIN_CONTROL
    ProcessingFeature.VOICE_ISOLATION -> DesktopVoiceFeature.VOICE_ISOLATION
}
