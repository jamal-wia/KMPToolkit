package io.github.jamal_wia.kmptoolkit.video.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The headless video player: state, transport and settings, with no UI. Render it with
 * `kmptoolkit-video-player-compose` (`VideoPlayerSurface`, or `VideoPlayer` with controls), or drive
 * it from a view model and draw your own.
 *
 * The transport contract matches `kmptoolkit-audio-player`'s `AudioPlayer` — [prepare] suspends and
 * never throws on failure, a newer [prepare] replaces an older one, calls outside a playable state
 * are ignored, [release] is idempotent and final. What a video needs on top is here too: volume and
 * mute, a [RepeatMode], buffering, buffered position and picture size.
 *
 * Obtain one from a platform factory (`createVideoPlayer(context)` on Android, `createVideoPlayer()`
 * on iOS) or from [createVideoPlayer] with your own [VideoPlaybackEngine]. Do not implement this
 * interface yourself — the state machine stays shared, and new members may be added in any release;
 * implementing it requires opting in to [ToolkitInheritanceApi], which exists to make that explicit.
 * A test double is `createVideoPlayer(FakeVideoPlaybackEngine())` from
 * `kmptoolkit-video-player-testing`.
 *
 * **Threading.** Every method may be called from any thread, and the flows are safe to collect
 * anywhere. Each call is one atomic transition: it is serialized with the other calls, with the
 * position poll and with the platform's own events (an end of media, a failure), so none of those
 * can overwrite a state another one just wrote. A call returns with its transition applied — after
 * `pause()`, [stateFlow] already holds `Paused`. Driving a player from one thread (normally the main
 * thread, as a screen does) is still the simplest way to reason about the order of your own calls.
 */
@SubclassOptInRequired(ToolkitInheritanceApi::class)
public interface VideoPlayer : AutoCloseable {

    /** Current state. Starts at [VideoPlayerState.Idle], never completes. */
    public val stateFlow: StateFlow<VideoPlayerState>

    /**
     * Playhead in milliseconds, never above a known duration, refreshed at
     * [VideoPlayerConfig.positionUpdateIntervalMs] while playing.
     */
    public val playbackPositionFlow: StateFlow<Long>

    /**
     * How far ahead of the start the platform has buffered, in milliseconds — the second track of a
     * seek bar. `0` when nothing is loaded; equal to the duration for a local file.
     */
    public val bufferedPositionFlow: StateFlow<Long>

    /** Whether playback is stalled waiting for data. Independent of [stateFlow]; `false` when idle. */
    public val isBufferingFlow: StateFlow<Boolean>

    /** Size of the decoded picture, or `null` until the platform reports one (and when idle). */
    public val videoSizeFlow: StateFlow<VideoSize?>

    /**
     * The refusal of the latest [play] the system did not let start, or `null`. After one the state is
     * [VideoPlayerState.Paused] with the source still loaded, and the value is set before that state is published.
     * Back to `null` on the next [play], [prepare], [unload] and [release].
     *
     * The default is for implementations that never report a refusal.
     *
     * @since 8.0.0
     */
    public val playRefusalFlow: StateFlow<PlaybackRefusedException?> get() = NeverRefused

    /**
     * Rate in effect, already clamped to the configured range. Starts at `1.0` clamped into that range
     * (a range that excludes `1.0` starts at its nearest bound).
     */
    public val playbackSpeedFlow: StateFlow<Float>

    /**
     * The configured [VideoPlayerConfig.minPlaybackSpeed]`..`[VideoPlayerConfig.maxPlaybackSpeed]; every
     * value of [playbackSpeedFlow] lies in it. Lets a speed menu offer only rates the player accepts.
     *
     * @since 4.0.0
     */
    public val playbackSpeedRange: ClosedFloatingPointRange<Float>

    /** Output volume in `0f..1f`, independent of [isMutedFlow]. `1.0` until [setVolume]. */
    public val volumeFlow: StateFlow<Float>

