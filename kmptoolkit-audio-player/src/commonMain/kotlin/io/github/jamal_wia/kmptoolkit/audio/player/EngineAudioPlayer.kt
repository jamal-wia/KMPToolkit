package io.github.jamal_wia.kmptoolkit.audio.player

import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Builds an [AudioPlayer] on top of an arbitrary [PlaybackEngine].
 *
 * Use this overload when you supply the engine yourself — a fake in a test, or your own Media3 or
 * game-audio backend. To play audio on a device, prefer the platform factories, which construct the
 * built-in engine for you: `createAudioPlayer(context)` in `androidMain`, `createAudioPlayer()` in
 * `iosMain`.
 *
 * The returned player takes ownership of [engine]: it installs itself as the engine's listener and
 * calls [PlaybackEngine.release] from its own [AudioPlayer.release]. Do not release the engine
 * yourself, and do not share one engine between two players.
 *
 * @param engine the platform seam to drive.
 * @param config tunables; see [AudioPlayerConfig].
 * @param coroutineContext context for the position-polling coroutine. The default is
 *   [Dispatchers.Default] — polling only reads two numbers and writes two `StateFlow`s, so it has no
 *   reason to occupy the main thread. Pass a `TestDispatcher` to make polling deterministic in
 *   tests. A [Job] in it is ignored: the player runs under a job of its own, so that releasing it
 *   never cancels a job that belongs to the caller.
 * @return a player in [PlayerState.Idle], ready for [AudioPlayer.prepare].
 */
public fun createAudioPlayer(
    engine: PlaybackEngine,
    config: AudioPlayerConfig = AudioPlayerConfig(),
    coroutineContext: CoroutineContext = Dispatchers.Default,
): AudioPlayer = EngineAudioPlayer(engine, config, coroutineContext)

/**
 * The whole state machine, once, in common code — the only part of this library that is worth
 * testing and the only part that would otherwise be duplicated per platform.
 *
 * The donor implementation this is ported from kept a full copy of these transitions inside each
 * platform engine, which is how the two drifted apart (its Android `stop()` re-prepared the source,
 * its iOS `stop()` released the player). Splitting the seam at [PlaybackEngine] leaves each platform
 * with nothing but API translation.
 *
 * ### One load at a time
 *
 * An engine is never asked to load while another load is still running on it. A [prepare] that
 * arrives mid-load cancels the load in flight and waits for it to finish unwinding before its own
 * begins; [unload] and [release] cancel it too. Without that, two overlapping loads interleave on
 * one native handle — the second one's `release()` tears down the player the first is still
 * awaiting, which on Android leaves the first `prepare` suspended forever and on iOS fails it with
 * an error that then overwrites the second one's state.
 *
 * Only the most recent load writes state. A superseded [prepare] returns quietly: the caller that
 * replaced it now owns the outcome.
 *
 * ### One transition at a time
 *
 * Every transition — a transport call, an engine callback, a poll tick, the steps of [prepare] around
 * the suspended load — runs under one [StateMachineLock], so none can interleave with another. Without
 * it, a poll tick on a background thread that read `Playing` just before the engine reported the end
 * on the main thread would write its stale `Playing` over `Completed`, and the player would claim to
 * be playing forever. Transport calls wait for the lock; engine callbacks and poll ticks never wait —
 * they are handed to the thread holding it. Everything marked "guarded" is touched only under it.
 *
 * ### A collector that calls back
 *
 * A collector on an immediate dispatcher (`Dispatchers.Main.immediate`, `Unconfined`) runs inside the write that
 * woke it and may call the player. Every transition therefore does its engine calls first, then publishes its flows
 * and writes [stateFlow] last, and every write of the position, the stall or the state goes through [publish]. A call
 * made from inside those writes acts on the state the running transition is establishing ([effectiveState]: inside the
 * writes of [pause] it treats the player as `Paused`), and the transition stops at the first write inside which the call
 * changed the player, so the call is never undone. [unload], [release] and a cancelled [prepare] are the exceptions:
 * the reset is their point, so it goes on unless a [prepare] the collector started now owns the source.
 *
 * ### An engine that calls back
 *
 * An engine that calls the player from inside one of the player's engine calls (directly, or through code it calls
 * synchronously) has that call run right after the running transition and before the outermost player call returns, like
 * a listener report made from there ([deferredFromEngine]): it acts on the state the transition published and is never
 * undone. Every engine call the player makes under the lock goes through one counted wrapper ([EngineCalls]), so no call
 * site can miss this. After `release()` the engine is never called again: `dispose` is the last call it receives.
 *
 * The [interrupted] checks after engine calls remain for a [prepare] such an engine starts synchronously in a coroutine
 * from inside one of its methods: [prepare] is not deferred, and a transition stops once it changed the player, leaving
 * behind only what the new state owes ([settleInterruptedPlay], [resumeAfterInterruptedEnd]). A call that throws after
 * the engine was already driven settles on `Error` ([settled]).
 *
 * ### Settings are the player's
 *
 * Speed, volume, mute and the repeat mode belong to the player, not to the engine: they are pushed to the
 * engine before a loaded source is published as `Ready` and whenever they change while a source is loaded, so
 * an engine that forgets them on a new load cannot lose them. Volume and mute reach the engine folded into one
 * effective volume (`0f` while muted).
 */
