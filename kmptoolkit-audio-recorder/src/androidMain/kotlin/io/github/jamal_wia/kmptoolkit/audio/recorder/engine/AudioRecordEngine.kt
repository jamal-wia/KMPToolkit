@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.media.MediaRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.RateConversion
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp.PerTrackRates
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.inputSignalRefusal
import io.github.jamal_wia.kmptoolkit.audio.recorder.signalSupport
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceId
import io.github.jamal_wia.kmptoolkit.audio.recorder.PlaybackPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.playbackOrDefault
import io.github.jamal_wia.kmptoolkit.audio.recorder.AppliedProcessing
import io.github.jamal_wia.kmptoolkit.audio.recorder.Applied
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.CaptureFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputKind
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputId
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSelection
import io.github.jamal_wia.kmptoolkit.audio.recorder.openedInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.PauseBehavior
import io.github.jamal_wia.kmptoolkit.audio.recorder.ProcessingFeature
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderOperation
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.StartRefusal
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.SupportReport
import io.github.jamal_wia.kmptoolkit.audio.recorder.Toggle
import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.core.audio.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.core.audio.RouteBluetooth
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate

private const val READ_DURATION_DIVISOR: Int = 100 // a read of 10 ms

/** How many reads lie between two looks for a phone call below API 29: half a second. */
private const val CALL_CHECK_READS: Int = 50

/** What a record without a microphone has: no processing at all. */
private val NO_PROCESSING: AppliedProcessing =
    AppliedProcessing(Applied.OFF, Applied.OFF, Applied.OFF, Applied.OFF, systemMicrophoneMode = null)

/** Rates tried, in order, when the requested one is refused and the recorder may resample. */
private val FALLBACK_RATES: List<Int> = listOf(48_000, 44_100)

/**
 * Android capture over `AudioRecord`: one record per source, each read by a loop of its own. It reports what the platform
 * does and decides no policy.
 *
 * When the requested rate is refused and [RateConversion.ALLOW_LIBRARY_RESAMPLER] is set, audio is delivered at the rate
 * the platform opened and `ActualFormat.resampledFrom` names it; resampling is the recorder's job.
 */
