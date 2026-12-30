package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AudioInputEngine
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EncoderPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineCallResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineOpenResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineOpenSpec
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.MonitorPort
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp.PerTrackRates
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp.TrackAligner
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.dsp.TrackMixer
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.PermissionState
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.MicrophoneOwners
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.FileSink
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.FileSinkFactory
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.FileSinkListener
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.FileSinkOpening
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.FileSinkSpec
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.LossyBuffer
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.outputs.LossyFanOut
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline.FrameIngest
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline.PipelineInbox
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline.PipelineListener
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline.PipelineMessage
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline.PipelineResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.internal.pipeline.PipelineRunner
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileError
import kotlin.coroutines.CoroutineContext
import kotlin.math.ceil
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.EngineSink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The state machine of [AudioRecorder] over one [AudioInputEngine]. The audio itself goes through a
 * [PipelineRunner], one per recording; this class decides the transitions.
 *
 * ### Threading
 *
 * The app calls from one thread, but engines, sinks and the pipeline report from others. Every transition runs
 * under [gate]: operations through `exclusive`, reports through `submit`, which never blocks the reporting thread.
 * Slow work never runs under it. Whoever finishes a recording (stop, cancel, the system) first sets [finalizing];
 * operations that arrive meanwhile wait for it or are refused, and [release] leaves the engine to it.
 *
 * Commands reach the pipeline through the same queue as the audio, so what is recorded is decided by the order of
 * the two and not by timing.
 *
 * @param workerContext where the pipeline and everything slow runs. A [Job] in it is ignored.
 * @param ingestCapacity how many engine blocks may wait for the pipeline before audio is reported lost.
 * @param requestPermission asks the user for the microphone, where the platform library may do that (desktop); an
 *   application asks itself on the mobile platforms.
 */
