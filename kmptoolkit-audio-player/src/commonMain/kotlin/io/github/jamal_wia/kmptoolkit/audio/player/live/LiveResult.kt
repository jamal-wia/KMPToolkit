package io.github.jamal_wia.kmptoolkit.audio.player.live

import io.github.jamal_wia.kmptoolkit.core.audio.BuiltInOutput
import io.github.jamal_wia.kmptoolkit.core.audio.OtherAppsAudio
import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported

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

    /** The output cannot play [format]; [reason] says why. */
    public class UnsupportedFormat(
        public val format: LiveAudioFormat,
        public val reason: Unsupported,
    ) : LivePlaybackError {
        override fun equals(other: Any?): Boolean =
            this === other || other is UnsupportedFormat &&
                format == other.format &&
                reason == other.reason

        override fun hashCode(): Int = listOf(format, reason).hashCode()

        override fun toString(): String = "UnsupportedFormat(format=$format, reason=$reason)"
    }

    /** The platform cannot follow [otherApps]; [reason] says why. */
    public data class UnsupportedOtherApps(
        public val otherApps: OtherAppsAudio,
        public val reason: Unsupported,
    ) : LivePlaybackError

    /** The platform cannot play on [output] as asked; [reason] says why. */
    public data class UnsupportedOutput(
        public val output: BuiltInOutput,
        public val reason: Unsupported,
    ) : LivePlaybackError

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
