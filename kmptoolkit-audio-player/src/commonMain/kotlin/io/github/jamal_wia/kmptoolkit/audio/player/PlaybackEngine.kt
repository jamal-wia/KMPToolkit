package io.github.jamal_wia.kmptoolkit.audio.player

/**
 * The thin platform seam an [AudioPlayer] drives — "make a sound", with no opinion about state.
 *
 * The library ships one implementation per platform (`MediaPlayer` on Android, `AVPlayer` on iOS, an
 * adapter over a desktop engine on the JVM) and you normally never see this type: the factories build it
 * for you. It is public for two reasons, both real:
 *
 * - a consumer can back the same [AudioPlayer] contract with a different engine (ExoPlayer/Media3, a
 *   game audio mixer) without reimplementing the state machine;
 * - it is the substitution point that makes [AudioPlayer] testable off-device —
 *   `kmptoolkit-audio-player-testing` ships a scriptable `FakePlaybackEngine`.
 *
 * Everything interesting — state transitions, position polling, settings, the release contract,
 * clamping, the load deadline — lives above this interface, in the [AudioPlayer] implementation, in
 * `commonMain`, tested once. An engine only has to translate the calls below onto its platform API.
 *
 * ### Contract for implementors
 *
 * - **[release] takes the loaded source out of service before it returns and keeps the engine reusable**: from then
 *   on nothing is reported for it and nothing reaches it. The platform's own teardown of the native object may
 *   finish afterwards on a thread the engine owns, exactly once; an engine never runs a teardown that can block on
 *   the caller's thread. It must be idempotent and safe after
 *   a failed [load]. The player may call it more than once and calls it during teardown regardless of what
 *   state the engine reached. [dispose] frees what the engine keeps across sources, exactly once, last.
 * - **[load] after [release] must work.** `AudioPlayer.unload` releases the engine and a later `prepare` loads
 *   into the same one again.
 * - **[load] honors cancellation and returns promptly after it, however long the platform's own work takes.** A
 *   cancelled load never waits for the platform to create or open the native player, prepare the source or tear it
 *   down. A call the platform documents as returning at once is not such work and may run in place (see below). Work it
 *   abandons frees its own resources when it finishes. The player never runs two loads on one engine at once
 *   and waits for a cancelled one to unwind, so an engine that ignores cancellation wedges its own player's
 *   next `prepare` (documented, not defended against). Cancelled, it leaves nothing loaded.
 * - **[load] reports failure by throwing**, and must leave nothing playable behind when it does. A
 *   `CancellationException` thrown while the player still wants the load is a failure like any other. The
 *   player bounds every load with [AudioPlayerConfig.loadTimeout], so an engine needs no timer of its own; one
 *   that has a timer documents it. A failure right after `load` returned goes through
 *   [PlaybackEngineListener.onFailed].
 * - **Never call the listener after [release] returns**, including callbacks queued on a platform thread. A call
 *   already running on another thread has returned before [release] returns.
 * - **Every method except [load] returns without waiting for native work**: no blocking I/O, no wait for a load,
 *   a release or another thread. A platform call documented as returning at once (a setter, a listener install, a
 *   call that only starts asynchronous work, such as Android's `prepareAsync`) is not native work: any method,
 *   [load] included, may make it in place, and an engine does not defend against such a call stalling. A native teardown that can block runs on a thread of the engine's ([release]).
 *   [durationMs], [positionMs] and [supportedSpeedRange] are cheap: the player polls
 *   the first two from its coroutine context every [AudioPlayerConfig.positionUpdateIntervalMs]. An engine whose
 *   platform object is confined to one thread answers from values it caches there; one whose platform answers
 *   these reads in place from any thread may read it directly. They return `0` when unknown, never a negative or
 *   `NaN`-derived value.
 * - **Any method may be called from any thread** (the app's, the poller's, the thread an event was reported on),
 *   never two at once. An engine confined to one thread marshals onto it.
 * - **The listener may be called from any thread**, including from inside one of these calls and while the engine
 *   holds a lock of its own.
 * - **Calling the player from inside a method.** A call to the [AudioPlayer] made from inside one of these methods (an
 *   app callback forwarded synchronously, an error handler that releases the player) runs after the player's current
 *   transition, the same way a listener report made from there does, and returns before it has taken effect; what it
 *   throws is dropped. [load] is the exception (it runs outside the player's transitions), and so is
 *   [AudioPlayer.prepare], which is not delayed. Each such call runs after the one before it, so none deepens the
 *   stack; a method that makes the player call that same method again every time (a [seekTo] that calls [seekTo])
 *   loops forever, and only the engine can end that loop.
 * - **Transport and settings calls tolerate the wrong state and do not throw** ([start], [pause], [seekTo],
 *   [setSpeed], [setVolume], [setLooping]): swallow the platform's "illegal state". If a method throws anyway,
 *   the player settles instead of wedging: a failing `prepare` step ends in [PlayerState.Error]; `release()`
 *   leaves the player [PlayerState.Idle] and disposed, then rethrows; `unload()` leaves it [PlayerState.Idle],
 *   then rethrows (when the teardown waits for an abandoned load to unwind, it finishes after `release()` has returned and what the engine throws then is dropped); a throwing position or completion read ends in [PlayerState.Error].
 * - **[seekTo] receives `0..Long.MAX_VALUE / 1_000_000`.** While the length is known the target is also clamped to
 *   `0..`[durationMs]. While it is unknown, a relative skip can pass the real end, and the engine clamps or
 *   ignores it.
 * - **A completion describes the playhead when it was reported.** While the engine is not started (after [load],
 *   after [pause], after it stopped at its end) its playhead moves only by [seekTo], and an end is reported only for a
 *   playhead at the end: one that played there while started, or that a [seekTo] onto the end put there. An end
 *   reported while the engine is not started is therefore one it reached before (its platform posted it before the
 *   pause), and [positionMs] reads the end until the next [seekTo]. Do not report it synchronously from inside
 *   [seekTo] unless the seek lands on the end. The player can drop a completion as stale only when it hears it
 *   before the superseding call returns, so an engine that hands its calls or its events to another thread must
 *   not report an end that a [seekTo] away from the end, already called, has superseded (even if that seek has not
 *   been applied yet). A seek made on another thread while the engine is already reporting an end (it has decided
 *   to and is calling the listener) does not supersede that end, because no method but [release] waits for a
 *   listener call; the player may then publish it. A seek made before that decision, or on the thread the engine
 *   reports on, is never affected. When the player drops a stale completion while playing it calls
 *   [start] again; an engine that stops at its end resumes from the seek target.
 * - **[setLooping]`(true)`: the engine restarts at the end without [PlaybackEngineListener.onCompleted].** An end
 *   the platform had already posted when looping was switched on is a real end of the source, not a looped one: it
 *   may still be reported, and the player (which owns the repeat mode and the chosen rate) restarts the source.
 * - **[setVolume] and [setLooping] apply to the loaded source and to every later one until changed.** The player
 *   also pushes them again before it publishes `Ready`, so an engine that forgets them on a new load does not
 *   lose them.
 *
 * @since 7.0.0 for [setVolume], [setLooping], [supportedSpeedRange], [dispose] and the contract text above.
 */
