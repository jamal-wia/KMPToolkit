package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.Codec
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputError
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.files.FileWriter

/**
 * The encoders of a platform.
 *
 * @since 8.0.0
 */
@ToolkitInternalApi
public interface EncoderPort {
    public fun support(codec: Codec, format: PcmFormat): Support

    /**
     * Opens an encoder writing to [target], container included. FLAC and Opus/Ogg take [EncoderTarget.Writer]
     * (crash-safe page by page); AAC/M4A takes [EncoderTarget.Path] because the platform muxers own their file.
     * An Opus encoder that lives outside this module needs the recorder to expose its Ogg page writer as
     * `@ToolkitInternalApi`.
     */
    public fun open(codec: Codec, format: PcmFormat, target: EncoderTarget): EncoderResult<AudioEncoder>
}

/**
 * Where an encoder writes.
 *
 * @since 8.0.0
 */
@ToolkitInternalApi
public sealed interface EncoderTarget {
    public class Writer(public val writer: FileWriter) : EncoderTarget

    public class Path(public val path: String) : EncoderTarget
}

/**
 * Outcome of an encoder operation.
 *
 * @since 8.0.0
 */
@ToolkitInternalApi
public sealed interface EncoderResult<out T> {
    public data class Success<out T>(public val value: T) : EncoderResult<T>

    public data class Failure(public val error: OutputError) : EncoderResult<Nothing>
}

/**
 * One open encoder. One owner; not thread-safe.
 *
 * @since 8.0.0
 */
@ToolkitInternalApi
public interface AudioEncoder {
    /** Encodes [frames] interleaved frames from [offset], an index into [samples]. */
    public fun encode(samples: FloatArray, offset: Int, frames: Int): EncoderResult<Unit>

    /** Flushes, writes the trailer and keeps the file valid. */
    public fun finish(): EncoderResult<Unit>

    public fun abandon()
}
