package io.github.jamal_wia.kmptoolkit.audio.recorder

import kotlin.time.Duration

/**
 * What a finished recording produced.
 *
 * @param frames frames recorded, pre-roll included.
 * @param lostFrames frames of the recording that were lost.
 * @since 8.0.0
 */
public class RecordingResult(
    public val id: RecordingId,
    public val frames: Long,
    public val duration: Duration,
    public val format: ActualFormat,
    public val files: List<RecordedFile>,
    public val lostFrames: Long,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is RecordingResult && id == other.id && frames == other.frames &&
            duration == other.duration && format == other.format && files == other.files &&
            lostFrames == other.lostFrames

    override fun hashCode(): Int = listOf(id, frames, duration, format, files, lostFrames).hashCode()

    override fun toString(): String =
        "RecordingResult(id=$id, frames=$frames, duration=$duration, format=$format, files=$files, " +
            "lostFrames=$lostFrames)"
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