public interface PlaybackEngine {

    /**
     * Installs the callback sink for asynchronous events, replacing any previous one. Passing
     * `null` detaches — the player does this when it is released, after any load it abandoned has returned and before it
     * frees the source, so the detach never overlaps another call.
     *
     * @param listener the sink, or `null` to detach.
     */
    public fun setListener(listener: PlaybackEngineListener?)

    /**
     * Loads [source] and suspends until it is ready to play, discarding anything loaded before.
     *
     * A `CancellationException` thrown while the calling coroutine is still active (an engine's own
     * timeout) counts as a load failure, like any other throwable; the player surfaces it as
     * [PlayerState.Error].
     *
     * @param source what to load.
     * @throws Throwable any platform error — surfaced by the player as [PlayerState.Error].
     */
    public suspend fun load(source: AudioSource)

    /**
     * Starts or resumes output at the current playhead. A platform that does not let output start leaves the source
     * loaded and reports [PlaybackEngineListener.onStartRefused], from inside this call or later; it does not throw.
     */
    public fun start()

    /** Suspends output, leaving the playhead in place. */
    public fun pause()

    /**
     * Moves the playhead. [positionMs] is never negative and never above `Long.MAX_VALUE / 1_000_000`. It is clamped
     * to `0..`[durationMs] while the length is known; while [durationMs] is `0` a relative skip passes its
     * target unclamped by the length, the engine clamps it or ignores it, and the player publishes
     * what [positionMs] reports afterwards.
     *
     * @param positionMs target position in milliseconds.
     */
    public fun seekTo(positionMs: Long)

    /**
     * Sets the output rate. The caller has already clamped [speed] into the player's speed range. Must not
     * throw: a rate the platform refuses is ignored and playback keeps its previous rate.
     *
     * @param speed rate multiplier.
     */
    public fun setSpeed(speed: Float)

