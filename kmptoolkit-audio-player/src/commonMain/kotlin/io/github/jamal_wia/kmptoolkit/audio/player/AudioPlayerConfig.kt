package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Tunables shared by every [AudioPlayer] instance built from it.
 *
 * The defaults match what a media-player UI normally wants; override them where your screen differs
 * — a waveform scrubber wants a shorter [positionUpdateIntervalMs] than a single progress bar, and a
 * podcast player wants a wider speed range than a sound-effect player.
 *
 * Validated in `init`, so a nonsensical configuration fails where it is written rather than as
 * silently wrong playback later.
 *
 * A plain class with value equality, not a `data class`, so a setting can be added in a minor release
 * without a binary break (a data class's `copy` and `componentN` would change shape).
 *
 * @property positionUpdateIntervalMs how often [AudioPlayer.playbackPositionFlow] and the
 *   [PlayerState.Playing.currentPosition] of the current state are refreshed while playing. Must be
 *   positive. Lower values cost one platform position read per tick.
 * @property minPlaybackSpeed lower bound [AudioPlayer.setPlaybackSpeed] clamps to. Must be finite and positive
 *   — `0f` is not "paused", it is a rate the platforms reject.
 * @property maxPlaybackSpeed upper bound [AudioPlayer.setPlaybackSpeed] clamps to. Must be finite and at
 *   least [minPlaybackSpeed].
 * @property loadTimeout how long [AudioPlayer.prepare] waits for the engine to load a source before it ends in
 *   [PlayerState.Error] holding an [AudioPlayerLoadTimeoutException]. Must be positive; [Duration.INFINITE] disables
 *   the bound (no timer is started). One bound for every engine on every platform.
 * @since 7.0.0
 */
public class AudioPlayerConfig(
    public val positionUpdateIntervalMs: Long = DEFAULT_POSITION_UPDATE_INTERVAL_MS,
    public val minPlaybackSpeed: Float = DEFAULT_MIN_PLAYBACK_SPEED,
    public val maxPlaybackSpeed: Float = DEFAULT_MAX_PLAYBACK_SPEED,
    public val loadTimeout: Duration = DEFAULT_LOAD_TIMEOUT,
) {
    init {
        require(positionUpdateIntervalMs > 0L) {
            "positionUpdateIntervalMs must be positive, was $positionUpdateIntervalMs"
        }
        require(minPlaybackSpeed.isFinite() && minPlaybackSpeed > 0f) {
            "minPlaybackSpeed must be finite and positive, was $minPlaybackSpeed"
        }
        require(maxPlaybackSpeed.isFinite()) {
            "maxPlaybackSpeed must be finite, was $maxPlaybackSpeed"
        }
        require(maxPlaybackSpeed >= minPlaybackSpeed) {
            "maxPlaybackSpeed ($maxPlaybackSpeed) must be at least " +
                "minPlaybackSpeed ($minPlaybackSpeed)"
        }
        require(loadTimeout.isPositive()) {
            "loadTimeout must be positive, was $loadTimeout"
        }
    }

    override fun equals(other: Any?): Boolean = other is AudioPlayerConfig &&
        other.positionUpdateIntervalMs == positionUpdateIntervalMs &&
        other.minPlaybackSpeed == minPlaybackSpeed &&
        other.maxPlaybackSpeed == maxPlaybackSpeed &&
        other.loadTimeout == loadTimeout

    override fun hashCode(): Int {
        var result: Int = positionUpdateIntervalMs.hashCode()
        result = 31 * result + minPlaybackSpeed.hashCode()
        result = 31 * result + maxPlaybackSpeed.hashCode()
        result = 31 * result + loadTimeout.hashCode()
        return result
    }

    override fun toString(): String = "AudioPlayerConfig(positionUpdateIntervalMs=$positionUpdateIntervalMs, " +
        "minPlaybackSpeed=$minPlaybackSpeed, maxPlaybackSpeed=$maxPlaybackSpeed, loadTimeout=$loadTimeout)"

    public companion object {

        /** Ten refreshes per second — smooth enough for a progress bar, cheap enough to poll. */
        public const val DEFAULT_POSITION_UPDATE_INTERVAL_MS: Long = 100L

        /** Slowest rate both `MediaPlayer` and `AVPlayer` reproduce without artefacts. */
        public const val DEFAULT_MIN_PLAYBACK_SPEED: Float = 0.25f

        /** Fastest rate both platforms reproduce intelligibly. */
        public const val DEFAULT_MAX_PLAYBACK_SPEED: Float = 3.0f

        /**
         * Thirty seconds: long enough for a slow mobile stream to buffer, short enough that a dead one reports.
         *
         * @since 7.0.0
         */
        public val DEFAULT_LOAD_TIMEOUT: Duration = 30.seconds
    }
}
