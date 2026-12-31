@file:OptIn(ToolkitInheritanceApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.testing

import io.github.jamal_wia.kmptoolkit.audio.recorder.CaptureOption
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.SupportReport
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.Applied
import io.github.jamal_wia.kmptoolkit.audio.recorder.AppliedProcessing
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioChunk
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.audio.recorder.EncodedOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.FileOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.LevelReading
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputError
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputId
import io.github.jamal_wia.kmptoolkit.audio.recorder.PlannedFile
import io.github.jamal_wia.kmptoolkit.audio.recorder.PlaybackPolicy
import io.github.jamal_wia.kmptoolkit.audio.recorder.PreparedRecording
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordedFile
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderOperation
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderState
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingEvent
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.StartTrigger
import io.github.jamal_wia.kmptoolkit.audio.recorder.WavOutput
import io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi
import io.github.jamal_wia.kmptoolkit.files.Paths
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow

private const val BUFFER: Int = 256

/**
 * An [AudioRecorder] that touches no microphone and no file, for testing the code that drives one. The test plays the
 * platform: [emitChunk], [emitEvent], [simulateInterruption] and [simulateOutputFailure] do what a device would.
 *
 * Every call runs on the calling thread; it is meant for single-threaded tests.
 *
 * @param directory the absolute directory of the generated file paths.
 * @since 8.0.0
 */
public class FakeAudioRecorder(
    private val directory: String = DEFAULT_FAKE_DIRECTORY,
) : AudioRecorder {
    init {
        require(isAbsolutePath(directory)) { "directory must be an absolute path, was '$directory'" }
    }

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

    private val _levelReadings: MutableSharedFlow<LevelReading> = hotFlow()
    override val levelReadings: Flow<LevelReading> = _levelReadings.asSharedFlow()

    private val _audio: MutableSharedFlow<AudioChunk> = hotFlow()
    override val audio: Flow<AudioChunk> = _audio.asSharedFlow()

    /** [PreparedRecording.audio] of the recording under way; closed when that recording ends. */
    private var recordingAudio: Channel<AudioChunk>? = null

    private val _events: MutableSharedFlow<RecordingEvent> = hotFlow()
    override val events: Flow<RecordingEvent> = _events.asSharedFlow()

    /** What the fake answers to the permission check of [prepare]. */
    public var permissionGranted: Boolean = true

    /**
     * The answer of [support]; by default everything is supported. [prepare] refuses an explicit
     * [InputSignal] that [SupportReport.inputSignals] marks [Support.No] with
     * [RecorderError.UnsupportedCaptureOption], as the real recorder does.
     */
    public var supportReport: SupportReport = everythingSupported()

    /** The input the next [prepare] reports, with the signal that really opens ([ActualInput.signal]). */
    public var actualInput: ActualInput? = null

    private val failures: MutableMap<RecorderOperation, RecorderError> = mutableMapOf()
    private val _requests: MutableList<RecordingRequest> = mutableListOf()
    private val _deletedPaths: MutableList<String> = mutableListOf()

    /** Every request that reached [prepare], refused ones included. */
    public val requests: List<RecordingRequest> get() = _requests.toList()

    /** Files the real recorder would have deleted. */
    public val deletedPaths: List<String> get() = _deletedPaths.toList()

    /** How many times [release] did something: 0 or 1. */
    public var releaseCount: Int = 0
        private set

    private var request: RecordingRequest? = null
    private var files: List<PlannedFile> = emptyList()
    private val outputFailures: MutableMap<OutputId, OutputError> = mutableMapOf()
    private var frames: Long = 0

    /** Position of the device-audio track of separate tracks; [frames] is that of track 0. */
    private var deviceFrames: Long = 0
    private var scriptedResult: RecordingResult? = null
    private var pausedWhileWaiting: Boolean = false
    private var sequence: Long = 0

    /** The next call of [operation] fails with [error], after the state checks. */
    public fun failNext(operation: RecorderOperation, error: RecorderError) {
        failures[operation] = error
    }

    /** What the next successful [stop] returns instead of the result built from what was emitted. */
    public fun completeWith(result: RecordingResult) {
        scriptedResult = result
    }

    override suspend fun support(request: RecordingRequest): SupportReport = supportReport

    override suspend fun prepare(request: RecordingRequest): RecorderResult<PreparedRecording> {
        val current: RecorderState = _state.value
        if (current == RecorderState.Released) return released(RecorderOperation.PREPARE)
        when (current) {
            is RecorderState.Ready, is RecorderState.Armed -> discard()
            RecorderState.Idle, is RecorderState.Completed, is RecorderState.Interrupted, is RecorderState.Failed -> Unit
            else -> return illegal(current, RecorderOperation.PREPARE)
        }
        _requests += request
        reset()
        // Published as the real recorder does, although nothing here takes time.
        _state.value = RecorderState.Preparing
        val refusal: RecorderError? =
            if (!permissionGranted) {
                RecorderError.PermissionDenied
            } else {
                take(RecorderOperation.PREPARE) ?: unsupportedSignal(request)
            }
        if (refusal != null) return fail(refusal)
        this.request = request
        sequence++
        files = request.outputs.files.map { PlannedFile(it.id, it.path ?: generatePath(request, it), track = 0) }
        val applied = AppliedProcessing(Applied.OFF, Applied.OFF, Applied.OFF, Applied.OFF, systemMicrophoneMode = null)
        _input.value = actualInput
        _processing.value = applied
        val armed: Boolean = request.preRoll > Duration.ZERO || request.trigger is StartTrigger.OnSound
        _state.value = if (armed) RecorderState.Armed(request.id) else RecorderState.Ready(request.id)
        val audioOfRecording: Channel<AudioChunk>? = if (request.outputs.stream == null) {
            null
        } else {
            Channel(BUFFER, BufferOverflow.DROP_OLDEST)
        }
        recordingAudio = audioOfRecording
        return RecorderResult.Success(
            PreparedRecording(
                request.id, format(request), actualInput, applied, files,
                audio = audioOfRecording?.let { singleCollector(it) },
                otherApps = (request.playback ?: PlaybackPolicy()).otherApps,
            ),
        )
    }

    override fun start(): RecorderResult<Unit> {
        val current: RecorderState = _state.value
        if (current == RecorderState.Released) return released(RecorderOperation.START)
        if (current !is RecorderState.Ready && current !is RecorderState.Armed) {
            return illegal(current, RecorderOperation.START)
        }
        take(RecorderOperation.START)?.let { error ->
            discardFiles()
            return fail(error)
        }
        val request: RecordingRequest = checkNotNull(request)
        _state.value = if (request.trigger is StartTrigger.OnSound) {
            RecorderState.WaitingForSound(request.id)
        } else {
            RecorderState.Recording(request.id)
        }
        return SUCCESS
    }

    override fun pause(): RecorderResult<Unit> {
        val current: RecorderState = _state.value
        if (current == RecorderState.Released) return released(RecorderOperation.PAUSE)
        if (current !is RecorderState.Recording && current !is RecorderState.WaitingForSound) {
            return illegal(current, RecorderOperation.PAUSE)
        }
        take(RecorderOperation.PAUSE)?.let { return RecorderResult.Failure(it) }
        pausedWhileWaiting = current is RecorderState.WaitingForSound
        _level.value = 0f
        _state.value = RecorderState.Paused(checkNotNull(request).id, _elapsed.value)
        return SUCCESS
    }

    override fun resume(): RecorderResult<Unit> {
        val current: RecorderState = _state.value
        if (current == RecorderState.Released) return released(RecorderOperation.RESUME)
        if (current !is RecorderState.Paused) return illegal(current, RecorderOperation.RESUME)
        take(RecorderOperation.RESUME)?.let { return RecorderResult.Failure(it) }
        _state.value = if (pausedWhileWaiting) {
            RecorderState.WaitingForSound(current.id)
        } else {
            RecorderState.Recording(current.id)
        }
        return SUCCESS
    }

    override suspend fun stop(): RecorderResult<RecordingResult> {
        val current: RecorderState = _state.value
        if (current == RecorderState.Released) return released(RecorderOperation.STOP)
        if (current is RecorderState.Interrupted) return RecorderResult.Success(current.result)
        if (!current.isUnderWay()) return illegal(current, RecorderOperation.STOP)
        _level.value = 0f
        take(RecorderOperation.STOP)?.let { return fail(it, result()) }
        val result: RecordingResult = scriptedResult ?: result()
        scriptedResult = null
        endAudio(discard = false)
        _state.value = RecorderState.Completed(result)
        return RecorderResult.Success(result)
    }

    override suspend fun cancel(): RecorderResult<Unit> {
        val current: RecorderState = _state.value
        if (current == RecorderState.Released) return released(RecorderOperation.CANCEL)
        val finished: RecordingResult? = when (current) {
            is RecorderState.Interrupted -> current.result
            is RecorderState.Failed -> current.partial
            else -> null
        }
        when {
            current is RecorderState.Ready || current is RecorderState.Armed || current.isUnderWay() -> discard()
            finished != null -> {
                endAudio(discard = true)
                _deletedPaths += finished.files.map { it.path }
            }
            else -> return illegal(current, RecorderOperation.CANCEL)
        }
        reset()
        _state.value = RecorderState.Idle
        return SUCCESS
    }

    override fun release() {
        val current: RecorderState = _state.value
        if (current == RecorderState.Released) return
        releaseCount++
        if (current is RecorderState.Ready || current is RecorderState.Armed) discardFiles()
        endAudio(discard = false)
        reset()
        _state.value = RecorderState.Released
    }

    /**
     * Delivers audio of the microphone, as a device would while recording: advances [elapsed] and, when the request
     * asked for a stream, emits it on [audio]. Ignored, with `false`, unless the state is Recording.
     *
     * @param track 0 is the microphone or the only track, 1 the device audio of separate tracks; only track 0
     *   advances [elapsed].
     * @throws IllegalArgumentException when [samples] is not whole frames of the requested channel count, or [track]
     *   is not 0 or 1.
     */
    public fun emitChunk(samples: FloatArray, droppedFrames: Long = 0, track: Int = 0): Boolean {
        require(track == 0 || track == 1) { "track must be 0 or 1, was $track" }
        val request: RecordingRequest = request ?: return false
        if (_state.value !is RecorderState.Recording) return false
        val channels: Int = request.format.channelCount
        require(samples.size % channels == 0) { "samples must be whole frames, was ${samples.size}" }
        val start: Long = (if (track == 0) frames else deviceFrames) + droppedFrames
        val end: Long = start + samples.size / channels
        if (track == 0) {
            frames = end
            _elapsed.value = duration(frames, request)
        } else {
            deviceFrames = end
        }
        if (request.outputs.stream != null) {
            val chunk = AudioChunk(
                request.id, track, samples, channels, request.format.sampleRate, start, droppedFrames,
                captureTimeNanos = null,
            )
            _audio.tryEmit(chunk)
            recordingAudio?.trySend(chunk)
        }
        return true
    }

    /** Sends [event] to [events]; a TriggerFired also ends the wait for sound. */
    public fun emitEvent(event: RecordingEvent) {
        if (event is RecordingEvent.TriggerFired && _state.value is RecorderState.WaitingForSound) {
            _state.value = RecorderState.Recording(event.recordingId)
        }
        _events.tryEmit(event)
    }

    /** Publishes a level reading, ignored unless the state is Recording or WaitingForSound. */
    public fun emitLevel(reading: LevelReading) {
        val now: RecorderState = _state.value
        if (now !is RecorderState.Recording && now !is RecorderState.WaitingForSound) return
        _level.value = reading.normalized
        _levelReadings.tryEmit(reading)
    }

    /**
     * The system ends the recording for [reason].
     *
     * @return false when there was nothing to interrupt.
     */
    public fun simulateInterruption(reason: InterruptionReason): Boolean {
        val current: RecorderState = _state.value
        val prepared: Boolean = current is RecorderState.Ready || current is RecorderState.Armed
        if (!prepared && !current.isUnderWay()) return false
        val id = checkNotNull(request).id
        if (prepared) discardFiles()
        _level.value = 0f
        val result: RecordingResult = if (prepared) {
            RecordingResult(id, 0, Duration.ZERO, format(checkNotNull(request)), emptyList(), 0)
        } else {
            result()
        }
        endAudio(discard = false)
        _state.value = RecorderState.Interrupted(result, reason)
        _events.tryEmit(RecordingEvent.Interrupted(id, frames, reason))
        return true
    }

    /**
     * The system pauses the recording for [reason], as a rule of
     * [io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionAction.PAUSE] does: the event, then
     * [RecorderState.Paused], until the test resumes, stops or cancels.
     *
     * @return false when the recording is neither recording nor waiting for sound.
     * @since 8.1.0
     */
    public fun simulatePause(reason: InterruptionReason): Boolean {
        val current: RecorderState = _state.value
        if (current !is RecorderState.Recording && current !is RecorderState.WaitingForSound) return false
        _events.tryEmit(RecordingEvent.Interrupted(checkNotNull(request).id, frames, reason))
        val paused: RecorderResult<Unit> = pause()
        return paused is RecorderResult.Success
    }

    /**
     * The file output [output] fails with [error]; the recording goes on.
     *
     * @return false when no recording is under way or it has no such output.
     */
    public fun simulateOutputFailure(output: OutputId, error: OutputError): Boolean {
        if (!_state.value.isUnderWay() || files.none { it.output == output }) return false
        outputFailures[output] = error
        _events.tryEmit(RecordingEvent.OutputFailed(checkNotNull(request).id, frames, output, error))
        return true
    }

    private fun RecorderState.isUnderWay(): Boolean =
        this is RecorderState.Recording || this is RecorderState.Paused || this is RecorderState.WaitingForSound

    private fun result(): RecordingResult {
        val request: RecordingRequest = checkNotNull(request)
        val recorded: List<RecordedFile> = files.map { file ->
            val error: OutputError? = outputFailures[file.output]
            RecordedFile(file.output, file.path, part = 1, track = 0, startFrame = 0, frames, error == null, error)
        }
        return RecordingResult(request.id, frames, duration(frames, request), format(request), recorded, 0)
    }

    /** Completes [PreparedRecording.audio]; [discard] also throws away what was not taken. */
    private fun endAudio(discard: Boolean) {
        val channel: Channel<AudioChunk> = recordingAudio ?: return
        if (discard) {
            while (channel.tryReceive().isSuccess) continue
        }
        channel.close()
    }

    private fun discard() {
        endAudio(discard = true)
        discardFiles()
        _level.value = 0f
    }

    private fun discardFiles() {
        _deletedPaths += files.map { it.path }
        files = emptyList()
    }

    private fun reset() {
        frames = 0
        deviceFrames = 0
        files = emptyList()
        outputFailures.clear()
        pausedWhileWaiting = false
        _elapsed.value = Duration.ZERO
        _level.value = 0f
        _input.value = null
        _processing.value = null
    }

    private fun format(request: RecordingRequest): ActualFormat = ActualFormat(
        requested = request.format,
        deviceSampleRate = null,
        deviceChannelCount = null,
        capturePrecision = CapturePrecision.FLOAT32,
        resampledFrom = null,
    )

    private fun duration(frames: Long, request: RecordingRequest): Duration =
        (frames * 1_000_000_000L / request.format.sampleRate).nanoseconds

    private fun generatePath(request: RecordingRequest, output: FileOutput): String {
        val extension: String = when {
            output is WavOutput -> "wav"
            output is EncodedOutput -> output.codec::class.simpleName.orEmpty().lowercase()
            else -> "bin"
        }
        // The real join drops a trailing separator and collapses repeated ones.
        val joined: String = directory.replace(Regex("/{2,}"), "/").trimEnd('/')
        return "$joined/${request.storage.fileNamePrefix}_${sequence}_${output.id.value}.$extension"
    }

    private fun take(operation: RecorderOperation): RecorderError? = failures.remove(operation)

    private fun unsupportedSignal(request: RecordingRequest): RecorderError? {
        if (request.inputSignal == InputSignal.AUTO) return null
        val answer: Support.No = supportReport.inputSignals[request.inputSignal] as? Support.No ?: return null
        return RecorderError.UnsupportedCaptureOption(CaptureOption.INPUT_SIGNAL, answer.reason)
    }

    private fun released(operation: RecorderOperation): RecorderResult.Failure =
        RecorderResult.Failure(RecorderError.AlreadyReleased(operation))

    private fun illegal(state: RecorderState, operation: RecorderOperation): RecorderResult.Failure =
        RecorderResult.Failure(RecorderError.IllegalState(state, operation))

    private fun fail(error: RecorderError, partial: RecordingResult? = null): RecorderResult.Failure {
        endAudio(discard = false)
        _state.value = RecorderState.Failed(error, partial)
        return RecorderResult.Failure(error)
    }

    // path-hygiene-ignore: PH5 the fake's logical paths are POSIX-style; the host's own absolute form is covered by Paths.isAbsolute on the same line
    private fun isAbsolutePath(path: String): Boolean = path.startsWith('/') || Paths.isAbsolute(path)

    public companion object {
        /** The directory of generated paths when none is given. */
        public const val DEFAULT_FAKE_DIRECTORY: String = "/fake/recordings"

        private val SUCCESS: RecorderResult<Unit> = RecorderResult.Success(Unit)

        private fun <T> hotFlow(): MutableSharedFlow<T> =
            MutableSharedFlow(extraBufferCapacity = BUFFER, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    }
}

/** As the real [PreparedRecording.audio]: one collector at a time, the second fails. */
private fun singleCollector(channel: Channel<AudioChunk>): Flow<AudioChunk> {
    val collected: MutableStateFlow<Boolean> = MutableStateFlow(false)
    return flow {
        check(collected.compareAndSet(expect = false, update = true)) {
            "PreparedRecording.audio has one collector at a time; collect AudioRecorder.audio for several"
        }
        try {
            emitAll(channel.receiveAsFlow())
        } finally {
            collected.value = false
        }
    }
}