    /**
     * Sets the effective output volume, `0f..1f` (the player folds mute in as `0f`). Must not throw. Applies to
     * the loaded source and to every later one until changed.
     *
     * @param volume linear output volume.
     * @since 7.0.0
     */
    public fun setVolume(volume: Float)

    /**
     * Whether the platform restarts the source at its end instead of completing. While `true` the engine never
     * reports [PlaybackEngineListener.onCompleted]. Must not throw.
     *
     * @param looping `true` to restart at the end.
     * @since 7.0.0
     */
    public fun setLooping(looping: Boolean)

    /** Total length of the loaded source in milliseconds, or `0` if unknown. */
    public fun durationMs(): Long

    /** Current playhead position in milliseconds, or `0` if unknown. */
    public fun positionMs(): Long

    /**
     * The playback rates this engine can reproduce. The player reads it once, when it is created, so it must be
     * constant; the player's speed range is this intersected with the configured range. Default: any rate. A
     * range with a `NaN` or negative bound, an infinite lower bound, no positive rate (`0f..0f`), or an empty one, is an engine bug and makes `createAudioPlayer`
     * throw `IllegalArgumentException`.
     *
     * @since 7.0.0
     */
    public val supportedSpeedRange: ClosedFloatingPointRange<Float> get() = 0f..Float.POSITIVE_INFINITY

    /**
     * Takes the loaded source out of service; its native teardown may finish afterwards on an engine thread. The
     * engine stays reusable. Idempotent.
     */
    public fun release()

    /**
     * Frees what the engine keeps across sources. Called exactly once, from `AudioPlayer.release()`, after the last
     * [release] (which may itself be deferred until an abandoned load unwinds); nothing is called afterwards.
     * The default does nothing, which is truthful for an engine whose [release] frees everything.
     *
     * @since 7.0.0
     */
    public fun dispose() {}
}

/**
 * How a [PlaybackEngine] reports what it cannot report by returning: the source ran to its end, playback broke
 * after it had started, and playback started or stopped waiting for data.
 *
 * Failures raised *while loading* are thrown from [PlaybackEngine.load] instead — a caller is
 * already waiting there, so a callback would only be a second way to say the same thing.
 *
 * Its methods must return without waiting for another thread: an engine may call them while holding a lock of its
 * own, and its `release()` waits for a call already running.
 */
public interface PlaybackEngineListener {

    /**
     * The loaded source played to its end. Never reported for an end reached while looping; an end the platform
     * had already posted when looping was switched on may still arrive, and the player restarts the source then.
     */
    public fun onCompleted()

    /**
     * Playback failed after loading succeeded.
     *
     * Also honoured when it arrives after [PlaybackEngine.load] has returned but before the player has
     * published [PlayerState.Ready]: the player then ends in [PlayerState.Error], never in `Ready`. An
     * engine must not call it while `load` is still running — a load failure is thrown from `load`.
     *
     * @param cause the platform error, surfaced unchanged as [PlayerState.Error].
     */
    public fun onFailed(cause: Throwable)

    /**
     * Playback started or stopped waiting for data. The player publishes it through [AudioPlayer.isBufferingFlow]
     * while a source is loaded; a stall reported while it is still loading is held and published when the load
     * settles.
     *
     * @param isBuffering `true` when a stall began, `false` when it ended.
     * @since 7.0.0
     */
    public fun onBufferingChanged(isBuffering: Boolean)

    /**
     * The platform did not let a [PlaybackEngine.start] begin; the source stays loaded and nothing is playing. The
     * player pauses the engine, settles on [PlayerState.Paused] and publishes [refusal] through
     * [AudioPlayer.playRefusalFlow]. The default ignores it.
     *
     * @since 8.0.0
     */
    public fun onStartRefused(refusal: PlaybackRefusedException) {}
}

/**
 * A built-in engine that keeps something alive across sources while it is in use, such as the audio session on iOS:
 * the player calls [releaseForReplacement] instead of [PlaybackEngine.release] when its next call is a load.
 */
internal interface SourceReplacingEngine {

    /** [PlaybackEngine.release] of the source alone. A later `release` still lets everything go. */
    fun releaseForReplacement()
}

/**
 * The largest position the player hands to [PlaybackEngine.seekTo], `Long.MAX_VALUE / 1_000_000`: about 292
 * years, which still fits a `Long` in nanoseconds, so platforms that convert to microseconds or add offsets of
 * their own do not wrap around.
 *
 * @since 7.0.0
 */
internal const val MAX_ENGINE_POSITION_MS: Long = Long.MAX_VALUE / 1_000_000L
