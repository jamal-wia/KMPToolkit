package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A headless audio player: load one source, control the transport, observe typed state.
 *
 * "Headless" means it owns no UI and no notification. It renders nothing, shows no player
 * controls, publishes no media session, and holds no reference to an `Activity` or a `UIViewController`
 * — it exposes state and you render it. Obtain an instance from the platform factory
 * (`createAudioPlayer(context)` on Android, `createAudioPlayer()` on iOS, the desktop engine artifacts'
 * `createJavaFxAudioPlayer()` and `createVlcjAudioPlayer()` on the JVM) or over any engine with
 * `createAudioPlayer(engine)`.
 *
 * Only KMPToolkit implements this interface: new abstract members may arrive in any release, so
 * implementing it requires opting in to [ToolkitInheritanceApi]. To test code that consumes a player, build a
 * real one over the scriptable `FakePlaybackEngine` of `kmptoolkit-audio-player-testing`.
 *
 * ### Lifecycle contract
 *
 * The instance owns a native handle (`android.media.MediaPlayer`, `AVFoundation.AVPlayer`) and an
 * internal coroutine that polls the playhead. Neither is reclaimed by garbage collection, so
 * **whoever creates a player releases it**, exactly once, when the screen or component that owns it
 * goes away:
 *
 * 1. [release] frees the native handle (immediately, or as soon as a load still running on the
 *    platform has unwound), cancels the position-polling coroutine, and detaches the
 *    engine's callbacks. [close] is the same operation under the [AutoCloseable] name, so a player
 *    also works with `use { }`.
 * 2. **[release] is idempotent.** Calling it a second (or tenth) time does nothing at all and never
 *    touches the already-freed handle.
 * 3. **A released player is inert, not fatal.** Nothing reaches the engine and nothing throws, so a stray
 *    click arriving after teardown cannot crash the app. [play], [pause], [stop], [seekTo], [seekForward],
 *    [seekBackward] and [replay] are no-ops. The settings calls [setPlaybackSpeed], [setVolume], [setMuted] and
 *    [setRepeatMode] still record their value in their flow, exactly as before the first [prepare] or after
 *    [unload] (settings belong to the player, not to a source), and never reach the engine.
 * 4. **[prepare] after release reports [PlayerState.Error] holding an
 *    [AudioPlayerReleasedException]** rather than silently doing nothing — loading a source is the
 *    one call where a caller genuinely waits for a result, and a silent no-op there is
 *    indistinguishable from a hang.
 * 5. After [release] the state is [PlayerState.Idle] and [playbackPositionFlow] is `0`. Every flow stays
 *    readable. [stateFlow], [playbackPositionFlow] and [isBufferingFlow] stop changing (apart from rule 4); a
 *    settings flow changes only when its own setter is called (rule 3).
 * 6. Late callbacks from the platform — a completion or failure that was already in flight when
 *    [release] ran — are dropped instead of resurrecting a dead player's state.
 *
 * A released player cannot be revived. Create another one — or, for a player that is meant to
 * outlive the screens using it (a DI singleton, say), [unload] it instead of releasing it.
 *
 * ### Threading
 *
 * Every transition is serialized inside the player — transport and settings calls, the player's own position
 * poll (on a background dispatcher by default) and the platform's events (end of media, failure,
 * delivered on the main thread) — so none of them can overwrite a state another one just wrote.
 * Driving one player from one thread (a UI screen's main thread is the normal choice) is still the
 * simplest way to reason about the order of your own calls. [stateFlow] and [playbackPositionFlow]
 * are `StateFlow`s and are safe to collect from anywhere. [release] is safe to call concurrently with
 * the transport calls in the sense that it cannot double-free a native handle, but a transport call
 * racing a release may be either applied or dropped — do not depend on which.
 */
@SubclassOptInRequired(ToolkitInheritanceApi::class)
public interface AudioPlayer : AutoCloseable {

    /**
     * The player's current state. Starts at [PlayerState.Idle] and never completes.
     *
     * This is the single source of truth for the UI: [PlayerState.Playing] and [PlayerState.Paused]
     * carry the position, so a screen that renders a progress bar can collect this flow alone.
     */
    public val stateFlow: StateFlow<PlayerState>

    /**
     * The playhead position in milliseconds, refreshed every
     * [AudioPlayerConfig.positionUpdateIntervalMs] while playing. The other states keep the playhead as it
     * is ([PlayerState.Paused] the position it paused at, [PlayerState.Ready] the position of the last seek,
     * [PlayerState.Completed] the duration); it is `0` in [PlayerState.Idle] and after [prepare], [stop],
     * [unload] and [release].
     *
     * A narrower alternative to [stateFlow] for a component that only draws a scrubber: it changes
     * on position ticks only, so collecting it does not wake on unrelated state changes.
     */
    public val playbackPositionFlow: StateFlow<Long>

    /**
     * The playback rate in effect, always inside [playbackSpeedRange]. `1.0` clamped into the range until
     * [setPlaybackSpeed] is called; survives [prepare] and [unload], so a chosen rate carries over to the next
     * source.
     *
     * @since 7.0.0
     */
    public val playbackSpeedFlow: StateFlow<Float>

    /**
     * The rates [setPlaybackSpeed] accepts: [AudioPlayerConfig.minPlaybackSpeed]`..`[AudioPlayerConfig.maxPlaybackSpeed]
     * intersected with what the engine can reproduce (`PlaybackEngine.supportedSpeedRange`). Constant per player, so
     * a speed menu can offer only rates the player accepts. If the two ranges do not overlap, the range collapses to
     * the single engine bound nearest the configured range.
     *
     * @since 7.0.0
     */
    public val playbackSpeedRange: ClosedFloatingPointRange<Float>

    /**
     * Output volume, `0f..1f`, independent of [isMutedFlow]. `1f` until [setVolume]; survives [prepare] and
     * [unload].
     *
     * @since 7.0.0
     */
    public val volumeFlow: StateFlow<Float>

    /**
     * Whether output is muted. Muting keeps [volumeFlow], so unmuting restores it. `false` until [setMuted];
     * survives [prepare] and [unload].
     *
     * @since 7.0.0
     */
    public val isMutedFlow: StateFlow<Boolean>

    /**
     * What happens at the end of the source. [RepeatMode.Off] until [setRepeatMode]; survives [prepare] and
     * [unload].
     *
     * @since 7.0.0
     */
    public val repeatModeFlow: StateFlow<RepeatMode>

    /**
     * Whether playback is stalled waiting for data. Independent of [stateFlow] (a stall does not change the
     * state): `false` whenever no source is loaded, and reset to `false` on [PlayerState.Completed],
     * [PlayerState.Error], [unload], [release] and every new [prepare]. A stall reported while the source is still
     * loading is published when the load settles.
     *
     * @since 7.0.0
     */
    public val isBufferingFlow: StateFlow<Boolean>

    /**
     * The refusal of the latest [play] the system did not let start, or `null`. After one the state is
     * [PlayerState.Paused] with the source still loaded, and the value is set before that state is published.
     * Back to `null` on the next [play], [prepare], [unload] and [release].
     *
     * The default is for implementations that never report a refusal.
     *
     * @since 8.0.0
     */
    public val playRefusalFlow: StateFlow<PlaybackRefusedException?> get() = NeverRefused

    /**
     * The playback rate in effect.
     *
     * Observe [playbackSpeedFlow] instead; this is its current value.
     */
    @Deprecated("Observe playbackSpeedFlow instead.", ReplaceWith("playbackSpeedFlow.value"), DeprecationLevel.WARNING)
    public val playbackSpeed: Float get() = playbackSpeedFlow.value

    /**
     * Loads [source] and suspends until it is playable or has failed.
     *
     * Moves through [PlayerState.Preparing] and settles on either [PlayerState.Ready] or
     * [PlayerState.Error]. Any previously loaded source is discarded first. The current
     * [playbackSpeedFlow] rate, [volumeFlow] and mute, and [repeatModeFlow] are applied to the new source before it
     * is [PlayerState.Ready].
     *
     * **Failure is reported, not thrown.** A missing asset, an unreachable URL or a codec the
     * platform cannot decode ends in [PlayerState.Error] carrying the platform exception; the call
     * itself returns normally. That keeps a load failure — which is expected and recoverable — out
     * of the caller's `try`/`catch`, and in the same flow the UI already collects.
     *
     * **Cancellation is honored.** If the calling coroutine is cancelled mid-load, the partially
     * loaded source is discarded, the state returns to [PlayerState.Idle], and the
     * `CancellationException` propagates — so a `LaunchedEffect` or a scoped `launch` that goes away
     * leaves no half-open native handle behind.
     *
     * **An engine's own cancellation is a failure.** A `CancellationException` thrown by the engine
     * while the caller is still active (an engine's own timeout) is a load failure and arrives as
     * [PlayerState.Error]; only the caller's own cancellation, or a newer [prepare], [unload] or
     * [release], ends the call by cancellation.
     *
     * **A blank file path is refused.** An [AudioSource.File] whose path is blank ends in
     * [PlayerState.Error] with an `IllegalArgumentException`, without reaching the platform.
     *
     * **After [release]**, every call reports the same [PlayerState.Error] instance
     * ([AudioPlayerReleasedException]), so repeating the call emits nothing new.
     *
     * **A load is bounded by [AudioPlayerConfig.loadTimeout]** (30 seconds by default). A source that
     * has not settled by then is abandoned: the engine's load is cancelled, nothing stays loaded, and
     * the state becomes [PlayerState.Error] holding an [AudioPlayerLoadTimeoutException]; the call
     * itself returns normally. [kotlin.time.Duration.INFINITE] disables the bound. The same bound
     * applies to every engine on every platform; a desktop engine may have a load step that cannot be
     * cut short (its factory says which), and the call then returns only when that step does. A caller
     * that wants a shorter deadline for one call can still wrap it, for example in
     * `withTimeoutOrNull(10.seconds)`; cancellation returns the player to [PlayerState.Idle], and
     * [unload], [release] or a new [prepare] also end a load that is waiting.
     *
     * @param source what to load; see [AudioSource].
     */
    public suspend fun prepare(source: AudioSource)

    /**
     * Starts or resumes playback.
     *
     * Ignored unless [PlayerState.isPlayable] — there is nothing to play in [PlayerState.Idle],
     * [PlayerState.Preparing] or [PlayerState.Error] — and ignored while already
     * [PlayerState.Playing], so a double tap does not restart the audio.
     *
     * Calling it in [PlayerState.Completed] starts over from the beginning, exactly like [replay]:
     * at the end there is nothing left to resume.
     */
    public fun play()

    /**
     * Suspends playback, keeping the playhead where it is.
     *
     * Ignored unless currently [PlayerState.Playing].
     */
    public fun pause()

    /**
     * Stops playback and rewinds to the beginning, leaving the source loaded.
     *
     * Ends in [PlayerState.Ready], so [play] starts from `0` again without another [prepare].
     * Ignored unless [PlayerState.isPlayable].
     */
    public fun stop()

    /**
     * Moves the playhead to [positionMs], clamped to `0..duration`.
     *
     * Ignored unless [PlayerState.isPlayable]. Playing stays playing and paused stays paused;
     * seeking out of [PlayerState.Completed] moves to [PlayerState.Paused], because once the
     * playhead is no longer at the end "completed" is no longer true.
     *
     * @param positionMs target position in milliseconds; out-of-range values are clamped rather
     *   than rejected.
     */
    public fun seekTo(positionMs: Long)

    /**
     * Moves the playhead [amountMs] later, clamped to the end of the source. The arithmetic
     * saturates, so `Long.MAX_VALUE` means "to the end" and never wraps around to the start.
     *
     * @param amountMs how far to skip ahead, in milliseconds.
     */
    public fun seekForward(amountMs: Long = DEFAULT_SEEK_AMOUNT_MS)

    /**
     * Moves the playhead [amountMs] earlier, clamped to `0`. The arithmetic saturates, so
     * `Long.MAX_VALUE` means "to the start".
     *
     * @param amountMs how far to skip back, in milliseconds.
     */
    public fun seekBackward(amountMs: Long = DEFAULT_SEEK_AMOUNT_MS)

    /**
     * Rewinds to the beginning and plays — the "start over" action, valid from any playable state
     * including [PlayerState.Completed].
     */
    public fun replay()

    /**
     * Sets the playback rate, clamped into [playbackSpeedRange] and readable back from
     * [playbackSpeedFlow].
     *
     * Takes effect immediately while playing and is applied on the next [play] otherwise. After [release] the
     * clamped rate is still recorded in [playbackSpeedFlow] and reaches no engine. It is
     * never an error to ask for a rate outside the range — the value is clamped, because a UI
     * offering a fixed set of speed buttons should not have to know the platform's limits.
     * Infinities clamp to the range ends. `Float.NaN` names no rate and is ignored: the current
     * rate stays in effect.
     *
     * @param speed rate multiplier: `1.0` is normal, `0.5` half, `2.0` double.
     */
    public fun setPlaybackSpeed(speed: Float)

    /**
     * Sets the output volume, clamped into `0f..1f` (`Float.NaN` is ignored, `-0f` becomes `0f`) and readable
     * back from [volumeFlow]. Does not change [isMutedFlow]. While a source is loaded the new volume reaches the
     * engine at once (`0f` if muted); otherwise it is applied to the next source. After [release] it is still recorded and reaches no
     * engine.
     *
     * @param volume linear volume: `1f` is full, `0f` silent.
     * @since 7.0.0
     */
    public fun setVolume(volume: Float)

    /**
     * Mutes or unmutes output. [volumeFlow] is kept, so unmuting restores it. After [release] it is still recorded and reaches no
     * engine.
     *
     * @param muted `true` to silence output.
     * @since 7.0.0
     */
    public fun setMuted(muted: Boolean)

    /**
     * Sets what happens at the end of the source; takes effect for the source already loaded and for later ones.
     * Under [RepeatMode.One] the state never becomes [PlayerState.Completed]. After [release] it is still
     * recorded and reaches no engine.
     *
     * @param mode the end-of-source behaviour.
     * @since 7.0.0
     */
    public fun setRepeatMode(mode: RepeatMode)

    /**
     * Discards the loaded source and frees its native handle, but keeps the player usable.
     *
     * The counterpart of [release] for a player whose owner outlives any one piece of audio — a
     * process-wide instance shared by screens that come and go. Each screen unloads what it played
     * when it goes away, the native handle is freed as promptly as [release] would free it, and the
     * next [prepare] works as on a fresh player.
     *
     * After it: [PlayerState.Idle], [playbackPositionFlow] at `0`, [isBufferingFlow] `false`; the speed, volume,
     * mute and repeat mode are unchanged. A
     * [prepare] still loading is abandoned — it returns without touching the state, which already
     * says [PlayerState.Idle]. Calling it on a player with nothing loaded, or twice, does nothing
     * further; on a released player it does nothing at all. If the engine throws while freeing its source, the
     * player still ends [PlayerState.Idle] and the next [prepare] works; the exception is rethrown.
     *
     * The default implementation only calls [stop], which rewinds but keeps the source loaded, for
     * implementations that opt in through [ToolkitInheritanceApi] and do not override it. Every player this
     * library creates overrides it with the behavior above, and a decorator must delegate it rather than inherit
     * the default.
     */
    public fun unload() {
        stop()
    }

    /**
     * Frees the native handle and stops all internal work, for good. The handle is freed
     * immediately, or as soon as a blocking `setDataSource` returns; neither [release], [unload], a newer
     * [prepare] nor the load timeout waits for it (the handle is never freed under it). If the engine throws, the
     * player still ends [PlayerState.Idle] and the engine is disposed, then it rethrows (when the teardown waits for an abandoned load to unwind, it finishes after `release()` has returned and what the engine throws then is dropped).
     * Idempotent; see the lifecycle contract on [AudioPlayer]. To free the handle but keep using the player, see [unload].
     */
    public fun release()

    /** [AutoCloseable] alias for [release], so a player can be used with `use { }`. */
    override fun close(): Unit = release()
}

/** Skip amount used by [AudioPlayer.seekForward] and [AudioPlayer.seekBackward] by default. */
public const val DEFAULT_SEEK_AMOUNT_MS: Long = 10_000L

/** The [AudioPlayer.playRefusalFlow] of an implementation that reports no refusal. */
private val NeverRefused: StateFlow<PlaybackRefusedException?> =
    MutableStateFlow<PlaybackRefusedException?>(null).asStateFlow()

