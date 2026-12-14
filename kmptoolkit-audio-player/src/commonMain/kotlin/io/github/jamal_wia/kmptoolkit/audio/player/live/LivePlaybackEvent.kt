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
    public class Underrun(
        override val position: Long,
        public val frames: Long,
    ) : LivePlaybackEvent {
        override fun equals(other: Any?): Boolean =
            this === other || other is Underrun &&
                position == other.position &&
                frames == other.frames

        override fun hashCode(): Int = listOf(position, frames).hashCode()

        override fun toString(): String = "Underrun(position=$position, frames=$frames)"
    }

    /** The sound moved to another output. */
    public class RouteChanged(
        override val position: Long,
        public val output: LiveOutputRoute,
    ) : LivePlaybackEvent {
        override fun equals(other: Any?): Boolean =
            this === other || other is RouteChanged &&
                position == other.position &&
                output == other.output

        override fun hashCode(): Int = listOf(position, output).hashCode()

        override fun toString(): String = "RouteChanged(position=$position, output=$output)"
    }

    /** The system interrupted the playback. */
    public data class Interrupted(override val position: Long) : LivePlaybackEvent

    /** An interruption ended; [resumed] says whether playback continues. */
    public class InterruptionEnded(
        override val position: Long,
        public val resumed: Boolean,
    ) : LivePlaybackEvent {
        override fun equals(other: Any?): Boolean =
            this === other || other is InterruptionEnded &&
                position == other.position &&
                resumed == other.resumed

        override fun hashCode(): Int = listOf(position, resumed).hashCode()

        override fun toString(): String = "InterruptionEnded(position=$position, resumed=$resumed)"
    }
}

/**
 * Where the sound comes out.
 *
 * @since 8.0.0
 */
public enum class LiveOutputRoute { SPEAKER, EARPIECE, WIRED, USB, BLUETOOTH, OTHER, UNKNOWN }