@OptIn(ToolkitInternalApi::class, ToolkitInheritanceApi::class)
internal class DefaultAudioRecorder(
    private val engine: AudioInputEngine,
    private val encoders: EncoderPort,
    private val monitor: MonitorPort,
    private val fileSinks: FileSinkFactory,
    private val fileSystem: RecordingFileSystem,
    workerContext: CoroutineContext,
    private val epochClock: EpochClock,
    private val fileNameToken: FileNameToken = FileNameToken.Random,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    /**
     * Reads the clock the engine's capture times are on, see [EngineSink.onAudio]; blocks are stamped with it when
     * they arrive. `null`, for test doubles, counts from the creation of the recording on [timeSource].
     */
    private val captureClock: (() -> Long)? = null,
    private val freeSpacePollInterval: Duration = DEFAULT_FREE_SPACE_POLL_INTERVAL,
    private val owners: MicrophoneOwners = MicrophoneOwners.process,
    private val ingestCapacity: Int = DEFAULT_INGEST_CAPACITY,
    private val requestPermission: (suspend () -> Unit)? = null,
) : AudioRecorder {

    private val workerContext: CoroutineContext = workerContext.minusKey(Job)

    /** Timers; cancelled by [release]. */
    private val timers: CoroutineScope = CoroutineScope(SupervisorJob() + this.workerContext)

    /** Pipelines and finalizations; never cancelled, so a release cannot lose the end of a file. */
    private val finishers: CoroutineScope = CoroutineScope(SupervisorJob() + this.workerContext)

    private val gate: StateMachineLock = StateMachineLock()

    private val _state: MutableStateFlow<RecorderState> = MutableStateFlow(RecorderState.Idle)
    override val state: StateFlow<RecorderState> = _state.asStateFlow()

    private val _elapsed: MutableStateFlow<Duration> = MutableStateFlow(Duration.ZERO)
    override val elapsed: StateFlow<Duration> = _elapsed.asStateFlow()

    private val _level: MutableStateFlow<Float> = MutableStateFlow(0f)
    override val level: StateFlow<Float> = _level.asStateFlow()

    private val _input: MutableStateFlow<ActualInput?> = MutableStateFlow(null)
    override val input: StateFlow<ActualInput?> = _input.asStateFlow()

    private val _processing: MutableStateFlow<AppliedProcessing?> = MutableStateFlow(null)
    override val processing: StateFlow<AppliedProcessing?> = _processing.asStateFlow()

    private val levelStream: LossyFanOut<LevelReading> = LossyFanOut(
        keyOf = {},
        groupOf = {},
        weightOf = { 1L },
        report = { reading, _ -> listOf(reading) },
    )
    override val levelReadings: Flow<LevelReading> = levelStream.items

    private val stream: LossyFanOut<AudioChunk> = LossyFanOut(
        keyOf = { it.recordingId to it.track },
        groupOf = { it.recordingId },
        weightOf = { it.frameCount + it.droppedFrames },
        report = { chunk, lost ->
            listOf(
                if (lost == 0L) {
                    chunk
                } else {
                    AudioChunk(
                        chunk.recordingId, chunk.track, chunk.samples, chunk.channelCount, chunk.sampleRate,
                        chunk.startFrame, chunk.droppedFrames + lost, chunk.captureTimeNanos,
                    )
                },
            )
        },
    )
    override val audio: Flow<AudioChunk> = stream.items

    private val eventStream: LossyFanOut<RecordingEvent> = LossyFanOut(
        keyOf = { it.recordingId },
        groupOf = { it.recordingId },
        weightOf = { 1L },
        report = { event, lost ->
            if (lost == 0L) {
                listOf(event)
            } else {
                listOf(RecordingEvent.EventsLost(event.recordingId, event.position, lost), event)
            }
        },
    )
    override val events: Flow<RecordingEvent> = eventStream.items

    // --- Guarded by `gate` ---

    private var released: Boolean = false
    private var generation: Long = 0
    private var current: Session? = null

    /** The stream of the last prepared recording, emptied when that recording is cancelled. */
    private var lastAudio: LossyBuffer<AudioChunk>? = null
    private var finalizing: CompletableDeferred<Unit>? = null

    /** Completed by [release], so that a `prepare` that waits for an input gives up at once. */
    private val releaseSignal: CompletableDeferred<Unit> = CompletableDeferred()

    /** Claims on the explicit paths of the last recording, kept while the recorder may still delete them. */
    private var keptClaims: Map<String, OutputPathClaim> = emptyMap()

    private fun sinceCreated(): () -> Long {
        val origin: TimeMark = timeSource.markNow()
        return { origin.elapsedNow().inWholeNanoseconds }
    }

    private fun mixerFor(request: RecordingRequest): TrackMixer? {
        val layout: TrackLayout.Mixed = (request.sources as? CombinedSources)?.combinedLayout as? TrackLayout.Mixed
            ?: return null
        val rate: Int = request.format.sampleRate
        return TrackMixer(
            channelCount = request.format.channelCount,
            sampleRate = rate,
            // Half a second is how far one track may run ahead before the other counts as missing; an engine may
            // take longer than that to start.
            maxSkewFrames = rate / 2,
            startWaitFrames = rate * 2,
            gains = floatArrayOf(layout.microphoneGain, layout.deviceGain),
        )
    }

    private fun alignerFor(request: RecordingRequest): TrackAligner? =
        if ((request.sources as? CombinedSources)?.combinedLayout == TrackLayout.Separate) {
            TrackAligner(request.format.sampleRate)
        } else {
            null
        }

    private inner class Session(val request: RecordingRequest, val token: Long) : PipelineListener {
        val inbox: PipelineInbox = PipelineInbox()
        val messages: Channel<PipelineMessage> get() = inbox.messages
        val ingest: FrameIngest = FrameIngest(
            generation = token,
            format = request.format.sampleFormat,
            channelCount = request.format.channelCount,
            messages = messages,
            capacity = ingestCapacity,
            monitor = { samples -> monitor.write(samples, 0, samples.size / request.format.channelCount) },
            onEvent = { _, event -> gate.submit { onEngineEvent(this@Session, event) } },
            arrivalNanos = captureClock ?: sinceCreated(),
        )
        val result: CompletableDeferred<PipelineResult> = CompletableDeferred()
        var runner: Job? = null

        /** [PreparedRecording.audio]; holds what is not taken until the recording ends, then completes. */
        val audio: LossyBuffer<AudioChunk>? = if (request.outputs.stream != null) stream.newBuffer() else null
        private val chunkCapacity: Int = chunkCapacityOf(request)
        private val levelCapacity: Int = levelCapacityOf(request)
        var format: ActualFormat? = null
        val sinks: MutableList<Pair<OutputId, FileSink>> = mutableListOf()
        val directories: MutableSet<String> = mutableSetOf()
        var microphone: MicrophoneOwners.Claim? = null
        val claims: MutableMap<String, OutputPathClaim> = mutableMapOf()

        /** Explicit paths that held a file before this recording: a failed prepare leaves them alone. */
        val existing: MutableSet<String> = mutableSetOf()
        var monitorOn: Boolean = false

        /** Tells the loss reports of an earlier start of the monitor apart from those of the running one. */
        var monitorEpoch: Long = 0
        var watchdog: Job? = null
        var silence: Job? = null
        var silenceEpoch: Long = 0
        var spaceChecked: TimeMark = timeSource.markNow()
        var storageLow: Boolean = false
        var watchdogEpoch: Long = 0
        var interruptedBy: InterruptionReason? = null

        /**
         * Whether a rule asked the recording to pause and wait for the app, also while that pause is still on its way.
         * Until the app resumes, no end of an interruption ends or resumes the recording.
         */
        var pausedByRule: Boolean = false

        /** Whether the app resumed a recording a rule had paused, whose interruption may still report its end. */
        var resumedByApp: Boolean = false

        /** What the engine last said about silencing and about a phone call; guarded by the gate. */
        var silenced: Boolean = false
        var inCall: Boolean = false

        /** Tells the end of an earlier interruption apart from the running one. */
        var interruptionEpoch: Long = 0
        var waitingAtPause: Boolean = false
        var pauseToken: Long = 0

        /** What the engine reported before the recording was published; handled right after. Guarded by the gate. */
        val early: MutableList<EngineEvent> = mutableListOf()

        init {
            // The pipeline completes the result after it delivered its last chunk.
            result.invokeOnCompletion { audio?.close() }
        }

        override fun onChunk(chunk: AudioChunk) {
            stream.offer(chunk, chunkCapacity)
            audio?.offer(chunk, chunkCapacity)
        }

        override fun onRecordingEvent(event: RecordingEvent) {
            eventStream.offer(event, EVENT_BUFFER)
        }

        override fun onLevel(reading: LevelReading) {
            levelStream.offer(reading, levelCapacity)
            gate.submit {
                if (current === this && _state.value is RecorderState.Recording) _level.value = reading.normalized
            }
        }

        override fun onWaitingLevel(normalized: Float) {
            gate.submit {
                if (current === this && _state.value is RecorderState.WaitingForSound) _level.value = normalized
            }
        }

        override fun onElapsed(frames: Long) {
            gate.submit { if (current === this && !released) _elapsed.value = durationOf(frames, request) }
        }

        override fun onPaused(token: Long, frames: Long) {
            gate.submit {
                val state: RecorderState = _state.value
                if (current === this && token == pauseToken && state is RecorderState.Paused) {
                    _elapsed.value = durationOf(frames, request)
                    _state.value = RecorderState.Paused(state.id, durationOf(frames, request))
                }
            }
        }

        override fun onTriggerFired() {
            gate.submit {
                if (current === this && _state.value is RecorderState.WaitingForSound) {
                    _state.value = RecorderState.Recording(request.id)
                } else if (current === this) {
                    waitingAtPause = false
                }
            }
        }
    }

    override suspend fun support(request: RecordingRequest): SupportReport = engine.supportReport(request)

    // --- prepare ---

    override suspend fun prepare(request: RecordingRequest): RecorderResult<PreparedRecording> {
        val session: Session
        while (true) {
            var discard = false
            var wait: CompletableDeferred<Unit>? = null
            var refused: RecorderResult.Failure? = null
            var started: Session? = null
            gate.exclusive {
                val state: RecorderState = _state.value
                when {
                    released -> refused = releasedFailure(RecorderOperation.PREPARE)
                    finalizing != null -> wait = finalizing
                    state is RecorderState.Ready || state is RecorderState.Armed -> discard = true
                    state is RecorderState.Idle || state is RecorderState.Completed ||
                        state is RecorderState.Interrupted || state is RecorderState.Failed -> {
                        dropKeptClaims()
                        _elapsed.value = Duration.ZERO
                        _state.value = RecorderState.Preparing
                        started = Session(request, ++generation)
                    }
                    else -> refused = illegal(state, RecorderOperation.PREPARE)
                }
            }
            refused?.let { return it }
            wait?.await()
            if (discard) cancel()
            session = started ?: continue
            break
        }
        return openSession(session)
    }

    private suspend fun openSession(session: Session): RecorderResult<PreparedRecording> {
        var prepared: PreparedRecording? = null
        var failure: RecorderError? = null
        try {
            var refusal: RecorderError? = null
            var opened: PreparedRecording? = null
            withContext(workerContext) {
                refusal = open(session) { opened = it }
            }
            failure = refusal
            if (failure == null) {
                val result: PreparedRecording = checkNotNull(opened)
                gate.exclusive {
                    if (!released) {
                        current = session
                        lastAudio = session.audio
                        _input.value = result.input
                        _processing.value = result.processing
                        val armed: Boolean = isArmed(session.request)
                        _state.value = if (armed) {
                            RecorderState.Armed(session.request.id)
                        } else {
                            RecorderState.Ready(session.request.id)
                        }
                        prepared = result
                        session.early.forEach { onEngineEvent(session, it) }
                        session.early.clear()
                    }
                }
            }
        } catch (cancellation: CancellationException) {
            // Cancelled while the caller is active: the worker context refused the hop.
            if (!currentCoroutineContext().isActive) throw cancellation
            failure = RecorderError.EngineFailure(RecorderOperation.PREPARE, cancellation)
        } catch (@Suppress("TooGenericExceptionCaught") thrown: Throwable) {
            failure = RecorderError.EngineFailure(RecorderOperation.PREPARE, thrown)
        } finally {
            if (prepared == null) {
                withContext(NonCancellable) { discardSession(session) }
                gate.exclusive {
                    if (!released) {
                        _input.value = null
                        _processing.value = null
                        _state.value = failure?.let { RecorderState.Failed(it) } ?: RecorderState.Idle
                    }
                }
            }
        }
        prepared?.let { return RecorderResult.Success(it) }
        return gate.exclusive {
            if (released) {
                releasedFailure(RecorderOperation.PREPARE)
            } else {
                RecorderResult.Failure(checkNotNull(failure))
            }
        }
    }

    /** Opens everything the request names, filling [session]. The caller undoes a refusal. */
    private suspend fun open(session: Session, done: (PreparedRecording) -> Unit): RecorderError? {
        val request: RecordingRequest = session.request
        val usesMicrophone: Boolean = request.sources.microphoneInput != null
        if (usesMicrophone) {
            if (engine.permission() == PermissionState.NOT_DETERMINED) requestPermission?.invoke()
            val permission: PermissionState = engine.permission()
            if (permission == PermissionState.DENIED || permission == PermissionState.NOT_DETERMINED) {
                return RecorderError.PermissionDenied
            }
        }
        val resolved: ResolvedProcessing =
            resolvePlayback(resolveProcessing(request, engine::support), engine::support)
        var asked: RecordingRequest = resolved.request
        checkSupport(asked, resolved.report)?.let { return it }
        if (usesMicrophone) {
            session.microphone = owners.claim(request.id) ?: return RecorderError.MicrophoneBusy(owners.current)
        }
        val generatedDirectory: String = generatedDirectory(request.storage)
        val directoryOf: Map<OutputId, String> = request.outputs.files.associate { output ->
            val path: String? = output.path
            val directory: String = if (path == null) {
                generatedDirectory
            } else {
                if (!fileSystem.isAbsolute(path)) return RecorderError.DirectoryNotWritable(path)
                fileSystem.parentOf(path) ?: return RecorderError.DirectoryNotWritable(path)
            }
            output.id to directory
        }
        for (directory in directoryOf.values.toSet()) {
            checkDirectory(directory, request.minimumFreeSpaceBytes)?.let { return it }
            session.directories += directory
        }
        for (path in request.outputs.files.mapNotNull { it.path }) {
            val claim = OutputPathClaim()
            OutputPathOwners.claim(path, claim)
            session.claims[path] = claim
            if (fileSystem.exists(path)) session.existing += path
        }
        // A release() that already landed must not be followed by the microphone opening.
        if (isReleased()) return releasedWhilePreparing

        val opened: EngineOpenResult.Opened
        while (true) {
            val result: EngineOpenResult = openInput(EngineOpenSpec(asked, session.token), session.ingest)
            if (result is EngineOpenResult.Opened) {
                opened = result
                break
            }
            // An engine may learn only by trying that a best-effort feature is not there.
            val error: RecorderError = (result as EngineOpenResult.Refused).error
            val feature: ProcessingFeature = (error as? RecorderError.UnsupportedProcessing)?.feature ?: return error
            if (request.processing.toggle(feature) != Toggle.IF_AVAILABLE) return error
            if (asked.processing.toggle(feature) != Toggle.ON) return error
            asked = asked.withProcessing(asked.processing.with(listOf(feature), Toggle.OFF))
        }
        session.format = opened.format
        if (isReleased()) return releasedWhilePreparing
        // The engine names the rate it delivers when that is not the requested one; the ingest converts.
        val trackRates: List<Int?>? = (engine as? PerTrackRates)?.trackRates
        if (trackRates == null) {
            opened.format.resampledFrom?.let { session.ingest.resample(it, request.format.sampleRate) }
        } else {
            trackRates.forEachIndexed { track, rate ->
                rate?.let { session.ingest.resample(it, request.format.sampleRate, track) }
            }
        }

        val pcm: PcmFormat = pcmOf(request)
        val baseName = "${request.storage.fileNamePrefix}_${epochClock.nowMillis()}_${fileNameToken.next()}"
        val tracks: Int = if (request.sources.layout == TrackLayout.Separate) 2 else 1
        for (output in request.outputs.files) {
            val spec = FileSinkSpec(
                output, pcm, tracks, request.split, directoryOf.getValue(output.id), baseName,
            )
            val listener = object : FileSinkListener {
                override fun onFailed(error: OutputError) {
                    session.messages.trySend(PipelineMessage.SinkFailed(output.id, error))
                }

                override fun onPartCompleted(file: RecordedFile) {
                    session.messages.trySend(PipelineMessage.PartCompleted(output.id, file))
                }
            }
            when (val opening: FileSinkOpening = fileSinks.open(spec, listener)) {
                is FileSinkOpening.Refused -> return opening.error
                is FileSinkOpening.Opened -> session.sinks += output.id to opening.sink
            }
        }
        session.runner = PipelineRunner(
            request = request,
            format = opened.format,
            input = opened.input,
            inbox = session.inbox,
            ingest = session.ingest,
            sinks = session.sinks.toList(),
            listener = session,
            mixer = mixerFor(request),
            aligner = alignerFor(request),
        ).start(finishers, session.result)
        // Under the gate: a release() lands either before this, and nothing is started, or after it.
        val refused: RecorderError? = gate.exclusive {
            when {
                released -> releasedWhilePreparing
                !isArmed(request) -> null
                else -> {
                    (engine.start() as? EngineCallResult.Failure)?.error
                }
            }
        }
        if (refused != null) return refused
        done(
            PreparedRecording(
                id = request.id,
                format = opened.format,
                input = opened.input,
                processing = opened.processing,
                files = session.sinks.flatMap { it.second.files },
                output = opened.output,
                audio = session.audio?.items,
                // No report of support for it: the app's own session, of which nothing is known.
                otherApps = opened.otherApps
                    ?: asked.playbackOrDefault.otherApps.takeIf { resolved.report.playback !is Support.No },
            ),
        )
        return null
    }

    /** [AudioInputEngine.open], cut short by a [release] where it may wait for an input. */
    private suspend fun openInput(spec: EngineOpenSpec, sink: EngineSink): EngineOpenResult {
        val sources: AudioSources = spec.request.sources
        val waits: Boolean = sources.microphoneStart.waitTimeout != null ||
            sources.microphoneInput is InputSelection.BluetoothHeadset
        if (!waits) return engine.open(spec, sink)
        return coroutineScope {
            val opening: Deferred<EngineOpenResult> = async { engine.open(spec, sink) }
            val watcher: Job = launch {
                releaseSignal.await()
                opening.cancel()
            }
            try {
                opening.await()
            } catch (cancellation: CancellationException) {
                if (!isReleased()) throw cancellation
                // The caller's own cancellation still counts.
                currentCoroutineContext().ensureActive()
                EngineOpenResult.Refused(releasedWhilePreparing)
            } finally {
                watcher.cancel()
            }
        }
    }

    private fun isReleased(): Boolean = gate.exclusive { released }

    private val releasedWhilePreparing: RecorderError
        get() = RecorderError.AlreadyReleased(RecorderOperation.PREPARE)

    private suspend fun checkSupport(request: RecordingRequest, report: SupportReport): RecorderError? {
        (report.format as? Support.No)?.let { return RecorderError.UnsupportedFormat(request.format, it.reason) }
        (report.sources as? Support.No)?.let { return RecorderError.UnsupportedSource(it.reason) }
        (report.input as? Support.No)?.let { return RecorderError.InputUnavailable(it.reason) }
        if (request.inputSignal != InputSignal.AUTO) {
            (report.inputSignals[request.inputSignal] as? Support.No)?.let { return inputSignalRefusal(it.reason) }
        }
        for (feature in ProcessingFeature.entries) {
            val answer: Support.No = report.processing[feature] as? Support.No ?: continue
            if (request.processing.toggle(feature) == Toggle.ON) return RecorderError.UnsupportedProcessing(feature, answer.reason)
        }
        if (request.pause == PauseBehavior.KEEP_INPUT) {
            (report.pauseKeepInput as? Support.No)?.let { return RecorderError.UnsupportedSource(it.reason) }
        }
        if (request.playback != null) {
            (report.playback as? Support.No)?.let { return RecorderError.UnsupportedPlayback(it.reason) }
        }
        if (request.privacySensitive) {
            (report.privacySensitive as? Support.No)?.let {
                return RecorderError.UnsupportedCaptureOption(CaptureOption.PRIVACY_SENSITIVE, it.reason)
            }
        }
        val pcm: PcmFormat = pcmOf(request)
        for (output in request.outputs.files.filterIsInstance<EncodedOutput>()) {
            val answer: Support = encoders.support(output.codec, pcm)
            if (answer is Support.No) return RecorderError.UnsupportedCodec(output.id, answer.reason)
        }
        request.monitoring?.let { monitoring ->
            // Without a microphone there is nothing to hear oneself with, and device audio would be fed back.
            if (request.sources.microphoneInput == null) {
                return RecorderError.UnsupportedSource(Unsupported(UnsupportedCode.COMBINATION_NOT_OFFERED))
            }
            val answer: Support = monitor.support(monitoring, pcm)
            if (answer != Support.Supported) return RecorderError.UnsupportedSource(reasonOf(answer))
        }
        return null
    }

    private fun checkDirectory(directory: String, minimumFreeSpaceBytes: Long): RecorderError? {
        if (!fileSystem.ensureWritableDirectory(directory)) return RecorderError.DirectoryNotWritable(directory)
        if (minimumFreeSpaceBytes == 0L) return null
        val available: Long = fileSystem.freeSpaceBytes(directory)
        // -1: the platform could not tell, which is not "low".
        if (available < 0 || available >= minimumFreeSpaceBytes) return null
        return RecorderError.InsufficientStorage(directory, minimumFreeSpaceBytes, available)
    }

    private fun generatedDirectory(storage: RecordingStorage): String =
        storage.directoryPath ?: fileSystem.resolve(
            fileSystem.appPrivateDirectory(),
            storage.directoryName ?: fileSystem.applicationIdentifier(),
        )

    // --- start / pause / resume ---

    override fun start(): RecorderResult<Unit> = gate.exclusive {
        val state: RecorderState = _state.value
        if (released) return@exclusive releasedFailure(RecorderOperation.START)
        val session: Session? = current
        if (finalizing != null || session == null ||
            (state !is RecorderState.Ready && state !is RecorderState.Armed)
        ) {
            return@exclusive illegal(state, RecorderOperation.START)
        }
        val waiting: Boolean = session.request.trigger is StartTrigger.OnSound
        // Queued before the engine starts, so that nothing it delivers can precede it.
        session.messages.trySend(PipelineMessage.Start(waiting))
        if (state is RecorderState.Ready) {
            val started: EngineCallResult = engineCall(RecorderOperation.START) { engine.start() }
            if (started is EngineCallResult.Failure) {
                val done: CompletableDeferred<Unit> = takeOver(session)
                _state.value = RecorderState.Failed(started.error)
                launchUnrefusable {
                    discardSession(session)
                    gate.exclusive { endFinalize(done) }
                }
                return@exclusive RecorderResult.Failure(started.error)
            }
        }
        // Heard from start() on, not from prepare().
        startMonitor(session)
        // Before the state is published: a collector may call pause() from inside the publication.
        session.spaceChecked = timeSource.markNow()
        startWatchdog(session)
        _state.value = if (waiting) {
            RecorderState.WaitingForSound(session.request.id)
        } else {
            RecorderState.Recording(session.request.id)
        }
        SUCCESS
    }

    override fun pause(): RecorderResult<Unit> = gate.exclusive {
        val state: RecorderState = _state.value
        if (released) return@exclusive releasedFailure(RecorderOperation.PAUSE)
        val session: Session? = current
        if (finalizing != null || session == null ||
            (state !is RecorderState.Recording && state !is RecorderState.WaitingForSound)
        ) {
            return@exclusive illegal(state, RecorderOperation.PAUSE)
        }
        pauseNow(session, waiting = state is RecorderState.WaitingForSound)
    }

    /** Lock held, while recording or waiting for sound. */
    private fun pauseNow(session: Session, waiting: Boolean): RecorderResult<Unit> {
        val paused: EngineCallResult = engineCall(RecorderOperation.PAUSE) { engine.pause() }
        if (paused is EngineCallResult.Failure) return RecorderResult.Failure(paused.error)
        // Queued after: what arrived before the pause took effect is audio from before the pause.
        session.messages.trySend(PipelineMessage.Pause(++session.pauseToken))
        session.waitingAtPause = waiting
        // A released input says nothing about these any more; the next one tells again.
        if (session.request.pause == PauseBehavior.RELEASE_INPUT) {
            session.silenced = false
            session.inCall = false
        }
        stopMonitor(session)
        stopTimers(session)
        _level.value = 0f
        _state.value = RecorderState.Paused(session.request.id, _elapsed.value)
        return SUCCESS
    }

    override fun resume(): RecorderResult<Unit> = gate.exclusive {
        val state: RecorderState = _state.value
        if (released) return@exclusive releasedFailure(RecorderOperation.RESUME)
        val session: Session? = current
        if (finalizing != null || session == null || state !is RecorderState.Paused) {
            return@exclusive illegal(state, RecorderOperation.RESUME)
        }
        val waiting: Boolean = session.waitingAtPause
        session.messages.trySend(PipelineMessage.Resume(waiting))
        val resumed: EngineCallResult = engineCall(RecorderOperation.RESUME) { engine.resume() }
        if (resumed is EngineCallResult.Failure) {
            session.messages.trySend(PipelineMessage.Pause(session.pauseToken))
            return@exclusive RecorderResult.Failure(resumed.error)
        }
        if (session.pausedByRule) {
            session.pausedByRule = false
            session.resumedByApp = true
        }
        startMonitor(session)
        startWatchdog(session)
        _state.value = if (waiting) {
            RecorderState.WaitingForSound(session.request.id)
        } else {
            RecorderState.Recording(session.request.id)
        }
        // A kept input that is still silenced does not say so again.
        if (session.silenced && silenceActs(session)) debounceSilence(session)
        SUCCESS
    }

    private inline fun engineCall(operation: RecorderOperation, call: () -> EngineCallResult): EngineCallResult =
        try {
            call()
        } catch (@Suppress("TooGenericExceptionCaught") thrown: Throwable) {
            EngineCallResult.Failure(RecorderError.EngineFailure(operation, thrown))
        }

    // --- stop / cancel ---

    override suspend fun stop(): RecorderResult<RecordingResult> {
        val session: Session
        val done: CompletableDeferred<Unit>
        while (true) {
            var answer: RecorderResult<RecordingResult>? = null
            var wait: CompletableDeferred<Unit>? = null
            var taken: Pair<Session, CompletableDeferred<Unit>>? = null
            gate.exclusive {
                val state: RecorderState = _state.value
                val active: Session? = current
                when {
                    released -> answer = releasedFailure(RecorderOperation.STOP)
                    finalizing != null -> wait = finalizing
                    state is RecorderState.Interrupted -> answer = RecorderResult.Success(state.result)
                    active != null && state.isActive -> taken = active to takeOver(active)
                    else -> answer = illegal(state, RecorderOperation.STOP)
                }
            }
            answer?.let { return it }
            wait?.await()
            val (takenSession, takenDone) = taken ?: continue
            session = takenSession
            done = takenDone
            break
        }
        // Runs to the end even if the caller is cancelled: the recording is already taken over.
        return withContext(NonCancellable) { finishRecording(session, done, reason = null) }
    }

    override suspend fun cancel(): RecorderResult<Unit> {
        var session: Session? = null
        var files: List<RecordedFile> = emptyList()
        var claims: Map<String, OutputPathClaim> = emptyMap()
        val done: CompletableDeferred<Unit>
        while (true) {
            var refused: RecorderResult.Failure? = null
            var wait: CompletableDeferred<Unit>? = null
            var taken: CompletableDeferred<Unit>? = null
            gate.exclusive {
                val state: RecorderState = _state.value
                val active: Session? = current
                val finished: RecordingResult? = when (state) {
                    is RecorderState.Interrupted -> state.result
                    is RecorderState.Failed -> state.partial
                    else -> null
                }
                when {
                    released -> refused = releasedFailure(RecorderOperation.CANCEL)
                    finalizing != null -> wait = finalizing
                    active != null -> {
                        session = active
                        taken = takeOver(active)
                    }
                    finished != null -> {
                        files = finished.files
                        claims = keptClaims
                        taken = CompletableDeferred<Unit>().also { finalizing = it }
                    }
                    else -> refused = illegal(state, RecorderOperation.CANCEL)
                }
            }
            refused?.let { return it }
            wait?.await()
            done = taken ?: continue
            break
        }
        withContext(NonCancellable) {
            try {
                val active: Session? = session
                if (active != null) {
                    discardSession(active, keepExisting = false)
                } else {
                    withContext(workerContext) {
                        for (file in files) delete(file.path, claims)
                    }
                }
            } finally {
                gate.exclusive {
                    dropKeptClaims()
                    stream.clear()
                    lastAudio?.clear()
                    if (!released) {
                        _elapsed.value = Duration.ZERO
                        _input.value = null
                        _processing.value = null
                        _state.value = RecorderState.Idle
                    }
                    endFinalize(done)
                }
            }
        }
        return SUCCESS
    }

    // --- release ---

    override fun release() {
        gate.exclusive {
            if (released) return@exclusive
            released = true
            releaseSignal.complete(Unit)
            val session: Session? = current
            val state: RecorderState = _state.value
            // Until the files of this recording are closed, the next claim of one of its paths waits.
            session?.claims?.values?.forEach(OutputPathOwners::finalizing)
            // A finalization in flight owns the engine; so does a prepare.
            if (finalizing == null && session != null) {
                current = null
                stopTimers(session)
                closeInput(session)
                val discard: Boolean = state is RecorderState.Ready || state is RecorderState.Armed
                closeEngine()
                session.microphone?.let(owners::release)
                if (!discard) session.ingest.flushResampler()
                session.messages.trySend(PipelineMessage.Finish(keepTail = !discard) {})
                if (discard) {
                    launchUnrefusable {
                        val result: PipelineResult = session.result.await()
                        deleteFiles(session, result, keepExisting = false)
                        releaseClaims(session.claims)
                    }
                } else {
                    val claims: Map<String, OutputPathClaim> = session.claims.toMap()
                    session.result.invokeOnCompletion { releaseClaims(claims) }
                }
            }
            dropKeptClaims()
            _level.value = 0f
            _elapsed.value = Duration.ZERO
            _input.value = null
            _processing.value = null
            _state.value = RecorderState.Released
            timers.cancel()
        }
    }

    // --- Ending a recording ---

    /** Runs [block] on the worker, or on the fallback dispatcher when the worker no longer accepts work. */
    @OptIn(DelicateCoroutinesApi::class)
    private fun launchUnrefusable(block: suspend () -> Unit) {
        finishers.launch(start = CoroutineStart.ATOMIC) { withContext(NonCancellable) { block() } }
    }

    /** Takes the recording over for whoever is going to finish it. Lock held. */
    private fun takeOver(session: Session): CompletableDeferred<Unit> {
        stopTimers(session)
        _level.value = 0f
        // Until whoever finishes it has closed the files, the next claim of one of its paths waits.
        session.claims.values.forEach(OutputPathOwners::finalizing)
        return CompletableDeferred<Unit>().also { finalizing = it }
    }

    /** Lock held. */
    private fun endFinalize(done: CompletableDeferred<Unit>) {
        finalizing = null
        current = null
        done.complete(Unit)
    }

    /** Stops the engine delivering and the monitor. Returns what the engine threw, if anything. */
    private fun closeInput(session: Session): Throwable? {
        var failure: Throwable? = null
        try {
            engine.stop()
        } catch (@Suppress("TooGenericExceptionCaught") thrown: Throwable) {
            failure = thrown
        }
        session.ingest.close()
        stopMonitor(session)
        return failure
    }

    // --- Monitoring ---

    /** Lock held. A monitor that does not start is reported; the recording goes on without it. */
    private fun startMonitor(session: Session) {
        val monitoring: Monitoring = session.request.monitoring ?: return
        val epoch: Long = ++session.monitorEpoch
        val answer: Support = try {
            monitor.start(monitoring, pcmOf(session.request)) {
                // Off the reporting thread: stopping the monitor may wait for it.
                timers.launch { gate.exclusive { onMonitorLost(session, epoch) } }
            }
        } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") thrown: Throwable) {
            Support.No(Unsupported(UnsupportedCode.UNSUPPORTED_RUNTIME))
        }
        if (answer == Support.Supported) {
            session.monitorOn = true
            session.ingest.monitoring.value = true
        } else {
            session.messages.trySend(PipelineMessage.MonitoringStopped)
        }
    }

    /** Lock held, or the recording is taken over. */
    private fun stopMonitor(session: Session) {
        session.monitorEpoch++
        session.ingest.monitoring.value = false
        if (!session.monitorOn) return
        session.monitorOn = false
        try {
            monitor.stop()
        } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") thrown: Throwable) {
            // Monitoring is over either way, and the recording is not affected.
        }
    }

    /** Lock held. */
    private fun onMonitorLost(session: Session, epoch: Long) {
        if (released || finalizing != null || current !== session || epoch != session.monitorEpoch) return
        stopMonitor(session)
        session.messages.trySend(PipelineMessage.MonitoringStopped)
    }

    private fun closeEngine() {
        try {
            engine.close()
        } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") thrown: Throwable) {
            // The contract says it never throws; nothing is left to do with the handle if it does.
        }
    }

    /** Ends the pipeline, or the sinks when it never started. */
    private suspend fun finishPipeline(session: Session, keepTail: Boolean): PipelineResult {
        if (session.runner == null) {
            val files: List<RecordedFile> = session.sinks.flatMap { it.second.finish() }
            return PipelineResult(0, 0, 0, files)
        }
        if (keepTail) session.ingest.flushResampler()
        session.messages.trySend(PipelineMessage.Finish(keepTail) {})
        return session.result.await()
    }

    /** A file that was deleted or replaced during the recording is not there to be called complete. */
    private fun verified(result: PipelineResult): PipelineResult {
        val files: List<RecordedFile> = result.files.map { file ->
            if (fileSystem.exists(file.path) && fileSystem.isRegularFile(file.path)) {
                file
            } else {
                RecordedFile(
                    file.output, file.path, file.part, file.track, file.startFrame, file.frames,
                    complete = false, error = file.error ?: OutputError.File(FileError.NotFound(file.path)),
                )
            }
        }
        return PipelineResult(result.frames, result.preRollFrames, result.lostFrames, files, result.failure)
    }

    /** Closes everything of [session] and deletes what it created. */
    private suspend fun discardSession(session: Session, keepExisting: Boolean = true) {
        try {
            withContext(workerContext) { discardNow(session, keepExisting) }
        } catch (cancellation: CancellationException) {
            // Only the hop can have been refused here: do it in place.
            discardNow(session, keepExisting)
        }
    }

    private suspend fun discardNow(session: Session, keepExisting: Boolean) {
        closeInput(session)
        val result: PipelineResult = finishPipeline(session, keepTail = false)
        closeEngine()
        deleteFiles(session, result, keepExisting)
        session.microphone?.let(owners::release)
        releaseClaims(session.claims)
    }

    private fun deleteFiles(session: Session, result: PipelineResult, keepExisting: Boolean) {
        val paths: Set<String> =
            (session.sinks.flatMap { it.second.files }.map { it.path } + result.files.map { it.path }).toSet()
        for (path in paths) {
            if (keepExisting && path in session.existing) continue
            delete(path, session.claims)
        }
    }

    /** An explicit path is deleted only while its claim still owns it: a newer recorder may have taken it. */
    private fun delete(path: String, claims: Map<String, OutputPathClaim>) {
        val claim: OutputPathClaim? = claims[path]
        if (claim == null) {
            fileSystem.delete(path)
        } else {
            OutputPathOwners.deleteIfOwner(path, claim) { fileSystem.delete(path) }
        }
    }

    private fun releaseClaims(claims: Map<String, OutputPathClaim>) {
        for (claim in claims.values) OutputPathOwners.release(claim)
    }

    /** Lock held. */
    private fun dropKeptClaims() {
        releaseClaims(keptClaims)
        keptClaims = emptyMap()
    }

    /** Finishes a recording for [stop] ([reason] null) or because the system ended it. Runs non-cancellable. */
    private suspend fun finishRecording(
        session: Session,
        done: CompletableDeferred<Unit>,
        reason: InterruptionReason?,
    ): RecorderResult<RecordingResult> {
        var failure: Throwable? = null
        var result: PipelineResult? = null
        try {
            withContext(workerContext) {
                failure = closeInput(session)
                result = verified(finishPipeline(session, keepTail = true))
                closeEngine()
            }
        } catch (cancellation: CancellationException) {
            if (failure == null) failure = cancellation
        }
        val finished: PipelineResult = result ?: run {
            failure = closeInput(session) ?: failure
            val late: PipelineResult = verified(finishPipeline(session, keepTail = true))
            closeEngine()
            late
        }
        if (failure == null) failure = finished.failure
        val recording = RecordingResult(
            id = session.request.id,
            frames = finished.frames,
            duration = durationOf(finished.frames, session.request),
            format = checkNotNull(session.format),
            files = finished.files,
            lostFrames = finished.lostFrames,
            preRollFrames = finished.preRollFrames,
        )
        return gate.exclusive {
            try {
                session.microphone?.let(owners::release)
                // Commit: the files are this recording's now, until the next prepare or release.
                for ((path, claim) in session.claims) {
                    OutputPathOwners.commit(path, claim)
                    OutputPathOwners.finalized(claim)
                }
                if (released) releaseClaims(session.claims) else keptClaims = session.claims.toMap()
                if (!released) {
                    _elapsed.value = durationOf(finished.frames - finished.preRollFrames, session.request)
                    _input.value = null
                    _processing.value = null
                }
                val thrown: Throwable? = failure
                when {
                    thrown != null -> {
                        val error = RecorderError.EngineFailure(RecorderOperation.STOP, thrown)
                        if (!released) _state.value = RecorderState.Failed(error, recording)
                        RecorderResult.Failure(error)
                    }
                    else -> {
                        if (!released) {
                            _state.value = if (reason == null) {
                                RecorderState.Completed(recording)
                            } else {
                                RecorderState.Interrupted(recording, reason)
                            }
                        }
                        RecorderResult.Success(recording)
                    }
                }
            } finally {
                endFinalize(done)
            }
        }
    }

    /** The system ended the recording. Lock held; the slow part runs off it. */
    private fun endBySystem(session: Session, reason: InterruptionReason) {
        val state: RecorderState = _state.value
        val done: CompletableDeferred<Unit> = takeOver(session)
        launchUnrefusable {
            if (state is RecorderState.Ready || state is RecorderState.Armed) {
                // Nothing was recorded, so there is nothing to keep.
                discardSession(session, keepExisting = false)
                gate.exclusive {
                    val empty = RecordingResult(
                        session.request.id, 0, Duration.ZERO, checkNotNull(session.format), emptyList(), 0,
                    )
                    if (!released) _state.value = RecorderState.Interrupted(empty, reason)
                    endFinalize(done)
                }
            } else {
                finishRecording(session, done, reason)
            }
        }
    }

    // --- What the engine reports ---

    /** Lock held. */
    private fun onEngineEvent(session: Session, event: EngineEvent) {
        if (released || finalizing != null) return
        if (current !== session) {
            if (_state.value == RecorderState.Preparing && session.token == generation) session.early += event
            return
        }
        val state: RecorderState = _state.value
        val capturing: Boolean =
            state is RecorderState.Recording || state is RecorderState.WaitingForSound
        when (event) {
            is EngineEvent.Interrupted -> onInterrupted(session, state, event.reason)
            is EngineEvent.InterruptionEnded -> onInterruptionEnded(session, state, event.shouldResume)
            is EngineEvent.Silenced -> {
                session.silenced = event.silenced
                if (!event.silenced) {
                    stopSilence(session)
                } else if (capturing && silenceActs(session)) {
                    debounceSilence(session)
                }
            }

            is EngineEvent.InPhoneCall -> if (session.inCall != event.active) {
                session.inCall = event.active
                // The other rule applies from here on, with a grace of its own.
                if (session.silenced) {
                    stopSilence(session)
                    if (capturing && silenceActs(session)) debounceSilence(session)
                }
            }

            EngineEvent.DeviceLost -> when (session.request.interruptions.inputLost) {
                InterruptionAction.STOP -> endBySystem(session, InterruptionReason.InputDeviceLost)
                InterruptionAction.PAUSE -> when {
                    capturing -> pauseBySystem(session, InterruptionReason.InputDeviceLost)
                    state is RecorderState.Paused -> session.pausedByRule = true
                }

                InterruptionAction.CONTINUE -> Unit
            }

            // Before the start a pausing rule acts as CONTINUE, which has nothing to go on with here.
            is EngineEvent.InputGone -> {
                val waits: Boolean = session.request.interruptions.inputLost == InterruptionAction.PAUSE &&
                    (state is RecorderState.Paused || capturing && session.pausedByRule)
                if (!waits) endBySystem(session, InterruptionReason.EngineDied(event.platformCode))
            }

            is EngineEvent.Died -> endBySystem(session, InterruptionReason.EngineDied(event.platformCode))
            is EngineEvent.InputChanged -> _input.value = event.input
            is EngineEvent.ProcessingChanged -> _processing.value = event.applied
            EngineEvent.FirstAudio, EngineEvent.ExtensionFileFailed, is EngineEvent.Restarted,
            is EngineEvent.OutputChanged,
            -> Unit
        }
    }

    /** Lock held. */
    private fun onInterrupted(session: Session, state: RecorderState, reason: InterruptionReason) {
        session.interruptionEpoch++
        val capturing: Boolean = state is RecorderState.Recording || state is RecorderState.WaitingForSound
        // A failed engine and an ended capture leave nothing to continue with.
        val continuable: Boolean = reason is InterruptionReason.AudioSessionInterrupted ||
            reason == InterruptionReason.BuiltInMicrophoneMuted ||
            reason == InterruptionReason.MicrophoneSilenced
        var action: InterruptionAction = if (continuable) {
            session.request.interruptions.ruleFor(session.inCall)
        } else {
            InterruptionAction.STOP
        }
        // Before the start there is nothing to pause.
        if (action == InterruptionAction.PAUSE &&
            (state is RecorderState.Ready || state is RecorderState.Armed)
        ) {
            action = InterruptionAction.CONTINUE
        }
        if (action == InterruptionAction.STOP) {
            // A silenced microphone ends only a recording that captures.
            if (reason != InterruptionReason.MicrophoneSilenced || capturing) endBySystem(session, reason)
            return
        }
        session.interruptedBy = reason
        session.resumedByApp = false
        if (action != InterruptionAction.PAUSE) return
        if (capturing) pauseBySystem(session, reason) else session.pausedByRule = true
    }

    /**
     * Lock held. Not from here: the reporting thread may hold locks of the engine. A pause of the app meanwhile wins;
     * an engine that will not pause ends the recording.
     */
    private fun pauseBySystem(session: Session, reason: InterruptionReason) {
        // Already now: the end of another interruption may arrive before the pause is made.
        session.pausedByRule = true
        val pauses: Long = session.pauseToken
        timers.launch {
            gate.exclusive {
                if (released || finalizing != null || current !== session || pauses != session.pauseToken) {
                    return@exclusive
                }
                val state: RecorderState = _state.value
                if (state !is RecorderState.Recording && state !is RecorderState.WaitingForSound) return@exclusive
                val paused: RecorderResult<Unit> =
                    pauseNow(session, waiting = state is RecorderState.WaitingForSound)
                if (paused is RecorderResult.Failure) endBySystem(session, reason)
            }
        }
    }

    private fun silenceActs(session: Session): Boolean = engine.silenceEndsRecording &&
        session.request.interruptions.ruleFor(session.inCall) != InterruptionAction.CONTINUE

    /** Lock held. */
    private fun onInterruptionEnded(session: Session, state: RecorderState, shouldResume: Boolean) {
        val reason: InterruptionReason = session.interruptedBy ?: return
        session.interruptedBy = null
        // The app resumes a paused recording itself, whatever the system advises.
        if (session.pausedByRule) {
            session.messages.trySend(PipelineMessage.InterruptionEnded(resumed = false))
            return
        }
        // It did so already: the advice is moot, and only what the recording does now is told.
        if (session.resumedByApp) {
            val records: Boolean = state is RecorderState.Recording || state is RecorderState.WaitingForSound
            if (records) session.messages.trySend(PipelineMessage.ExpectInterruptionGap)
            session.messages.trySend(PipelineMessage.InterruptionEnded(resumed = records))
            return
        }
        if (!shouldResume) {
            endBySystem(session, reason)
            return
        }
        if (state is RecorderState.Paused) {
            // The app paused meanwhile; its own resume() reopens the input.
            session.messages.trySend(PipelineMessage.InterruptionEnded(resumed = false))
            return
        }
        session.messages.trySend(PipelineMessage.ExpectInterruptionGap)
        if (state is RecorderState.Ready) {
            session.messages.trySend(PipelineMessage.InterruptionEnded(resumed = true))
            return
        }
        // Not from here: this may run on the thread that reported the event, under locks of the engine, and
        // resume() may wait for a thread that needs them.
        val interruption: Long = session.interruptionEpoch
        val pauses: Long = session.pauseToken
        timers.launch { gate.exclusive { resumeAfterInterruption(session, reason, interruption, pauses) } }
    }

    /** Lock held, on a coroutine of the recorder. */
    private fun resumeAfterInterruption(
        session: Session,
        reason: InterruptionReason,
        interruption: Long,
        pauses: Long,
    ) {
        // A new interruption has its own end.
        if (released || finalizing != null || current !== session || interruption != session.interruptionEpoch) return
        if (_state.value is RecorderState.Paused) {
            session.messages.trySend(PipelineMessage.InterruptionEnded(resumed = false))
            return
        }
        // A pause and resume of the app meanwhile has reopened the input already.
        if (pauses == session.pauseToken) {
            val resumed: EngineCallResult = engineCall(RecorderOperation.RESUME) { engine.resume() }
            if (resumed is EngineCallResult.Failure) {
                endBySystem(session, reason)
                return
            }
        }
        session.messages.trySend(PipelineMessage.InterruptionEnded(resumed = true))
    }

    // --- Timers ---

    /** Lock held. */
    private fun debounceSilence(session: Session) {
        if (session.silence != null) return
        val epoch: Long = session.silenceEpoch
        session.silence = timers.launch {
            delay(session.request.silencedGrace)
            gate.submit {
                if (released || finalizing != null || current !== session || epoch != session.silenceEpoch) {
                    return@submit
                }
                val state: RecorderState = _state.value
                if (state is RecorderState.Recording || state is RecorderState.WaitingForSound) {
                    session.messages.trySend(
                        PipelineMessage.Interrupted(InterruptionReason.MicrophoneSilenced),
                    )
                    if (session.request.interruptions.ruleFor(session.inCall) == InterruptionAction.PAUSE) {
                        session.interruptedBy = InterruptionReason.MicrophoneSilenced
                        session.resumedByApp = false
                        pauseBySystem(session, InterruptionReason.MicrophoneSilenced)
                    } else {
                        endBySystem(session, InterruptionReason.MicrophoneSilenced)
                    }
                }
            }
        }
    }

    private fun stopSilence(session: Session) {
        session.silenceEpoch++
        session.silence?.cancel()
        session.silence = null
    }

    /** Lock held. Looks at the free space of every output directory while recording. */
    private fun startWatchdog(session: Session) {
        session.watchdog?.cancel()
        val reserve: Long = freeSpaceReserveBytes(session.request.minimumFreeSpaceBytes) ?: return
        if (session.directories.isEmpty() || session.storageLow) return
        val directories: List<String> = session.directories.toList()
        val since: TimeMark = session.spaceChecked
        val epoch: Long = session.watchdogEpoch
        session.watchdog = timers.launch {
            var last: TimeMark = since
            var low = false
            while (!low) {
                // Counted from the last look, so pausing often does not put the check off for ever.
                delay(freeSpacePollInterval - last.elapsedNow())
                val mark: TimeMark = timeSource.markNow()
                last = mark
                low = directories.any { fileSystem.freeSpaceBytes(it) in 0 until reserve }
                val isLow: Boolean = low
                gate.submit {
                    session.spaceChecked = mark
                    if (isLow && !released && current === session && finalizing == null &&
                        epoch == session.watchdogEpoch && !session.storageLow
                    ) {
                        session.storageLow = true
                        session.messages.trySend(PipelineMessage.StorageLow)
                    }
                }
            }
        }
    }

    /** Lock held. */
    private fun stopTimers(session: Session) {
        session.watchdogEpoch++
        session.watchdog?.cancel()
        session.watchdog = null
        stopSilence(session)
    }

    // --- Helpers ---

    private fun isArmed(request: RecordingRequest): Boolean =
        request.preRoll > Duration.ZERO || request.trigger is StartTrigger.OnSound

    /** The audio kept before recording begins that reaches the outputs in one go; zero without pre-roll. */
    private fun burstOf(request: RecordingRequest): Duration {
        val trigger: StartTrigger.OnSound? = request.trigger as? StartTrigger.OnSound
        if (request.preRoll == Duration.ZERO && trigger == null) return Duration.ZERO
        return request.preRoll + (trigger?.hold ?: Duration.ZERO) + request.level.window
    }

    /** [StreamOutput.bufferedChunks] on top of the chunks of the pre-roll and trigger burst, of each track. */
    private fun chunkCapacityOf(request: RecordingRequest): Int {
        val buffered: Int = request.outputs.stream?.bufferedChunks ?: return 0
        val burst: Duration = burstOf(request)
        if (burst == Duration.ZERO) return buffered
        val tracks: Int = if (request.sources.layout == TrackLayout.Separate) 2 else 1
        // Two chunks of margin for the partial ones at both ends.
        val chunks: Long = (ceil(burst / request.format.chunkDuration).toLong() + 2) * tracks
        return (buffered + chunks).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private fun levelCapacityOf(request: RecordingRequest): Int =
        LEVEL_BUFFER + ceil(burstOf(request) / request.level.window).toInt()

    private fun pcmOf(request: RecordingRequest): PcmFormat =
        PcmFormat(request.format.sampleRate, request.format.channelCount, request.format.sampleFormat)

    private fun durationOf(frames: Long, request: RecordingRequest): Duration =
        (frames.toDouble() / request.format.sampleRate).seconds

    private fun reasonOf(answer: Support): Unsupported =
        (answer as? Support.No)?.reason ?: Unsupported(UnsupportedCode.UNSUPPORTED_RUNTIME)

    private fun releasedFailure(operation: RecorderOperation): RecorderResult.Failure =
        RecorderResult.Failure(RecorderError.AlreadyReleased(operation))

    private fun illegal(state: RecorderState, operation: RecorderOperation): RecorderResult.Failure =
        RecorderResult.Failure(RecorderError.IllegalState(state, operation))

    private companion object {
        const val LEVEL_BUFFER = 64
        const val EVENT_BUFFER = 256
        val SUCCESS: RecorderResult<Unit> = RecorderResult.Success(Unit)
    }
}


/** How often, at most, the watchdog looks at free space while recording. */
internal val DEFAULT_FREE_SPACE_POLL_INTERVAL: Duration = 2.seconds

/** Engine blocks that may wait for the pipeline: a few seconds of audio at platform block sizes. */
internal const val DEFAULT_INGEST_CAPACITY: Int = 256

/** The smallest reserve the watchdog keeps free for finalizing files. */
internal const val MIN_FREE_SPACE_RESERVE_BYTES: Long = 2L * 1024 * 1024

/**
 * What the watchdog keeps free while recording: half the configured minimum, at least 2 MiB, never more than the
 * minimum itself; `null` when the minimum is 0, which switches storage checking off.
 */
internal fun freeSpaceReserveBytes(minimumFreeSpaceBytes: Long): Long? {
    if (minimumFreeSpaceBytes == 0L) return null
    return (minimumFreeSpaceBytes / 2)
        .coerceAtLeast(MIN_FREE_SPACE_RESERVE_BYTES)
        .coerceAtMost(minimumFreeSpaceBytes)
}
