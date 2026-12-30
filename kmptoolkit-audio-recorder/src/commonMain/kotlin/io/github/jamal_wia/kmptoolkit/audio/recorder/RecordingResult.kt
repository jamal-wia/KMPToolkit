package io.github.jamal_wia.kmptoolkit.audio.recorder

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What a finished recording produced.
 *
 * @param frames frames recorded, pre-roll included.
 * @param lostFrames frames of the recording that were lost.
 * @param preRollFrames frames of [frames] kept from before [AudioRecorder.start] (or before the sound that fired
 *   the trigger): the position where the recording "started" in every file. [AudioRecorder.elapsed] counts from
 *   there.
 * @since 8.0.0
 */
public class RecordingResult(
    public val id: RecordingId,
    public val frames: Long,
    public val duration: Duration,
    public val format: ActualFormat,
    public val files: List<RecordedFile>,
    public val lostFrames: Long,
    public val preRollFrames: Long = 0,
) {
    /** [preRollFrames] as time. */
    public val preRoll: Duration get() = (preRollFrames.toDouble() / format.requested.sampleRate).seconds

    override fun equals(other: Any?): Boolean =
        this === other || other is RecordingResult && id == other.id && frames == other.frames &&
            duration == other.duration && format == other.format && files == other.files &&
            lostFrames == other.lostFrames && preRollFrames == other.preRollFrames

    override fun hashCode(): Int = listOf(id, frames, duration, format, files, lostFrames, preRollFrames).hashCode()

    override fun toString(): String =
        "RecordingResult(id=$id, frames=$frames, duration=$duration, format=$format, files=$files, " +
            "lostFrames=$lostFrames, preRollFrames=$preRollFrames)"
}

/**
 * A file a recording wrote, or one part of it.
 *
 * @param part 1 for the first or only part.
 * @param track 0, or 1 for the device audio of separate tracks.
 * @param startFrame position of the first frame of the file in the recording.
 * @param complete false when the file holds less than was recorded for it; [error] says why.
 * @since 8.0.0
 */
public class RecordedFile(
    public val output: OutputId,
    public val path: String,
    public val part: Int,
    public val track: Int,
    public val startFrame: Long,
    public val frames: Long,
    public val complete: Boolean,
    public val error: OutputError?,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is RecordedFile && output == other.output && path == other.path &&
            part == other.part && track == other.track && startFrame == other.startFrame &&
            frames == other.frames && complete == other.complete && error == other.error

    override fun hashCode(): Int =
        listOf(output, path, part, track, startFrame, frames, complete, error).hashCode()

    override fun toString(): String =
        "RecordedFile(output=$output, path=$path, part=$part, track=$track, startFrame=$startFrame, " +
            "frames=$frames, complete=$complete, error=$error)"
}

/**
 * A file a recording is going to write.
 *
 * @since 8.0.0
 */
public class PlannedFile(
    public val output: OutputId,
    public val path: String,
    public val track: Int,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is PlannedFile && output == other.output && path == other.path && track == other.track

    override fun hashCode(): Int = 31 * (31 * output.hashCode() + path.hashCode()) + track

    override fun toString(): String = "PlannedFile(output=$output, path=$path, track=$track)"
}
