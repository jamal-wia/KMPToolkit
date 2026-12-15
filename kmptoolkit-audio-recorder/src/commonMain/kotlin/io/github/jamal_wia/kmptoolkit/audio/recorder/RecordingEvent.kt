package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.audio.AudioOutputKind
import io.github.jamal_wia.kmptoolkit.files.FileError

/**
 * Something that happened to a recording, delivered in order with the frame position it belongs to.
 *
 * @since 8.0.0
 */
public sealed interface RecordingEvent {
    public val recordingId: RecordingId

    /** Frame position the event belongs to. */
    public val position: Long

    /** The input really delivers audio now: the first non-empty platform buffer after open, resume or restart. */
    public class InputStarted(
        override val recordingId: RecordingId,
        override val position: Long,
        public val input: ActualInput?,
        public val format: ActualFormat,
    ) : RecordingEvent {
        override fun equals(other: Any?): Boolean =
            this === other || other is InputStarted &&
                recordingId == other.recordingId &&
                position == other.position &&
                input == other.input &&
                format == other.format

        override fun hashCode(): Int = listOf(recordingId, position, input, format).hashCode()

        override fun toString(): String = "InputStarted(recordingId=$recordingId, position=$position, input=$input, format=$format)"
    }

    /** The recording moved to another input. */
    public class InputChanged(
        override val recordingId: RecordingId,
        override val position: Long,
        public val input: ActualInput,
    ) : RecordingEvent {
        override fun equals(other: Any?): Boolean =
            this === other || other is InputChanged &&
                recordingId == other.recordingId &&
                position == other.position &&
                input == other.input

        override fun hashCode(): Int = listOf(recordingId, position, input).hashCode()

        override fun toString(): String = "InputChanged(recordingId=$recordingId, position=$position, input=$input)"
    }

    /** Playback moved to another output while the recording held the microphone. */
    public class OutputChanged(
        override val recordingId: RecordingId,
        override val position: Long,
        public val output: AudioOutputKind,
    ) : RecordingEvent {
        override fun equals(other: Any?): Boolean =
            this === other || other is OutputChanged &&
                recordingId == other.recordingId &&
                position == other.position &&
                output == other.output

        override fun hashCode(): Int = listOf(recordingId, position, output).hashCode()

        override fun toString(): String = "OutputChanged(recordingId=$recordingId, position=$position, output=$output)"
    }

    /** The system silenced (true) or unsilenced the input; samples keep flowing as zeros. */
    public class InputSilenced(
        override val recordingId: RecordingId,
        override val position: Long,
        public val silenced: Boolean,
    ) : RecordingEvent {
        override fun equals(other: Any?): Boolean =
            this === other || other is InputSilenced &&
                recordingId == other.recordingId &&
                position == other.position &&
                silenced == other.silenced

        override fun hashCode(): Int = listOf(recordingId, position, silenced).hashCode()

        override fun toString(): String = "InputSilenced(recordingId=$recordingId, position=$position, silenced=$silenced)"
    }

    /** [frames] are missing at [position]; files and stream carry the gap. */
    public class AudioLost(
        override val recordingId: RecordingId,
        override val position: Long,
        public val track: Int,
        public val frames: Long,
        public val cause: LossCause,
    ) : RecordingEvent {
        override fun equals(other: Any?): Boolean =
            this === other || other is AudioLost &&
                recordingId == other.recordingId &&
                position == other.position &&
                track == other.track &&
                frames == other.frames &&
                cause == other.cause

        override fun hashCode(): Int = listOf(recordingId, position, track, frames, cause).hashCode()

        override fun toString(): String =
            "AudioLost(recordingId=$recordingId, position=$position, " +
                "track=$track, frames=$frames, cause=$cause)"
    }

    /** The system interrupted the recording. */
    public class Interrupted(
        override val recordingId: RecordingId,
        override val position: Long,
        public val reason: InterruptionReason,
    ) : RecordingEvent {
        override fun equals(other: Any?): Boolean =
            this === other || other is Interrupted &&
                recordingId == other.recordingId &&
                position == other.position &&
                reason == other.reason

        override fun hashCode(): Int = listOf(recordingId, position, reason).hashCode()

        override fun toString(): String = "Interrupted(recordingId=$recordingId, position=$position, reason=$reason)"
    }

    /** An interruption ended; [resumed] says whether recording continues. */
    public class InterruptionEnded(
        override val recordingId: RecordingId,
        override val position: Long,
        public val resumed: Boolean,
    ) : RecordingEvent {
        override fun equals(other: Any?): Boolean =
            this === other || other is InterruptionEnded &&
                recordingId == other.recordingId &&
                position == other.position &&
                resumed == other.resumed

        override fun hashCode(): Int = listOf(recordingId, position, resumed).hashCode()

        override fun toString(): String = "InterruptionEnded(recordingId=$recordingId, position=$position, resumed=$resumed)"
    }

    /** The applied processing changed. */
    public class ProcessingChanged(
        override val recordingId: RecordingId,
        override val position: Long,
        public val applied: AppliedProcessing,
    ) : RecordingEvent {
        override fun equals(other: Any?): Boolean =
            this === other || other is ProcessingChanged &&
                recordingId == other.recordingId &&
                position == other.position &&
                applied == other.applied

        override fun hashCode(): Int = listOf(recordingId, position, applied).hashCode()

        override fun toString(): String = "ProcessingChanged(recordingId=$recordingId, position=$position, applied=$applied)"
    }

