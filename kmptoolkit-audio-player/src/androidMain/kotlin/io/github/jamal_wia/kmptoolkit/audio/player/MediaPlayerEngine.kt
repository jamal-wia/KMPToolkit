package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * [PlaybackEngine] backed by [android.media.MediaPlayer].
 *
 * `MediaPlayer` rather than Media3/ExoPlayer on purpose: this module is a small playback seam, and
 * ExoPlayer would add megabytes of transitively-published dependency to every consumer that only
 * wanted to play a notification chime. A consumer who needs ExoPlayer's format support can supply
 * their own [PlaybackEngine] — that is what the interface is public for.
 *
 * @param context application context, used only to open [AudioSource.Asset] file descriptors.
 * @param opener the blocking step of a load, [SourceOpener]; tests replace it to park a load inside the platform call.
 * @param ioView the dispatcher of the engine's blocking work (opens and native frees); tests replace it to make a
 *   dispatch refuse or to hold it.
 */
internal class MediaPlayerEngine(
    context: Context,
    private val opener: SourceOpener = ContextSourceOpener(context),
    ioView: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(OPEN_PARALLELISM),
) : PlaybackEngine {

    /**
     * The view the engine's tasks run on. A dispatcher that throws instead of taking a task leaves the coroutine of that
     * task unstarted and `Active` for ever, a leaked child of [openScope] (the coroutine library gives it no way to end).
     * So the view is answered for here: a task its `dispatch` refuses is cancelled and run in place. The task body runs
     * (the engine launches with `ATOMIC`), finds its job cancelled and ends the load without blocking, or just frees the
     * handle (the documented fallback of a refused free), and the coroutine finishes. The view's `isDispatchNeeded`
     * is asked inside [dispatch] for the same reason: thrown from the override itself it would strand the task just
     * like a throwing `dispatch`, so this class keeps the default answer (`true`) and handles both calls in one place.
     */
    private class GuardedView(private val view: CoroutineDispatcher) : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            // A view may take the task and still throw: the task runs at most once, by whoever gets there first.
            val taken: MutableStateFlow<Boolean> = MutableStateFlow(false)
            val once = Runnable { if (taken.compareAndSet(false, true)) block.run() }
            try {
                if (view.isDispatchNeeded(context)) view.dispatch(context, once) else once.run()
            } catch (failure: Throwable) {
                context[Job]?.cancel(CancellationException("the engine's IO view refused the task", failure))
                once.run()
                if (failure !is Exception) throw failure
            }
        }
    }

    /**
     * The engine's one cell of state about a load: an installed open and, once its task has published it, the live
     * handle. A class without `equals`, so [MutableStateFlow.compareAndSet] compares by identity: the instance a load
     * installed is its token, and a task can publish only into that very instance's place.
     */
    private class Open(val player: MediaPlayer?)

    // The live handle, and the token of a load still opening. One cell, so that "the load is still wanted and nothing
    // is published yet" and the publish itself are one compare-and-set: release() and a cancelled load clear the cell
    // first, and a task that finds it changed releases its own handle instead (PLAN 5.4). Written by the load, its IO
    // task, and release() wherever that runs; read by transport calls and by the platform's callbacks (the fence
    // below). A state holder rather than a @Volatile field (D-21/D-24).
    private val slot: MutableStateFlow<Open?> = MutableStateFlow(null)

    // Runs the blocking open of a source. Its tasks always finish by themselves (they release what they cannot
    // publish), so nothing ever has to cancel this scope. Not Dispatchers.IO itself: an abandoned open keeps its
    // thread until the platform returns, and on the shared pool (64 threads) that many abandoned opens would stall the
    // next load and every other IO job of the app. A view with its own, larger parallelism gets threads of its own
    // (limitedParallelism of Dispatchers.IO is not capped by the pool's limit), so an abandoned open costs a thread and
    // nothing else; only past OPEN_PARALLELISM parked opens would a new open wait.
    private val openScope: CoroutineScope =
        CoroutineScope(SupervisorJob() + GuardedView(ioView))

    // Native frees handed to openScope by release() and not finished yet: counted when scheduled, uncounted when the
    // free has returned. Read only by tests, as the barrier that tells "no free has run" from "no free is left".
    private val pendingFrees: MutableStateFlow<Int> = MutableStateFlow(0)

    /** How many native frees [release] scheduled that have not finished yet. */
    internal val queuedFrees: Int
        get() = pendingFrees.value

    /** The live `MediaPlayer`, or `null` while nothing is loaded or a load has not published its handle yet. */
    internal val livePlayer: MediaPlayer?
        get() = slot.value?.player

    // The load's wait for prepareAsync, while there is one, so that release() can end it.
    private val preparing: MutableStateFlow<CancellableContinuation<Unit>?> = MutableStateFlow(null)

    // Makes "is this player still current" and the listener call that follows one step with respect to release():
    // a platform callback runs both under it, release() takes the engine out of service under it. A callback then
    // either has returned before release() returns, or enters afterwards and fails the fence - the clause of
    // PlaybackEngine "never call the listener after release() returns; a call already running on another thread has
    // returned before release() returns". Re-entrant, because the player may call release() from inside a callback.
    // Never held across player.release() or the blocking open; the listener's own calls only submit to the player's
    // lock-free queue, so no lock cycle can form through it.
    // low-level-sync: blocking-thread - platform callbacks and release() are plain threads that must wait for each other
    private val callbackLock: ReentrantLock = ReentrantLock()

    // Written by the player's thread, read by the platform's callbacks on the main looper and by whichever thread
    // reports from inside a call: a plain field would let a callback keep calling a listener that was cleared. A cell
    // (nothing collects it), so the write is visible to the callback's next read.
    // Holds a fresh [ListenerSlot] per setListener call, never the listener itself (D-9): a cell compares by equals,
    // so a second listener equal to the first would be dropped and the replaced one would keep receiving events, and
    // a listener whose equals throws would break a plain detach.
    private val listener: MutableStateFlow<ListenerSlot?> = MutableStateFlow(null)

    /** One installation of a listener. A class without `equals`: the cell compares it by identity. */
    private class ListenerSlot(val listener: PlaybackEngineListener)

    // The volume and looping the player last asked for. They outlive every load (a fresh MediaPlayer starts at
    // full volume, without looping), so each load applies them again. Atomic cells, like mediaPlayer.
    private val volume: MutableStateFlow<Float> = MutableStateFlow(FULL_VOLUME)
    private val looping: MutableStateFlow<Boolean> = MutableStateFlow(false)

    // The rate setSpeed last asked for, `null` until one is asked for. Remembered because the platform cannot be told a
    // rate while it is not playing (see setSpeed), and the engine's own restart after a superseded end must play at it.
    // Kept across loads, like the iOS engine's (the player pushes the rate on every load anyway).
    private val speed: MutableStateFlow<Float?> = MutableStateFlow(null)

    /**
     * A seek away from the end that the platform has not confirmed yet, on [player]. While it is in the cell, an end of
     * that player is one the seek superseded. [confirmable] turns `true` on the main looper once everything that was
     * queued there before the seek was called has been delivered: only a seek completion heard after that can be this
     * seek's, not an earlier one's.
     */
    private class PendingSeek(val player: MediaPlayer) {
        val confirmable: MutableStateFlow<Boolean> = MutableStateFlow(false)
    }

    // Written by seekTo on the caller's thread (and put back there when the platform refuses the seek), read and cleared
    // by the platform's callbacks on the main looper. The latest seek wins: one to the end (or in a source of unknown
    // length) empties the cell.
    private val pendingSeek: MutableStateFlow<PendingSeek?> = MutableStateFlow(null)

    // The handle start() was last called on and pause() has not been called since: whether a dropped, superseded end
    // has to set the platform (which stopped there) playing again.
    private val playRequested: MutableStateFlow<MediaPlayer?> = MutableStateFlow(null)

    // The looper MediaPlayer delivers its callbacks on here (see load); used only to mark a point in its queue.
    private val callbackHandler: Handler = Handler(Looper.getMainLooper())

    override fun setListener(listener: PlaybackEngineListener?) {
        this.listener.value = listener?.let(::ListenerSlot)
    }

    override suspend fun load(source: AudioSource) {
        release()
        // A caller that has already left starts no platform work: the open below would otherwise run for nobody
        // (suspendCancellableCoroutine runs its block even for a cancelled job).
        currentCoroutineContext().ensureActive()

        // Created and opened off the main thread deliberately: setDataSource does blocking I/O for a file or a
        // URL. MediaPlayer delivers its callbacks on the main looper when the creating thread has no Looper of
        // its own, which is exactly what happens on the IO pool - so this needs no main-thread dispatcher and the
        // module needs no kotlinx-coroutines-android dependency.
        val installed = Open(null)
        slot.value = installed
        val player: MediaPlayer
        // The handle of this load once the open published it: what a failure below is read against.
        var opened: MediaPlayer? = null
        try {
            player = openSource(source, installed)
            opened = player

            // Set under callbackLock by the error callback that failed the load: a later error is then part of the
            // failing load, which throws it from load(), not a playback failure to report ("an engine must not call
            // onFailed while load is still running").
            var failedByError = false
            suspendCancellableCoroutine { continuation: CancellableContinuation<Unit> ->
                // The wait is registered and checked in one step under callbackLock, where release() clears the cell and
                // wakes it: either release() ran first and this sees the cleared cell, or it runs after and finds the
                // registered wait. A release() that cleared the cell before the wait existed has nobody else to wake
                // (decision D-4). Every platform call after that goes through whileCurrent, which checks the cell
                // before the call: a release() that ran meanwhile (from another thread, or from inside the previous
                // platform call) ends the load with a cancellation instead of another call on the freed handle.
                val registered: Boolean = callbackLock.withLock {
                    isCurrent(player).also { current: Boolean -> if (current) preparing.value = continuation }
                }
                if (registered) continuation.invokeOnCancellation { preparing.compareAndSet(continuation, null) }
                // Every resume happens under callbackLock, where release() also resumes: prepared, error and
                // release() race, and exactly one of them finds the continuation active.
                val started: Boolean = registered &&
                    whileCurrent(player) {
                        player.setOnPreparedListener {
                            callbackLock.withLock { if (continuation.isActive) continuation.resume(Unit) }
                        }
                    } &&
                    whileCurrent(player) {
                        player.setOnErrorListener { _, what: Int, extra: Int ->
                            val error: IOException = mediaPlayerError(what, extra)
                            // Awaited: the load fails. Resumed by prepared: report it as a playback failure -
                            // the player honours that until it publishes Ready - rather than keep it for a
                            // later check that could miss it. Cancelled (superseded, caller cancelled,
                            // unloaded): drop it, nobody failed and the cancel path reports Idle.
                            callbackLock.withLock {
                                if (continuation.isActive) {
                                    failedByError = true
                                    continuation.resumeWithException(error)
                                } else if (!continuation.isCancelled && !failedByError) reportIfCurrent(player) { it.onFailed(error) }
                            }
                            true
                        }
                    } &&
                    // Installed before prepareAsync so that buffering during the preparation reaches the player, which
                    // holds it until it publishes Ready. Fenced like the steady callbacks.
                    whileCurrent(player) { player.setOnInfoListener(infoListener(player)) } &&
                    whileCurrent(player) { player.prepareAsync() }
                if (!started) {
                    // Under the lock every resumer holds, so this cannot be a second resume.
                    callbackLock.withLock {
                        if (continuation.isActive) {
                            continuation.resumeWithException(CancellationException("released before the load began waiting"))
                        }
                    }
                }
            }
            preparing.value = null
            // release() may have freed this source after the prepared callback resumed the wait but before this
            // coroutine ran again (the resume is queued on the caller's dispatcher): release() then found nothing to
            // wake. A returning load promises a loaded source, so end it like a release during the wait (D-4).
            callbackLock.withLock {
                if (!isCurrent(player)) throw CancellationException("released while the load was resuming")
            }
            // Swap the one-shot preparation callbacks for the steady-state ones. Doing it here rather
            // than before prepareAsync() keeps a load failure out of onFailed(): the exception above is
            // the single, already-awaited report of it. Each step is a whileCurrent one, like the calls before the wait:
            // a release() that landed meanwhile ends the load without another call on the handle.
            // These calls return at once on the platform and run on the load's own thread, like every transport call
            // (PlaybackEngine: a call documented as returning at once is not native work); only the open and the native
            // free run off it.
            whileCurrentOrCancel(player) { player.setOnPreparedListener(null) }
            whileCurrentOrCancel(player) { applyOutputSettings(player) }
            // Fenced by handle: the platform reads a player's listener on the main looper while load()
            // or release() clears it on another thread, so a callback of a player the engine has already
            // replaced can still arrive. Unfenced it would complete or fail the source that replaced it.
            whileCurrentOrCancel(player) { player.setOnSeekCompleteListener { onSeekApplied(player) } }
            whileCurrentOrCancel(player) { player.setOnCompletionListener { onPlayedToEnd(player) } }
            whileCurrentOrCancel(player) {
                player.setOnErrorListener { _, what: Int, extra: Int ->
                    reportIfCurrent(player) { it.onFailed(mediaPlayerError(what, extra)) }
                    true
                }
            }
            // The steps after the wait do not suspend: a cancellation that landed during them is seen only here, and a
            // cancelled load leaves nothing loaded.
            currentCoroutineContext().ensureActive()
        } catch (failure: Throwable) {
            // Covers a source that would not attach, a prepare error, a platform that refuses one of the steady-state
            // setters above, and cancellation of the awaiting coroutine: whichever it was, the half-prepared player
            // must not outlive this call, and a load that throws publishes nothing. Clearing the cell first is also
            // what makes a still-running open release its own handle instead of publishing. Whether the caller left or
            // is waiting for the answer, the handle is out of service before load throws and its native free runs off
            // the caller's path (see release): a failed or cancelled load returns promptly whatever the native
            // release does.
            // A platform call that was already running when release() took the handle out of service (one that cannot
            // be checked first) fails on a freed handle: that failure is the release's doing, so the load ends as a
            // released load does, not with the platform's state error.
            val releasedMeanwhile: Boolean = opened?.let { handle: MediaPlayer -> !isCurrent(handle) } ?: false
            release()
            if (releasedMeanwhile && failure is Exception && failure !is CancellationException) {
                throw CancellationException("released while the load was running").apply { initCause(failure) }
            }
            throw failure
        }

        // The last step: a release() that completed anywhere after the guard above has freed this source, and a
        // returning load promises a live one. Past this check the release is ordered after the load, as for any call.
        callbackLock.withLock {
            if (!isCurrent(player)) throw CancellationException("released while the load was finishing")
        }
    }

    override fun start() {
        withPlayer { player ->
            playRequested.value = player
            if (!player.isPlaying) player.start()
        }
    }

    override fun pause() {
        // Cleared before the platform call: see onPlayedToEnd, which reads it again after its own start().
        playRequested.value = null
        withPlayer { player -> if (player.isPlaying) player.pause() }
    }

    override fun seekTo(positionMs: Long) {
        // MediaPlayer.seekTo takes an Int. A relative skip in a source of unknown length arrives unclamped
        // (up to Long.MAX_VALUE), and truncating it would wrap to a negative or tiny value. Saturating
        // gives the platform's own "far end": it clamps to the duration once it knows one.
        withPlayer { player ->
            val target: Int = positionMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            // A platform that cannot say the length right now is still asked to seek.
            val duration: Int = try {
                player.duration
            } catch (_: IllegalStateException) {
                0
            }
            // "Away from the end" needs a known end: an unknown length (0 or negative) supersedes nothing.
            val pending: PendingSeek? = if (target < duration) PendingSeek(player) else null
            // Recorded, and its marker queued, before the platform hears of the seek: an end delivered from now on is
            // already superseded, and the platform's confirmation cannot be queued ahead of the marker.
            val previous: PendingSeek? = pendingSeek.getAndUpdate { pending }
            if (pending != null) callbackHandler.post { pending.confirmable.value = true }
            try {
                player.seekTo(target)
            } catch (refused: Throwable) {
                // A refused seek moves nothing: it supersedes nothing and leaves an earlier accepted seek in effect.
                pendingSeek.compareAndSet(pending, previous)
                throw refused
            }
        }
    }

    override fun setSpeed(speed: Float) {
        this.speed.value = speed
        // Only while playing: assigning playbackParams to a paused MediaPlayer starts playback on
        // several API levels, which would turn "choose a speed" into "start playing".
        withPlayer { player ->
            if (player.isPlaying) applyRate(player, speed)
        }
    }

    /** Gives a playing [player] the rate [rate]. */
    private fun applyRate(player: MediaPlayer, rate: Float) {
        try {
            player.playbackParams = player.playbackParams.setSpeed(rate)
        } catch (_: IllegalArgumentException) {
            // The device refuses this rate. Playback goes on at the previous one: a crash, or a
            // player state out of step with audio that is already playing, would be worse.
        }
    }

    /**
     * Puts the rate setSpeed last asked for on [player], only while it is playing (see setSpeed). Applied again until the
     * cell is unchanged, so a setSpeed from another thread during this call is the last rate the platform hears (as in
     * applyOutputSettings). A platform state error here is swallowed, so the caller's loop still re-checks a pause.
     */
    private fun applyRememberedSpeed(player: MediaPlayer) {
        try {
            var rate: Float
            do {
                rate = speed.value ?: return
                if (!player.isPlaying) return
                applyRate(player, rate)
            } while (rate.toRawBits() != speed.value?.toRawBits())
        } catch (_: IllegalStateException) {
            // Released or failed meanwhile: the restart loop's re-check (and the release's own path) decide what follows.
        }
    }

    override fun setVolume(volume: Float) {
        this.volume.value = volume
        withPlayer { player -> player.setVolume(volume, volume) }
    }

    override fun setLooping(looping: Boolean) {
        this.looping.value = looping
        withPlayer { player -> player.isLooping = looping }
    }

    override fun durationMs(): Long = withPlayer { player ->
        player.duration.toLong().coerceAtLeast(0L)
    } ?: 0L

    override fun positionMs(): Long = withPlayer { player ->
        player.currentPosition.toLong().coerceAtLeast(0L)
    } ?: 0L

    /**
     * Takes the engine out of service in place (the cell is cleared, a load waiting for prepare is woken, the
     * listeners are detached, so nothing is reported for the handle from here on), then runs the native
     * `MediaPlayer.release()` on the engine's own IO view: the real call can block (a network prepare or a stalled
     * stream) and no method but `load` waits for native work. The handle is freed exactly once, whatever the view does:
     * its task frees it, or, if the launch itself fails, the caller does in place; a refused dispatch still runs the
     * task (see `CoroutineStart.ATOMIC`), and a task that was taken before the view failed finds the handle claimed.
     * Only a view with 512 parked opens or frees would delay the task.
     */
    override fun release() {
        val free: Free = detach() ?: return
        try {
            detachListeners(free.player)
        } finally {
            // Even if the platform threw an Error out of a setter above: the handle left the cell, nothing else can
            // reach it, so its free is scheduled before that Error leaves.
            scheduleFree(free)
        }
    }

    /** A handle that left the cell and is to be freed once: [claimed] is won by whichever of the task and the fallback runs first. */
    private class Free(val player: MediaPlayer) {
        val claimed: MutableStateFlow<Boolean> = MutableStateFlow(false)
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun scheduleFree(free: Free) {
        try {
            // ATOMIC: the body runs even if the dispatcher refuses the task (the coroutine library then cancels the
            // job and hands the task to a fallback thread), so the handle is never dropped unfreed.
            openScope.launch(start = CoroutineStart.ATOMIC) { runFree(free) }
        } catch (failure: Throwable) {
            // The dispatcher threw out of the launch itself (the library reports it as a DispatchException, which is not
            // a RuntimeException). It may have taken the task before it threw, so the free is claimed: whichever of the
            // task and this call runs first frees the handle, the other finds it claimed and does nothing.
            runFree(free)
            if (failure !is Exception) throw failure
        }
    }

    private fun runFree(free: Free) {
        if (!free.claimed.compareAndSet(false, true)) return
        try {
            freeHandle(free.player)
        } finally {
            pendingFrees.update { it - 1 }
        }
    }

    /**
     * Takes the engine out of service for the live handle and returns it as a [Free] to schedule, or `null` if there is
     * none. The cell is cleared whole, token and handle together: an open still in flight loses its place first. A load
     * parked in prepareAsync is woken here, under the lock its callbacks resume under. The free is counted before the
     * cell is cleared, so a handle that is out of service is never missing from [queuedFrees]; whoever finds a [Free]
     * returned owes it exactly one [runFree].
     */
    private fun detach(): Free? = callbackLock.withLock {
        var taken: MediaPlayer? = null
        while (true) {
            val previous: Open = slot.value ?: break
            val handle: MediaPlayer? = previous.player
            if (handle != null) pendingFrees.update { it + 1 }
            if (slot.compareAndSet(previous, null)) {
                taken = handle
                break
            }
            // The cell changed under us (an open published): look again, and take back the count made for the old value.
            if (handle != null) pendingFrees.update { it - 1 }
        }
        // Neither may keep a handle that is out of service reachable.
        pendingSeek.value = null
        playRequested.value = null
        preparing.getAndUpdate { null }?.let { waiting: CancellableContinuation<Unit> ->
            if (waiting.isActive) waiting.resumeWithException(CancellationException("released while preparing"))
        }
        taken?.let(::Free)
    }

    private fun detachListeners(player: MediaPlayer) {
        try {
            player.setOnPreparedListener(null)
            player.setOnCompletionListener(null)
            player.setOnSeekCompleteListener(null)
            player.setOnErrorListener(null)
            player.setOnInfoListener(null)
        } catch (_: RuntimeException) {
            // A platform that refuses to detach: the cell is already empty, so nothing else could free the handle.
        }
    }

    private fun freeHandle(player: MediaPlayer) {
        try {
            player.release()
        } catch (_: RuntimeException) {
            // Already torn down by the platform (or refusing): the handle is gone either way, and release() must not
            // replace the failure a load is reporting.
        }
    }

    /** Puts the player's volume and looping on a freshly prepared [player]. */
    private fun applyOutputSettings(player: MediaPlayer) {
        // Each setting on its own: a platform that refuses one (an IllegalStateException, "released by the platform
        // meanwhile; the load's own error path reports it") must not keep the other from the loaded source.
        try {
            // setVolume()/setLooping() write their cell and then apply to the published player, so a request that
            // lands while this runs is applied by that call too, possibly before our older value reaches the
            // platform. Applying again until the cell is unchanged makes the newest request the last one applied.
            // Compared by bits: NaN is never equal to itself.
            var applied: Float
            do {
                applied = volume.value
                player.setVolume(applied, applied)
            } while (applied.toRawBits() != volume.value.toRawBits())
        } catch (_: IllegalStateException) {
            // Refused or released by the platform meanwhile; looping below is still applied.
        }
        try {
            var appliedLooping: Boolean
            do {
                appliedLooping = looping.value
                player.isLooping = appliedLooping
            } while (appliedLooping != looping.value)
        } catch (_: IllegalStateException) {
            // As above.
        }
    }

    /**
     * Creates a `MediaPlayer`, opens [source] on it on the IO pool and returns it published as the live handle.
     *
     * The caller gets control back at once when it is cancelled, whatever the platform call is doing. A task that has
     * not yet started its open when that happens (it is queued behind others) never starts it. Otherwise the task is
     * an orphan: it finishes its blocking open, finds that [installed] is no longer the cell's value, releases
     * its own `MediaPlayer` and ends. The handle is therefore never freed under a running `setDataSource`
     * ([AudioPlayer.release]), and an orphan never touches the listener or any other state of the engine.
     */
    @OptIn(DelicateCoroutinesApi::class)
    private suspend fun openSource(source: AudioSource, installed: Open): MediaPlayer =
        suspendCancellableCoroutine { continuation: CancellableContinuation<MediaPlayer> ->
            // ATOMIC, like the free in release(): a view that refuses the task (an executor that rejects) makes the
            // coroutine library cancel the job and hand the task to a fallback thread, and a cancelled plain launch
            // would never run its body, leaving this load waiting for ever.
            openScope.launch(start = CoroutineStart.ATOMIC) {
                // Run by the fallback thread of a refused dispatch (the job is already cancelled, and the scope itself
                // is never cancelled): the load is told, and the blocking open is not run on a thread that is not ours.
                if (!isActive) {
                    continuation.resumeWithException(RejectedExecutionException("the engine's IO view refused the open"))
                    return@launch
                }
                // Checked where the work starts, not where it was queued: the open scope runs a bounded number of
                // opens at once, so a task can wait behind parked ones long after its load left. A load that was
                // cancelled, released or superseded meanwhile gets no platform work (no handle, no setDataSource).
                // An active continuation with a lost cell is a release() from another thread: told, so it cannot wait.
                if (!continuation.isActive || slot.value !== installed) {
                    continuation.resumeWithException(CancellationException("released before the source began opening"))
                    return@launch
                }
                val created: MediaPlayer
                try {
                    created = MediaPlayer()
                } catch (failure: Throwable) {
                    continuation.resumeWithException(failure)
                    return@launch
                }
                try {
                    opener.open(created, source)
                } catch (failure: Throwable) {
                    // The load is told even if the native free dies with an Error (which then goes on to the uncaught
                    // path): a load that waits for this task must always end.
                    try {
                        releaseQuietly(created)
                    } finally {
                        continuation.resumeWithException(failure)
                    }
                    return@launch
                }
                // The one publish: only into the place this load installed, and only while it is still there.
                if (slot.compareAndSet(installed, Open(created))) {
                    continuation.resume(created)
                } else {
                    // Cancelled, released or superseded while the platform call ran: nobody can reach this handle.
                    // A load still waiting for it (release() from another thread) is told, so it cannot wait forever;
                    // a cancelled one ignores this.
                    try {
                        releaseQuietly(created)
                    } finally {
                        continuation.resumeWithException(CancellationException("released while the source was opening"))
                    }
                }
            }
        }

    private fun releaseQuietly(player: MediaPlayer) {
        try {
            player.release()
        } catch (_: RuntimeException) {
            // The handle is gone either way, and there is nobody to tell.
        }
    }

    /**
     * Runs [block] against the live player, or returns `null` if there is none.
     *
     * `MediaPlayer` throws `IllegalStateException` for a call made in a state it did not expect —
     * after an error, or between a release and the state update above it. Swallowing that here is
     * what lets the player above stay a pure state machine, as [PlaybackEngine] requires.
     */
    private inline fun <T> withPlayer(block: (MediaPlayer) -> T): T? {
        val player: MediaPlayer = slot.value?.player ?: return null
        return try {
            block(player)
        } catch (_: IllegalStateException) {
            null
        }
    }

    /** The platform applied a seek of [player]: ends it raises from here on are real ones. */
    private fun onSeekApplied(player: MediaPlayer) {
        val pending: PendingSeek = pendingSeek.value ?: return
        if (pending.player === player && pending.confirmable.value) pendingSeek.compareAndSet(pending, null)
    }

    /**
     * The platform's completion of [player]. One heard while a seek away from the end is pending was queued before the
     * platform applied that seek, so it is not reported ("an engine must not report an end that a seek away from the
     * end, already called, has superseded"). `MediaPlayer` stopped at that end: if playback was asked for, it is
     * started again and goes on from the seek target.
     */
    private fun onPlayedToEnd(player: MediaPlayer) {
        callbackLock.withLock {
            if (!isCurrent(player)) return
            val superseding: PendingSeek? = pendingSeek.value?.takeIf { it.player === player }
            if (superseding == null) {
                // Cleared before the report, which may call start() again from inside it.
                playRequested.compareAndSet(player, null)
                reportIfCurrent(player) { it.onCompleted() }
            } else {
                // A seek supersedes the one end raised before it. Forgotten here too, so that a platform that never
                // confirms the seek cannot have every later end dropped.
                pendingSeek.compareAndSet(superseding, null)
                if (playRequested.value === player) resumeAfterSupersededEnd(player)
            }
        }
    }

    /**
     * Starts [player] again after a dropped end, at the rate setSpeed last asked for: the engine is the one starting the
     * platform here, so it asserts the rate, as the player does after every start it makes. start() and pause() run
     * without a lock: the latest of them wins.
     */
    private fun resumeAfterSupersededEnd(player: MediaPlayer) {
        try {
            do {
                val wanted: Boolean = playRequested.value === player
                if (wanted) {
                    player.start()
                    applyRememberedSpeed(player)
                } else if (player.isPlaying) {
                    player.pause()
                }
            } while (wanted != (playRequested.value === player))
        } catch (_: IllegalStateException) {
            // Released or failed meanwhile; its own path reports it.
        }
    }

    /** The fenced buffering callback of [player]: 701 and 702 only, anything else is not ours to report. */
    private fun infoListener(player: MediaPlayer): MediaPlayer.OnInfoListener =
        MediaPlayer.OnInfoListener { _, what: Int, _ ->
            when (what) {
                MediaPlayer.MEDIA_INFO_BUFFERING_START -> reportIfCurrent(player) { it.onBufferingChanged(true) }
                MediaPlayer.MEDIA_INFO_BUFFERING_END -> reportIfCurrent(player) { it.onBufferingChanged(false) }
            }
            true
        }

    /** Calls the listener with [report] if [player] is still the live handle, under [callbackLock] (see there). */
    private inline fun reportIfCurrent(player: MediaPlayer, report: (PlaybackEngineListener) -> Unit) {
        callbackLock.withLock {
            if (isCurrent(player)) listener.value?.let { slot: ListenerSlot -> report(slot.listener) }
        }
    }

    /** Whether [player] is still the engine's live handle, i.e. not replaced or released since. */
    private fun isCurrent(player: MediaPlayer): Boolean = slot.value?.player === player

    /**
     * Runs [action], a platform call on [player], only if [player] is still the engine's live handle, and answers whether
     * it did. Checked before every call a load makes, so a release() that already ran (also one made from inside the
     * previous platform call) is seen and the handle is not touched again. Not held under [callbackLock] across the
     * call: a platform call can wait for another thread that is itself in release(), which takes that lock. A release()
     * that lands from another thread inside the call itself cannot be excluded; the platform's state error that call may
     * get is read as that release's doing (see the catch in load).
     */
    private inline fun whileCurrent(player: MediaPlayer, action: () -> Unit): Boolean {
        if (!isCurrent(player)) return false
        action()
        return true
    }

    /** [whileCurrent] for a step after the wait: a handle that is no longer current ends the load as a release does. */
    private inline fun whileCurrentOrCancel(player: MediaPlayer, action: () -> Unit) {
        if (!whileCurrent(player, action)) throw CancellationException("released while the load was finishing")
    }

    private fun mediaPlayerError(what: Int, extra: Int): IOException =
        IOException("MediaPlayer failed: what=$what extra=$extra")

    private companion object {
        const val FULL_VOLUME: Float = 1.0f

        /** How many opens may be blocked in the platform at once before a new one waits (see `openScope`). */
        const val OPEN_PARALLELISM: Int = 512
    }
}

/**
 * The blocking step of an Android load: points a fresh `MediaPlayer` at a source. It may block for as long as the
 * platform likes, which is why the engine runs it where cancellation cannot be waited for. Internal and replaceable
 * so that a test can park a load inside the platform call.
 */
internal fun interface SourceOpener {
    /** Attaches [source] to [player]; blocks until the platform has accepted or refused it. */
    fun open(player: MediaPlayer, source: AudioSource)
}

/** The real [SourceOpener]: `setDataSource` of a file descriptor, a path or a URL. */
internal class ContextSourceOpener(private val context: Context) : SourceOpener {
    override fun open(player: MediaPlayer, source: AudioSource) {
        when (source) {
            is AudioSource.Asset ->
                context.assets.openFd(source.path).use { descriptor: AssetFileDescriptor ->
                    player.setDataSource(
                        descriptor.fileDescriptor,
                        descriptor.startOffset,
                        descriptor.length,
                    )
                }

            is AudioSource.File -> player.setDataSource(source.path)
            is AudioSource.Remote -> player.setDataSource(source.url)
        }
    }
}
