package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import kotlin.time.Duration
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * The microphone and device-audio recorder: one recording at a time per instance, and one microphone owner per
 * process. A recording is prepared from a [RecordingRequest], started, optionally paused and resumed, and stopped;
 * every output declared in the request receives the same captured audio.
 *
 * | From \ Operation | `prepare` | `start` | `pause` | `resume` | `stop` | `cancel` |
 * |---|---|---|---|---|---|---|
 * | Idle, Completed | yes | no | no | no | no | no |
 * | Preparing | no | no | no | no | no | no |
 * | Ready, Armed | yes | yes | no | no | no | yes |
 * | Recording, WaitingForSound | no | no | yes | no | yes | yes |
 * | Paused | no | no | no | yes, to Recording, or to WaitingForSound when paused there | yes | yes |
 * | Interrupted | yes | no | no | no | returns the result | yes |
 * | Failed | yes | no | no | no | no | with a partial result |
 * | Released | no | no | no | no | no | no |
 *
 * An illegal call returns [RecorderError.IllegalState] and changes nothing. The system can end a recording on its
 * own: [state] then moves to [RecorderState.Interrupted]; when that happens before `start`, the result is empty.
 * [state] can publish [RecorderState.Paused] twice, the second time with the exact elapsed. Nothing is thrown except
 * [IllegalArgumentException] from request constructors and `CancellationException`.
 *
 * Operations may be called from any thread, since transitions are serialised, but call them one at a time in the
 * order you mean. The flows can be collected from anywhere. The caller owns the recorder and
 * calls [release] once. This library declares no permission and requests none, except on a macOS
 * desktop with the native host (JDK 22+), where [prepare] asks while the permission is undecided.
 *
 * @since 8.0.0
 */
@SubclassOptInRequired(ToolkitInheritanceApi::class)
public interface AudioRecorder : AutoCloseable {
    /** Lifecycle position. Starts at [RecorderState.Idle]. */
    public val state: StateFlow<RecorderState>

    /**
     * Audio recorded into the current recording, counted in frames: it excludes pauses and pre-roll, includes lost
     * audio, and keeps the final value after the recording ends. [RecordingResult.duration] includes the pre-roll.
     * The sound that fired a [StartTrigger.OnSound] is not pre-roll.
     */
    public val elapsed: StateFlow<Duration>

    /**
     * Peak level `0f..1f` of the last level window while recording or while waiting for sound, `0f` otherwise.
     * [levelReadings] carries recorded audio only.
     */
    public val level: StateFlow<Float>

    /**
     * Every level window as a reading with its position. Hot; a collector more than 64 readings behind, on top of
     * the windows of the pre-roll, loses the oldest.
     */
    public val levelReadings: Flow<LevelReading>

    /** The microphone in use, `null` when there is none. */
    public val input: StateFlow<ActualInput?>

    /** The processing applied to the input, `null` when nothing is prepared. */
    public val processing: StateFlow<AppliedProcessing?>

    /**
     * The live stream of all recordings. Hot; it never completes. A collector gets only what is produced after it
     * started collecting: use [PreparedRecording.audio] to get one recording from its first frame to its end.
     * Each collector has its own buffer of [StreamOutput.bufferedChunks], on top of the chunks of the pre-roll; a
     * slow collector loses the oldest chunks and the next chunk it receives says how many frames it lost
     * ([AudioChunk.droppedFrames]). Chunks flow only for recorded audio, pre-roll included. The last, shorter chunk
     * is produced by [stop]; [cancel] discards what a collector has not taken. Empty when the request has no
     * [RecordingOutputs.stream]. With several collectors every collector gets the same array: treat it as read-only.
     */
    public val audio: Flow<AudioChunk>

    /**
     * Everything that happens to the recording, in order, each with its frame position. Hot; a collector that falls
     * 256 events behind loses the oldest and receives [RecordingEvent.EventsLost] next.
     */
    public val events: Flow<RecordingEvent>

