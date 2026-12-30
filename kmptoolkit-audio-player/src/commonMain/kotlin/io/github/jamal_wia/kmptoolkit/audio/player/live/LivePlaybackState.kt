package io.github.jamal_wia.kmptoolkit.audio.player.live

/**
 * Lifecycle position of a [LiveAudioPlayer].
 *
 * @since 8.0.0
 */
public sealed interface LivePlaybackState {
    public data object Idle : LivePlaybackState

    public data object Buffering : LivePlaybackState

    public data object Playing : LivePlaybackState

    public data object Paused : LivePlaybackState

    public data object Draining : LivePlaybackState

    public data object Ended : LivePlaybackState

    public data class Failed(public val error: LivePlaybackError) : LivePlaybackState

    public data object Released : LivePlaybackState
}
