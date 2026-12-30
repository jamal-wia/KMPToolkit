package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.ActualInput
import io.github.jamal_wia.kmptoolkit.audio.recorder.AppliedProcessing
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.CapturePrecision
import io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionReason
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderError
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.SupportReport
import io.github.jamal_wia.kmptoolkit.audio.recorder.Toggle
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import kotlinx.coroutines.flow.StateFlow

/**
 * Microphone permission as the platform reports it; [UNKNOWN] on desktop.
 *
 * @since 8.0.0
 */
@ToolkitInternalApi
public enum class PermissionState { GRANTED, DENIED, NOT_DETERMINED, UNKNOWN }

/**
 * The platform input, reduced to the calls the recorder needs. An engine decides no policy and reports only what the
 * platform tells it.
 *
 * Calls come in this order, from one caller at a time:
 * - [open] opens the platform input; no audio is delivered yet. A refused open leaves nothing open.
 * - [start] makes audio flow. The recorder calls it from its own start, or already at prepare when the request has
 *   pre-roll or a trigger.
 * - [pause] stops delivery; with [io.github.jamal_wia.kmptoolkit.audio.recorder.PauseBehavior.RELEASE_INPUT] in
 *   `spec.request` the engine also releases the platform input, with `KEEP_INPUT` it keeps it open. [resume] continues,
 *   reopening where needed. Blocks already in flight may still arrive after [pause]; the recorder discards them.
 * - [stop] ends delivery: nothing reaches the sink after it returns. A stopped engine is not started again.
 * - A request given to [support] and [open] never carries [Toggle.IF_AVAILABLE]: the recorder decides those first, so an
 *   engine only sees [Toggle.ON] and [Toggle.OFF].
 * - [close] releases everything. [stop] and [close] may be called in any state and repeatedly; after [close] the engine
 *   may be opened again.
 *
 * @since 8.0.0
 */
@ToolkitInternalApi
public interface AudioInputEngine {
    /** Never requests the permission. */
    public fun permission(): PermissionState

    public suspend fun support(request: RecordingRequest): SupportReport

    /** Opens the platform input or inputs and pushes audio and events to [sink], from any thread, until [close]. */
    public suspend fun open(spec: EngineOpenSpec, sink: EngineSink): EngineOpenResult

    public fun start(): EngineCallResult

    public fun pause(): EngineCallResult

    public fun resume(): EngineCallResult

    /** Idempotent, never throws. */
    public fun stop()

    /** Idempotent, never throws. */
    public fun close()

    public val devices: StateFlow<List<AudioDeviceInfo>>

    /**
     * Whether [EngineEvent.Silenced] of this engine is the platform's word, which
     * [io.github.jamal_wia.kmptoolkit.audio.recorder.InterruptionPolicy.STOP] ends a recording on. `false` where the
     * engine only guesses silence from the signal: it is then reported and never ends a recording.
     */
    public val silenceEndsRecording: Boolean
        get() = true
}

/**
 * What to open.
 *
 * @param generation token the engine passes back to the sink, so audio of an old session is discarded.
 * @since 8.0.0
 */
@ToolkitInternalApi
public class EngineOpenSpec(
    public val request: RecordingRequest,
    public val generation: Long,
)

/**
 * Outcome of [AudioInputEngine.open].
 *
 * @since 8.0.0
 */
@ToolkitInternalApi
public sealed interface EngineOpenResult {
    public class Opened(
        public val format: ActualFormat,
        public val input: ActualInput?,
        public val processing: AppliedProcessing,
        /** Where playback goes now; null where the platform does not tell. */
        public val output: AudioOutputKind? = null,
        /** What the engine did about other apps' audio after the system refused a best-effort wish; null as asked. */
        public val otherApps: OtherAppsAudio? = null,
    ) : EngineOpenResult

    public class Refused(public val error: RecorderError) : EngineOpenResult
}

/**
 * Outcome of a start, pause or resume of the engine.
 *
 * @since 8.0.0
 */
@ToolkitInternalApi
public sealed interface EngineCallResult {
    public data object Success : EngineCallResult

    public data class Failure(public val error: RecorderError) : EngineCallResult
}

/**
 * Where an engine delivers. Called from platform threads; never blocks.
 *
 * @since 8.0.0
 */
@ToolkitInternalApi
public interface EngineSink {
    /**
     * Audio of [track]. [buffer] holds [frames] interleaved frames from [offset] (an index into the array) and is
     * copied before this returns, so the engine may reuse it. [channelCount] is what [buffer] holds: an engine whose
     * source cannot deliver the requested count delivers its own, and the recorder converts it.
     *
     * A source the platform delivers nothing for while it is silent (device audio with nothing playing) delivers
     * zeros for that time or names it in [platformGapFrames]: positions would otherwise drift against the other track.
     *
     * @param captureTimeNanos when the first frame was captured, or null when unknown. Every engine of a platform uses
     *   the same monotonic clock: `CLOCK_MONOTONIC` on Android, host time on Apple platforms, the clock of
     *   `System.nanoTime` on desktop. Two sources are lined up by these times.
     * @param platformGapFrames frames the platform lost right before this block.
     */
    public fun onAudio(
        generation: Long,
        track: Int,
        buffer: FloatArray,
        offset: Int,
        frames: Int,
        channelCount: Int,
        precision: CapturePrecision,
        captureTimeNanos: Long?,
        platformGapFrames: Long,
    )

    /**
     * Something the platform reported about [track]; 0 for what belongs to no particular track
     * (interruption, processing).
     */
    public fun onEvent(generation: Long, track: Int, event: EngineEvent)
}

/**
 * What an engine reports on its own.
 *
 * @since 8.0.0
 */
@ToolkitInternalApi
public sealed interface EngineEvent {
    /** The first non-empty platform buffer after open, resume or restart. */
    public data object FirstAudio : EngineEvent

    public data class InputChanged(public val input: ActualInput) : EngineEvent

    /** Playback moved to another output. */
    public data class OutputChanged(public val output: AudioOutputKind) : EngineEvent

    public data class Silenced(public val silenced: Boolean) : EngineEvent

    public data class Interrupted(public val reason: InterruptionReason) : EngineEvent

    public data class InterruptionEnded(public val shouldResume: Boolean) : EngineEvent

    public data class ProcessingChanged(public val applied: AppliedProcessing) : EngineEvent

    /** The device that was recording, or the selected one, disappeared. */
    public data object DeviceLost : EngineEvent

    /**
     * Told after [DeviceLost], where the input is to pause for its loss and no other one can be opened: nothing records
     * until a resume opens anew. A recording that pauses, or is paused, waits for the app; any other has no input left
     * and ends as with [Died].
     *
     * @since 8.1.0
     */
    public data class InputGone(public val platformCode: Int?) : EngineEvent

    /**
     * A phone call began or ended, told before the event it explains. Only a platform that names a call says so.
     *
     * @since 8.1.0
     */
    public data class InPhoneCall(public val active: Boolean) : EngineEvent

    /** The engine restarted the input and [gapFrames] are missing. */
    public data class Restarted(public val gapFrames: Long) : EngineEvent

    /** A broadcast upload extension could not write one of its own files; the input goes on. */
    public data object ExtensionFileFailed : EngineEvent

    /** The input broke beyond use. */
    public data class Died(public val platformCode: Int?) : EngineEvent
}
