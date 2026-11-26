package io.github.jamal_wia.kmptoolkit.audio.player

/**
 * What happens when playback reaches the end of the source. Set with [AudioPlayer.setRepeatMode]. More modes
 * may be added in a minor release, so a `when` over it needs an `else` branch.
 *
 * @since 7.0.0
 */
public enum class RepeatMode {

    /** Stop at the end: the state becomes [PlayerState.Completed]. The default. */
    Off,

    /**
     * Start the same source over from `0` without passing through [PlayerState.Completed]. Only a source that
     * was playing restarts; a completion reported while paused rewinds to `0` and stays paused. Not gapless: a
     * short gap is possible while the platform restarts.
     */
    One,
}
