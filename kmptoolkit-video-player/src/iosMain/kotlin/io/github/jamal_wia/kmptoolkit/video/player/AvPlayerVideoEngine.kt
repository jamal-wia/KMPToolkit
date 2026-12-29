package io.github.jamal_wia.kmptoolkit.video.player

import io.github.jamal_wia.kmptoolkit.core.EndOfPlaybackArbiter
import io.github.jamal_wia.kmptoolkit.core.EndOfPlaybackPort
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.core.audio.AppAudioBus
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionCoordinator
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionHoldSlot
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionMode
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionNeed
import io.github.jamal_wia.kmptoolkit.core.audio.AudioSessionRefusedException
import io.github.jamal_wia.kmptoolkit.core.audio.SharedAudioSession
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.readValue
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemDidPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeErrorKey
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusReadyToPlay
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.CMTimeRangeValue
import platform.AVFoundation.cancelLoading
import platform.AVFoundation.cancelPendingSeeks
import platform.AVFoundation.currentItem
import platform.AVFoundation.currentTime
import platform.AVFoundation.duration
import platform.AVFoundation.loadedTimeRanges
import platform.AVFoundation.pause
import platform.AVFoundation.play
import platform.AVFoundation.presentationSize
import platform.AVFoundation.rate
import platform.AVFoundation.reasonForWaitingToPlay
import platform.AVFoundation.replaceCurrentItemWithPlayerItem
import platform.AVFoundation.seekToTime
import platform.AVFoundation.timeControlStatus
import platform.AVFoundation.volume
import platform.CoreMedia.CMTime
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.CoreMedia.CMTimeRange
import platform.CoreMedia.CMTimeRangeGetEnd
import platform.CoreMedia.kCMTimeZero
import platform.Foundation.NSBundle
import platform.Foundation.NSError
import platform.Foundation.NSNotification
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSRecursiveLock
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSThread
import platform.Foundation.NSURL
import platform.Foundation.NSValue
import platform.darwin.NSObjectProtocol
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/**
 * [VideoPlaybackEngine] backed by `AVFoundation.AVPlayer`.
 *
 * **One `AVPlayer` for the engine's whole life.** Each [load] swaps a new `AVPlayerItem` into the
 * same player, and [release] only empties it. That is what lets `kmptoolkit-video-player-compose`
 * attach an `AVPlayerLayer` to [player] once and keep it attached across sources. The engine keeps
 * the SPI's no-op `dispose()`: `avPlayerOrNull()` promises the same, emptied instance after the
 * player's release too, and an `AVPlayer` without an item holds nothing worth freeing early.
 *
 * **Threading.** Every AVFoundation call happens on the main thread: [load] hops there, and the
 * transport calls are dispatched to it from any other thread and run inline when already on it (the
 * normal case — a screen drives its player), in the order they were made either way: a call on the
 * main thread is dispatched too while calls dispatched before it are still queued, because running it
 * inline would let it overtake them — a main-thread `pause()` would land before a `start()` a
 * background thread dispatched a moment earlier, and the movie would play on while the player above
 * reports Paused. The polled getters are answered from atomics a main-thread monitor refreshes every
 * [MONITOR_INTERVAL_MS], so the player's polling coroutine may run on any thread.
 *
 * **Observation by polling, not KVO** — for the reason `kmptoolkit-audio-player` gives: key-value
 * observing has no Kotlin/Native binding that is safe against observing a deallocated object. The
 * monitor reads `status`, `timeControlStatus`, `presentationSize` and `loadedTimeRanges` on each
 * tick and reports only changes. End of playback and mid-playback failure come from
 * `NSNotificationCenter`, delivered on the main queue.
 *
 * **Never calling the listener after [release].** Each [load] creates a [Session]; [release] swaps
 * it out atomically before anything else, and every callback — monitor tick or notification —
 * checks it is still the current session on the main thread before calling the listener. The check and
 * the call are made under [listenerLock], which [release] takes after the swap, so it does not return
 * while a call is still running on the main thread.
 *
 * @param assetBundle bundle searched for [VideoSource.Asset].
 * @param assetSubdirectories bundle subdirectories searched, in order, after the bundle root.
 * @param managesAudioSession whether to hold the shared `AVAudioSession` for movie playback, from the first [start]
 *   until the source is released. A [load] does not claim it, so a source loads while the system would refuse to
 *   let it play.
 * @param audioSession the coordinator the hold is taken from; another one is injected only by tests.
 * @param resumeOtherApps whether the apps the hold stopped may go on once the session is let go.
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalAtomicApi::class, ToolkitInternalApi::class)
internal class AvPlayerVideoEngine(
    private val assetBundle: NSBundle,
    private val assetSubdirectories: List<String>,
    managesAudioSession: Boolean,
    audioSession: AudioSessionCoordinator,
    resumeOtherApps: Boolean = true,
) : VideoPlaybackEngine, SourceReplacingEngine {

    /** The engine over the process-wide audio session. */
    constructor(
        assetBundle: NSBundle,
        assetSubdirectories: List<String>,
        managesAudioSession: Boolean,
        resumeOtherApps: Boolean = true,
    ) : this(assetBundle, assetSubdirectories, managesAudioSession, SharedAudioSession, resumeOtherApps)

    private val sessionNeed: AudioSessionNeed = AudioSessionNeed(
        input = false,
        mode = AudioSessionMode.MOVIE_PLAYBACK,
        owner = "kmptoolkit-video-player",
        leavesOthersStopped = !resumeOtherApps,
        interruptsOthers = resumeOtherApps,
    )

    /** One loaded source: its AVFoundation objects, observers, and the values the getters return. */
    private class Session(val asset: AVURLAsset, val item: AVPlayerItem, val owner: Any) {
        /** Ends what [AppAudioBus.follow] began for [item]. Main thread only. */
        var untap: () -> Unit = {}

        // Cells (MutableStateFlow, nothing collects them): written on the main thread (and by seekTo on
        // the caller's thread), read by the synchronous getters from the player's polling thread (D-21, D-24).
        val durationMs: MutableStateFlow<Long> = MutableStateFlow(0L)
        val positionMs: MutableStateFlow<Long> = MutableStateFlow(0L)
        val bufferedPositionMs: MutableStateFlow<Long> = MutableStateFlow(0L)

        /**
         * The target of a seek AVPlayer has not finished yet. `seekToTime` completes asynchronously
         * and `currentTime()` keeps answering the old position until it does, so while a seek is
         * pending the position reported is the target — otherwise a refresh in that window (a
         * `start()` right after a rewind, a monitor tick) would report the old position and undo the
         * seek as far as every getter is concerned.
         */
        val pendingSeek: PendingSeekSlot = PendingSeekSlot()

        // Main thread only.
        val observers: MutableList<NSObjectProtocol> = mutableListOf()
        var monitor: Job? = null
        var isBuffering: Boolean = false
        var videoSize: VideoSize? = null
        var hasFailed: Boolean = false

        /** Whether the app last asked to play ([start] without a later [pause]); a looping restart honours it. */
        var wantsToPlay: Boolean = false

        /** What a reached end, a seek and a start mean for each other. Main thread only; set once, by [arbiterOf]. */
        lateinit var end: EndOfPlaybackArbiter<PendingSeekSlot.Token>
    }

    // A cell (MutableStateFlow, nothing collects it): release() is non-suspending and may run on any
    // thread; swapping first is what stops every main-thread callback of the old session. Session
    // compares by identity (D-21, D-24).
    private val session: MutableStateFlow<Session?> = MutableStateFlow(null)

    /** Hosts the per-session monitor; its jobs are cancelled per session, never the scope. */
    private val mainScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    // Cells (listener, speed, volume, looping; MutableStateFlow, nothing collects them): set through the
    // synchronous SPI from any thread and read on the main thread by dispatched blocks and observers
    // (D-21, D-24).
    // Every listener write stores a fresh [Installed] without equals (D-9), so an equal listener installed
    // second still replaces the first, as with a plain field.
    private class Installed(val listener: VideoPlaybackEngineListener)

    private val listenerCell: MutableStateFlow<Installed?> = MutableStateFlow(null)
    private var listener: VideoPlaybackEngineListener?
        get() = listenerCell.value?.listener
        set(value) {
            listenerCell.value = value?.let(::Installed)
        }

    /**
     * How many [onMain] blocks are dispatched to the main queue and not yet started, so a call on the main
     * thread knows whether running inline would overtake an earlier one. An atomic rather than a
     * coroutine tool: the SPI's transport calls are plain synchronous functions, and the count must
     * be right on whichever thread makes one.
     */
    // low-level-sync: non-suspending-spi - the transport calls are plain synchronous functions on any thread
    private val queued: AtomicInt = AtomicInt(0)

    /** The rate [start] plays at. Remembered because a paused AVPlayer cannot be told it yet. */
    private val speedCell: MutableStateFlow<Float> = MutableStateFlow(NORMAL_SPEED)
    private var speed: Float
        get() = speedCell.value
        set(value) {
            speedCell.value = value
        }

    private val volumeCell: MutableStateFlow<Float> = MutableStateFlow(FULL_VOLUME)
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

    /** Main thread only; created on first use. */
    private var avPlayer: AVPlayer? = null

    /**
     * The engine's `AVPlayer`, created on first access and kept until the engine is garbage — the
     * same instance before, between and after sources. Main thread only.
     */
    internal val player: AVPlayer
        get() {
            check(NSThread.isMainThread) { "AvPlayerVideoEngine.player must be used on the main thread" }
            return avPlayer ?: AVPlayer().also { created: AVPlayer ->
                created.volume = volume
                avPlayer = created
            }
        }

    /** Test hook: whether a seek AVPlayer has not finished yet is still held as the playhead (any thread). */
    internal val hasPendingSeek: Boolean get() = session.value?.pendingSeek?.targetMs != null

    /** Test hook: how the engine reads an item's clock, in milliseconds. Real AVFoundation unless a test replaces it. */
    private class Clock(val millisOf: (AVPlayerItem) -> Long)

    private val clockCell: MutableStateFlow<Clock> = MutableStateFlow(Clock { item -> item.currentTime().toMillis() })
    internal var clockMsOf: (AVPlayerItem) -> Long
        get() = clockCell.value.millisOf
        set(value) {
            clockCell.value = Clock(value)
        }

    /** The session hold of the source that was played; null when the app owns the session. */
    private val sessionHold: AudioSessionHoldSlot? =
        if (managesAudioSession) AudioSessionHoldSlot(audioSession) else null

    // Held around every listener call and passed through by releaseSource(). Recursive: a listener may release.
    // low-level-sync: non-suspending-spi - release() is a plain synchronous function that must wait for a running call
    private val listenerLock: NSRecursiveLock = NSRecursiveLock()

    /** How many times [release] ran, so a load knows that one came while it was on its way. */
    private val releases: MutableStateFlow<Int> = MutableStateFlow(0)

    override fun setListener(listener: VideoPlaybackEngineListener?) {
        this.listener = listener
    }

    override suspend fun load(source: VideoSource) {
        releaseSource()
        val epoch: Int = releases.value
        // The hold of the source before is kept for this one, and given back if the load fails (not if it is cancelled).
        val owner = Any()
        // On main: behind a start already queued there, whose claim would otherwise stay with the source before.
        sessionHold?.let { slot: AudioSessionHoldSlot -> onMain { slot.adopt(owner) } }
        try {
            loadSource(source, epoch, owner)
        } catch (failure: Throwable) {
            // A cancelled load keeps the hold: the load that replaced it takes it over, and a caller that gave up makes
            // the player release the engine, which lets it go.
            if (currentCoroutineContext().isActive) {
                sessionHold?.let { slot: AudioSessionHoldSlot -> onMain { slot.release(owner) } }
            }
            throw failure
        }
    }

    private suspend fun loadSource(source: VideoSource, epoch: Int, owner: Any) {
        val url: NSURL = resolveUrl(source)
        val options: Map<Any?, Any?>? = urlAssetOptions(source)

        var opened: Session? = null
        try {
            withContext(Dispatchers.Main) {
                open(url, options, epoch, owner) { created: Session -> opened = created }
            }
        } catch (cancellation: CancellationException) {
            // The main-thread body can be done while the caller has not resumed yet: cancelling it then makes
            // withContext throw although the source is ready. The swap makes the getters read 0 at once.
            val loaded: Session? = opened
            if (loaded != null && session.compareAndSet(loaded, null)) onMain { tearDown(loaded) }
            throw cancellation
        }
    }

    /** The main-thread body of [load]; [onCreated] hears the session before it can become current. */
    private suspend fun open(
        url: NSURL,
        options: Map<Any?, Any?>?,
        epoch: Int,
        owner: Any,
        onCreated: (Session) -> Unit,
    ) {
        check(releases.value == epoch) { "The engine was released while loading" }
        val asset = AVURLAsset(uRL = url, options = options)
        val item = AVPlayerItem(asset = asset)
        val loading = Session(asset, item, owner)
        loading.end = arbiterOf(loading)
        onCreated(loading)
        // App-audio capture hears an AVPlayer only through a tap on its item.
        loading.untap = AppAudioBus.follow(item)
        session.value = loading
        try {
            // A release() counts itself before it swaps the session: one that came before the line above
            // is seen here, a later one takes this session itself.
            check(releases.value == epoch) { "The engine was released while loading" }
            observeNotifications(loading)
            val current: AVPlayer = player
            current.volume = volume
            current.replaceCurrentItemWithPlayerItem(item)
            awaitReadyToPlay(loading)
            refresh(loading)
            // The first refresh reports the picture size; a listener may release in response.
            check(session.value === loading) { "The engine was released while loading" }
            loading.monitor = mainScope.launch {
                while (isActive && session.value === loading) {
                    delay(MONITOR_INTERVAL_MS)
                    refresh(loading)
                }
            }
        } catch (failure: Throwable) {
            // Cancelled, failed, or released under our feet: leave nothing playable behind.
            // compareAndSet so a concurrent release() that already took the session tears it
            // down exactly once.
            if (session.compareAndSet(loading, null)) tearDown(loading)
            throw failure
        }
    }

    override fun start() {
        onMain {
            val current: Session = session.value ?: return@onMain
            current.wantsToPlay = true
            // Every start claims again: the system may have deactivated the session since the last one.
            if (!claimSession(current)) return@onMain
            if (!current.end.start()) {
                val avPlayer: AVPlayer = player
                avPlayer.play()
                // Right after play() the player is usually still waiting to reach its rate, so the rate
                // is assigned here too; assigning it only "while playing" would drop it.
                avPlayer.rate = speed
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
            player.pause()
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
            player.pause()
            refresh(current)
        }
    }

    override fun seekTo(positionMs: Long) {
        val current: Session = session.value ?: return
        // Answer the polled getter with the target at once: the seek itself completes later.
        val seek: PendingSeekSlot.Token = current.pendingSeek.begin(positionMs)
        current.positionMs.value = positionMs
        onMain {
            if (session.value !== current) return@onMain
            current.end.seek(seek) { seekPlayer(current, seek) }
        }
    }

    /**
     * Seeks [player] to [seek]'s target for [current], which must already hold [seek] as its pending
     * seek. Main thread.
     *
     * Zero tolerance: a seek bar and a "watched 95%" check both want the frame asked for, not the
     * nearest keyframe seconds away. The pending target is cleared when this seek completes —
     * finished or interrupted — unless a newer seek replaced it meanwhile, whatever its target.
     */
    private fun seekPlayer(current: Session, seek: PendingSeekSlot.Token) {
        player.seekToTime(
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
            val avPlayer: AVPlayer = this.avPlayer ?: return@onMain
            // A non-zero rate on a paused AVPlayer resumes it, so only a moving player (non-zero
            // rate, buffering or not) gets the new rate now; a paused one picks it up in start().
            if (avPlayer.rate != 0f) avPlayer.rate = speed
        }
    }

    override fun setVolume(volume: Float) {
        this.volume = volume
        onMain { avPlayer?.volume = volume }
    }

    override fun setLooping(looping: Boolean) {
        this.looping = looping
    }

    override fun durationMs(): Long = session.value?.durationMs?.value ?: 0L

    override fun positionMs(): Long = session.value?.positionMs?.value ?: 0L

    override fun bufferedPositionMs(): Long = session.value?.bufferedPositionMs?.value ?: 0L

    override fun release() {
        releases.update { it + 1 }
        releaseSource()
        // Behind the teardown: the release of the last hold may deactivate the session, not under a running player.
        val slot: AudioSessionHoldSlot = sessionHold ?: return
        onMain { slot.releaseAll() }
    }

    override fun releaseForReplacement() {
        releases.update { it + 1 }
        releaseSource()
    }

    /** Takes the loaded or loading source out of service, leaving the session hold alone. */
    private fun releaseSource() {
        // The swap comes first and is atomic: from here on no callback of that session passes its
        // "still current" check, whichever thread release() was called from.
        val released: Session? = session.getAndUpdate { null }
        // Waits for a listener call already running on the main thread; no later one passes its check.
        listenerLock.lock()
        listenerLock.unlock()
        if (released != null) onMain { tearDown(released) }
    }

    /**
     * Polls `AVPlayerItem.status` until the item is playable or has failed. Main thread. Naturally
     * cancellable, which is what makes [load]'s cancellation contract hold.
     */
    private suspend fun awaitReadyToPlay(loading: Session) {
        while (true) {
            check(session.value === loading) { "The engine was released while loading" }
            when (loading.item.status) {
                AVPlayerItemStatusReadyToPlay -> return
                AVPlayerItemStatusFailed -> throw itemFailure(loading.item.error)
                else -> delay(STATUS_POLL_INTERVAL_MS)
            }
        }
    }

    /** Main thread: re-reads the item, updates the cached values, reports what changed. */
    private fun refresh(current: Session) {
        if (session.value !== current) return
        val item: AVPlayerItem = current.item

        val durationMs: Long = item.duration.toMillis()
        // The item's clock runs a moment past the end before AVPlayer stops it: the end is the last playhead there is.
        val positionMs: Long = current.pendingSeek.targetMs
            ?: clockMsOf(item).let { clockMs: Long -> if (durationMs > 0L) minOf(clockMs, durationMs) else clockMs }
        current.durationMs.value = durationMs
        current.positionMs.value = positionMs
        current.bufferedPositionMs.value = bufferedEndMs(item.loadedRangesMs(), positionMs)

        val size: VideoSize? = item.presentationSize.useContents { videoSizeOrNull(width, height) }
        if (size != current.videoSize) {
            current.videoSize = size
            ifCurrent(current) { onVideoSizeChanged(size) }
        }

        val avPlayer: AVPlayer = player
        val buffering: Boolean = isStalled(avPlayer.timeControlStatus, avPlayer.reasonForWaitingToPlay)
        if (buffering != current.isBuffering) {
            current.isBuffering = buffering
            ifCurrent(current) { onBufferingChanged(buffering) }
        }

        if (item.status == AVPlayerItemStatusFailed) reportFailure(current, item.error)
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

    /** Main thread. The arbiter of [current]'s end over this engine. */
    private fun arbiterOf(current: Session): EndOfPlaybackArbiter<PendingSeekSlot.Token> =
        EndOfPlaybackArbiter(object : EndOfPlaybackPort<PendingSeekSlot.Token> {
            override val durationMs: Long get() = current.item.duration.toMillis()
            override val clockMs: Long get() = clockMsOf(current.item)
            override val pendingTargetMs: Long? get() = current.pendingSeek.targetMs
            override val wantsToPlay: Boolean get() = current.wantsToPlay
            override val isLooping: Boolean get() = looping
            override fun isPending(seek: PendingSeekSlot.Token): Boolean = current.pendingSeek.isLatest(seek)
            override fun targetMsOf(seek: PendingSeekSlot.Token): Long = seek.targetMs
            override fun seekToStart(): PendingSeekSlot.Token {
                val seek: PendingSeekSlot.Token = current.pendingSeek.begin(0L)
                current.positionMs.value = 0L
                seekPlayer(current, seek)
                return seek
            }

            override fun resumeIfPlaying() = onMain {
                if (session.value === current && current.wantsToPlay) {
                    player.play()
                    player.rate = speed
                }
            }

            override fun runBehindQueued(block: () -> Unit) = onMain { if (session.value === current) block() }
            override fun refresh() = refresh(current)
            override fun reportCompletion() = ifCurrent(current) { onCompleted() }
        })

    /** Main thread. The end of playback AVFoundation reported; see [EndOfPlaybackArbiter]. */
    private fun onPlayedToEnd(current: Session) {
        if (session.value !== current) return
        current.end.playedToEnd()
    }

    private fun reportFailure(current: Session, error: NSError?) {
        if (session.value !== current || current.hasFailed) return
        current.hasFailed = true
        ifCurrent(current) { onFailed(itemFailure(error)) }
    }

    /** Main thread. Leaves the shared player empty and the session inert. */
    private fun tearDown(released: Session) {
        released.monitor?.cancel()
        released.monitor = null
        released.untap()
        released.observers.forEach { observer: NSObjectProtocol ->
            NSNotificationCenter.defaultCenter.removeObserver(observer)
        }
        released.observers.clear()
        released.item.cancelPendingSeeks()
        released.asset.cancelLoading()
        val avPlayer: AVPlayer = this.avPlayer ?: return
        // `==` (isEqual:), not `===`: Kotlin/Native may hand out distinct wrappers for one
        // Objective-C object, so reference identity is not a reliable test here.
        if (avPlayer.currentItem == released.item) {
            avPlayer.pause()
            avPlayer.replaceCurrentItemWithPlayerItem(null)
        }
    }

    private fun resolveUrl(source: VideoSource): NSURL = when (source) {
        is VideoSource.Asset -> resolveAssetUrl(source.path)
            ?: throw IllegalArgumentException("Asset not found in bundle: ${source.path}")

        is VideoSource.File -> {
            require(source.path.isNotBlank()) { "File path is blank" }
            NSURL.fileURLWithPath(source.path)
        }

        // Since iOS 17 NSURL accepts almost any string (an empty one included), so a URL without
        // a scheme is refused here rather than failing later as an "unsupported URL".
        is VideoSource.Remote -> source.url.takeIf { url: String -> url.isNotBlank() }
            ?.let { url: String -> NSURL.URLWithString(url) }
            ?.takeIf { url: NSURL -> !url.scheme.isNullOrEmpty() }
            ?: throw IllegalArgumentException("Not a valid URL: ${source.url}")
    }

    private fun resolveAssetUrl(path: String): NSURL? {
        // NSBundle reads an empty name or an empty extension as "any" and would hand back some other resource, so
        // a path whose file name lacks either (the extension is required, see VideoSource.Asset) names nothing.
        val fileName: String = path.substringAfterLast('/')
        val dot: Int = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.lastIndex) return null
        val name: String = path.substringBeforeLast(".")
        val extension: String = path.substringAfterLast(".", "")
        val roots: List<String?> = listOf(null) + assetSubdirectories
        return roots.firstNotNullOfOrNull { subdirectory: String? ->
            assetBundle.URLForResource(name = name, withExtension = extension, subdirectory = subdirectory)
        }
    }

    private fun AVPlayerItem.loadedRangesMs(): List<Pair<Long, Long>> =
        loadedTimeRanges.mapNotNull { value: Any? ->
            val range: CValue<CMTimeRange> = (value as? NSValue)?.CMTimeRangeValue ?: return@mapNotNull null
            val startMs: Long = range.useContents { secondsToMillis(CMTimeGetSeconds(start.readValue())) }
            val endMs: Long = CMTimeRangeGetEnd(range).toMillis()
            startMs to endMs
        }

    /**
     * Calls the listener only while [current] is still the loaded session — re-checked right before
     * each call, because a listener reacting to an earlier callback may have released the engine.
     */
    private inline fun ifCurrent(current: Session, call: VideoPlaybackEngineListener.() -> Unit) {
        listenerLock.lock()
        try {
            if (session.value === current) listener?.call()
        } finally {
            listenerLock.unlock()
        }
    }

    private fun CValue<CMTime>.toMillis(): Long = secondsToMillis(CMTimeGetSeconds(this))

    /** Runs [block] on the main thread after every block dispatched before it — see the class KDoc. */
    private inline fun onMain(crossinline block: () -> Unit) {
        if (NSThread.isMainThread && queued.load() == 0) {
            block()
            return
        }
        val _ = queued.incrementAndFetch()
        dispatch_async(dispatch_get_main_queue()) {
            // Uncounted before it runs: a call made from inside it comes after it anyway, and only
            // what is still queued may hold that call back.
            val _ = queued.decrementAndFetch()
            block()
        }
    }

    private companion object {
        const val MILLIS_PER_SECOND: Double = 1000.0

        /** `CMTime` timescale of 1/1000 s, i.e. millisecond resolution. */
        const val CM_TIME_TIMESCALE: Int = 1000
        const val STATUS_POLL_INTERVAL_MS: Long = 20L

        /** Fine enough for a position the player polls at 250 ms by default; trivial on main. */
        const val MONITOR_INTERVAL_MS: Long = 50L
        const val NORMAL_SPEED: Float = 1.0f
        const val FULL_VOLUME: Float = 1.0f
    }
}

/** An `AVPlayerItem` failure as the exception [VideoPlayerState.Error] carries. */
internal fun itemFailure(error: NSError?): IllegalStateException = IllegalStateException(
    if (error == null) {
        "AVPlayerItem failed: unknown error"
    } else {
        "AVPlayerItem failed (${error.domain} ${error.code}): ${error.localizedDescription}"
    }
)