    /** The sound went quiet (true) or came back, by the request's LevelSettings. */
    public class SilenceChanged(
        override val recordingId: RecordingId,
        override val position: Long,
        public val silent: Boolean,
    ) : RecordingEvent {
        override fun equals(other: Any?): Boolean =
            this === other || other is SilenceChanged &&
                recordingId == other.recordingId &&
                position == other.position &&
                silent == other.silent

        override fun hashCode(): Int = listOf(recordingId, position, silent).hashCode()

        override fun toString(): String = "SilenceChanged(recordingId=$recordingId, position=$position, silent=$silent)"
    }

    /**
     * Hearing yourself stopped, or could not start again, although the recording goes on: the headphones or the output
     * were lost. It is tried again by the next resume.
     */
    public class MonitoringStopped(
        override val recordingId: RecordingId,
        override val position: Long,
    ) : RecordingEvent {
        override fun equals(other: Any?): Boolean =
            this === other || other is MonitoringStopped &&
                recordingId == other.recordingId &&
                position == other.position

        override fun hashCode(): Int = listOf(recordingId, position).hashCode()

        override fun toString(): String = "MonitoringStopped(recordingId=$recordingId, position=$position)"
    }

    /** The start trigger fired. */
    public class TriggerFired(
        override val recordingId: RecordingId,
        override val position: Long,
    ) : RecordingEvent {
        override fun equals(other: Any?): Boolean =
            this === other || other is TriggerFired &&
                recordingId == other.recordingId &&
                position == other.position

        override fun hashCode(): Int = listOf(recordingId, position).hashCode()

        override fun toString(): String = "TriggerFired(recordingId=$recordingId, position=$position)"
    }

    /**
     * A broadcast upload extension could not write one of its own WAV or FLAC files (iOS `BroadcastOutputs`), for
     * instance because the disk is full; the recording goes on. Told once per recording, and only while it records
     * from that broadcast.
     */
    public class ExtensionFileFailed(
        override val recordingId: RecordingId,
        override val position: Long,
    ) : RecordingEvent {
        override fun equals(other: Any?): Boolean =
            this === other || other is ExtensionFileFailed &&
                recordingId == other.recordingId &&
                position == other.position

        override fun hashCode(): Int = listOf(recordingId, position).hashCode()

        override fun toString(): String = "ExtensionFileFailed(recordingId=$recordingId, position=$position)"
    }

    /** An output failed; the stream and the other outputs continue. */
    public class OutputFailed(
        override val recordingId: RecordingId,
        override val position: Long,
        public val output: OutputId,
        public val error: OutputError,
    ) : RecordingEvent {
        override fun equals(other: Any?): Boolean =
            this === other || other is OutputFailed &&
                recordingId == other.recordingId &&
                position == other.position &&
                output == other.output &&
                error == other.error

        override fun hashCode(): Int = listOf(recordingId, position, output, error).hashCode()

        override fun toString(): String = "OutputFailed(recordingId=$recordingId, position=$position, output=$output, error=$error)"
    }

    /** A part of a split file output is complete and closed. */
    public class PartCompleted(
        override val recordingId: RecordingId,
        override val position: Long,
        public val output: OutputId,
        public val file: RecordedFile,
    ) : RecordingEvent {
        override fun equals(other: Any?): Boolean =
            this === other || other is PartCompleted &&
                recordingId == other.recordingId &&
                position == other.position &&
                output == other.output &&
                file == other.file

        override fun hashCode(): Int = listOf(recordingId, position, output, file).hashCode()

        override fun toString(): String = "PartCompleted(recordingId=$recordingId, position=$position, output=$output, file=$file)"
    }

    /** This collector fell behind and [count] events before this one were lost. */
    public class EventsLost(
        override val recordingId: RecordingId,
        override val position: Long,
        public val count: Long,
    ) : RecordingEvent {
        override fun equals(other: Any?): Boolean =
            this === other || other is EventsLost &&
                recordingId == other.recordingId &&
                position == other.position &&
                count == other.count

        override fun hashCode(): Int = listOf(recordingId, position, count).hashCode()

        override fun toString(): String = "EventsLost(recordingId=$recordingId, position=$position, count=$count)"
    }
}

/**
 * Why audio is missing.
 *
 * @since 8.0.0
 */
public enum class LossCause {
    PLATFORM_OVERRUN,
    ENGINE_RESTART,
    INTERRUPTION,
    INGEST_OVERFLOW,

    /**
     * One source of combined sources delivered nothing for a while, or started late; its positions hold silence.
     * Told once per stall, when the source is back or at stop.
     */
    SOURCE_STALLED,
}

/**
 * Why an output failed.
 *
 * @since 8.0.0
 */
public sealed interface OutputError {
    /** A file operation failed. */
    public data class File(public val error: FileError) : OutputError

    /** An encoder failed. */
    public data class Encoder(public val codec: String, public val platformCode: Int?) : OutputError

    /** The writer fell further behind than its backlog allows. */
    public data class Backlog(public val frames: Long) : OutputError

    /** Free space fell below the reserve of the request. */
    public data object StorageLow : OutputError

    /** A consumer's [AudioProcessor] threw. */
    public data class Processor(public val cause: Throwable) : OutputError
}