    /** Whether output is muted. Muting keeps [volumeFlow], so unmuting restores it. */
    public val isMutedFlow: StateFlow<Boolean>

    /** What happens at the end of the source. [RepeatMode.Off] until [setRepeatMode]. */
    public val repeatModeFlow: StateFlow<RepeatMode>

    /**
     * Loads [source], suspending until it is playable or has failed. Discards any previous source and
     * resets the playhead to `0`; keeps speed, volume, mute and repeat mode. Settles on
     * [VideoPlayerState.Ready] or [VideoPlayerState.Error] — **does not throw on failure**. Honors
     * cancellation. A [kotlinx.coroutines.CancellationException] the engine throws on its own while the
     * load is still wanted (a timeout inside the engine, say) is a failure like any other: `Error`
     * carrying that exception, and this call returns normally. A newer call replaces this one. After [release]: sets
     * `Error(VideoPlayerReleasedException)` and loads nothing.
     */
    public suspend fun prepare(source: VideoSource)

    /**
     * Ready/Paused/Completed → Playing. From Completed it starts over, like [replay]. A start the system refuses
     * (iOS, during a phone call for example) leaves the player Paused and is reported through [playRefusalFlow].
     */
    public fun play()

    /** Playing → Paused. Ignored in any other state. */
    public fun pause()

    /** Any playable state → Ready with the playhead at `0`; the source stays loaded. */
    public fun stop()

    /**
     * Moves the playhead, clamped to `0..duration`. Playing stays Playing, Paused stays Paused,
     * Completed becomes Paused. While the duration is unknown (`0`) an absolute seek clamps to `0`.
     */
    public fun seekTo(positionMs: Long)

    /**
     * `seekTo(position + amountMs)`, saturating. On a source of unknown length (duration `0`) the target is
     * not clamped to `0`: it is floored at `0` and capped at `Long.MAX_VALUE / 1_000_000`. A negative amount
     * moves backward.
     */
    public fun seekForward(amountMs: Long = DEFAULT_SEEK_AMOUNT_MS)

    /**
     * `seekTo(position - amountMs)`, saturating, with the same unknown-length rule as [seekForward]. A
     * negative amount moves forward; `Long.MIN_VALUE` reaches the end.
     */
    public fun seekBackward(amountMs: Long = DEFAULT_SEEK_AMOUNT_MS)

    /** Seek to `0` and play, from any playable state. */
    public fun replay()

    /** Clamps [speed] into the configured range and applies it. Never rejects a value. */
    public fun setPlaybackSpeed(speed: Float)

    /** Clamps [volume] into `0f..1f` and applies it. Does not change [isMutedFlow]. */
    public fun setVolume(volume: Float)

    /** Mutes or unmutes output, keeping the volume. */
    public fun setMuted(muted: Boolean)

    /** Sets what happens at the end of the source; takes effect for the source already loaded. */
    public fun setRepeatMode(mode: RepeatMode)

    /**
     * Abandons a load in flight, frees the loaded source and resets to Idle/`0`, keeping the player
     * usable for the next [prepare] and keeping speed, volume, mute and repeat mode.
     */
    public fun unload()

    /** Frees every native resource and resets to Idle/`0`. Idempotent; not reversible. */
    public fun release()

    /** [AutoCloseable] alias for [release], so a player can be used with `use { }`. */
    override fun close(): Unit = release()
}

/** Default step for [VideoPlayer.seekForward] and [VideoPlayer.seekBackward]: ten seconds. */
public const val DEFAULT_SEEK_AMOUNT_MS: Long = 10_000L

/** The [VideoPlayer.playRefusalFlow] of an implementation that reports no refusal. */
private val NeverRefused: StateFlow<PlaybackRefusedException?> =
    MutableStateFlow<PlaybackRefusedException?>(null).asStateFlow()
