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
 * ### Settings are the player's
 *
 * Speed, volume, mute and the repeat mode belong to the player, not to the engine: they are pushed to the
 * engine before a loaded source is published as `Ready` and whenever they change while a source is loaded, so
 * an engine that forgets them on a new load cannot lose them. Volume and mute reach the engine folded into one
 * effective volume (`0f` while muted).
 */
@OptIn(ToolkitInheritanceApi::class, ToolkitInternalApi::class)
private class EngineAudioPlayer(
    private val engine: PlaybackEngine,
    private val config: AudioPlayerConfig,
    coroutineContext: CoroutineContext,
) : AudioPlayer, PlaybackEngineListener {

    private val gate: StateMachineLock = StateMachineLock()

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
    private class Load(val job: CompletableJob, val finished: CompletableJob = Job())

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
        resolveSpeedRange(config.minPlaybackSpeed, config.maxPlaybackSpeed, engine.supportedSpeedRange)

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

    /** The volume the engine should output: [volumeFlow], or `0f` while muted. */
    private val effectiveVolume: Float
        get() = if (_isMutedFlow.value) MUTED_VOLUME else _volumeFlow.value

    init {
        engine.setListener(this)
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
                        freeEngineSource()
                    } catch (@Suppress("TooGenericExceptionCaught") cause: Throwable) {
                        // prepare never throws on failure: an engine that cannot drop its source settles on Error
                        // (the epoch moved, so whatever it reports is stale).
                        resetBuffering()
                        _playbackPositionFlow.value = 0L
                        _stateFlow.value = PlayerState.Error(cause)
                        return@exclusive false
                    }
                } else {
                    sourceEpoch.update { it + 1 }
                }
                resetBuffering()
                _playbackPositionFlow.value = 0L
                _stateFlow.value = PlayerState.Preparing
                engineHoldsSource = true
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
                    }
                    resetBuffering()
                    _stateFlow.value = PlayerState.Error(failure)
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
                if (currentLoad.value === load) {
                    try {
                        freeEngineSource()
                    } catch (@Suppress("TooGenericExceptionCaught") releaseFailure: Throwable) {
                        // Idle however the engine's release goes (a cancelled prepare settles on Idle); the caller
                        // still gets its cancellation, with the engine's exception attached.
                        if (releaseFailure !== cancellation) cancellation.addSuppressed(releaseFailure)
                    }
                    resetBuffering()
                    if (!released) _stateFlow.value = PlayerState.Idle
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
                predecessor.invokeOnCompletion { load.finished.complete() }
            }
        }

        gate.exclusive {
            if (!isCurrent(load)) return@exclusive
            // Still Preparing: a platform error that arrived after the engine's load returned but
            // before this block (see onFailed) already moved the state to Error, and Ready must not
            // overwrite it.
            if (_stateFlow.value !is PlayerState.Preparing) return@exclusive
            // Settings belong to the player and outlive every source; push them onto the fresh load before it is
            // published, so an engine that forgets them on a new load cannot lose them.
            val duration: Long
            try {
                engine.setSpeed(_playbackSpeedFlow.value)
                engine.setVolume(effectiveVolume)
                engine.setLooping(_repeatModeFlow.value == RepeatMode.One)
                duration = engine.durationMs()
            } catch (@Suppress("TooGenericExceptionCaught") cause: Throwable) {
                // A setting the engine refuses is not left as Preparing forever: free the source and settle on
                // Error. These calls are synchronous, so a CancellationException from one is the engine's failure.
                try {
                    freeEngineSource()
                } catch (@Suppress("TooGenericExceptionCaught") releaseFailure: Throwable) {
                    cause.addSuppressed(releaseFailure)
                }
                resetBuffering()
                _stateFlow.value = PlayerState.Error(cause)
                return@exclusive
            }
            _isBufferingFlow.value = preparingBuffering
            _stateFlow.value = PlayerState.Ready(duration)
        }
    }

    override fun play(): Unit = gate.exclusive { playLocked() }

    override fun pause(): Unit = gate.exclusive {
        if (released) return@exclusive
        val current: PlayerState = _stateFlow.value
        if (current !is PlayerState.Playing) return@exclusive

        engine.pause()
        stopPositionUpdates()
        val position: Long = engine.positionMs()
        _playbackPositionFlow.value = position
        _stateFlow.value = PlayerState.Paused(
            duration = freshDuration(current.duration),
            currentPosition = position,
        )
    }

    override fun stop(): Unit = gate.exclusive {
        if (released) return@exclusive
        val current: PlayerState = _stateFlow.value
        if (!current.isPlayable) return@exclusive

        engine.pause()
        stopPositionUpdates()
        engine.seekTo(0L)
        transportEpoch.update { it + 1 }
        _playbackPositionFlow.value = 0L
        _stateFlow.value = PlayerState.Ready(freshDuration(current.duration ?: 0L))
    }

    override fun seekTo(positionMs: Long): Unit = gate.exclusive { seekToLocked(positionMs) }

    override fun seekForward(amountMs: Long): Unit = gate.exclusive {
        if (released) return@exclusive
        if (!_stateFlow.value.isPlayable) return@exclusive
        seekToLocked(saturatingAdd(engine.positionMs(), amountMs), relative = true)
    }

    override fun seekBackward(amountMs: Long): Unit = gate.exclusive {
        if (released) return@exclusive
        if (!_stateFlow.value.isPlayable) return@exclusive
        // -Long.MIN_VALUE does not exist as a Long, so the largest amount stands in for it.
        seekToLocked(
            saturatingAdd(engine.positionMs(), if (amountMs == Long.MIN_VALUE) Long.MAX_VALUE else -amountMs),
            relative = true,
        )
    }

    override fun replay(): Unit = gate.exclusive {
        if (released) return@exclusive
        if (!_stateFlow.value.isPlayable) return@exclusive
        seekToLocked(0L)
        playLocked()
    }

    override fun setPlaybackSpeed(speed: Float): Unit = gate.exclusive {
        // NaN names no rate and coerceIn would pass it through, so it is ignored: the current rate
        // (always inside the range) stays. Infinities clamp to the range ends like any large value.
        if (speed.isNaN()) return@exclusive
        _playbackSpeedFlow.value = speed.coerceIn(playbackSpeedRange.start, playbackSpeedRange.endInclusive)
        if (released) return@exclusive
        if (_stateFlow.value is PlayerState.Playing) engine.setSpeed(_playbackSpeedFlow.value)
    }

    override fun setVolume(volume: Float): Unit = gate.exclusive {
        // NaN names no volume and coerceIn would pass it through, so it is ignored.
        if (volume.isNaN()) return@exclusive
        // + 0f: a signed zero becomes 0f (IEEE 754), so -0f and 0f are one value to StateFlow's bitwise equals.
        _volumeFlow.value = volume.coerceIn(MUTED_VOLUME, FULL_VOLUME) + 0f
        pushVolumeLocked()
    }

    override fun setMuted(muted: Boolean): Unit = gate.exclusive {
        _isMutedFlow.value = muted
        pushVolumeLocked()
    }

    override fun setRepeatMode(mode: RepeatMode): Unit = gate.exclusive {
        _repeatModeFlow.value = mode
        if (released) return@exclusive
        if (_stateFlow.value.isPlayable) engine.setLooping(mode == RepeatMode.One)
    }

    override fun unload(): Unit = gate.exclusive {
        if (released) return@exclusive
        stopPositionUpdates()
        // Idle however the engine's release goes: an engine that throws is rethrown after the reset, and
        // abandonLoad has already completed the placeholder, so the next prepare is not left waiting.
        try {
            abandonLoad(dispose = false)
        } finally {
            resetBuffering()
            _stateFlow.value = PlayerState.Idle
            _playbackPositionFlow.value = 0L
        }
    }

    override fun release(): Unit = gate.exclusive {
        if (released) return@exclusive
        released = true

        stopPositionUpdates()
        scope.cancel()
        // Idle however the engine's own calls go; the engine's exception is rethrown after the reset.
        try {
            try {
                engine.setListener(null)
            } finally {
                abandonLoad(dispose = true)
            }
        } finally {
            resetBuffering()
            _stateFlow.value = PlayerState.Idle
            _playbackPositionFlow.value = 0L
        }
    }

    // Both callbacks describe a loaded source. One arriving when nothing is loaded — posted by the
    // platform just before an unload or release detached it — is stale and must not resurrect state.
    // They arrive on the engine's thread and are submitted, never waited for.

    override fun onCompleted() {
        // Stamped here, on the reporting thread, before the action is queued behind a running transition.
        val source: Long = sourceEpoch.value
        val transport: Long = transportEpoch.value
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
        if (released || _stateFlow.value !is PlayerState.Playing) return
        engine.start()
        engine.setSpeed(_playbackSpeedFlow.value)
    }

    private fun completedLocked() {
        val current: PlayerState = _stateFlow.value
        if (released || !current.isPlayable) return
        val known: Long = freshDuration(current.duration ?: 0L)
        if (_repeatModeFlow.value == RepeatMode.One) {
            // An engine loops on its own and never reports this while looping, but the mode can change just as
            // the platform posts the end. Completed is never reached under One: start over, which is what the
            // platform would have done, but only a source that was playing. A paused one is rewound and stays
            // paused (a looping platform would have wrapped to 0 just before the pause); a Ready or Completed one
            // has nothing to restart.
            when (current) {
                is PlayerState.Playing -> {
                    engine.seekTo(0L)
                    engine.start()
                    _playbackPositionFlow.value = 0L
                    _stateFlow.value = PlayerState.Playing(duration = known, currentPosition = 0L)
                    startPositionUpdates()
                }
                is PlayerState.Paused -> {
                    engine.seekTo(0L)
                    _playbackPositionFlow.value = 0L
                    _stateFlow.value = PlayerState.Paused(duration = known, currentPosition = 0L)
                }
                else -> Unit
            }
            return
        }
        stopPositionUpdates()
        // A source of unknown length that played to its end has a length now: where it ended.
        val end: Long = if (known > 0L) known else engine.positionMs().takeIf { it > 0L } ?: _playbackPositionFlow.value
        resetBuffering()
        _playbackPositionFlow.value = end
        _stateFlow.value = PlayerState.Completed(end)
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
        val current: PlayerState = _stateFlow.value
        if (released || !(current.isPlayable || current is PlayerState.Preparing)) return
        stopPositionUpdates()
        resetBuffering()
        _stateFlow.value = PlayerState.Error(cause)
    }

    // A stall describes a loaded source. One that arrives while prepare still publishes the load is kept for its
    // last step; one when nothing is loaded is stale and must not leave an idle player "buffering".
    override fun onBufferingChanged(isBuffering: Boolean) {
        val stamp: Long = sourceEpoch.value
        gate.submit { if (stamp == sourceEpoch.value) bufferingChangedLocked(isBuffering) }
    }

    private fun bufferingChangedLocked(isBuffering: Boolean) {
        if (released) return
        val current: PlayerState = _stateFlow.value
        if (current is PlayerState.Preparing) {
            preparingBuffering = isBuffering
            return
        }
        // A stall after the end describes nothing the listener waits for: Completed is never buffering.
        if (!current.isPlayable || current is PlayerState.Completed) return
        _isBufferingFlow.value = isBuffering
    }

    // --- Transitions shared by several entry points. Lock held. ---

    private fun playLocked() {
        if (released) return
        val current: PlayerState = _stateFlow.value
        if (!current.isPlayable || current is PlayerState.Playing) return

        val duration: Long = freshDuration(current.duration ?: 0L)
        // A seek onto the end of a completed source leaves Paused with the playhead at the end, which
        // is the end just the same.
        val atEnd: Boolean = duration > 0L && engine.positionMs() >= duration
        if (current is PlayerState.Completed || atEnd) {
            // From the end there is nothing left to resume. MediaPlayer restarts from 0 on its own
            // while AVPlayer sits at the end without completing again, so rewind explicitly and make
            // both platforms mean the same thing.
            engine.seekTo(0L)
            transportEpoch.update { it + 1 }
            _playbackPositionFlow.value = 0L
        }
        engine.start()
        engine.setSpeed(_playbackSpeedFlow.value)
        _stateFlow.value = PlayerState.Playing(
            duration = duration,
            currentPosition = engine.positionMs(),
        )
        startPositionUpdates()
    }

    private fun seekToLocked(positionMs: Long, relative: Boolean = false) {
        if (released) return
        val current: PlayerState = _stateFlow.value
        if (!current.isPlayable) return

        val duration: Long = freshDuration(current.duration ?: 0L)
        // A length of 0 means the platform has not reported one yet (a live stream, a header not parsed).
        // An absolute seek still clamps to 0..0 then, but a relative skip has no end to clamp to: moving
        // from 30 s by +/-5 s must not land on 0, so its target goes to the engine, which knows better.
        // It is capped at MAX_ENGINE_POSITION_MS either way, because platforms convert to microseconds and add
        // offsets of their own, and a larger value wraps.
        val target: Long = if (relative && duration <= 0L) {
            positionMs.coerceIn(0L, MAX_ENGINE_POSITION_MS)
        } else {
            positionMs.coerceIn(0L, minOf(maxOf(0L, duration), MAX_ENGINE_POSITION_MS))
        }
        engine.seekTo(target)
        // A seek onto the end does not make an earlier completion stale; a seek anywhere else does.
        if (duration <= 0L || target < duration) transportEpoch.update { it + 1 }
        _playbackPositionFlow.value = target

        _stateFlow.value = when (current) {
            is PlayerState.Playing -> current.copy(duration = duration, currentPosition = target)
            is PlayerState.Paused -> current.copy(duration = duration, currentPosition = target)
            // Once the playhead has moved off the end, "completed" is no longer a true description
            // of the player — Paused is, and it is the state play() resumes from correctly.
            is PlayerState.Completed -> PlayerState.Paused(duration, target)
            // A Ready player picks up a length the platform learned since the load.
            is PlayerState.Ready -> PlayerState.Ready(duration)
            else -> current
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

    /** Runs the engine's load, returning its failure instead of throwing it. Cancellation still throws. */
    private suspend fun loadCatching(source: AudioSource): Throwable? = try {
        if (source is AudioSource.File && source.path.isBlank()) {
            // NSURL.fileURLWithPath("") raises an Objective-C exception Kotlin/Native cannot catch, so a
            // blank path never reaches an engine. release() keeps "a failed load leaves nothing loaded".
            freeEngineSource()
            return IllegalArgumentException("AudioSource.File path is blank")
        }
        engine.load(source)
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
     * @param dispose also [PlaybackEngine.dispose] the engine, after the source is freed: only on the final
     *   [release]. The engine is disposed (when asked) and the placeholder completes whatever the engine throws,
     *   whether this runs now or deferred until the abandoned load has unwound; it is never done from [unload].
     */
    private fun abandonLoad(dispose: Boolean) {
        val placeholder = Load(Job().apply { cancel() })
        val abandoned: Load? = currentLoad.getAndUpdate { placeholder }
        abandoned?.job?.cancel()
        val freeEngine: () -> Unit = {
            try {
                freeEngineSource()
            } finally {
                try {
                    if (dispose) engine.dispose()
                } finally {
                    placeholder.finished.complete()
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

    /**
     * The only way the player frees the engine's source. Every report the engine made before this returns belongs
     * to a dropped source and is stale, so the epoch moves — also when the engine's release throws, and also for a
     * report the engine makes from inside the release itself (it read the old epoch, and acts after this).
     * Safe without the lock: the epoch is an atomic cell.
     */
    private fun freeEngineSource() {
        try {
            engine.release()
        } finally {
            engineHoldsSource = false
            sourceEpoch.update { it + 1 }
        }
    }

    /** Lock held. Pushes the effective volume while a source is loaded; otherwise the next load picks it up. */
    private fun pushVolumeLocked() {
        if (released) return
        if (_stateFlow.value.isPlayable) engine.setVolume(effectiveVolume)
    }

    /** Lock held. A stall describes a source, so it ends with the source (and a new one starts clean). */
    private fun resetBuffering() {
        preparingBuffering = false
        _isBufferingFlow.value = false
    }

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
        try {
            duration = freshDuration(current.duration)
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
        if (!_stateFlow.compareAndSet(current, refreshed)) return
        _playbackPositionFlow.value = position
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