@OptIn(ToolkitInheritanceApi::class, ToolkitInternalApi::class)
private class EngineAudioPlayer(
    private val platform: PlaybackEngine,
    private val config: AudioPlayerConfig,
    coroutineContext: CoroutineContext,
) : AudioPlayer, PlaybackEngineListener {

    private val gate: StateMachineLock = StateMachineLock()

    /** How many of the player's engine calls are on the stack of the thread holding the lock. Guarded. */
    private var insideEngine: Int = 0

    /** Every non-suspending engine call goes through here, so [deferredFromEngine] knows about all of them. */
    private val engine: EngineCalls = EngineCalls()

    /**
     * The non-suspending members of [PlaybackEngine] the player calls, each counted in [insideEngine]. Not a
     * [PlaybackEngine]: `load`, which runs outside the lock, cannot be called through it by mistake. Lock held.
     */
    private inner class EngineCalls {
        fun setListener(listener: PlaybackEngineListener?): Unit = counted { platform.setListener(listener) }
        fun start(): Unit = counted { platform.start() }
        fun pause(): Unit = counted { platform.pause() }
        fun seekTo(positionMs: Long): Unit = counted { platform.seekTo(positionMs) }
        fun setSpeed(speed: Float): Unit = counted { platform.setSpeed(speed) }
        fun setVolume(volume: Float): Unit = counted { platform.setVolume(volume) }
        fun setLooping(looping: Boolean): Unit = counted { platform.setLooping(looping) }
        fun durationMs(): Long = counted { platform.durationMs() }
        fun positionMs(): Long = counted { platform.positionMs() }
        fun release(): Unit = counted { platform.release() }
        fun releaseForReplacement(): Unit = counted {
            (platform as? SourceReplacingEngine)?.releaseForReplacement() ?: platform.release()
        }
        fun dispose(): Unit = counted { platform.dispose() }

        private inline fun <T> counted(call: () -> T): T {
            insideEngine++
            try {
                return call()
            } finally {
                insideEngine--
            }
        }
    }

    /**
     * Lock held. A player call made by the engine from inside one of the player's own engine calls runs after the running
     * transition, exactly like a listener report made from there (StateMachineLock.submit), so it acts on the state that
     * transition published and nothing of it is undone. What it throws is dropped: nobody waits for it.
     */
    private fun deferredFromEngine(call: () -> Unit): Boolean {
        if (insideEngine == 0) return false
        gate.submit {
            try {
                call()
            } catch (@Suppress("TooGenericExceptionCaught") ignored: Throwable) {
                // A submitted action must not throw (StateMachineLock); the engine that asked is not waiting for an answer.
            }
        }
        return true
    }

    // A Job in the consumer's context would replace the SupervisorJob and make release() cancel the
    // consumer's own Job (a viewModelScope's, say), so it is stripped; everything else is kept.
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + coroutineContext.minusKey(Job))

    /** The polling coroutine while playing. Guarded. */
    private var positionJob: Job? = null

    /** The load in flight, or the last one to finish. Swapped with getAndUpdate by [prepare], [unload], [release]. */
    private val currentLoad: MutableStateFlow<Load?> = MutableStateFlow(null)

    /**
     * One [prepare] call. Deliberately not a data class: [currentLoad] swaps and compares with `equals`,
     * and identity equality is what makes "this very load" mean that.
     *
     * @property job parents the engine work, so cancelling it cancels exactly this load.
     * @property finished completes when the call, and every load before it, has fully unwound.
     *   Waiting on [job] would not do: a
     *   load cancelled while still waiting for its own predecessor has no children yet, so its job
     *   completes at once — and a third prepare waiting on it would start while the first is still
     *   running on the engine.
     */
    private class Load(val job: CompletableJob, val finished: CompletableJob = Job(), val isPlaceholder: Boolean = false)

    // Written under the lock; read unlocked by the fast-path check in prepare(), so it is an atomic cell
    // (a MutableStateFlow nothing collects) behind an accessor, the shape of EngineVideoPlayer.released.
    private val releasedCell: MutableStateFlow<Boolean> = MutableStateFlow(false)
    private var released: Boolean
        get() = releasedCell.value
        set(value) {
            releasedCell.value = value
        }

    /**
     * The one `Error` every [prepare] after [release] reports. [PlayerState.Error] compares its cause by
     * identity, so a fresh exception per call would be a new emission each time and a consumer that retries
     * on `Error` would loop forever. Created lazily so the stack trace points at the first misuse. Guarded.
     */
    private var releasedError: PlayerState.Error? = null

    private val _stateFlow: MutableStateFlow<PlayerState> = MutableStateFlow(PlayerState.Idle)
    override val stateFlow: StateFlow<PlayerState> = _stateFlow.asStateFlow()

    private val _playbackPositionFlow: MutableStateFlow<Long> = MutableStateFlow(0L)
    override val playbackPositionFlow: StateFlow<Long> = _playbackPositionFlow.asStateFlow()

    /**
     * The rates this player accepts: the configured range intersected with the engine's (rule in `AudioPlayer`'s
     * `playbackSpeedRange`). Computed once, here, so an engine with an invalid range fails `createAudioPlayer`
     * before it is wired to the player.
     */
    override val playbackSpeedRange: ClosedFloatingPointRange<Float> =
        // `platform`: a constant read while the player is being built, not a call a transition makes.
        resolveSpeedRange(config.minPlaybackSpeed, config.maxPlaybackSpeed, platform.supportedSpeedRange)

    // Clamped like every later value: a range that excludes 1.0 must not start outside itself.
    private val _playbackSpeedFlow: MutableStateFlow<Float> = MutableStateFlow(
        NORMAL_PLAYBACK_SPEED.coerceIn(playbackSpeedRange.start, playbackSpeedRange.endInclusive),
    )
    override val playbackSpeedFlow: StateFlow<Float> = _playbackSpeedFlow.asStateFlow()

    private val _volumeFlow: MutableStateFlow<Float> = MutableStateFlow(FULL_VOLUME)
    override val volumeFlow: StateFlow<Float> = _volumeFlow.asStateFlow()

    private val _isMutedFlow: MutableStateFlow<Boolean> = MutableStateFlow(false)
    override val isMutedFlow: StateFlow<Boolean> = _isMutedFlow.asStateFlow()

    private val _repeatModeFlow: MutableStateFlow<RepeatMode> = MutableStateFlow(RepeatMode.Off)
    override val repeatModeFlow: StateFlow<RepeatMode> = _repeatModeFlow.asStateFlow()

    private val _isBufferingFlow: MutableStateFlow<Boolean> = MutableStateFlow(false)
    override val isBufferingFlow: StateFlow<Boolean> = _isBufferingFlow.asStateFlow()

    private val _playRefusalFlow: MutableStateFlow<PlaybackRefusedException?> = MutableStateFlow(null)
    override val playRefusalFlow: StateFlow<PlaybackRefusedException?> = _playRefusalFlow.asStateFlow()

    /**
     * A stall the engine reported while [prepare] was still publishing the load: kept for [prepare]'s last step,
     * which publishes it with `Ready` (the engine reports each change once). Cleared with every source reset.
     * Guarded.
     */
    private var preparingBuffering: Boolean = false

    /**
     * Bumped by [freeEngineSource] (every `engine.release()` the player makes) and when a new source begins. A
     * report stamped with an older value belongs to a source the player has dropped. Written under the lock, read
     * without it, on the reporting thread: a [MutableStateFlow] only as an atomic cell.
     */
    private val sourceEpoch: MutableStateFlow<Long> = MutableStateFlow(0L)

    /**
     * Whether the engine may still hold a source this player handed it: set when a prepare begins, cleared by
     * [freeEngineSource]. A prepare frees such a source before it starts, so the replaced source is gone (and its
     * reports are stale) rather than racing the next load. Guarded.
     */
    private var engineHoldsSource: Boolean = false

    /**
     * Bumped, after the engine call, by every transition that moves the playhead off the end (a seek away from the
     * end, [stop], the rewind of a play from the end). A completion stamps it on the reporting thread and is
     * handled as stale when it moved: it described a playhead the transition has since left. Written under the
     * lock, read without it, like [sourceEpoch].
     */
    private val transportEpoch: MutableStateFlow<Long> = MutableStateFlow(0L)

    /**
     * Counts the completions the engine reported ([onCompleted]), bumped on the reporting thread. [seekToLocked] reads it
     * around the engine's seek: with no length known, a completion reported during a skip that does not move the playhead
     * back is how the player learns that the skip landed on the real end (the engine contract allows that report only then). Like [sourceEpoch], an
     * atomic cell.
     */
    private val completionsReported: MutableStateFlow<Long> = MutableStateFlow(0L)

    /** The volume the engine should output: [volumeFlow], or `0f` while muted. */
    private val effectiveVolume: Float
        get() = if (_isMutedFlow.value) MUTED_VOLUME else _volumeFlow.value

    /** Bumped by every [publish]: a transition compares it before and after a write to see whether a collector's call changed the player. Guarded. */
    private var writes: Long = 0L

    /**
     * The state the running transition is about to publish, set by [establishing] while it publishes the flows and the
     * state, `null` otherwise. [effectiveState] reads it, so a collector's call made from inside those writes acts on
     * the truth rather than on the state being left. Guarded.
     */
    private var establishing: PlayerState? = null

    /**
     * Lock held. Publishes [value] for the running transition. False when a collector called the player from inside this
     * write and that call changed something: the transition stops there (no later write, no engine call), so the
     * collector's call is never undone. A call that writes nothing does not interrupt.
     */
    private fun <T> publish(flow: MutableStateFlow<T>, value: T): Boolean {
        val mine: Long = ++writes
        flow.value = value
        return writes == mine
    }

    /**
     * Lock held. Whether the player was changed since [entry] (a value of [writes] taken when the transition began). A
     * call the engine makes to the player from inside its own call is deferred ([deferredFromEngine]) and changes nothing
     * here; only a [prepare] it starts synchronously in a coroutine does, and the transition then stops before its next
     * engine call or write, so that prepare is never undone.
     */
    private fun interrupted(entry: Long): Boolean = writes != entry

    /** Lock held. What a transition's entry reads: the state a running transition is establishing, else [stateFlow]. */
    private fun effectiveState(): PlayerState = establishing ?: _stateFlow.value

    /**
     * Lock held. Runs the publishing part of a transition whose engine calls are done and whose closing state is
     * [target]. When the block published nothing the outer target, if any, is restored; when it published anything the
     * target is cleared, since the published state has replaced what an outer transition was heading for.
     */
    private inline fun <T> establishing(target: PlayerState, block: () -> T): T {
        val outer: PlayerState? = establishing
        val before: Long = writes
        establishing = target
        try {
            return block()
        } finally {
            establishing = if (writes == before) outer else null
        }
    }

    /**
     * Lock held. Settles on `Idle` after the engine's source was dropped ([unload], [release] and the cancel path of
     * [prepare]). A call a collector makes from inside the reset sees `Idle`; a [prepare] such a call started owns the
     * state from then on ([stillOwner] turns false): the reset stops there, and the state shows `Preparing` for that
     * prepare unless it has already finished and published its own result.
     *
     * The playhead goes back to `0` on every path (a cancelled [prepare] too: its source is gone, and one whose caller was
     * cancelled before the load began still holds the playhead of the source it dropped).
     */
    private fun settleIdle(stillOwner: () -> Boolean) {
        establishing(PlayerState.Idle) {
            preparingBuffering = false
            if (stillOwner()) clearRefusal()
            if (stillOwner()) publish(_isBufferingFlow, false)
            if (stillOwner()) publish(_playbackPositionFlow, 0L)
            if (stillOwner()) {
                publish(_stateFlow, PlayerState.Idle)
            } else {
                val replacing: Load? = currentLoad.value
                if (!released && replacing != null && !replacing.isPlaceholder && !replacing.finished.isCompleted) {
                    publish(_stateFlow, PlayerState.Preparing)
                }
            }
        }
    }

    /**
     * Lock held. An engine call (a reading, or a command) the transition makes after it already drove the engine in the
     * same transition. A call that throws then would leave the state telling the opposite of the engine (`Playing` over a
     * paused one, `Ready` over a started one) or a poll that no longer runs: the player settles on `Error` (as a poll
     * tick does) instead, and the caller still hears the exception. The calls never suspend, so a [CancellationException]
     * from one is the engine's failure.
     */
    private inline fun <T> settled(call: () -> T): T = try {
        call()
    } catch (@Suppress("TooGenericExceptionCaught") cause: Throwable) {
        failedLocked(cause)
        throw cause
    }

    init {
        // `platform`: no transition runs yet and the lock is not held, so there is nothing to defer a call behind.
        platform.setListener(this)
    }

    override suspend fun prepare(source: AudioSource) {
        if (released) {
            gate.exclusive {
                _stateFlow.value = releasedError ?: PlayerState.Error(AudioPlayerReleasedException()).also { releasedError = it }
            }
            return
        }
        // A child of the caller's job, so the caller's cancellation still reaches the engine, and a
        // handle of our own, so a later prepare/unload/release can cancel just this load.
        val load = Load(Job(parent = currentCoroutineContext()[Job]))
        val previous: Load? = currentLoad.getAndUpdate { load }
        try {
            previous?.let {
                previous.job.cancel()
                previous.finished.join()
            }
            val started: Boolean = gate.exclusive {
                if (!isCurrent(load)) return@exclusive false
                stopPositionUpdates()
                // A new source begins: whatever the previous one still reports is stale. A source the engine still
                // holds is freed first, so its reports made until the engine drops it carry the old epoch too.
                if (engineHoldsSource) {
                    try {
                        // The old source is being dropped: a prepare the engine starts from inside its release finds the
                        // player preparing, not playing the source that is going away.
                        establishing(PlayerState.Preparing) { freeEngineSource(replacing = true) }
                    } catch (@Suppress("TooGenericExceptionCaught") cause: Throwable) {
                        // prepare never throws on failure: an engine that cannot drop its source settles on Error
                        // (the epoch moved, so whatever it reports is stale).
                        // A prepare the engine started from inside its failing release has settled this load.
                        if (!isCurrent(load)) return@exclusive false
                        val closing: PlayerState = PlayerState.Error(cause)
                        establishing(closing) {
                            if (resetSourceFlows()) publish(_stateFlow, closing)
                        }
                        return@exclusive false
                    }
                } else {
                    sourceEpoch.update { it + 1 }
                }
                // Not stopped by the write guard: a collector of one of these flows may have called the player, but this
                // prepare is a request of its own and goes on unless it was replaced or the player released.
                establishing(PlayerState.Preparing) {
                    preparingBuffering = false
                    clearRefusal()
                    publish(_isBufferingFlow, false)
                    publish(_playbackPositionFlow, 0L)
                    if (!isCurrent(load)) {
                        // Replaced from inside this reset by a prepare that waits for this one to unwind: show the state
                        // of the load that replaced it. An unload or release that replaced it has published Idle itself.
                        val replacing: Load? = currentLoad.value
                        if (!released && replacing != null && !replacing.isPlaceholder) publish(_stateFlow, PlayerState.Preparing)
                        return@exclusive false
                    }
                    engineHoldsSource = true
                    publish(_stateFlow, PlayerState.Preparing)
                }
                true
            }
            if (!started) return

            // The failure comes back as a value rather than being thrown out of withContext: an
            // exception crossing that boundary may be replaced by a stack-trace-recovered copy, and
            // PlayerState.Error promises the engine's own Throwable.
            val outcome: LoadOutcome = withContext(load.job) { boundedLoad(source) }
            val failure: Throwable? = outcome.failure
            if (failure != null) {
                gate.exclusive {
                    if (!isCurrent(load)) return@exclusive
                    // A timed-out load was cancelled, so the engine holds nothing; freeing it anyway keeps
                    // "a load that did not finish leaves nothing loaded" true whatever the engine does.
                    if (outcome.timedOut) {
                        try {
                            freeEngineSource()
                        } catch (@Suppress("TooGenericExceptionCaught") releaseFailure: Throwable) {
                            // The timeout is what the caller needs to hear; the engine's own failure rides along.
                            failure.addSuppressed(releaseFailure)
                        }
                        // A prepare the engine started from inside its release has replaced this load.
                        if (!isCurrent(load)) return@exclusive
                    }
                    val closing: PlayerState = PlayerState.Error(failure)
                    establishing(closing) {
                        if (resetBuffering()) publish(_stateFlow, closing)
                    }
                }
                return
            }
        } catch (cancellation: CancellationException) {
            if (currentLoad.value !== load) {
                // Superseded. Whatever replaced this load owns the engine and the state now; touching
                // either here would tear down the newer load. The engine's own cancellation path has
                // already discarded what this one got to.
                if (currentCoroutineContext().isActive) return
                throw cancellation
            }
            // The caller went away. A cancelled prepare must not leave a half-loaded engine
            // reachable: drop whatever it got to, report Idle rather than Error (nobody failed), and
            // let the cancellation propagate so structured concurrency still works.
            //
            // The caller may have been cancelled while still waiting for the load it replaced, which
            // is then still unwinding on the engine: releasing now would tear into it. Wait for it
            // first, and release only if nothing newer took over meanwhile. This load stays current
            // until its finally, so a prepare arriving meanwhile waits for all of it.
            withContext(NonCancellable) { previous?.finished?.join() }
            gate.exclusive {
                // Not after a release(): one that ran between the unlocked `released` check and the registration of this load
                // has already stopped the poll, freed the source, settled Idle and disposed the engine, and the load that
                // replaced its placeholder is never read again (every later prepare returns at the `released` check).
                if (isCurrent(load)) {
                    // A caller cancelled before its load began never reached the block that stops the poll and rewinds the
                    // playhead: a playing source it was about to replace is dropped here, so both happen here too.
                    stopPositionUpdates()
                    try {
                        freeEngineSource()
                    } catch (@Suppress("TooGenericExceptionCaught") releaseFailure: Throwable) {
                        // Idle however the engine's release goes (a cancelled prepare settles on Idle); the caller
                        // still gets its cancellation, with the engine's exception attached.
                        if (releaseFailure !== cancellation) cancellation.addSuppressed(releaseFailure)
                    }
                    if (!released) settleIdle { currentLoad.value === load && !released }
                    // The cancelled load stays current only until it has settled: a long-lived player must not keep the
                    // caller (its job is the cause the load's own job ended with) reachable. A spent placeholder that
                    // shares `finished` takes its place, so a prepare arriving later still waits for the whole unwind.
                    currentLoad.compareAndSet(load, Load(Job().apply { cancel() }, load.finished, isPlaceholder = true))
                }
            }
            throw cancellation
        } finally {
            load.job.complete()
            // Transitive: "this load and every load before it has unwound". A superseded load whose
            // caller is cancelled while it still waits for its predecessor rethrows without joining
            // it; completing `finished` right here would release a newer load (or abandonLoad's
            // engine.release) while that predecessor is still running on the engine. Chaining the
            // completion keeps the cancelled caller free and the ordering intact.
            val predecessor: Job? = previous?.finished
            if (predecessor == null || predecessor.isCompleted) {
                load.finished.complete()
            } else {
                // Through the gate's queue, not inline: a handler that completed `finished` itself would fire the next
                // cancelled caller's handler from inside its own call, one stack frame per caller, and thousands of
                // callers cancelled behind one slow unwind would overflow the stack. A submitted action that runs
                // another submit only queues it, so the chain unwinds in a loop.
                predecessor.invokeOnCompletion { gate.submit { load.finished.complete() } }
            }
        }

        gate.exclusive {
            if (!isCurrent(load)) return@exclusive
            // Still Preparing: a platform error that arrived after the engine's load returned but
            // before this block (see onFailed) already moved the state to Error, and Ready must not
            // overwrite it.
            if (effectiveState() !is PlayerState.Preparing) return@exclusive
            // Settings belong to the player and outlive every source; push them onto the fresh load before it is
            // published, so an engine that forgets them on a new load cannot lose them.
            val duration: Long
            val sourceAtPush: Long = sourceEpoch.value
            try {
                // A setting changed meanwhile (a collector, a prepare the engine started from inside one of these calls)
                // is pushed again and a dropped source ends this; the engine's other calls into the player run afterwards.
                var pushed: Triple<Float, Float, Boolean>
                var read: Long
                do {
                    pushed = Triple(_playbackSpeedFlow.value, effectiveVolume, _repeatModeFlow.value == RepeatMode.One)
                    // Checked after every call: a source dropped from inside one (a whole nested prepare can run there)
                    // must not receive the calls that follow.
                    engine.setSpeed(pushed.first)
                    if (!isCurrent(load) || sourceEpoch.value != sourceAtPush) return@exclusive
                    engine.setVolume(pushed.second)
                    if (!isCurrent(load) || sourceEpoch.value != sourceAtPush) return@exclusive
                    engine.setLooping(pushed.third)
                    if (!isCurrent(load) || sourceEpoch.value != sourceAtPush) return@exclusive
                    read = engine.durationMs()
                    if (!isCurrent(load) || sourceEpoch.value != sourceAtPush) return@exclusive
                } while (pushed != Triple(_playbackSpeedFlow.value, effectiveVolume, _repeatModeFlow.value == RepeatMode.One))
                duration = read
            } catch (@Suppress("TooGenericExceptionCaught") cause: Throwable) {
                // A setting the engine refuses is not left as Preparing forever: free the source and settle on
                // Error. These calls are synchronous, so a CancellationException from one is the engine's failure.
                // A source a nested prepare dropped (one the engine started from inside one of these calls) is not freed a
                // second time: a newer source is not this load's to free.
                if (!isCurrent(load) || sourceEpoch.value != sourceAtPush) return@exclusive
                try {
                    freeEngineSource()
                } catch (@Suppress("TooGenericExceptionCaught") releaseFailure: Throwable) {
                    cause.addSuppressed(releaseFailure)
                }
                if (!isCurrent(load)) return@exclusive
                val closing: PlayerState = PlayerState.Error(cause)
                establishing(closing) {
                    if (resetBuffering()) publish(_stateFlow, closing)
                }
                return@exclusive
            }
            val ready: PlayerState = PlayerState.Ready(duration)
            establishing(ready) {
                // The stall is a fact about the source: it stops only when the source was dropped (this load replaced,
                // released, or a new source begun). The state is a transport write and keeps the publish guard, so a
                // collector's play, seek or stop stands.
                val epoch: Long = sourceEpoch.value
                val bufferingStood: Boolean = publish(_isBufferingFlow, preparingBuffering)
                if (!bufferingStood || !isCurrent(load) || sourceEpoch.value != epoch) return@exclusive
                publish(_stateFlow, ready)
            }
        }
    }

    override fun play(): Unit = gate.exclusive {
        if (deferredFromEngine(::play)) return@exclusive
        playLocked()
    }

    override fun pause(): Unit = gate.exclusive {
        if (deferredFromEngine(::pause)) return@exclusive
        if (released) return@exclusive
        val current: PlayerState = effectiveState()
        if (current !is PlayerState.Playing) return@exclusive

        val entry: Long = writes
        // Until the engine calls are done a prepare the engine starts from inside them sees the state this pause heads for.
        establishing(PlayerState.Paused(current.duration, _playbackPositionFlow.value)) {
            engine.pause()
            stopPositionUpdates()
            if (interrupted(entry)) return@exclusive
            val position: Long = settled { engine.positionMs() }
            if (interrupted(entry)) return@exclusive
            val duration: Long = settled { freshDuration(current.duration) }
            if (interrupted(entry)) return@exclusive
            val closing: PlayerState = PlayerState.Paused(duration = duration, currentPosition = position)
            establishing(closing) {
                if (!publish(_playbackPositionFlow, position)) return@exclusive
                publish(_stateFlow, closing)
            }
        }
    }

    override fun stop(): Unit = gate.exclusive {
        if (deferredFromEngine(::stop)) return@exclusive
        if (released) return@exclusive
        val current: PlayerState = effectiveState()
        if (!current.isPlayable) return@exclusive

        val entry: Long = writes
        establishing(PlayerState.Ready(current.duration ?: 0L)) {
            engine.pause()
            stopPositionUpdates()
            if (interrupted(entry)) return@exclusive
            // The engine is paused already: a refusal of the seek settles on Error rather than keep Playing over it.
            settled { engine.seekTo(0L) }
            transportEpoch.update { it + 1 }
            if (interrupted(entry)) return@exclusive
            val duration: Long = settled { freshDuration(current.duration ?: 0L) }
            if (interrupted(entry)) return@exclusive
            val closing: PlayerState = PlayerState.Ready(duration)
            establishing(closing) {
                if (!publish(_playbackPositionFlow, 0L)) return@exclusive
                publish(_stateFlow, closing)
            }
        }
    }

    override fun seekTo(positionMs: Long): Unit = gate.exclusive {
        if (deferredFromEngine { seekTo(positionMs) }) return@exclusive
        seekToLocked(positionMs)
    }

    override fun seekForward(amountMs: Long): Unit = gate.exclusive {
        if (deferredFromEngine { seekForward(amountMs) }) return@exclusive
        if (released) return@exclusive
        if (!effectiveState().isPlayable) return@exclusive
        val from: Long = engine.positionMs()
        seekToLocked(saturatingAdd(from, amountMs), skipFrom = from)
    }

    override fun seekBackward(amountMs: Long): Unit = gate.exclusive {
        if (deferredFromEngine { seekBackward(amountMs) }) return@exclusive
        if (released) return@exclusive
        if (!effectiveState().isPlayable) return@exclusive
        // -Long.MIN_VALUE does not exist as a Long, so the largest amount stands in for it.
        val from: Long = engine.positionMs()
        seekToLocked(saturatingAdd(from, if (amountMs == Long.MIN_VALUE) Long.MAX_VALUE else -amountMs), skipFrom = from)
    }

    override fun replay(): Unit = gate.exclusive {
        if (deferredFromEngine(::replay)) return@exclusive
        if (released) return@exclusive
        if (!effectiveState().isPlayable) return@exclusive
        // The seek and the play are one transition: a collector that changed the player during the seek ends it.
        if (!seekToLocked(0L)) return@exclusive
        // The play starts from what the seek published, also when replay runs inside another transition's writes.
        establishing(_stateFlow.value) { playLocked() }
    }

    override fun setPlaybackSpeed(speed: Float): Unit = gate.exclusive {
        if (deferredFromEngine { setPlaybackSpeed(speed) }) return@exclusive
        // NaN names no rate and coerceIn would pass it through, so it is ignored: the current rate
        // (always inside the range) stays. Infinities clamp to the range ends like any large value.
        if (speed.isNaN()) return@exclusive
        _playbackSpeedFlow.value = speed.coerceIn(playbackSpeedRange.start, playbackSpeedRange.endInclusive)
        if (released) return@exclusive
        if (effectiveState() is PlayerState.Playing) engine.setSpeed(_playbackSpeedFlow.value)
    }

    override fun setVolume(volume: Float): Unit = gate.exclusive {
        if (deferredFromEngine { setVolume(volume) }) return@exclusive
        // NaN names no volume and coerceIn would pass it through, so it is ignored.
        if (volume.isNaN()) return@exclusive
        // + 0f: a signed zero becomes 0f (IEEE 754), so -0f and 0f are one value to StateFlow's bitwise equals.
        _volumeFlow.value = volume.coerceIn(MUTED_VOLUME, FULL_VOLUME) + 0f
        pushVolumeLocked()
    }

    override fun setMuted(muted: Boolean): Unit = gate.exclusive {
        if (deferredFromEngine { setMuted(muted) }) return@exclusive
        _isMutedFlow.value = muted
        pushVolumeLocked()
    }

    override fun setRepeatMode(mode: RepeatMode): Unit = gate.exclusive {
        if (deferredFromEngine { setRepeatMode(mode) }) return@exclusive
        _repeatModeFlow.value = mode
        if (released) return@exclusive
        // The flow's value, not the parameter: a collector of repeatModeFlow may have set another mode inside the write.
        if (effectiveState().isPlayable) engine.setLooping(_repeatModeFlow.value == RepeatMode.One)
    }

    override fun unload(): Unit = gate.exclusive {
        if (deferredFromEngine(::unload)) return@exclusive
        if (released) return@exclusive
        stopPositionUpdates()
        // Idle however the engine's release goes: an engine that throws is rethrown after the reset, and
        // abandonLoad has already completed the placeholder, so the next prepare is not left waiting.
        val placeholder: Load = newPlaceholder()
        try {
            // The source is being dropped: a prepare the engine starts from inside its release finds an idle player.
            establishing(PlayerState.Idle) { abandonLoad(placeholder, finalRelease = false) }
        } finally {
            // A prepare a collector called from inside the reset replaced the placeholder and owns the source and the
            // state now: the reset stops there, or it would overwrite what that prepare published for its own source.
            settleIdle { currentLoad.value === placeholder }
        }
    }

    override fun release(): Unit = gate.exclusive {
        if (deferredFromEngine(::release)) return@exclusive
        if (released) return@exclusive
        released = true

        stopPositionUpdates()
        scope.cancel()
        // Idle however the engine's own calls go; the engine's exception is rethrown after the reset when the teardown runs
        // now, and dropped when it is deferred until an abandoned load has unwound (nobody is waiting for it then).
        try {
            abandonLoad(newPlaceholder(), finalRelease = true)
        } finally {
            // A nested prepare is refused, so nothing replaces this reset.
            settleIdle { true }
        }
    }

    // Both callbacks describe a loaded source. One arriving when nothing is loaded — posted by the
    // platform just before an unload or release detached it — is stale and must not resurrect state.
    // They arrive on the engine's thread and are submitted, never waited for.

    override fun onCompleted() {
        // Stamped here, on the reporting thread, before the action is queued behind a running transition.
        val source: Long = sourceEpoch.value
        val transport: Long = transportEpoch.value
        completionsReported.update { it + 1 }
        gate.submit { completedOrStaleLocked(source, transport) }
    }

    private fun completedOrStaleLocked(source: Long, transport: Long) {
        if (source != sourceEpoch.value) return
        try {
            if (transport == transportEpoch.value) completedLocked() else staleCompletionLocked()
        } catch (@Suppress("TooGenericExceptionCaught") cause: Throwable) {
            // A submitted action must not throw (StateMachineLock), and a read that throws breaks the engine
            // contract: settle on Error instead. The calls are synchronous, so a CancellationException from one
            // is the engine's failure, not ours.
            failedLocked(cause)
        }
    }

    /**
     * A completion that a transport call made after it was reported superseded. The engine reached its end before
     * that call (a seek that was being applied as the end came), so the call wins and the completion is dropped. A
     * platform that stops at its end does not resume by itself on a seek made around it, so a player that is
     * Playing asserts the start again: the same pair [playLocked] makes. A no-op on an engine that is already
     * playing. A player that is not Playing is left alone: a paused one must not start.
     */
    private fun staleCompletionLocked() {
        if (released || effectiveState() !is PlayerState.Playing) return
        startAtChosenRate(writes)
    }

    /**
     * Lock held. Starts the engine and asserts the chosen rate: a platform may reset the rate when it starts (`AVPlayer.play()`),
     * and the rate is the one setting that start touches, so every path that starts a playing engine again ends with this pair
     * (the same one [playLocked] makes). False when a prepare the engine started from inside one of these calls changed the
     * player: the engine is not called again, and a player left `Playing` still gets what it owes ([settleInterruptedPlay]).
     */
    private fun startAtChosenRate(entry: Long): Boolean {
        engine.start()
        // A prepare started from inside the start ends this: only a player left Playing still owes the rate and the poll.
        if (interrupted(entry)) {
            settleInterruptedPlay()
            return false
        }
        settled { engine.setSpeed(_playbackSpeedFlow.value) }
        if (interrupted(entry)) {
            settleInterruptedPlay()
            return false
        }
        return true
    }

    private fun completedLocked() {
        val current: PlayerState = effectiveState()
        if (released || !current.isPlayable) return
        val entry: Long = writes
        val known: Long = freshDuration(current.duration ?: 0L)
        if (interrupted(entry)) return resumeAfterInterruptedEnd()
        if (_repeatModeFlow.value == RepeatMode.One) {
            // An engine loops on its own and never reports this while looping, but the mode can change just as
            // the platform posts the end. Completed is never reached under One: start over, which is what the
            // platform would have done, but only a source that was playing. A paused one is rewound and stays
            // paused (a looping platform would have wrapped to 0 just before the pause); a Ready or Completed one
            // has nothing to restart.
            when (current) {
                is PlayerState.Playing -> {
                    val closing: PlayerState = PlayerState.Playing(duration = known, currentPosition = 0L)
                    establishing(closing) {
                        engine.seekTo(0L)
                        if (interrupted(entry)) return
                        if (!startAtChosenRate(entry)) return
                    }
                    startPositionUpdates()
                    establishing(closing) {
                        if (!publish(_playbackPositionFlow, 0L)) return
                        publish(_stateFlow, closing)
                    }
                }
                is PlayerState.Paused -> {
                    val closing: PlayerState = PlayerState.Paused(duration = known, currentPosition = 0L)
                    establishing(closing) { engine.seekTo(0L) }
                    if (interrupted(entry)) return
                    establishing(closing) {
                        if (!publish(_playbackPositionFlow, 0L)) return
                        publish(_stateFlow, closing)
                    }
                }
                else -> Unit
            }
            return
        }
        stopPositionUpdates()
        // A source of unknown length that played to its end has a length now: where it ended.
        val end: Long = if (known > 0L) known else engine.positionMs().takeIf { it > 0L } ?: _playbackPositionFlow.value
        if (interrupted(entry)) return resumeAfterInterruptedEnd()
        val closing: PlayerState = PlayerState.Completed(end)
        establishing(closing) {
            if (!resetBuffering() || !publish(_playbackPositionFlow, end)) return resumeAfterInterruptedEnd()
            publish(_stateFlow, closing)
        }
    }

    /**
     * Lock held. The end the engine reported was acted on (the poll stopped) and a call made from inside the writes
     * that publish it (a collector's seek or play) changed the player. If that call left the player `Playing`, the
     * engine, which stopped at its end, is started again and polled, as for a completion a transport call superseded
     * ([staleCompletionLocked]); anything else it left owes nothing.
     */
    private fun resumeAfterInterruptedEnd() {
        if (released || effectiveState() !is PlayerState.Playing) return
        val entry: Long = writes
        if (!settled { startAtChosenRate(entry) }) return
        startPositionUpdates()
    }

    // Preparing counts as well: the engine installs its steady-state error callback when its load
    // returns, which is slightly before prepare() publishes Ready, and an error landing in that
    // window describes the source that was just loaded.
    override fun onFailed(cause: Throwable) {
        val stamp: Long = sourceEpoch.value
        gate.submit { if (stamp == sourceEpoch.value) failedLocked(cause) }
    }

    /** Lock held. Settles on Error for a loaded (or still publishing) source; a report with nothing loaded is stale. */
    private fun failedLocked(cause: Throwable) {
        val current: PlayerState = effectiveState()
        if (released || !(current.isPlayable || current is PlayerState.Preparing)) return
        stopPositionUpdates()
        val closing: PlayerState = PlayerState.Error(cause)
        establishing(closing) {
            if (resetBuffering()) publish(_stateFlow, closing)
        }
    }

    override fun onStartRefused(refusal: PlaybackRefusedException) {
        val stamp: Long = sourceEpoch.value
        gate.submit { if (stamp == sourceEpoch.value) startRefusedLocked(refusal) }
    }

    /**
     * Lock held. The engine did not start: the player that said `Playing` goes back to `Paused`, and the engine is
     * paused too, so that a start queued behind the refused one does not leave it playing under a paused state.
     */
    private fun startRefusedLocked(refusal: PlaybackRefusedException) {
        val current: PlayerState = effectiveState()
        if (released || current !is PlayerState.Playing) return
        val entry: Long = writes
        stopPositionUpdates()
        try {
            establishing(PlayerState.Paused(current.duration, _playbackPositionFlow.value)) {
                engine.pause()
                if (interrupted(entry)) return
                val position: Long = engine.positionMs()
                if (interrupted(entry)) return
                val closing: PlayerState = PlayerState.Paused(duration = current.duration, currentPosition = position)
                establishing(closing) {
                    if (!publish(_playRefusalFlow, refusal)) return
                    if (!publish(_playbackPositionFlow, position)) return
                    publish(_stateFlow, closing)
                }
            }
        } catch (@Suppress("TooGenericExceptionCaught") cause: Throwable) {
            // A submitted action must not throw (StateMachineLock).
            failedLocked(cause)
        }
    }

    // A stall describes a loaded source. One that arrives while prepare still publishes the load is kept for its
    // last step; one when nothing is loaded is stale and must not leave an idle player "buffering".
    override fun onBufferingChanged(isBuffering: Boolean) {
        val stamp: Long = sourceEpoch.value
        gate.submit { if (stamp == sourceEpoch.value) bufferingChangedLocked(isBuffering) }
    }

    private fun bufferingChangedLocked(isBuffering: Boolean) {
        if (released) return
        val current: PlayerState = effectiveState()
        if (current is PlayerState.Preparing) {
            preparingBuffering = isBuffering
            return
        }
        // A stall after the end describes nothing the listener waits for: Completed is never buffering.
        if (!current.isPlayable || current is PlayerState.Completed) return
        publish(_isBufferingFlow, isBuffering)
    }

    // --- Transitions shared by several entry points. Lock held. ---

    private fun playLocked() {
        if (released) return
        val current: PlayerState = effectiveState()
        if (!current.isPlayable || current is PlayerState.Playing) return
        if (!clearRefusal()) return

        val entry: Long = writes
        val duration: Long = freshDuration(current.duration ?: 0L)
        if (interrupted(entry)) return
        // A seek onto the end of a completed source leaves Paused with the playhead at the end, which
        // is the end just the same.
        val atEnd: Boolean = duration > 0L && engine.positionMs() >= duration
        if (interrupted(entry)) return
        val rewind: Boolean = current is PlayerState.Completed || atEnd
        if (rewind) {
            // From the end there is nothing left to resume. MediaPlayer restarts from 0 on its own
            // while AVPlayer sits at the end without completing again, so rewind explicitly and make
            // both platforms mean the same thing.
            engine.seekTo(0L)
            transportEpoch.update { it + 1 }
            if (interrupted(entry)) return
        }
        // From the start on the engine runs: a prepare the engine starts from inside these calls sees a playing player.
        val position: Long = establishing(PlayerState.Playing(duration = duration, currentPosition = if (rewind) 0L else _playbackPositionFlow.value)) {
            engine.start()
            if (interrupted(entry)) return settleInterruptedPlay()
            // A refusal of the rate settles on Error rather than keep Ready or Paused over a running engine.
            settled { engine.setSpeed(_playbackSpeedFlow.value) }
            if (interrupted(entry)) return settleInterruptedPlay()
            val read: Long = settled { engine.positionMs() }
            if (interrupted(entry)) return settleInterruptedPlay()
            read
        }
        // Every engine call and the poll come before the first write, so a collector's call from inside a write
        // finds the player playing, as the state it sees says.
        startPositionUpdates()
        val closing: PlayerState = PlayerState.Playing(duration = duration, currentPosition = position)
        establishing(closing) {
            // The position the state carries, also when no rewind: an engine may land a seek elsewhere than requested.
            if (!publish(_playbackPositionFlow, position)) return
            publish(_stateFlow, closing)
        }
    }

    /**
     * Lock held. A play the engine started, interrupted by a prepare the engine started from inside one of its calls. If
     * the player is left `Playing`, this play still owes what makes `Playing` true: the rate the
     * engine plays at and the poll. Anything else it left (`Paused`, `Idle`, a released player) owes nothing.
     */
    private fun settleInterruptedPlay() {
        if (released || effectiveState() !is PlayerState.Playing) return
        settled { engine.setSpeed(_playbackSpeedFlow.value) }
        startPositionUpdates()
    }

    /**
     * Lock held. Returns whether the seek ran to its end without a collector's call changing the player; a seek that
     * has nothing to do (released, not playable) also returns true: there was nothing to interrupt.
     *
     * @param skipFrom the playhead a relative skip started from, `null` for an absolute seek.
     */
    private fun seekToLocked(positionMs: Long, skipFrom: Long? = null): Boolean {
        if (released) return true
        val current: PlayerState = effectiveState()
        if (!current.isPlayable) return true

        val entry: Long = writes
        val duration: Long = freshDuration(current.duration ?: 0L)
        if (interrupted(entry)) return false
        // A length of 0 means the platform has not reported one yet (a live stream, a header not parsed).
        // An absolute seek still clamps to 0..0 then, but a relative skip has no end to clamp to: moving
        // from 30 s by +/-5 s must not land on 0, so its target goes to the engine, which knows better.
        // It is capped at MAX_ENGINE_POSITION_MS either way, because platforms convert to microseconds and add
        // offsets of their own, and a larger value wraps.
        val target: Long = if (skipFrom != null && duration <= 0L) {
            positionMs.coerceIn(0L, MAX_ENGINE_POSITION_MS)
        } else {
            positionMs.coerceIn(0L, minOf(maxOf(0L, duration), MAX_ENGINE_POSITION_MS))
        }
        // The state the seek heads for, for a playhead at [at].
        fun stateAt(at: Long): PlayerState = when (current) {
            is PlayerState.Playing -> current.copy(duration = duration, currentPosition = at)
            is PlayerState.Paused -> current.copy(duration = duration, currentPosition = at)
            // Once the playhead has moved off the end, "completed" is no longer a true description
            // of the player — Paused is, and it is the state play() resumes from correctly.
            is PlayerState.Completed -> PlayerState.Paused(duration, at)
            // A Ready player picks up a length the platform learned since the load.
            is PlayerState.Ready -> PlayerState.Ready(duration)
            else -> current
        }
        val next: PlayerState = stateAt(target)
        // A prepare the engine starts from inside the seek sees the state the seek heads for.
        val reportedBefore: Long = completionsReported.value
        establishing(next) { engine.seekTo(target) }
        // A seek onto the end does not make an earlier completion stale; a seek anywhere else does. With no length known
        // the end cannot be told from the target: a relative skip can pass the real end, and the engine, which clamps
        // onto it, reports the completion from inside the seek (the only time the engine contract lets it). That report
        // marks a seek that landed on the end, so it is kept like the known-length one. A seek that moves the playhead
        // back (seekBackward, an absolute seek, which is clamped to 0 with no length, replay) supersedes any end reported
        // meanwhile, also one reported on another thread while the seek ran.
        val landedOnEnd: Boolean = if (duration > 0L) {
            target >= duration
        } else {
            skipFrom != null && target >= skipFrom && completionsReported.value != reportedBefore
        }
        if (!landedOnEnd) transportEpoch.update { it + 1 }
        if (interrupted(entry)) return false
        // With no length known the player cannot clamp: the engine does, or ignores the seek (a live source), so what the
        // seek published is what the engine reports. A known length is clamped here, and the target stands.
        val landed: Long = if (duration > 0L) target else settled { engine.positionMs() }
        if (interrupted(entry)) return false
        val closing: PlayerState = stateAt(landed)
        return establishing(closing) {
            if (!publish(_playbackPositionFlow, landed)) false else publish(_stateFlow, closing)
        }
    }

    /** What [boundedLoad] settled on: [failure] is `null` for a successful load, [timedOut] marks the deadline. */
    private class LoadOutcome(val failure: Throwable?, val timedOut: Boolean = false)

    /**
     * Runs [loadCatching] under [AudioPlayerConfig.loadTimeout]. Called inside `withContext(load.job)`, so the
     * deadline cancels only this load. [Duration.INFINITE][kotlin.time.Duration.INFINITE] starts no timer.
     *
     * When the timer fires, the block's job is cancelled and [loadCatching] sees `isActive == false`, so it
     * rethrows instead of reporting the cancellation as an engine failure; `withTimeoutOrNull` then returns
     * `null`. A caller's or a newer load's cancellation arrives through the same parent and is not a timeout.
     */
    private suspend fun boundedLoad(source: AudioSource): LoadOutcome {
        if (config.loadTimeout == Duration.INFINITE) return LoadOutcome(loadCatching(source))
        return withTimeoutOrNull(config.loadTimeout) { LoadOutcome(loadCatching(source)) }
            ?: LoadOutcome(AudioPlayerLoadTimeoutException(config.loadTimeout), timedOut = true)
    }

    /**
     * NSURL.fileURLWithPath("") raises an Objective-C exception Kotlin/Native cannot catch, so a blank path never
     * reaches an engine. release() keeps "a failed load leaves nothing loaded"; an engine whose release throws does not
     * change the reason the caller hears (the `IllegalArgumentException`), it rides along as suppressed.
     */
    private fun refuseBlankPath(): Throwable {
        val refusal = IllegalArgumentException("AudioSource.File path is blank")
        try {
            // This runs inside the load, outside the lock, and every engine call but load is made under it.
            gate.exclusive { freeEngineSource() }
        } catch (@Suppress("TooGenericExceptionCaught") releaseFailure: Throwable) {
            refusal.addSuppressed(releaseFailure)
        }
        return refusal
    }

    /** Runs the engine's load, returning its failure instead of throwing it. Cancellation still throws. */
    private suspend fun loadCatching(source: AudioSource): Throwable? = try {
        if (source is AudioSource.File && source.path.isBlank()) return refuseBlankPath()
        // `platform`: load suspends and runs outside the lock by design; a call made from inside it runs at once.
        platform.load(source)
        null
    } catch (cancellation: CancellationException) {
        // Active here means neither the caller nor this load (superseded, unload, release) was cancelled:
        // the engine gave up on its own, which is a load failure like any other. Decided here, inside
        // withContext(load.job), so the throwable never crosses that boundary and stays the engine's own.
        if (currentCoroutineContext().isActive) cancellation else throw cancellation
    } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
        // Deliberately broad: an engine reports every load failure by throwing, and the whole point
        // of PlayerState.Error is to hand that Throwable to the consumer unchanged instead of
        // guessing which platform types are worth catching.
        failure
    }

    /**
     * Lock held. Ends whatever load is current and frees the engine — but only once that load has
     * finished unwinding, since freeing the engine under a load that is still running on it is exactly
     * the interleaving this class exists to rule out.
     *
     * The load is replaced by an already-cancelled placeholder whose [Load.finished] completes after
     * the engine is freed, so a [prepare] arriving in the meantime still waits for all of it. Swapping
     * in `null` instead would let that prepare start while the abandoned load was still unwinding.
     *
     * @param placeholder the [newPlaceholder] that replaces the load; the caller keeps it, so it can tell afterwards
     *   whether a [prepare] a collector called meanwhile replaced it.
     * @param finalRelease only from [release]: also detach the listener (first) and [PlaybackEngine.dispose] the engine
     *   (after the source is freed). The detach waits with everything else for the abandoned load to unwind, so it never
     *   overlaps the engine's `load` ("never two at once"). Whatever the engine throws, the source is freed, the engine is
     *   disposed (when asked) and the placeholder completes, whether this runs now or deferred; it is never done from
     *   [unload]. The synchronous path rethrows what the engine throws (pinned by AudioPlayerCatalogueAdvP1Test); the
     *   deferred path drops it, as nobody is waiting.
     */
    private fun abandonLoad(placeholder: Load, finalRelease: Boolean) {
        val abandoned: Load? = currentLoad.getAndUpdate { placeholder }
        abandoned?.job?.cancel()
        val freeEngine: () -> Unit = {
            try {
                if (finalRelease) engine.setListener(null)
            } finally {
                try {
                    freeEngineSource()
                } finally {
                    try {
                        if (finalRelease) engine.dispose()
                    } finally {
                        placeholder.finished.complete()
                    }
                }
            }
        }
        val unwinding: Job? = abandoned?.finished?.takeUnless { it.isCompleted }
        if (unwinding == null) {
            freeEngine()
        } else {
            // Completes on whichever thread finishes the abandoned prepare; back under the lock
            // from there, like every other engine call.
            unwinding.invokeOnCompletion {
                gate.submit {
                    try {
                        freeEngine()
                    } catch (@Suppress("TooGenericExceptionCaught") ignored: Throwable) {
                        // A submitted action must not throw (StateMachineLock), and nobody is waiting to receive
                        // it here; the engine was disposed (when asked) and the placeholder has completed either way.
                    }
                }
            }
        }
    }

    private fun newPlaceholder(): Load = Load(Job().apply { cancel() }, isPlaceholder = true)

    /**
     * The only way the player frees the engine's source. Every report the engine made before this returns belongs
     * to a dropped source and is stale, so the epoch moves — also when the engine's release throws, and also for a
     * report the engine makes from inside the release itself (it read the old epoch, and acts after this).
     * Lock held.
     *
     * @param replacing true when a load into the same engine follows at once, so that what the engine keeps across
     *   sources while it is in use (the audio session on iOS) is not let go in between.
     */
    private fun freeEngineSource(replacing: Boolean = false) {
        try {
            if (replacing) engine.releaseForReplacement() else engine.release()
        } finally {
            engineHoldsSource = false
            sourceEpoch.update { it + 1 }
        }
    }

    /** Lock held. Pushes the effective volume while a source is loaded; otherwise the next load picks it up. */
    private fun pushVolumeLocked() {
        if (released) return
        if (effectiveState().isPlayable) engine.setVolume(effectiveVolume)
    }

    /** Lock held. A stall describes a source, so it ends with the source (and a new one starts clean). False when a collector's call changed the player in the middle (see [publish]). */
    private fun resetBuffering(): Boolean {
        preparingBuffering = false
        return publish(_isBufferingFlow, false)
    }

    /** Lock held. Resets everything that describes a source, never the settings. False as [resetBuffering]. */
    private fun resetSourceFlows(): Boolean {
        if (!clearRefusal() || !resetBuffering()) return false
        return publish(_playbackPositionFlow, 0L)
    }

    /** Lock held. A refusal describes one play, so the next one and the next source start without it. False as [resetBuffering]. */
    private fun clearRefusal(): Boolean = _playRefusalFlow.value == null || publish(_playRefusalFlow, null)

    private fun isCurrent(load: Load): Boolean = !released && currentLoad.value === load

    /** Lock held. (Re)starts polling; each tick is submitted, so it is serialized like a callback. */
    private fun startPositionUpdates() {
        stopPositionUpdates()
        positionJob = scope.launch {
            val poller: Job? = currentCoroutineContext()[Job]
            while (isActive) {
                delay(config.positionUpdateIntervalMs)
                gate.submit { pollLocked(poller) }
            }
        }
    }

    /** Lock held. One poll tick of [poller] — a no-op if polling was stopped or restarted since. */
    private fun pollLocked(poller: Job?) {
        if (released || poller == null || positionJob !== poller) return
        val current: PlayerState = _stateFlow.value
        if (current !is PlayerState.Playing) return
        val duration: Long
        val position: Long
        val entry: Long = writes
        try {
            duration = freshDuration(current.duration)
            // After a prepare the engine started from inside the length read, the engine is not read again.
            if (interrupted(entry)) return
            position = engine.positionMs()
        } catch (@Suppress("TooGenericExceptionCaught") cause: Throwable) {
            // A tick has no caller to receive this: left to the scope's handler it would end the poll silently or
            // crash the thread. A reading that throws breaks the engine contract; settle on Error instead. The
            // readings never suspend, so a CancellationException from one is the engine's failure, not the tick's.
            failedLocked(cause)
            return
        }
        // Compare-and-set as well as the lock: the tick must only ever refine the Playing state it
        // read, never replace a state another transition wrote.
        val refreshed: PlayerState.Playing = current.copy(duration = duration, currentPosition = position)
        // The position first, the state last, like every transition: a collector of the state finds the position flow
        // already agreeing. A collector of the position that changed the player published its own state and position:
        // they stand, and the compare-and-set below fails.
        if (!publish(_playbackPositionFlow, position)) return
        _stateFlow.compareAndSet(current, refreshed)
    }

    /**
     * Lock held. The length to publish: a positive platform value wins, because a length reported after
     * playback started replaces the `0` of "not known yet"; `0` never overwrites a length already known,
     * so a live stream that flaps back to `0` does not reset a progress bar. [reported] is a reading the
     * caller already took.
     */
    private fun freshDuration(known: Long, reported: Long = engine.durationMs()): Long =
        if (reported > 0L) reported else known

    /** Lock held. */
    private fun stopPositionUpdates() {
        positionJob?.cancel()
        positionJob = null
    }

    private companion object {
        const val NORMAL_PLAYBACK_SPEED: Float = 1.0f
        const val FULL_VOLUME: Float = 1.0f
        const val MUTED_VOLUME: Float = 0.0f
    }
}