internal class AudioRecordEngine(
    private val records: RecordFactory,
    private val loops: ReaderLoops,
    private val processing: CaptureProcessing,
    private val routing: CaptureRouting,
    private val deviceAudio: DeviceTrackSource,
    catalog: () -> List<AudioDeviceInfo>,
    observeDevices: (onChange: () -> Unit) -> AutoCloseable,
    private val encoderSupport: (RecordingRequest) -> Map<OutputId, Support> =
        { emptyMap() },
    private val monitoringSupport: (RecordingRequest) -> Support = { Support.Unknown },
    private val communicationMode: () -> AutoCloseable = { AutoCloseable {} },
    private val playback: PlaybackPort = NoPlaybackPort,
    private val attributionTag: String? = null,
) : AudioInputEngine, PerTrackRates {

    private val session: MutableStateFlow<Session?> = MutableStateFlow(null)

    override val trackRates: List<Int?>? get() = session.value?.rates()

    override val devices: StateFlow<List<AudioDeviceInfo>> = DeviceListFlow(catalog, observeDevices)

    override fun permission(): PermissionState =
        if (records.hasRecordPermission()) PermissionState.GRANTED else PermissionState.DENIED

    override suspend fun support(request: RecordingRequest): SupportReport {
        val microphone: InputSelection? = request.openedInput
        val format: CaptureFormat = request.format
        val opens: Boolean = channelCounts(format).any { channels ->
            rates(format).any { rate ->
                ladder(format.sampleFormat).any { records.supports(rate, channels, it) }
            }
        }
        val needsDevice: Boolean = microphone == null || request.sources.layout != null
        return SupportReport(
            format = if (opens) Support.Supported else no(UnsupportedCode.COMBINATION_NOT_OFFERED),
            sources = if (needsDevice) deviceAudio.support(request.sources) else Support.Supported,
            processing = ProcessingFeature.entries.associateWith {
                if (microphone == null) {
                    no(UnsupportedCode.COMBINATION_NOT_OFFERED)
                } else {
                    processing.support(it, request.inputSignal)
                }
            },
            codecs = encoderSupport(request),
            input = if (microphone == null) {
                Support.Supported
            } else {
                routing.support(microphone, request.sources.microphoneStart)
            },
            // Without a microphone the monitor would play device audio back into what is being captured.
            monitoring = if (microphone == null) {
                no(UnsupportedCode.COMBINATION_NOT_OFFERED)
            } else {
                monitoringSupport(request)
            },
            pauseKeepInput = Support.Supported,
            silenceReporting = if (records.sdk >= 29) Support.Supported else Support.Unknown,
            // Some audio HALs have no capture position; only a running record shows it.
            captureTimestamps = Support.Unknown,
            playback = playbackSupport(request),
            privacySensitive = when {
                records.sdk < 30 -> Support.No(Unsupported(UnsupportedCode.OS_VERSION_TOO_OLD, "30"))
                // Playback capture has no such setting.
                microphone == null -> no(UnsupportedCode.COMBINATION_NOT_OFFERED)
                else -> Support.Supported
            },
            // The signal of a platform source is not the app's to choose.
            inputSignals = if (microphone == null) {
                signalSupport(
                    raw = no(UnsupportedCode.COMBINATION_NOT_OFFERED),
                    speech = no(UnsupportedCode.COMBINATION_NOT_OFFERED),
                    standard = no(UnsupportedCode.COMBINATION_NOT_OFFERED),
                )
            } else {
                signalSupport(
                    raw = processing.signalSupport(InputSignal.RAW),
                    speech = processing.signalSupport(InputSignal.SPEECH),
                    standard = processing.signalSupport(InputSignal.STANDARD),
                )
            },
        )
    }

    /** Whether the record of [request] holds the communication mode, the only one in which playback can be routed. */
    private fun communicates(request: RecordingRequest): Boolean = request.sources.microphoneInput != null &&
        processing.source(request.processing, request.inputSignal) == MediaRecorder.AudioSource.VOICE_COMMUNICATION

    private fun capturesDevice(request: RecordingRequest): Boolean =
        request.sources.microphoneInput == null || request.sources.layout != null

    private fun playbackSupport(request: RecordingRequest): Support {
        val policy: PlaybackPolicy = request.playback ?: return Support.Supported
        // Stopping or ducking other apps would silence the very audio a device recording is after.
        if (capturesDevice(request) && policy.otherApps != OtherAppsAudio.MIX) return no(UnsupportedCode.COMBINATION_NOT_OFFERED)
        // Media playback comes out of the loudspeaker by itself; the earpiece exists only for a call.
        if (policy.builtInOutput == BuiltInOutput.EARPIECE) {
            if (!communicates(request)) return no(UnsupportedCode.COMBINATION_NOT_OFFERED)
            if (!playback.hasEarpiece()) return no(UnsupportedCode.HARDWARE_ABSENT)
        }
        return Support.Supported
    }

    override suspend fun open(spec: EngineOpenSpec, sink: EngineSink): EngineOpenResult {
        close()
        if (!records.hasRecordPermission()) return EngineOpenResult.Refused(RecorderError.PermissionDenied)
        val request: RecordingRequest = spec.request
        refusal(request)?.let { return EngineOpenResult.Refused(it) }
        val opening = Session(spec, sink)
        var opened = false
        try {
            val input: ActualInput? = opening.build()
            session.value = opening
            opened = true
            return EngineOpenResult.Opened(
                opening.format(),
                input,
                opening.applied(),
                opening.watchOutput(),
                opening.mixedInstead(),
            )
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

    /** What cannot be met whatever the platform answers. */
    private fun refusal(request: RecordingRequest): RecorderError? {
        if (request.sources.microphoneInput != null) return processing.refusal(request.processing, request.inputSignal)
        // A platform source has no microphone signal to choose.
        if (request.inputSignal != InputSignal.AUTO) {
            return inputSignalRefusal(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
        }
        val asked: ProcessingFeature? = with(request.processing) {
            listOf(
                ProcessingFeature.NOISE_SUPPRESSION to noiseSuppression,
                ProcessingFeature.ECHO_CANCELLATION to echoCancellation,
                ProcessingFeature.GAIN_CONTROL to gainControl,
                ProcessingFeature.VOICE_ISOLATION to voiceIsolation,
            ).firstOrNull { it.second == Toggle.ON }?.first
        }
        return when {
            asked != null -> RecorderError.UnsupportedProcessing(
                asked,
                Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED),
            )
            request.monitoring != null ->
                RecorderError.UnsupportedSource(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
            else -> null
        }
    }

    private fun rates(format: CaptureFormat): List<Int> = when (format.rateConversion) {
        RateConversion.PLATFORM_ONLY -> listOf(format.sampleRate)
        RateConversion.ALLOW_LIBRARY_RESAMPLER -> (listOf(format.sampleRate) + FALLBACK_RATES).distinct()
    }

    /** The requested channel count, then mono and stereo: the recorder converts what a record delivers. */
    private fun channelCounts(format: CaptureFormat): List<Int> = listOf(format.channelCount, 1, 2).distinct()

    /**
     * Float first; a high-precision request prefers 32 and 24 bit over 16 bit when float is refused. The
     * communication source starts with 16 bit whatever is asked: platform pre-processing is built around it, and a
     * float record may not get the effects at all.
     */
    private fun ladder(requested: SampleFormat, source: Int? = null): List<PcmEncoding> {
        var encodings: List<PcmEncoding> = when (requested) {
            SampleFormat.INT16 -> listOf(PcmEncoding.FLOAT32, PcmEncoding.INT16)
            SampleFormat.INT24, SampleFormat.FLOAT32 ->
                listOf(PcmEncoding.FLOAT32, PcmEncoding.INT32, PcmEncoding.INT24_PACKED, PcmEncoding.INT16)
        }
        if (source == MediaRecorder.AudioSource.VOICE_COMMUNICATION) {
            encodings = listOf(PcmEncoding.INT16) + (encodings - PcmEncoding.INT16)
        }
        return encodings.filter { records.sdk >= it.minimumSdk }
    }

    private fun no(code: UnsupportedCode): Support = Support.No(Unsupported(code))

    /**
     * The silencing monitor is best effort: where the platform refuses it, also with a [LinkageError] on an old or
     * patched device, the record cannot tell silencing, as below API 29, and recording goes on.
     */
    private inline fun <T> bestEffort(call: () -> T): T? = try {
        call()
    } catch (@Suppress("SwallowedException", "TooGenericExceptionCaught") refused: RuntimeException) {
        null
    } catch (@Suppress("SwallowedException") missing: LinkageError) {
        null
    }

    /** Everything of one open. Calls arrive from one caller at a time; platform callbacks only report. */
    private inner class Session(private val spec: EngineOpenSpec, private val sink: EngineSink) {
        private val request: RecordingRequest = spec.request
        private val tracks: MutableList<Track> = mutableListOf()
        private var route: MicrophoneRoute? = null
        private var mode: AutoCloseable? = null // the communication mode, while a communication record runs
        private var deviceTrack: DeviceTrack? = null
        private var deviceInput: ActualInput? = null // the input of a recording without a microphone

        /** The microphone input last reported, with its signal; written by the caller and platform callbacks. */
        private val microphoneInput: MutableStateFlow<ActualInput?> = MutableStateFlow(null)

        // The focus of the playback policy; only the caller touches it.
        private var focus: AutoCloseable? = null
        // The wish for a built-in output: it lives as long as the recording, also over a pause, so that a reply
        // played meanwhile in the call mode comes out of it too.
        private var builtIn: RouteWish? = null
        private val inCommunication: MutableStateFlow<Boolean> = MutableStateFlow(false)
        private val told: MutableStateFlow<AudioOutputKind?> = MutableStateFlow(null)
        // Orders the reports of the route, which the caller and two platform threads make.
        private val outputLock: StateMachineLock = StateMachineLock()
        private var watching: AutoCloseable? = null
        private val paused: MutableStateFlow<Boolean> = MutableStateFlow(false)

        /** The processing last told to the recorder; also updated from a platform callback. */
        private val processed: MutableStateFlow<AppliedProcessing?> = MutableStateFlow(null)
        /** Below API 29: a call was seen and not yet seen to end. */
        private val inCall: MutableStateFlow<Boolean> = MutableStateFlow(false)
        private val disposed: MutableStateFlow<Boolean> = MutableStateFlow(false)

        // Set by stop(): nothing reaches the sink afterwards, whatever thread a late callback comes from.
        private val stopped: MutableStateFlow<Boolean> = MutableStateFlow(false)

        /** Takes the focus the policy asks for; false when the system refuses it. */
        private fun holdFocus(): Boolean {
            val policy: PlaybackPolicy = request.playbackOrDefault
            if (policy.otherApps == OtherAppsAudio.MIX || focus != null) return true
            // A best-effort pause would silence the very audio a device recording is after.
            if (!policy.otherAppsRequired && capturesDevice(request)) return true
            focus = playback.holdFocus(policy.otherApps)
            return focus != null || !policy.otherAppsRequired
        }

        /** MIX when a best-effort focus was asked for and refused. */
        fun mixedInstead(): OtherAppsAudio? {
            val others: OtherAppsAudio = request.playbackOrDefault.otherApps
            return OtherAppsAudio.MIX.takeIf { others != OtherAppsAudio.MIX && focus == null }
        }

        private fun releaseFocus() {
            focus?.close()
            focus = null
        }

        /** Where playback goes now, and from now on every change as an event. */
        fun watchOutput(): AudioOutputKind? {
            val now: AudioOutputKind? = playback.output(inCommunication.value)
            told.value = now
            watching = playback.observeOutput { tellOutput() }
            return now
        }

        /** The look and the report are one step, or an older look could be reported after a newer one. */
        private fun tellOutput(): Unit = outputLock.exclusive {
            val now: AudioOutputKind = playback.output(inCommunication.value) ?: return@exclusive
            if (told.getAndUpdate { now } != now) emit(0, EngineEvent.OutputChanged(now))
        }

        /** Wishes the built-in output of the policy, unless the input is a Bluetooth headset, which carries both. */
        private fun wishBuiltIn() {
            if (request.openedInput is InputSelection.BluetoothHeadset) return
            val policy: PlaybackPolicy = request.playbackOrDefault
            // A followed headset is taken by the route alone, which also says when it holds one.
            val bluetooth: RouteBluetooth = if (request.openedInput is InputSelection.ConnectedHeadset) {
                RouteBluetooth.AVOID
            } else {
                RouteBluetooth.FOLLOW
            }
            builtIn = playback.wishBuiltIn(policy.builtInOutput, bluetooth)
        }

        private fun dropBuiltIn() {
            builtIn?.close()
            builtIn = null
        }

        suspend fun build(): ActualInput? {
            if (!holdFocus()) throw CaptureRefusedException(SESSION_REFUSED)
            wishBuiltIn()
            val selection: InputSelection? = request.openedInput
            var input: ActualInput? = null
            if (selection != null) {
                val opened: MicrophoneRoute = routing.open(
                    selection,
                    request.interruptions.inputLost,
                    builtIn,
                    request.sources.microphoneStart,
                    request.reportsEveryLoss,
                )
                route = opened
                val microphone = Track(index = 0, isMicrophone = true)
                tracks.add(microphone)
                microphone.create()
                input = opened.actualInput(microphone.record()).withSignal(microphone.signal)
                microphoneInput.value = input
            }
            // A platform source has no scope, so the shape of the sources decides.
            if (selection == null || request.sources.layout != null) {
                val index: Int = tracks.size
                deviceTrack = deviceAudio.open(request.sources) { emit(index, EngineEvent.Interrupted(PROJECTION)) }
                val device = Track(index = index, isMicrophone = false)
                tracks.add(device)
                device.create()
                if (input == null) {
                    input = ActualInput(null, InputKind.DEVICE_AUDIO, device.record().deviceSampleRate)
                    deviceInput = input
                }
            }
            return input
        }

        fun rates(): List<Int?>? =
            if (tracks.size < 2) null else tracks.map { track -> track.converted() }

        fun format(): ActualFormat {
            val first: Track = tracks.first()
            return ActualFormat(
                requested = request.format,
                deviceSampleRate = first.record().deviceSampleRate,
                // What the record was opened with: the source count of the library, as on the other platforms.
                deviceChannelCount = first.channels,
                capturePrecision = first.encoding.precision,
                resampledFrom = first.converted(),
            )
        }

        fun applied(): AppliedProcessing = (tracks.first().effects?.applied ?: NO_PROCESSING)
            .also { processed.value = it }

        /** The platform names the running effects only for a running record. */
        private fun refreshProcessing(attached: AttachedProcessing, record: AudioRecordPort) {
            val running: Set<ProcessingFeature> = bestEffort { record.activeEffects }.orEmpty()
            val before: AppliedProcessing = attached.applied
            fun read(feature: ProcessingFeature, value: Applied): Applied =
                if (feature in running) Applied.ON else value
            val applied = AppliedProcessing(
                noiseSuppression = read(ProcessingFeature.NOISE_SUPPRESSION, before.noiseSuppression),
                echoCancellation = read(ProcessingFeature.ECHO_CANCELLATION, before.echoCancellation),
                gainControl = read(ProcessingFeature.GAIN_CONTROL, before.gainControl),
                voiceIsolation = before.voiceIsolation,
                systemMicrophoneMode = before.systemMicrophoneMode,
            )
            if (processed.getAndUpdate { applied } != applied) emit(0, EngineEvent.ProcessingChanged(applied))
        }

        /**
         * A record of the communication source holds the communication mode itself: without it the mode would follow
         * whoever else holds it, as a player that pauses between replies, and each switch reopens the input under the
         * running recording. Echo cancellation needs that mode too.
         */
        private fun holdMode(): Boolean {
            if (mode != null || !communicates(request)) return true
            // Below API 29 asking for it during a phone call would take the mode away from the call.
            if (records.sdk < 29 && records.isInCall()) return true
            // The route of the wish is requested as the mode is taken.
            mode = communicationMode()
            inCommunication.value = true
            tellOutput()
            // Only a wish the app expressed is refused; the default is a best effort.
            val policy: PlaybackPolicy = request.playback ?: return true
            val essential: Boolean = policy.otherAppsRequired || policy.builtInOutput != BuiltInOutput.LOUDSPEAKER
            return !essential || builtIn?.refused != true
        }

        private fun releaseMode() {
            val held: AutoCloseable = mode ?: return
            inCommunication.value = false
            held.close()
            mode = null
            tellOutput()
        }

        /** Gives back what a start or resume took for the policy, after the records are halted. */
        private fun releasePlayback() {
            releaseMode()
            releaseFocus()
        }

        fun start(): EngineCallResult {
            paused.value = false
            if (!holdFocus() || !holdMode()) {
                releasePlayback()
                return EngineCallResult.Failure(SESSION_REFUSED)
            }
            val failure: RecorderError? = tracks.firstNotNullOfOrNull { it.start(RecorderOperation.START) }
            if (failure != null) {
                tracks.forEach { it.halt() }
                releaseMode()
                return EngineCallResult.Failure(failure)
            }
            refreshInput()
            return EngineCallResult.Success
        }

        fun pause(): EngineCallResult {
            paused.value = true
            route?.paused()
            if (request.pause == PauseBehavior.RELEASE_INPUT) {
                tracks.forEach { it.halt() }
                tracks.forEach { it.release() }
                releaseFocus()
            }
            releaseMode()
            return EngineCallResult.Success
        }

        fun resume(): EngineCallResult {
            // Also after an interruption that paused nothing: the records that run are kept.
            if (request.pause == PauseBehavior.KEEP_INPUT || !paused.value) {
                if (paused.value && !holdMode()) {
                    releaseMode()
                    return EngineCallResult.Failure(SESSION_REFUSED)
                }
                paused.value = false
                route?.unpaused()
                return EngineCallResult.Success
            }
            route?.resumed()
            if (!holdFocus() || !holdMode()) {
                route?.paused()
                releasePlayback()
                return EngineCallResult.Failure(SESSION_REFUSED)
            }
            try {
                tracks.forEach { it.create() }
            } catch (refused: CaptureRefusedException) {
                route?.paused()
                tracks.forEach { it.release() }
                releaseMode()
                return EngineCallResult.Failure(refused.error)
            }
            paused.value = false
            val failure: RecorderError? = tracks.firstNotNullOfOrNull { it.start(RecorderOperation.RESUME) }
            if (failure != null) {
                route?.paused()
                tracks.forEach { it.halt() }
                tracks.forEach { it.release() }
                releaseMode()
                paused.value = true
                return EngineCallResult.Failure(failure)
            }
            refreshInput()
            return EngineCallResult.Success
        }

        /** The platform names the device rate only once a record runs, so the input is described again. */
        private fun refreshInput() {
            val record: AudioRecordPort = tracks.first().record()
            val microphone: MicrophoneRoute? = route
            if (microphone != null) {
                microphone.refresh(record)
                tellSignal()
                return
            }
            val rate: Int = record.deviceSampleRate ?: return
            val input = ActualInput(null, InputKind.DEVICE_AUDIO, rate)
            if (input != deviceInput) {
                deviceInput = input
                emit(0, EngineEvent.InputChanged(input))
            }
        }

        /**
         * A record rebuilt after a pause may come up on another source (an automatic choice that fell back): the signal
         * is then told again, and the app never reads a stale one.
         */
        private fun tellSignal() {
            val now: ActualSignal = tracks.first().signal
            val before: ActualInput = microphoneInput.value ?: return
            if (before.signal == now) return
            val input: ActualInput = before.withSignal(now)
            if (microphoneInput.compareAndSet(before, input)) emit(0, EngineEvent.InputChanged(input))
        }

        fun stop() {
            stopped.value = true
            tracks.forEach { it.halt() }
            releasePlayback()
            dropBuiltIn()
            route?.stopped()
        }

        fun dispose() {
            if (!disposed.compareAndSet(expect = false, update = true)) return
            stop()
            dropBuiltIn()
            watching?.close()
            tracks.forEach { it.release() }
            route?.close()
            deviceTrack?.close()
        }

        private fun emit(track: Int, event: EngineEvent) {
            if (!disposed.value && !stopped.value) sink.onEvent(spec.generation, track, withSignal(event))
        }

        /** The routing knows the device and not the source: the microphone's input changes get the signal here. */
        private fun withSignal(event: EngineEvent): EngineEvent {
            if (event !is EngineEvent.InputChanged || route == null) return event
            val microphone: Track = tracks.firstOrNull() ?: return event
            val input: ActualInput = event.input.withSignal(microphone.signal)
            microphoneInput.value = input
            return EngineEvent.InputChanged(input)
        }

        /** One record with its reading loop. [create] and [release] repeat over a pause that releases the input. */
        private inner class Track(
            private val index: Int,
            private val isMicrophone: Boolean,
        ) {
            private var current: AudioRecordPort? = null
            private var loop: ReaderLoop? = null
            private var halting: MutableStateFlow<Boolean> = MutableStateFlow(false) // replaced by every start
            /** What the platform last said about silencing: only its end is news to the route. */
            private val wasSilenced: MutableStateFlow<Boolean> = MutableStateFlow(false)
            /** Whether the recorder was told of a phone call. */
            private val toldCall: MutableStateFlow<Boolean> = MutableStateFlow(false)

            /** From API 29 a silenced input is a phone call's where the audio mode says so. */
            private fun tellCall(calling: Boolean) {
                if (toldCall.getAndUpdate { calling } != calling) emit(index, EngineEvent.InPhoneCall(calling))
            }
            var effects: AttachedProcessing? = null
                private set
            var encoding: PcmEncoding = PcmEncoding.INT16
                private set

            private val opened: MutableStateFlow<ActualSignal> = MutableStateFlow(ActualSignal.UNKNOWN)

            /** The signal of the source the record was built with; read by platform callbacks too. */
            val signal: ActualSignal get() = opened.value

            /** What the records run at; chosen by the first one built, kept by every rebuild. */
            private var rate: Int = request.format.sampleRate
            private var built: Boolean = false

            /** What the records deliver; like the rate chosen by the first one built. */
            var channels: Int = request.format.channelCount
                private set

            /** The rate the recorder has to convert from, or `null` when the records run at the requested one. */
            fun converted(): Int? = rate.takeIf { it != request.format.sampleRate }

            fun record(): AudioRecordPort = checkNotNull(current)

            fun create() {
                val source: Int? =
                    if (isMicrophone) processing.source(request.processing, request.inputSignal) else null
                // Some devices declare an unprocessed source and then cannot build its record. The recognition
                // source also comes without noise suppression and gain control. Only an automatic choice may fall
                // back, and it then reports the speech signal; an explicit one never changes into another.
                val sources: List<Int?> = if (source == MediaRecorder.AudioSource.UNPROCESSED &&
                    request.inputSignal == InputSignal.AUTO
                ) {
                    listOf(source, MediaRecorder.AudioSource.VOICE_RECOGNITION)
                } else {
                    listOf(source)
                }
                val playback: PlaybackCaptureSpec? = if (isMicrophone) null else deviceTrack?.spec
                var initFailed = false
                // A record rebuilt after a pause keeps the rate the format was reported with.
                val layouts: List<Pair<Int, Int>> = if (built) {
                    listOf(channels to rate)
                } else {
                    // The requested channel count first: converting it is the fallback.
                    channelCounts(request.format).flatMap { count -> rates(request.format).map { count to it } }
                }
                for (from: Int? in sources) {
                    for ((count: Int, candidate: Int) in layouts) {
                        for (tried in ladder(request.format.sampleFormat, from)) {
                            val spec = RecordSpec(
                                candidate,
                                count,
                                tried,
                                from,
                                playback,
                                privacySensitive = isMicrophone && request.privacySensitive,
                                attributionTag = attributionTag,
                            )
                            val record: AudioRecordPort = when (val creation: RecordCreation = records.create(spec)) {
                                is RecordCreation.Created -> creation.record
                                RecordCreation.FormatRefused -> continue
                                RecordCreation.InitFailed -> {
                                    initFailed = true
                                    continue
                                }
                            }
                            current = record
                            encoding = tried
                            rate = candidate
                            channels = count
                            built = true
                            opened.value = sourceSignal(from)
                            if (isMicrophone) {
                                effects = processing.attach(record.sessionId, request.processing, checkNotNull(from))
                                route?.bind(record) { emit(index, it) }
                            }
                            return
                        }
                    }
                    // Only a record that did not come up is worth another source.
                    if (!initFailed) break
                }
                throw CaptureRefusedException(if (initFailed) initFailure() else formatRefusal())
            }

            private fun formatRefusal(): RecorderError = RecorderError.UnsupportedFormat(
                request.format,
                Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED),
            )

            private fun initFailure(): RecorderError = if (isMicrophone) {
                // The device declares the raw signal and cannot open it: said so, and not replaced by another one.
                if (request.inputSignal == InputSignal.RAW) {
                    inputSignalRefusal(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
                } else {
                    RecorderError.InputUnavailable(reason = null)
                }
            } else {
                RecorderError.UnsupportedSource(Unsupported(UnsupportedCode.PLATFORM_CANNOT))
            }

            fun start(operation: RecorderOperation): RecorderError? {
                val record: AudioRecordPort = record()
                val attached: AttachedProcessing? = effects
                if (isMicrophone) {
                    wasSilenced.value = false
                    toldCall.value = false
                    bestEffort {
                        record.setSilenceListener { silenced ->
                            if (silenced && records.sdk >= 29) tellCall(records.isInCall())
                            emit(index, EngineEvent.Silenced(silenced))
                            if (!silenced) tellCall(false)
                            if (silenced) route?.silenced()
                            // Told on every change of the record's configuration, not only when silencing ends.
                            if (wasSilenced.getAndUpdate { silenced } && !silenced) route?.unsilenced()
                            attached?.let { refreshProcessing(it, record) }
                        }
                    }
                }
                try {
                    record.start()
                } catch (error: IllegalStateException) {
                    return RecorderError.EngineFailure(operation, error)
                }
                if (!record.isRecording) return startRefusal()
                // A silenced start has no configuration change to wait for.
                if (isMicrophone && bestEffort { record.isSilenced } == true) {
                    wasSilenced.compareAndSet(expect = false, update = true)
                    route?.silenced()
                    tellCall(records.isInCall())
                    emit(index, EngineEvent.Silenced(true))
                    // It may have ended meanwhile, reported before the lines above: looked at again, so that neither
                    // the recording nor the route stays silenced.
                    if (bestEffort { record.isSilenced } == false) {
                        wasSilenced.value = false
                        emit(index, EngineEvent.Silenced(false))
                        tellCall(false)
                        route?.unsilenced()
                    }
                }
                attached?.let { refreshProcessing(it, record) }
                val stopping = MutableStateFlow(false)
                halting = stopping
                val reader = Reader(record, stopping, rate, channels)
                loop = loops.start("kmptoolkit-capture-$index", reader::step)
                return null
            }

            // Below API 29 a microphone held by another process makes the start fail; later the platform starts it
            // silenced instead, so there a failed start has no cause to name.
            private fun startRefusal(): RecorderError = if (isMicrophone && records.sdk < 29) {
                RecorderError.MicrophoneBusy(owner = null)
            } else {
                RecorderError.StartRefused(StartRefusal.UNKNOWN)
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
                try {
                    if (isMicrophone) {
                        route?.unbind()
                        bestEffort { record.setSilenceListener(null) }
                    }
                    effects?.release()
                    effects = null
                } finally {
                    // Whatever else fails, the microphone is given back.
                    record.release()
                }
            }

            private inner class Reader(
                private val record: AudioRecordPort,
                private val stopping: MutableStateFlow<Boolean>,
                private val rate: Int,
                private val channels: Int,
            ) {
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
                private val overruns = OverrunDetector(record.bufferFrames.toLong())
                private var awaitingFirst: Boolean = true
                private var readsUntilCallCheck: Int = 0

                /** Frames read during a phone call and not delivered: the gap of the interruption. */
                private var heldBack: Long = 0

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
                    val timestamp: RecordTimestamp? = record.timestamp()
                    val lost: Long = overruns.lostBefore(timestamp?.framePosition, framesRead, frames)
                    val firstFrame: Long = framesRead + lost
                    framesRead = firstFrame + frames
                    watchCall()
                    // A kept input is read on so that its buffer does not overflow; the audio is dropped.
                    if (paused.value) return true
                    // Audio of a phone call is never recorded: it is read on and counted as the gap.
                    if (isMicrophone && inCall.value) {
                        heldBack += lost + frames
                        return true
                    }
                    val gap: Long = lost + heldBack
                    heldBack = 0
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
                        captureTimeNanos = captureTime(timestamp, firstFrame),
                        platformGapFrames = gap,
                    )
                    return true
                }

                /**
                 * Below API 29 the platform neither silences nor tells a recording about a call, so the audio mode is
                 * looked at while the microphone is read.
                 */
                private fun watchCall() {
                    if (!isMicrophone || records.sdk >= 29 && !wasSilenced.value) return
                    if (readsUntilCallCheck-- > 0) return
                    readsUntilCallCheck = CALL_CHECK_READS - 1
                    val calling: Boolean = records.isInCall()
                    // A call can begin while something else already silences the input.
                    if (records.sdk >= 29) {
                        tellCall(calling)
                        return
                    }
                    if (inCall.getAndUpdate { calling } == calling) return
                    emit(index, EngineEvent.InPhoneCall(calling))
                    val event: EngineEvent = if (calling) {
                        EngineEvent.Interrupted(InterruptionReason.AudioSessionInterrupted(wasSuspended = false))
                    } else {
                        EngineEvent.InterruptionEnded(shouldResume = true)
                    }
                    emit(index, event)
                    if (calling) route?.silenced() else route?.unsilenced()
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

                private fun captureTime(timestamp: RecordTimestamp?, firstFrame: Long): Long? {
                    if (timestamp == null) return null
                    return timestamp.nanoTime - (timestamp.framePosition - firstFrame) * 1_000_000_000L / rate
                }
            }
        }
    }

    private companion object {
        val PROJECTION: InterruptionReason = InterruptionReason.ProjectionStopped
        val SESSION_REFUSED: RecorderError = RecorderError.StartRefused(StartRefusal.SESSION_REFUSED)
    }
}

/** The public identity of a platform device id. */
internal fun deviceIdOf(platformId: Int): AudioDeviceId = AudioDeviceId(platformId.toString())
