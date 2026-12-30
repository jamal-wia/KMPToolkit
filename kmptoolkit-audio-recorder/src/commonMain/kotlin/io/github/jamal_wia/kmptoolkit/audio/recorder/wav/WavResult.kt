package io.github.jamal_wia.kmptoolkit.audio.recorder.wav

import io.github.jamal_wia.kmptoolkit.files.FileError

/**
 * Outcome of a [WavWriter] operation.
 *
 * @since 8.0.0
 */
public sealed interface WavResult<out T> {
    public data class Success<out T>(public val value: T) : WavResult<T>

    public data class Failure(public val error: WavError) : WavResult<Nothing>
}

/** The value of a success, or `null`. */
public fun <T> WavResult<T>.getOrNull(): T? = (this as? WavResult.Success<T>)?.value

/** The error of a failure, or `null`. */
public fun <T> WavResult<T>.errorOrNull(): WavError? = (this as? WavResult.Failure)?.error

/**
 * Why a [WavWriter] operation failed.
 *
 * @since 8.0.0
 */
public sealed interface WavError {
    /** The file system refused. */
    public data class File(public val error: FileError) : WavError

    /** The write would make the data larger than [maxDataBytes]; nothing was written and the writer still works. */
    public data class SizeLimitReached(public val dataBytes: Long, public val maxDataBytes: Long) : WavError

    /** The writer was already finished or abandoned. */
    public data object Closed : WavError
}