/** `a + b` that stops at [Long.MAX_VALUE] / [Long.MIN_VALUE] instead of wrapping around. */
private fun saturatingAdd(a: Long, b: Long): Long {
    val sum: Long = a + b
    // Overflow happened exactly when both operands share a sign that the sum does not.
    return if (((a xor sum) and (b xor sum)) < 0L) {
        if (a < 0L) Long.MIN_VALUE else Long.MAX_VALUE
    } else {
        sum
    }
}

/**
 * The speed range of a player: the configured range intersected with the engine's. If the two do not overlap, the
 * configuration cannot be honoured and the range collapses to the single engine bound nearest the configured one.
 *
 * @throws IllegalArgumentException if [engineRange] has a `NaN` or negative bound, or is empty: an engine bug,
 *   surfaced where the engine is wired.
 */
private fun resolveSpeedRange(
    configMin: Float,
    configMax: Float,
    engineRange: ClosedFloatingPointRange<Float>,
): ClosedFloatingPointRange<Float> {
    val engineMin: Float = engineRange.start
    val engineMax: Float = engineRange.endInclusive
    require(!engineMin.isNaN() && !engineMax.isNaN()) { "PlaybackEngine.supportedSpeedRange has a NaN bound: $engineRange" }
    require(engineMin >= 0f && engineMax >= 0f) { "PlaybackEngine.supportedSpeedRange has a negative bound: $engineRange" }
    require(engineMin <= engineMax) { "PlaybackEngine.supportedSpeedRange is empty: $engineRange" }
    // A rate of 0 is not "paused" and an infinite one is not a rate: neither may become the player's only speed.
    require(engineMin.isFinite()) { "PlaybackEngine.supportedSpeedRange has an infinite lower bound: $engineRange" }
    require(engineMax > 0f) { "PlaybackEngine.supportedSpeedRange allows no positive rate: $engineRange" }
    val low: Float = maxOf(configMin, engineMin)
    val high: Float = minOf(configMax, engineMax)
    if (low <= high) return low..high
    // Disjoint: the engine's range lies below the configured one, or above it.
    return if (engineMax < configMin) engineMax..engineMax else engineMin..engineMin
}
