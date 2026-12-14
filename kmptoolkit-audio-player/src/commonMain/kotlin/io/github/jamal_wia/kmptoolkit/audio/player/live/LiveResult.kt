package io.github.jamal_wia.kmptoolkit.audio.player.live

/**
 * Outcome of a [LiveAudioPlayer] operation.
 *
 * @since 8.0.0
 */
public sealed interface LiveResult<out T> {
    public data class Success<out T>(public val value: T) : LiveResult<T>

    public data class Failure(public val error: LivePlaybackError) : LiveResult<Nothing>
}

/** The value on success, `null` on failure. */
public fun <T> LiveResult<T>.getOrNull(): T? = when (this) {
    is LiveResult.Success -> value
    is LiveResult.Failure -> null
}

/** The error on failure, `null` on success. */
public fun <T> LiveResult<T>.errorOrNull(): LivePlaybackError? = when (this) {
    is LiveResult.Success -> null
    is LiveResult.Failure -> error
}

/** Whether this is a [LiveResult.Success]. */
public val LiveResult<*>.isSuccess: Boolean
    get() = this is LiveResult.Success

/**
 * Why a live playback operation failed.
 *
 * @since 8.0.0
 */
public sealed interface LivePlaybackError {
    public data class IllegalState(public val state: LivePlaybackState) : LivePlaybackError

    public data object AlreadyReleased : LivePlaybackError

    /** [reason] is a diagnostic code, never text to display. */
    public class UnsupportedFormat(
        public val format: LiveAudioFormat,
        public val reason: String?,
    ) : LivePlaybackError {
        override fun equals(other: Any?): Boolean =
            this === other || other is UnsupportedFormat &&
                format == other.format &&
                reason == other.reason

        override fun hashCode(): Int = listOf(format, reason).hashCode()

        override fun toString(): String = "UnsupportedFormat(format=$format, reason=$reason)"
    }

    public data class OutputUnavailable(public val platformCode: Int?) : LivePlaybackError

    /** The audio session refused the playback. */
    public class SessionRefused(
        public val domain: String?,
        public val code: Long?,
    ) : LivePlaybackError {
        override fun equals(other: Any?): Boolean =
            this === other || other is SessionRefused &&
                domain == other.domain &&
                code == other.code

        override fun hashCode(): Int = listOf(domain, code).hashCode()

        override fun toString(): String = "SessionRefused(domain=$domain, code=$code)"
    }

    public data class EngineFailure(public val cause: Throwable?) : LivePlaybackError
}
