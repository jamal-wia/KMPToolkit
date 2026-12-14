package io.github.jamal_wia.kmptoolkit.audio.player.live

/**
 * Something that happened to a live playback, with the frame position it belongs to.
 *
 * @since 8.0.0
 */
public sealed interface LivePlaybackEvent {
    /** Frames taken for playback before this event. */
    public val position: Long

    /** The queue ran dry and [frames] of silence were played. */
    public data class Underrun(override val position: Long, public val frames: Long) : LivePlaybackEvent

    /** The sound moved to another output. */
    public data class RouteChanged(override val position: Long, public val output: LiveOutputRoute) :
        LivePlaybackEvent

    /** The system interrupted the playback. */
    public data class Interrupted(override val position: Long) : LivePlaybackEvent

    /** An interruption ended; [resumed] says whether playback continues. */
    public data class InterruptionEnded(override val position: Long, public val resumed: Boolean) :
        LivePlaybackEvent
}

/**
 * Where the sound comes out.
 *
 * @since 8.0.0
 */
public enum class LiveOutputRoute { SPEAKER, EARPIECE, WIRED, USB, BLUETOOTH, OTHER, UNKNOWN }
