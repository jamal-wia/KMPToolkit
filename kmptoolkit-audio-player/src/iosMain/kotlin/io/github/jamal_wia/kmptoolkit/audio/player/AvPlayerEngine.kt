package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import io.github.jamal_wia.kmptoolkit.core.ReentrantLockHandle
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AppAudioBus
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionCoordinator
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionHoldSlot
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionMode
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionNeed
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionRefusedException
import io.github.jamal_wia.kmptoolkit.core.audio.SharedAudioSession
import io.github.jamal_wia.kmptoolkit.core.newReentrantLock
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.readValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import platform.AVFAudio.setActive
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemDidPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeErrorKey
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemStatus
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusReadyToPlay
import platform.AVFoundation.asset
import platform.AVFoundation.cancelLoading
import platform.AVFoundation.cancelPendingSeeks
import platform.AVFoundation.currentTime
import platform.AVFoundation.duration
import platform.AVFoundation.pause
import platform.AVFoundation.play
import platform.AVFoundation.rate
import platform.AVFoundation.replaceCurrentItemWithPlayerItem
import platform.AVFoundation.reasonForWaitingToPlay
import platform.AVFoundation.status
import platform.AVFoundation.seekToTime
import platform.AVFoundation.timeControlStatus
import platform.AVFoundation.volume
import platform.CoreMedia.CMTime
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.CoreMedia.kCMTimeZero
import platform.Foundation.NSBundle
import platform.Foundation.NSError
import platform.Foundation.NSNotification
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSThread
import platform.Foundation.NSURL
import platform.darwin.NSObjectProtocol
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/**
 * [PlaybackEngine] backed by `AVFoundation.AVPlayer`, structured like the video module's
 * `AvPlayerVideoEngine`.
 *
 * **One `AVPlayer` per load.** Each [load] builds a [Session] (player, item, observers, monitor and
 * the cached values the getters answer); [release] swaps it out atomically first and tears it down
 * on the main queue afterwards, so it never waits for the main thread; it waits only for a listener call already
 * running on main to return.
 *
 * **Threading.** Every AVFoundation call happens on the main thread: [load] hops there, and the
 * transport and settings calls are dispatched to it from any other thread, in the order they were
 * made (see [onMain]). The getters answer from cells a main-thread monitor refreshes every
 * [MONITOR_INTERVAL_MS], so the player's polling coroutine may run on any thread.
 *
 * **Observation by polling, not KVO**: key-value observing has no Kotlin/Native binding that is
 * safe against observing a deallocated object. The monitor reads `status` and `timeControlStatus`
 * on each tick and reports only changes. End of playback and mid-playback failure come from
 * `NSNotificationCenter`, delivered on the main queue.
 *
 * **Never calling the listener after [release].** [release] swaps the session out before anything
 * else and every callback (monitor tick or notification) checks, on the main thread right before
 * the call, that its session is still the current one. That check and the call run under `callbackLock`, under
 * which [release] also swaps the session, so a listener call is either over when [release] returns or fails its check.
 *
 * @param assetBundle bundle searched for [AudioSource.Asset]; see `createAudioPlayer` in this
 *   source set.
 * @param assetSubdirectories bundle subdirectories searched after the bundle root.
 * @param managesAudioSession whether to hold the shared `AVAudioSession` for playback, from the first [start]
 *   until the source is released. A [load] does not claim it, so a source loads while the system would refuse to
 *   let it play.
 * @param audioSession the coordinator the hold is taken from; another one is injected only by tests.
 * @param resumeOtherApps whether the apps the hold stopped may go on once the session is let go.
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class, ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)
internal class AvPlayerEngine(
    private val assetBundle: NSBundle,
    private val assetSubdirectories: List<String>,
    managesAudioSession: Boolean,
    audioSession: AudioSessionCoordinator,
    resumeOtherApps: Boolean = true,
) : PlaybackEngine, SourceReplacingEngine {

    /** The engine over the process-wide audio session. */
    constructor(
        assetBundle: NSBundle,
        assetSubdirectories: List<String>,
        managesAudioSession: Boolean,
        resumeOtherApps: Boolean = true,
    ) : this(assetBundle, assetSubdirectories, managesAudioSession, SharedAudioSession, resumeOtherApps)

    private val sessionNeed: AudioSessionNeed = AudioSessionNeed(
        input = false,
        mode = AudioSessionMode.DEFAULT,
        owner = "kmptoolkit-audio-player",
        leavesOthersStopped = !resumeOtherApps,
        interruptsOthers = resumeOtherApps,
    )

    /**
     * Holder of a value stored in a cell, without `equals`: every set creates a new one, so the cell always sees a
     * change and a replacement that is `equals()`-equal to the old value still replaces it (D-9).
     */
    private class Slot<out T>(val value: T)

    /**
     * The stages of one load. [Done] is the window between the main-thread body finishing and the caller of [load]
     * resuming; a failure arriving in [Loading] or [Done] is recorded as [Failed] and thrown by [load].
     */
    private sealed class HandOver {
        data object Loading : HandOver()
        data object Done : HandOver()
        data object Delivered : HandOver()
        class Failed(val error: NSError?) : HandOver()
    }

    /** One loaded source: its AVFoundation objects, observers, and the values the getters return. */
    private class Session(val player: AVPlayer, val item: AVPlayerItem, val owner: Any) {
        /** Ends what [AppAudioBus.follow] began for [item]. Main thread only. */
        var untap: () -> Unit = {}

        // Cells (MutableStateFlow, nothing collects them): written on the main thread (seekTo also on the
        // caller's thread), read by the synchronous getters from the player's polling thread.
        val durationMs: MutableStateFlow<Long> = MutableStateFlow(0L)
        val positionMs: MutableStateFlow<Long> = MutableStateFlow(0L)

        /**
         * The target of a seek AVPlayer has not finished yet. `seekToTime` completes asynchronously and
         * `currentTime()` keeps answering the old position until it does, so while a seek is pending the
         * position reported is the target; otherwise a refresh in that window would put the old playhead
         * back as far as every getter is concerned.
         */
        val pendingSeek: PendingSeekSlot = PendingSeekSlot()

        // Main thread only.
        val observers: MutableList<NSObjectProtocol> = mutableListOf()
        var monitor: Job? = null
        var isBuffering: Boolean = false
        var hasFailed: Boolean = false

        /** The seek of the latest looping restart, which is the engine's own and supersedes no end (main thread only). */
        var restartSeek: PendingSeekSlot.Token? = null

        /**
         * Where this session's load stands (a cell: the main-thread body, a failure notification and the caller
         * thread resuming from [load] all move it). Until the load handed the source over to its caller a failure is
         * thrown by that load, not reported ([PlaybackEngineListener]); no completion is reported for the session either (a stall is:
         * the player holds it until the load settles).
         */
        val handOver: MutableStateFlow<HandOver> = MutableStateFlow(HandOver.Loading)

        /** Whether the app last asked to play ([start] without a later [pause]); a looping restart honours it. */
        var wantsToPlay: Boolean = false

        /** The latest [seekTo] applied since the last [start] or looping restart (main thread only). */
        var lastAppSeek: PendingSeekSlot.Token? = null

        /**
         * Whether any [seekTo] applied since the last [start] or looping restart went onto or past the end of a source
         * of known length, whether or not a later one moved away again (main thread only).
         */
        var seekedOntoEnd: Boolean = false

        /**
         * Whether a [seekTo] moved the playhead away from an end it had already reached, so that the report of that
         * end, which AVFoundation may still owe, is superseded (main thread only).
         */
        var supersededEnd: Boolean = false

        /** Whether the end reached since the last [start] has been reported: it is owed no more (main thread only). */
        var endReported: Boolean = false
    }

    // A cell (MutableStateFlow, nothing collects it): release() is non-suspending and may run on any thread;
    // swapping first is what stops every main-thread callback of the old session. Session compares by identity.
    private val session: MutableStateFlow<Session?> = MutableStateFlow(null)

    /** Hosts the per-session monitor; its jobs are cancelled per session, never the scope. */
    private val mainScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // Cells (listener, speed, volume, looping): set through the synchronous SPI from any thread and read on
    // the main thread by dispatched blocks and observers. MutableStateFlows nothing collects.
    // Every set stores a fresh [Slot] (D-9): a MutableStateFlow drops a write equal to its value, so storing the listener
    // itself would keep the OLD listener when the new one is equals()-equal to it (a data class, a value-equal fake).
    private val listener: MutableStateFlow<Slot<PlaybackEngineListener?>> = MutableStateFlow(Slot(null))

    /**
     * The load in flight, as the signal [release] completes to end it (a cell, nothing collects it; every set stores a
     * fresh [Slot]). The caller of [load] waits for its main-thread body OR this signal, so a release ends the load
     * at once even while the main queue is not turning; the body's own cleanup runs on main whenever it does.
     */
    private val loadAbort: MutableStateFlow<Slot<CompletableDeferred<Unit>?>> = MutableStateFlow(Slot(null))

    /**
     * How many [onMain] blocks are dispatched to the main queue and not yet started, so a call already on the
     * main thread knows whether running inline would overtake an earlier one.
     */
    // low-level-sync: non-suspending-spi - a lock-free counter behind the synchronous SPI, which must not block or suspend
    private val queued: AtomicInt = AtomicInt(0)

    /**
     * Counts every [release] call, also one that finds no session: a [load] still on its way to the main thread has
     * no session to swap out yet, so it compares this count before and after the hop to learn it was released.
     */
    // low-level-sync: non-suspending-spi - a lock-free counter bumped by the non-suspending release()
    private val releases: AtomicInt = AtomicInt(0)

    // Makes "is this session still current" and the listener call that follows one step with respect to release():
    // every listener call runs both under it, release() swaps the session out under it. A call then either has
    // returned before release() returns, or enters afterwards and fails the check (PlaybackEngine: "a call already
    // running on another thread has returned before release() returns"). Reentrant, because the player may release
    // from inside a callback. Held only for the check plus the call and for the swap, never across a wait for main or
    // any native work, so release() still never waits for the main thread; the listener's own calls only submit to
    // the player's non-blocking queue, so no lock cycle can form through it.
    // low-level-sync: blocking-thread - main-queue callbacks and release() on any thread must wait for each other
    private val callbackLock: ReentrantLockHandle = newReentrantLock()

    /** The rate [start] plays at. Remembered because a paused AVPlayer cannot be told it yet. */
    private val speedCell: MutableStateFlow<Float> = MutableStateFlow(NORMAL_SPEED)
    private var speed: Float
        get() = speedCell.value
        set(value) {
            speedCell.value = value
        }

    // The volume and looping the player last asked for; they outlive every load, so each load applies them again.
    private val volumeCell: MutableStateFlow<Float> = MutableStateFlow(NORMAL_VOLUME)
    private var volume: Float
        get() = volumeCell.value
        set(value) {
            volumeCell.value = value
        }

    private val loopingCell: MutableStateFlow<Boolean> = MutableStateFlow(false)
    private var looping: Boolean
        get() = loopingCell.value
        set(value) {
            loopingCell.value = value
        }

    /** Whether a session is held; a test hook for "a failed or cancelled load leaves nothing". */
    internal val hasPlayer: Boolean get() = session.value != null

    // Test hooks, read on the main thread only: the objects of the current session.
    internal val loadedPlayer: AVPlayer? get() = session.value?.player
    internal val loadedItem: AVPlayerItem? get() = session.value?.item

    /** Test hook: whether a seek AVPlayer has not finished yet is still held as the playhead (any thread). */
    internal val hasPendingSeek: Boolean get() = session.value?.pendingSeek?.targetMs != null

    /** Test hook: how a load builds the item of its URL. A plain `AVPlayerItem` unless a test replaces it. */
    private val itemOfCell: MutableStateFlow<Slot<(NSURL) -> AVPlayerItem>> =
        MutableStateFlow(Slot { url: NSURL -> AVPlayerItem(uRL = url) })
    internal var itemOf: (NSURL) -> AVPlayerItem
        get() = itemOfCell.value.value
        set(value) {
            itemOfCell.value = Slot(value)
        }

    /** Test hook: how the engine reads an item's status (load poll and monitor). Real AVFoundation unless a test replaces it. */
    private val itemStatusOfCell: MutableStateFlow<Slot<(AVPlayerItem) -> AVPlayerItemStatus>> =
        MutableStateFlow(Slot { item: AVPlayerItem -> item.status })
    internal var itemStatusOf: (AVPlayerItem) -> AVPlayerItemStatus
        get() = itemStatusOfCell.value.value
        set(value) {
            itemStatusOfCell.value = Slot(value)
        }

    /** Test hook: how the monitor decides the player is stalled. Real AVFoundation unless a test replaces it. */
    private val stalledOfCell: MutableStateFlow<Slot<(AVPlayer) -> Boolean>> =
        MutableStateFlow(Slot { player: AVPlayer -> isStalled(player.timeControlStatus, player.reasonForWaitingToPlay) })
    internal var stalledOf: (AVPlayer) -> Boolean
        get() = stalledOfCell.value.value
        set(value) {
            stalledOfCell.value = Slot(value)
        }

    /** Test hook: how [refresh] reads the item's clock, in milliseconds. Real AVFoundation unless a test replaces it. */
    private val clockMsOfCell: MutableStateFlow<Slot<(AVPlayerItem) -> Long>> =
        MutableStateFlow(Slot { item: AVPlayerItem -> item.currentTime().toMillis() })
    internal var clockMsOf: (AVPlayerItem) -> Long
        get() = clockMsOfCell.value.value
        set(value) {
            clockMsOfCell.value = Slot(value)
        }

    /** Test hook: called on the main thread at the start of every teardown of a session. */
    private val tearDownObserverCell: MutableStateFlow<Slot<(() -> Unit)?>> = MutableStateFlow(Slot(null))
    internal var tearDownObserver: (() -> Unit)?
        get() = tearDownObserverCell.value.value
        set(value) {
            tearDownObserverCell.value = Slot(value)
        }

    /** The session hold of the source that was played; null when the app owns the session. */
    private val sessionHold: AudioSessionHoldSlot? =
        if (managesAudioSession) AudioSessionHoldSlot(audioSession) else null

    override fun setListener(listener: PlaybackEngineListener?) {
        this.listener.value = Slot(listener)
    }

    override suspend fun load(source: AudioSource) {
        releaseSource()
        val epoch: Int = releases.load()
        // The hold of the source before is kept for this one, and given back if the load fails (not if it is cancelled).
        val owner = Any()
        // On main: behind a start already queued there, whose claim would otherwise stay with the source before.
        sessionHold?.let { slot: AudioSessionHoldSlot -> onMain { slot.adopt(owner) } }
        try {
            loadSource(source, epoch, owner)
        } catch (failure: Throwable) {
            // A cancelled load keeps the hold: the load that replaced it takes it over, and a caller that gave up makes
            // the player release the engine, which lets it go.
            if (currentCoroutineContext().isActive) letGo(owner)
            throw failure
        }
    }

    /** Gives back the hold [owner] has, behind the teardowns already posted to the main queue. */
    private fun letGo(owner: Any) {
        val slot: AudioSessionHoldSlot = sessionHold ?: return
        onMain { slot.release(owner) }
    }

    private suspend fun loadSource(source: AudioSource, epoch: Int, owner: Any) {
        val url: NSURL = resolveUrl(source)

        // The main-thread body runs as a coroutine of its own on mainScope and the caller only awaits it: a cancelled
        // caller leaves at once (PlaybackEngine: load "returns promptly after" a cancellation, whatever main is doing),
        // while the cleanup of the body runs on main whenever the queue turns. A body cancelled before it started never
        // runs; one cancelled while suspended tears its own session down in its catch; one that already finished is torn
        // down by the completion handler below.
        // A cell (nothing collects it): the body publishes its session here, a cancelled caller on any thread reads it.
        val installed: MutableStateFlow<Session?> = MutableStateFlow(null)
        // Set, and looked at by the body before it publishes, under callbackLock: once the caller has left, a body
        // already running on main can no longer make its session the engine one.
        val abandoned: MutableStateFlow<Boolean> = MutableStateFlow(false)
        // Published before the epoch is looked at again: a release() either sees this signal and completes it, or has
        // already counted and is seen here, so no release can slip between the epoch read above and the publication.
        val aborted: CompletableDeferred<Unit> = CompletableDeferred()
        val abortSlot: Slot<CompletableDeferred<Unit>?> = Slot(aborted)
        loadAbort.value = abortSlot
        if (releases.load() != epoch) aborted.complete(Unit)
        val body: Deferred<Session> = mainScope.async {
            val item = itemOf(url)
            val created = AVPlayer(playerItem = item)
            created.volume = volume
            val loading = Session(created, item, owner)
            // App-audio capture hears an AVPlayer only through a tap on its item.
            loading.untap = AppAudioBus.follow(item)
            // A release() from another thread that ran before the session was visible swapped nothing out; the epoch
            // tells this load it was released anyway.
            val published: Boolean = withCallbackLock {
                val wanted: Boolean = !abandoned.value && releases.load() == epoch
                if (wanted) {
                    session.value = loading
                    installed.value = loading
                }
                wanted
            }
            try {
                check(published) { RELEASED_WHILE_LOADING }
                observeNotifications(loading)
                awaitReadyToPlay(loading)
                refresh(loading)
                // refresh reads the status too: a failure it saw (isLoaded is still false) is thrown here, not lost.
                throwIfLoadFailed(loading)
                check(session.value === loading) { RELEASED_WHILE_LOADING }
                loading.handOver.compareAndSet(HandOver.Loading, HandOver.Done)
                loading.monitor = mainScope.launch {
                    while (isActive && session.value === loading) {
                        delay(MONITOR_INTERVAL_MS)
                        refresh(loading)
                    }
                }
                loading
            } catch (failure: Throwable) {
                // A load that throws or is cancelled leaves nothing playable behind (see PlaybackEngine).
                // compareAndSet so a concurrent release() that already took the session tears it down
                // exactly once.
                if (!published || session.compareAndSet(loading, null)) tearDown(loading)
                throw failure
            }
        }
        // What a load that ends without handing its source over leaves behind (PlaybackEngine: "leaves nothing loaded"):
        // if the body is still running it is cancelled and cleans up itself; if it finished (before or after this point)
        // its session is swapped out here, unless release() or the body's own catch already took it (compareAndSet:
        // torn down exactly once). Nothing here waits for main.
        fun abandon(cancelBody: Boolean) {
            withCallbackLock { abandoned.value = true }
            if (cancelBody) body.cancel()
            // The swap is atomic and needs no main thread, so the engine holds nothing the moment load returns; only the
            // teardown of the native objects is posted to main.
            installed.value?.let { started: Session ->
                if (session.compareAndSet(started, null)) onMain { tearDown(started) }
            }
            body.invokeOnCompletion { cause: Throwable? ->
                if (cause == null) {
                    val orphan: Session = body.getCompleted()
                    if (session.compareAndSet(orphan, null)) onMain { tearDown(orphan) }
                }
            }
        }
        val finished: Session = try {
            // The body's end or a release(), whichever comes first; a cancelled caller leaves at once either way.
            select<Session?> {
                body.onAwait { done: Session -> done }
                aborted.onAwait { null }
            } ?: run {
                // A body that already published its session is cancelled so its polling ends now (release() swapped the
                // session out and posted its teardown). One that has not started is left to run: when main turns it finds
                // the engine released and tears down whatever it created exactly once.
                abandon(cancelBody = installed.value != null)
                throw IllegalStateException(RELEASED_WHILE_LOADING)
            }
        } catch (cancellation: CancellationException) {
            abandon(cancelBody = true)
            throw cancellation
        } finally {
            loadAbort.compareAndSet(abortSlot, Slot(null))
        }
        // The body finished, but a release() (or a listener's release from a monitor tick) may have taken the session
        // between the body's end and this resumption, a window the caller's dispatcher decides: that load never returns
        // normally for a source release() already freed (the release already tears the session down).
        check(session.value === finished) { RELEASED_WHILE_LOADING }
        // The caller has the source now. A failure that arrived between the body's end and this point is thrown
        // here (the listener never heard it); from now on failures are reported.
        val before: HandOver = finished.handOver.getAndUpdate { stage: HandOver ->
            if (stage is HandOver.Done) HandOver.Delivered else stage
        }
        if (before is HandOver.Failed) {
            if (session.compareAndSet(finished, null)) onMain { tearDown(finished) }
            throw itemFailure(before.error)
        }
    }

    override fun start() {
        onMain {
            val current: Session = session.value ?: return@onMain
            current.wantsToPlay = true
            // Every start claims again: the system may have deactivated the session since the last one.
            if (!claimSession(current)) return@onMain
            if (looping && restsAtEnd(current)) {
                // The end of a looping source the app seeked onto: AVPlayer may have posted it already and does not
                // post it again, so waiting for it could leave the source standing there. It goes round from here.
                restartFromZero(current)
            } else {
                current.lastAppSeek = null
                current.seekedOntoEnd = false
                current.supersededEnd = false
                current.endReported = false
                current.player.play()
                // Right after play() the player is usually still waiting to reach its rate rather than
                // playing, so a rate pushed only while "playing" would be lost here. Assigning it now is
                // what makes a chosen speed hold from the very first play and on every resume.
                current.player.rate = speed
            }
            refresh(current)
        }
    }

    /**
     * Main thread. Takes or renews the session hold for [current]. False when the system refused it: nothing plays,
     * the source stays loaded and the listener has been told.
     */
    private fun claimSession(current: Session): Boolean {
        val slot: AudioSessionHoldSlot = sessionHold ?: return true
        try {
            slot.acquire(sessionNeed, current.owner)
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            // Anything else would end the process from this main-queue block; it is a play that did not start too.
            val refused: AudioSessionRefusedException? = failure as? AudioSessionRefusedException
            current.wantsToPlay = false
            current.player.pause()
            refresh(current)
            ifCurrent(current) {
                onStartRefused(PlaybackRefusedException(refused?.errorDomain, refused?.errorCode, failure))
            }
            return false
        }
        // A release() on another thread meanwhile has posted the release of the hold behind this block.
        return session.value === current
    }

    override fun pause() {
        onMain {
            val current: Session = session.value ?: return@onMain
            current.wantsToPlay = false
            current.player.pause()
            refresh(current)
        }
    }

    override fun seekTo(positionMs: Long) {
        val current: Session = session.value ?: return
        // Saturated: a relative skip in a source of unknown length can arrive up to Long.MAX_VALUE, at the
        // edge of CMTime's Int64 value; an invalid CMTime is a needless risk.
        val targetMs: Long = positionMs.coerceIn(0L, MAX_SEEK_MS)
        // Answer the polled getter with the target at once: the seek itself completes later.
        val seek: PendingSeekSlot.Token = current.pendingSeek.begin(targetMs)
        current.positionMs.value = targetMs
        onMain {
            if (session.value !== current) return@onMain
            current.lastAppSeek = seek
            val leavesReachedEnd: Boolean = leavesReachedEnd(current, seek.targetMs)
            current.supersededEnd = leavesReachedEnd
            if (isAtOrPastEnd(current, seek.targetMs)) current.seekedOntoEnd = true
            seekPlayer(current, seek)
            // AVPlayer pauses at its end, and the report that would set it playing again may come late or not at all.
            if (leavesReachedEnd) resumeIfPlaying(current)
        }
    }

    /**
     * Seeks [current]'s player to [seek]'s target, which must already hold [seek] as its pending seek.
     * Main thread. Zero tolerance: the playhead the caller asked for, not the nearest sync point. The
     * pending target is cleared when this seek completes (finished or interrupted) unless a newer seek
     * replaced it meanwhile, whatever its target.
     */
    private fun seekPlayer(current: Session, seek: PendingSeekSlot.Token) {
        current.player.seekToTime(
            time = CMTimeMakeWithSeconds(seek.targetMs / MILLIS_PER_SECOND, CM_TIME_TIMESCALE),
            toleranceBefore = kCMTimeZero.readValue(),
            toleranceAfter = kCMTimeZero.readValue(),
        ) { _: Boolean ->
            current.pendingSeek.complete(seek)
        }
    }

    override fun setSpeed(speed: Float) {
        this.speed = speed
        onMain {
            val current: Session = session.value ?: return@onMain
            // Assigning a non-zero rate to a paused AVPlayer resumes it, so the rate is only pushed while
            // the player is meant to be moving (a non-zero rate, whether or not it is buffering); a
            // paused one picks the remembered speed up in start().
            if (current.player.rate != 0f) current.player.rate = this.speed
        }
    }

    override fun setVolume(volume: Float) {
        this.volume = volume
        onMain { session.value?.player?.volume = this.volume }
    }

    override fun setLooping(looping: Boolean) {
        this.looping = looping
    }

    override fun durationMs(): Long = session.value?.durationMs?.value ?: 0L

    override fun positionMs(): Long = session.value?.positionMs?.value ?: 0L

    override fun release() {
        releaseSource()
        // Behind the teardown: deactivating the session while the player still runs is refused by the system, and the
        // apps it stopped would then hear nothing of it.
        val slot: AudioSessionHoldSlot = sessionHold ?: return
        onMain { slot.releaseAll() }
    }

    override fun releaseForReplacement() {
        releaseSource()
    }

    /** Takes the loaded or loading source out of service, leaving the session hold alone. */
    private fun releaseSource() {
        // The swap comes first and is atomic: from here on no callback of that session passes its
        // "still current" check, whichever thread release() was called from.
        val released: Session? = withCallbackLock {
            releases.incrementAndFetch()
            session.getAndUpdate { null }
        }
        // Ends a load still waiting for its body (the main queue may not be turning); after the count above, so a load
        // publishing its signal later finds the count changed.
        loadAbort.value.value?.complete(Unit)
        if (released == null) return
        onMain { tearDown(released) }
    }

    /**
     * Polls `AVPlayerItem.status` until the item is playable or has failed. Main thread. Polling rather than
     * KVO (see the class KDoc); it runs only during loading and is naturally cancellable, which is what makes
     * `prepare()`'s cancellation contract hold on iOS.
     */
    private suspend fun awaitReadyToPlay(loading: Session) {
        while (true) {
            check(session.value === loading) { RELEASED_WHILE_LOADING }
            throwIfLoadFailed(loading)
            when (itemStatusOf(loading.item)) {
                AVPlayerItemStatusReadyToPlay -> return
                AVPlayerItemStatusFailed -> throw itemFailure(loading.item.error)
                else -> delay(STATUS_POLL_INTERVAL_MS)
            }
        }
    }

    /** Throws the failure recorded while [loading] was still loading, if any. Main thread. */
    private fun throwIfLoadFailed(loading: Session) {
        val stage: HandOver = loading.handOver.value
        if (stage is HandOver.Failed) throw itemFailure(stage.error)
    }

    /** Test hook: one monitor tick on the calling (main) thread. */
    internal fun refreshNow() {
        refresh(session.value ?: return)
    }

    /** Main thread: re-reads the item, updates the cached values, reports what changed (D1, D2). */
    private fun refresh(current: Session) {
        if (session.value !== current) return
        val item: AVPlayerItem = current.item

        val pending: Long? = current.pendingSeek.targetMs
        val clockMs: Long = pending ?: clockMsOf(item)
        val durationMs: Long = item.duration.toMillis()
        // The item's clock runs a moment past the end before AVPlayer stops it or a pause takes hold (observed after a
        // seek onto the end of a playing item): the end is the last playhead there is.
        val positionMs: Long = if (pending == null && durationMs > 0L) minOf(clockMs, durationMs) else clockMs
        current.durationMs.value = durationMs
        current.positionMs.value = positionMs
        // A seekTo on another thread may have begun after the read above and written its target before
        // the write above; its begin() precedes its write, so looking again here puts the target back.
        current.pendingSeek.targetMs?.let { target: Long ->
            if (target != positionMs) current.positionMs.value = target
        }

        val buffering: Boolean = stalledOf(current.player)
        if (buffering != current.isBuffering) {
            current.isBuffering = buffering
            ifCurrent(current) { onBufferingChanged(buffering) }
        }

        if (itemStatusOf(item) == AVPlayerItemStatusFailed) reportFailure(current, item.error)
    }

    private fun observeNotifications(current: Session) {
        val center: NSNotificationCenter = NSNotificationCenter.defaultCenter
        current.observers += center.addObserverForName(
            name = AVPlayerItemDidPlayToEndTimeNotification,
            `object` = current.item,
            queue = NSOperationQueue.mainQueue,
        ) { _: NSNotification? ->
            onPlayedToEnd(current)
        }
        current.observers += center.addObserverForName(
            name = AVPlayerItemFailedToPlayToEndTimeNotification,
            `object` = current.item,
            queue = NSOperationQueue.mainQueue,
        ) { notification: NSNotification? ->
            val error: NSError? =
                notification?.userInfo?.get(AVPlayerItemFailedToPlayToEndTimeErrorKey) as? NSError
            reportFailure(current, error)
        }
    }

    /**
     * Main thread. The end of a looping source restarts it without a report; otherwise it completes. An end that a
     * seek away from the end, already accepted by [seekTo], has superseded is neither reported nor restarted
     * ([PlaybackEngine]: a completion describes the playhead when it was reported): that seek is applied right
     * after (or is under way), and the player AVFoundation paused at the end is set playing again if the app was
     * playing. A seek to or past the end supersedes nothing, so its end is a real one; on a looping source that seek is
     * still the later call, so the restart comes after it and only if the app is playing then: a paused source stays
     * where the seek put it. AVFoundation can post the end of a seek onto the end after that seek, and even a later one
     * away from the end, has completed: a paused source stays where the app's latest seek put it then too
     * ([Session.seekedOntoEnd]).
     */
    private fun onPlayedToEnd(current: Session) {
        if (session.value !== current) return
        // Nothing has been played before load handed the source over (and nothing is reported for it before).
        if (current.handOver.value !is HandOver.Delivered) return
        // The report of an end a seek has moved away from can arrive after that seek has completed. A playhead that is
        // back at the end by now has reached it again, and that end is a real one.
        if (current.supersededEnd) {
            current.supersededEnd = false
            if (current.pendingSeek.targetMs == null && !isClockAtEnd(current)) {
                resumeIfPlaying(current)
                return
            }
        }
        val pendingTarget: Long? = current.pendingSeek.targetMs
        val ownRestart: Boolean = current.restartSeek?.let(current.pendingSeek::isLatest) == true
        if (pendingTarget != null && !ownRestart && pendingTarget < current.item.duration.toMillis()) {
            resumeIfPlaying(current)
            return
        }
        if (!looping) {
            refresh(current)
            current.endReported = true
            ifCurrent(current) { onCompleted() }
        } else if (pendingTarget == null || ownRestart) {
            // A paused source reaches no end by itself, so after a seek onto the end this one is AVFoundation's late
            // report of that seek. The app's seeks are the later calls: the playhead stays; start() takes it from there.
            val lateEndOfASeek: Boolean = !current.wantsToPlay && !ownRestart && current.seekedOntoEnd
            if (!lateEndOfASeek) restartFromZero(current)
        } else {
            // A seek to or past the end is accepted and not applied yet: restarting here would put the restart's
            // playhead over the accepted one, and the seek block queued behind would then move the player back to the
            // end. Queued behind it instead, so the calls take effect in the order they were made.
            onMain {
                val later: Long? = current.pendingSeek.targetMs
                val movedAway: Boolean = later != null && later < current.item.duration.toMillis()
                if (session.value === current && current.wantsToPlay && !movedAway) restartFromZero(current)
            }
        }
    }

    /**
     * Main thread. Whether the latest [seekTo] applied since the last [start] or looping restart went onto or past the
     * end of a source of known length, and no other seek has been accepted since.
     */
    private fun restsAtEnd(current: Session): Boolean {
        val seek: PendingSeekSlot.Token = current.lastAppSeek ?: return false
        val isLatest: Boolean = current.pendingSeek.targetMs == null || current.pendingSeek.isLatest(seek)
        return isLatest && isAtOrPastEnd(current, seek.targetMs)
    }

    /** Main thread. Whether [positionMs] is on or past the end of a source of known length. */
    private fun isAtOrPastEnd(current: Session, positionMs: Long): Boolean {
        val durationMs: Long = current.item.duration.toMillis()
        return durationMs > 0L && positionMs >= durationMs
    }

    /** Main thread. Whether the item's clock stands on the end of a source of known length. */
    private fun isClockAtEnd(current: Session): Boolean {
        val durationMs: Long = current.item.duration.toMillis()
        return durationMs > 0L && clockMsOf(current.item) >= durationMs - END_TOLERANCE_MS
    }

    /**
     * Main thread. Whether a seek to [targetMs], not applied yet, takes the playhead back from an end that has not
     * been reported yet.
     */
    private fun leavesReachedEnd(current: Session, targetMs: Long): Boolean =
        !current.endReported && !isAtOrPastEnd(current, targetMs) && isClockAtEnd(current)

    /** Main thread. Takes a looping source back to its beginning. */
    private fun restartFromZero(current: Session) {
        val seek: PendingSeekSlot.Token = current.pendingSeek.begin(0L)
        current.positionMs.value = 0L
        current.restartSeek = seek
        current.lastAppSeek = null
        current.seekedOntoEnd = false
        current.supersededEnd = false
        seekPlayer(current, seek)
        // Only a source the app is playing restarts: a pause that ran before this notification stays a pause.
        resumeIfPlaying(current)
    }

    /**
     * Main thread. Plays [current] again at the remembered speed if the app last asked to play; run behind the
     * calls already queued, so it comes after the seek block that moves the playhead off the end. A pause that ran
     * in between stays a pause ([Session.wantsToPlay]).
     */
    private fun resumeIfPlaying(current: Session) {
        onMain {
            if (session.value === current && current.wantsToPlay) {
                current.player.play()
                current.player.rate = speed
            }
        }
    }

    /** Main thread. At most once per session, and only while [current] is the loaded session. */
    private fun reportFailure(current: Session, error: NSError?) {
        if (session.value !== current || current.hasFailed) return
        current.hasFailed = true
        // Until load handed the source over to its caller it throws this failure and the listener hears nothing
        // (PlaybackEngineListener); the move to Failed and the hand-over are one atomic step each, so exactly one wins.
        val before: HandOver = current.handOver.getAndUpdate { stage: HandOver ->
            if (stage is HandOver.Delivered) stage else HandOver.Failed(error)
        }
        if (before !is HandOver.Delivered) return
        ifCurrent(current) { onFailed(itemFailure(error)) }
    }

    /** Main thread. Leaves the session inert and its player paused and empty of work. */
    private fun tearDown(released: Session) {
        tearDownObserver?.invoke()
        released.monitor?.cancel()
        released.monitor = null
        released.untap()
        released.observers.forEach { observer: NSObjectProtocol ->
            NSNotificationCenter.defaultCenter.removeObserver(observer)
        }
        released.observers.clear()
        released.item.cancelPendingSeeks()
        // End the asset's own loading (a connection attempt to a stalled stream keeps the item and its player alive
        // natively until it ends); a source already loaded is unaffected, the session is dead anyway.
        released.item.asset.cancelLoading()
        released.player.pause()
        // Detach the item: whatever it is doing (buffering a stream, decoding) ends now, not when the GC frees the wrappers.
        released.player.replaceCurrentItemWithPlayerItem(null)
    }

    /**
     * Calls the listener only while [current] is still the loaded session, re-checked right before each
     * call, because a listener reacting to an earlier callback may have released the engine.
     */
    private inline fun ifCurrent(current: Session, call: PlaybackEngineListener.() -> Unit) {
        withCallbackLock { if (session.value === current) listener.value.value?.call() }
    }

    private inline fun <T> withCallbackLock(block: () -> T): T {
        callbackLock.lock()
        try {
            return block()
        } finally {
            callbackLock.unlock()
        }
    }

    /**
     * Runs [block] on the main thread after every block dispatched before it: a call on the main thread is
     * dispatched too while earlier calls are still queued, because running it inline would let it overtake
     * them (a main-thread `pause()` would land before a `start()` another thread dispatched a moment earlier).
     */
    private inline fun onMain(crossinline block: () -> Unit) {
        if (NSThread.isMainThread && queued.load() == 0) {
            block()
            return
        }
        queued.incrementAndFetch()
        dispatch_async(dispatch_get_main_queue()) {
            // Uncounted before it runs: a call made from inside it comes after it anyway, and only what is
            // still queued may hold that call back.
            queued.decrementAndFetch()
            block()
        }
    }

    private fun resolveUrl(source: AudioSource): NSURL = when (source) {
        is AudioSource.Asset -> resolveAssetUrl(source.path)
            ?: throw IllegalArgumentException("Asset not found in bundle: ${source.path}")

        is AudioSource.File -> NSURL.fileURLWithPath(source.path)
        is AudioSource.Remote -> NSURL.URLWithString(source.url)
            ?: throw IllegalArgumentException("Not a valid URL: ${source.url}")
    }

    private fun resolveAssetUrl(path: String): NSURL? {
        // NSBundle reads an empty name or an empty extension as "any" and would hand back some other resource, so
        // a path whose file name lacks either (the extension is required, see AudioSource.Asset) names nothing.
        val fileName: String = path.substringAfterLast('/')
        val dot: Int = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.lastIndex) return null
        val name: String = path.substringBeforeLast(".")
        val extension: String = path.substringAfterLast(".", "")
        val roots: List<String?> = listOf(null) + assetSubdirectories
        return roots.firstNotNullOfOrNull { subdirectory: String? ->
            assetBundle.URLForResource(
                name = name,
                withExtension = extension,
                subdirectory = subdirectory,
            )
        }
    }

    private fun CValue<CMTime>?.toMillis(): Long {
        val time: CValue<CMTime> = this ?: return 0L
        val seconds: Double = CMTimeGetSeconds(time)
        if (seconds.isNaN() || seconds.isInfinite() || seconds <= 0.0) return 0L
        return (seconds * MILLIS_PER_SECOND).toLong()
    }

    private companion object {
        const val RELEASED_WHILE_LOADING: String = "The engine was released while loading"
        const val MILLIS_PER_SECOND: Double = 1000.0
        const val MAX_SEEK_MS: Long = Int.MAX_VALUE.toLong()

        /** How short of the duration the item's clock may stand and still be at the end. */
        const val END_TOLERANCE_MS: Long = 10L

        /** `CMTime` timescale of 1/1000 s, i.e. millisecond resolution. */
        const val CM_TIME_TIMESCALE: Int = 1000
        const val STATUS_POLL_INTERVAL_MS: Long = 20L

        /** Fine enough for a position the player polls at 250 ms by default; trivial on main. */
        const val MONITOR_INTERVAL_MS: Long = 50L
        const val NORMAL_SPEED: Float = 1.0f
        const val NORMAL_VOLUME: Float = 1.0f
    }
}