    /**
     * What [prepare] would answer for [request], asked of this recorder's own configuration (its encoders and session
     * ownership included); it opens nothing and changes nothing. [AudioInputs.support] answers the same for the
     * configuration it was created with.
     */
    public suspend fun support(request: RecordingRequest): SupportReport

    /**
     * Checks permission, request support, the microphone owner and the directories and free space of the outputs;
     * opens the input and the outputs. Ends in [RecorderState.Ready], or [RecorderState.Armed] when the request has
     * pre-roll or a trigger. A failure leaves nothing open and no file behind.
     */
    public suspend fun prepare(request: RecordingRequest): RecorderResult<PreparedRecording>

    /** To [RecorderState.Recording], or [RecorderState.WaitingForSound]. The pre-roll is recorded first. */
    public fun start(): RecorderResult<Unit>

    /** To [RecorderState.Paused]; see [PauseBehavior]. A pause is not a loss: positions continue. */
    public fun pause(): RecorderResult<Unit>

    /** Continues after [pause]. A refusal is a typed failure and the state stays [RecorderState.Paused]. */
    public fun resume(): RecorderResult<Unit>

    /**
     * Finishes every output and closes the input. Nothing new is produced after it returns; chunks a collector has
     * not taken yet are still delivered to it, the last one ending at [RecordingResult.frames].
     */
    public suspend fun stop(): RecorderResult<RecordingResult>

    /** Abandons the recording: closes the input and deletes every file it created. */
    public suspend fun cancel(): RecorderResult<Unit>

    /**
     * Permanently disposes. An active recording is stopped and its files kept; their last writes may complete just
     * after this returns, so call [stop] first when the file is needed at once. A [prepare] of the same explicit
     * path by another recorder waits until they are complete. Idempotent, never throws.
     */
    public fun release()

    /** [release], so that a recorder works with `use`. */
    override fun close(): Unit = release()
}

/**
 * What [AudioRecorder] opened for a request.
 *
 * @param input the microphone in use; null when the sources contain no microphone.
 * @param files the first part of each file output.
 * @param output where playback goes now; null where the platform does not tell. A later change is
 *   [RecordingEvent.OutputChanged].
 * @param audio the live stream of this recording, null when the request has no [RecordingOutputs.stream]. It buffers
 *   from [AudioRecorder.prepare], so nothing is lost before it is collected, and completes after the last chunk
 *   once the recording ends by [AudioRecorder.stop], [AudioRecorder.cancel] (which discards what was not taken),
 *   [AudioRecorder.release], an interruption or a failure. It has one buffer and takes one collector at a time: a
 *   second concurrent collection fails with [IllegalStateException], so use [AudioRecorder.audio] for several. A collector more than
 *   [StreamOutput.bufferedChunks] behind, on top of the pre-roll, loses the oldest chunks
 *   ([AudioChunk.droppedFrames]). Not part of [equals].
 * @param otherApps what was asked of the platform about other apps' audio: the request's [PlaybackPolicy], the default
 *   without one, or [OtherAppsAudio.MIX] where a best-effort wish could not be met. Null where the app manages the
 *   audio session itself.
 * @since 8.0.0
 */
public class PreparedRecording(
    public val id: RecordingId,
    public val format: ActualFormat,
    public val input: ActualInput?,
    public val processing: AppliedProcessing,
    public val files: List<PlannedFile>,
    public val output: AudioOutputKind? = null,
    public val audio: Flow<AudioChunk>? = null,
    public val otherApps: OtherAppsAudio? = null,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is PreparedRecording && id == other.id && format == other.format &&
            input == other.input && processing == other.processing && files == other.files &&
            output == other.output && otherApps == other.otherApps

    override fun hashCode(): Int = listOf(id, format, input, processing, files, output, otherApps).hashCode()

    override fun toString(): String =
        "PreparedRecording(id=$id, format=$format, input=$input, processing=$processing, files=$files, output=$output, " +
            "otherApps=$otherApps)"
}
