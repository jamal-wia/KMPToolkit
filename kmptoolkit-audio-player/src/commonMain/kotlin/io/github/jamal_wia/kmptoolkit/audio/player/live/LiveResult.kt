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

/**
 * Why a live playback operation failed.
 *
 * @since 8.0.0
 */
public sealed interface LivePlaybackError {
    public data class IllegalState(public val state: LivePlaybackState) : LivePlaybackError

    public data object AlreadyReleased : LivePlaybackError

    /** [reason] is a diagnostic code, never text to display. */
    public data class UnsupportedFormat(public val format: LiveAudioFormat, public val reason: String?) :
        LivePlaybackError

    public data class OutputUnavailable(public val platformCode: Int?) : LivePlaybackError

    public data class SessionRefused(public val domain: String?, public val code: Long?) : LivePlaybackError

    public data class EngineFailure(public val cause: Throwable?) : LivePlaybackError
}
