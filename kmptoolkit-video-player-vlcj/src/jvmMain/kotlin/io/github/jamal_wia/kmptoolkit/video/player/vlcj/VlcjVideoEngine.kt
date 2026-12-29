package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoFrame
import io.github.jamal_wia.kmptoolkit.video.player.VideoFrameSource
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSize
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.lang.ref.Cleaner
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.IntBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext

/**
 * The [VideoPlaybackEngine] over VLC (through VLCJ), rendering into memory for
 * [VideoFrameSource.frames].
 *
 * ### Lifecycle
 *
 * - One libvlc instance ([VlcRuntime]) per engine, created by the first [load] and **kept across
 *   [release]**: the player calls [release] on every unload and every abandoned prepare, and
 *   rebuilding libvlc (a plugin scan) each time would make those slow. It is freed by [dispose],
 *   which the player calls once from `VideoPlayer.release()`. A [Cleaner] stays registered only as
 *   a safety net for a player that is dropped without being released: once the engine is
 *   garbage-collected it releases every native player still open and then the instance, rather
 *   than leaking them for the life of the process. A player that is still playing is not
 *   collectable (the position poller keeps it reachable), so the net does not stop it: release it.
 * - One native media player per loaded source (a *session*), so events still queued from a
 *   previous source can be recognised and dropped by identity.
 *
 * ### Readiness
 *
 * [load] prepares the media and waits for libvlc's parser (local and network) to finish, which is
 * what opens the source and fails it when it cannot be opened. Output does not start until
 * [start], so there is no picture before the first [start]; seeks made before it are remembered and
 * applied once playback begins.
 *
 * ### Threading
 *
 * - Nothing slow runs on the caller's thread, which is usually the UI thread: resolving the source,
 *   locating and loading libvlc, and creating the native player run on [Dispatchers.IO]; tearing a
 *   session down (stopping a stalled network input can take libvlc's whole timeout) and freeing
 *   libvlc run on one serial [teardown] thread. Only the barrier that makes a closed session
 *   unreachable is synchronous.
 * - Every native call on a session's player is made inside that session's `nativeCalls` monitor and
 *   outside [lock]. [lock] guards state only, because libvlc's callbacks take it and libvlc 3's play,
 *   pause, rate, volume and time controls return at once, but `set_time` waits for an event
 *   callback that is running: a seek made under a monitor a callback needs would hang for good.
 *   `nativeCalls` is taken only off VLC's threads and no callback ever waits for it, so a native call
 *   can wait for at most one callback and never for the thread that makes it. Every call checks the
 *   session is still open first, and closing a session waits for the native call in flight, so no
 *   call can reach a native player after its session was freed. The blocking calls (stop, release)
 *   run only on [teardown]. Never add a call that can block (a synchronous stop, a set_media that
 *   releases a running input) to a caller-thread path.
 *   After [release] returns, no native call starts on that session; when it ran off VLC's threads,
 *   the call that was in flight has finished too. The native player is freed only after every call
 *   made on it has returned.
 * - VLCJ delivers events on its own event thread and pictures on libvlc's video-output thread;
 *   neither may call back into libvlc (VLCJ's documented rule). Events therefore only update cached
 *   values and notify the listener; a transport call that arrives on one of those threads (a
 *   listener reacting synchronously) is submitted to VLCJ's task thread with
 *   [VlcNativePlayer.submit], and a getter answers from the cache.
 * - Transport calls reach libvlc in the order they were made, whichever threads made them. A call
 *   runs at once only when nothing of its session is still waiting on the task thread; otherwise it
 *   is submitted behind what is (see [inOrder]). Each call's guards — not started yet, already at
 *   the end — are decided when it runs, against the state the calls before it left, never when it
 *   was made. Running a later call at once instead would let it overtake: a restart submitted from
 *   `onCompleted` on the event thread, then a `pause()` from the UI that found the source still
 *   ended and was dropped, then the restart playing on while the player above reported Paused.
 * - An end that libvlc reports while a [seekTo] made before it still waits for VLCJ's task thread is superseded:
 *   the listener does not hear it, and a source that was playing is started again from the seek's
 *   target. A seek made as a looping source wraps is applied again once the replay has begun.
 * - The listener is only invoked under [listenerLock] for the current, open session; closing a
 *   session takes that lock first, so no callback — queued or in flight — reaches the listener
 *   after [release] returns.
 *
 * @param createRuntime builds the libvlc instance; the seam tests replace.
 * @param teardown the serial executor native teardown runs on.
 * @param resolve maps a source onto what VLC opens; blocking, run on [Dispatchers.IO].
 */
@OptIn(ToolkitInternalApi::class)
internal class VlcjVideoEngine(
    vlcArgs: List<String>,
    private val discover: () -> Boolean = VlcNativeDiscovery::discover,
    private val classLoader: ClassLoader? = null,
    createRuntime: (List<String>) -> VlcRuntime = ::VlcjRuntime,
    private val teardown: Executor = newTeardownExecutor(),
    private val resolve: (VideoSource, ClassLoader) -> ResolvedMedia = VlcMediaResolver::resolve,
    private val nanoTime: () -> Long = System::nanoTime,
) : VideoPlaybackEngine, VideoFrameSource {

    // Monitors, not Mutexes: they are taken on VLC's native event and video-output threads (JNA
    // callbacks), on VLCJ's task thread and by the synchronous SPI, none of which can suspend (D-21).
    // State cells (a MutableStateFlow used only as an atomic cell, never collected) hold the fields
    // written under them or on one VLC thread and read unlocked by the getters.
    // [lock] guards state and is never held across a native call; the per-session
    // [Session.nativeCalls] orders and guards the native calls themselves.
    // Owns the source resolutions so that a caller can abandon one (see resolveMedia). SupervisorJob: a failed
    // resolution is reported through its own handoff only. Never cancelled: an abandoned resolution still has to
    // finish and free its temporary copy. Two-level bound (D-24): an engine holds at most RESOLUTIONS_PER_ENGINE of the
    // RESOLUTIONS_PER_PROCESS permits that all vlcj engines share (disposed ones included while their resolutions are
    // stuck); work runs on a view of Dispatchers.IO of its own only while it holds both, so it never waits for a thread.
    // Resolutions stuck in a stream that never ends pin at most 16 threads of one engine and 64 of the process, and never
    // starve the application's use of Dispatchers.IO. Four engines stuck at their share exhaust the process bound; after
    // that loads of every vlcj engine queue until the caller cancels (stuck work of a disposed engine counts until it
    // returns). The queue is the permits' waiting list, held by the callers: a caller cancelled while it waits leaves the
    // list with everything it captured, so a queued resolution that was cancelled never starts and is not retained.
    // The libvlc discovery of a load takes its permits from the same shares (see abandonable).
    private val resolutions: CoroutineScope = CoroutineScope(SupervisorJob() + RESOLUTION_FAMILY)

    private val engineShare: Semaphore = Semaphore(RESOLUTIONS_PER_ENGINE)

    private val lock = Any()
    private val listenerLock = Any()
    private val frameLock = Any()

    /**
     * True on VLC's event and video-output threads while this engine handles a callback. A
     * ThreadLocal: those are native threads with no coroutine context to carry this marker.
     */
    private val onVlcThread: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }

    // Captures only constructor parameters, never `this`: it is the Cleaner's action.
    private val runtime: RuntimeHolder = RuntimeHolder({ createRuntime(vlcArgs) }, teardown)
    private val cleanable: Cleaner.Cleanable = CLEANER.register(this, runtime)

    /** Guarded by [listenerLock]: written by [setListener] and read by [notify], both inside it. */
    private var listener: VideoPlaybackEngineListener? = null

    private val sessionCell: MutableStateFlow<Session?> = MutableStateFlow(null)
    private var session: Session?
        get() = sessionCell.value
        set(value) {
            sessionCell.value = value
        }

    private val speedCell: MutableStateFlow<Float> = MutableStateFlow(1f)
    private var speed: Float
        get() = speedCell.value
        @JvmName("writeSpeed") // the SPI override setSpeed would clash with this setter's JVM name
        set(value) {
            speedCell.value = value
        }

    private val volumeCell: MutableStateFlow<Float> = MutableStateFlow(1f)
    private var volume: Float
        get() = volumeCell.value
        @JvmName("writeVolume") // the SPI override setVolume would clash with this setter's JVM name
        set(value) {
            volumeCell.value = value
        }

    private val loopingCell: MutableStateFlow<Boolean> = MutableStateFlow(false)
    private var looping: Boolean
        get() = loopingCell.value
        @JvmName("writeLooping") // the SPI override setLooping would clash with this setter's JVM name
        set(value) {
            loopingCell.value = value
        }

    private val frameFlow: MutableStateFlow<VideoFrame?> = MutableStateFlow(null)

    override val frames: StateFlow<VideoFrame?> = frameFlow.asStateFlow()

    override fun setListener(listener: VideoPlaybackEngineListener?) {
        // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
        synchronized(listenerLock) { this.listener = listener }
    }

    override suspend fun load(source: VideoSource) {
        closeSession(session)
        val loader: ClassLoader = classLoader
            ?: Thread.currentThread().contextClassLoader
            ?: VlcjVideoEngine::class.java.classLoader
        val media: ResolvedMedia = resolveMedia(source, loader)
        // No suspension point between here and the try: from now on the session owns the media.
        val opened = Session(media)
        try {
            val found: Boolean = abandonable(discover)
            if (!found) {
                throw VlcUnavailableException(
                    "libvlc was not found, or does not match this JVM's CPU architecture. " +
                        "Install VLC 3.x or bundle libvlc with the application."
                )
            }
            // Creating libvlc blocks and ignores cancellation: awaited, not entered, so a cancelled load
            // returns at once. The instance is kept for the next load whoever asked for it.
            val holder: RuntimeHolder = runtime
            abandonable { holder.acquire() }
            session = opened
            withContext(Dispatchers.IO) { opened.open() }
            when (opened.parsed.await()) {
                VlcParseStatus.DONE, VlcParseStatus.SKIPPED -> Unit
                VlcParseStatus.FAILED -> throw VlcPlaybackException("VLC could not open the source")
                VlcParseStatus.TIMEOUT -> throw VlcPlaybackException("VLC timed out opening the source")
            }
            val parsedSize: VideoSize? = opened.inspectParsedMedia()
            opened.parsedSize = parsedSize
            opened.loaded = true
            if (parsedSize != null) opened.reportVideoSize(parsedSize)
        } catch (error: Throwable) {
            closeSession(opened)
            throw error
        }
    }

    override fun start() {
        val s: Session = session ?: return
        inOrder(s, atCall = { s.playIntent = true }) {
            if (!s.loaded) return@inOrder null
            // A start from rest (the first one, or from the end) is followed by a fresh Playing;
            // a resume from pause, or a start while playing, is not.
            val fromRest: Boolean = !s.started || s.ended
            if (fromRest) s.outputBegun = false
            s.started = true
            // From the end, play() replays the source: it is not at the end any more from here
            // on, so a pause() made after this start is applied rather than dropped as "ended".
            s.ended = false
            Plan({ s.player?.play() })
        }
    }

    override fun pause() {
        val s: Session = session ?: return
        inOrder(s, atCall = { s.playIntent = false }) {
            if (!s.loaded || !s.started || s.ended) return@inOrder null
            Plan({ s.player?.pause() })
        }
    }

    override fun seekTo(positionMs: Long) {
        // libvlc takes microseconds: above Long.MAX_VALUE / 1000 its ms-to-us conversion wraps and the
        // seek is ignored (probe time2.c). The core passes a relative skip on, unclamped, when the
        // duration is unknown, so a huge target can arrive here.
        val target: Long = positionMs.coerceIn(0L, MAX_SEEK_MS)
        val s: Session = session ?: return
        if (!s.loaded) return
        inOrder(s, atCall = {
            // Reported at once, and held until libvlc has applied the seek (see Session.holdsSeekTarget):
            // whatever else of this session is still queued, or a clock reading taken before the
            // seek, would otherwise put the old playhead back over the target. In the same lock
            // region as the ordering decision, so two seeks reach libvlc in the order their
            // targets were recorded.
            s.seeksInFlight++
            s.seeksWaiting++
            s.seekTargetMs = target
            s.seekHoldUntilNanos = 0L
            s.timeMs = target
        }) {
            s.seeksWaiting--
            // Before the first start, between start() and the first Playing (no output yet),
            // while a looping source restarts, and after the end, libvlc has no running input to seek in: remember the target
            // and apply it when output begins. Nothing starts playing here.
            if (!s.started || s.ended || !s.outputBegun) {
                s.pendingSeekMs = target
                s.timeMs = target
                s.seeksInFlight--
                null
            } else {
                Plan({ s.player?.setTime(target) }) { applied: Boolean ->
                    // Still above 0 until here, so a clock reading taken before the seek is rejected.
                    s.seeksInFlight--
                    if (applied && s.ended) {
                        // The decision found the source running, so its end was reported while setTime
                        // was in flight: libvlc 3 makes set_time wait for the running EndReached callback
                        // and then ignores the seek on the ended input (probe seekend5.c). The seek wins:
                        // park its target like a seek made after the end, so the next start (the player
                        // asserts one when it drops the completion as stale, or a play) resumes from it.
                        // With a newer seek still in flight, that one parks its own target when decided.
                        if (s.seeksInFlight == 0) {
                            s.pendingSeekMs = target
                            s.timeMs = target
                        }
                    } else if (applied) {
                        // A seek made meanwhile from a VLC thread has recorded a newer target already.
                        if (s.seeksInFlight == 0) s.timeMs = target
                        // libvlc 3 applies set_time asynchronously on its input thread, so the clock
                        // may still read the old time for a moment after the call returned.
                        s.seekHoldUntilNanos = nanoTime() + SEEK_HOLD_NANOS
                    }
                }
            }
        }
        // An end being reported right now was decided without this seek: it finishes first, so the player above
        // takes it as made before the seek. Outside nativeCalls, which nothing may hold while waiting here.
        // low-level-sync: native-callback - a barrier on the lock the listener calls are made under
        synchronized(listenerLock) {}
    }

    // The value is stored first and applySettings() reads the latest one when it runs, so whichever
    // call runs last applies the last value set.

    override fun setSpeed(speed: Float) {
        // The player clamps into a finite range; this is the boundary guard for any other caller.
        // Checked before the value is stored, so a re-apply (after load, at Playing) never resurrects it.
        if (!speed.isFinite() || speed <= 0f) return
        // libvlc 3 plays rates from 1/32 to 32 only: below that the clock does not advance while the state
        // reads Playing, and a tiny rate wraps (probe rate2.c). The player's playbackSpeedFlow still
        // shows the speed that was asked for.
        this.speed = speed.coerceIn(MIN_VLC_RATE, MAX_VLC_RATE)
        val s: Session = session ?: return
        inOrder(s) { if (s.started) Plan({ s.applySettings() }) else null }
    }

    override fun setVolume(volume: Float) {
        // NaN is not a volume and would make volumePercent throw; out-of-range values are clamped there.
        if (volume.isNaN()) return
        this.volume = volume
        val s: Session = session ?: return
        inOrder(s) { if (s.started) Plan({ s.applySettings() }) else null }
    }

    override fun setLooping(looping: Boolean) {
        this.looping = looping
        // A VLCJ-side flag (its own finished-event handler replays the media), not a native call.
        withOpenSession { s -> s.player?.setRepeat(looping) }
    }

    override fun durationMs(): Long {
        val s: Session = session ?: return 0L
        if (s.closed || !s.loaded) return 0L
        return s.lengthMs.coerceAtLeast(0L)
    }

    override fun positionMs(): Long {
        val s: Session = session ?: return 0L
        if (s.closed || !s.loaded) return 0L
        // A seek still queued (RepeatMode.One restarts from the end this way) outranks "ended", and a parked
        // pending seek too: it was called after that one was parked.
        // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
        val inFlight: Long? = synchronized(lock) { if (s.seeksInFlight > 0) s.seekTargetMs else null }
        if (inFlight != null) return inFlight
        if (s.pendingSeekMs >= 0L) return s.pendingSeekMs
        // An unknown length (0) is not an end position.
        if (s.ended) return if (s.lengthMs > 0L) durationMs() else s.timeMs.coerceAtLeast(0L)
        // No clock is read before the output exists: libvlc's reading in a loop gap is the end of the cycle that ended.
        if (s.started && s.outputBegun && !inCallbackContext()) {
            // low-level-sync: blocking-thread - orders native calls off VLC's threads; set_time may wait for a running callback
            synchronized(s.nativeCalls) {
                // The seek target stands until libvlc reports a time near it (see holdsSeekTarget).
                // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
                val player: VlcNativePlayer? = synchronized(lock) {
                    if (!isOpen(s) || s.holdsSeekTarget()) null else s.player
                }
                // A clock read that throws is no reading: the last known time stands and the next poll tries again.
                val time: Long = try {
                    player?.time() ?: -1L
                } catch (@Suppress("TooGenericExceptionCaught") ignored: Exception) {
                    -1L
                }
                // Checked again: a seek made from a VLC thread, which does not wait for nativeCalls,
                // may have recorded its target while the clock was being read.
                // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
                if (time >= 0L) synchronized(lock) { if (!s.holdsSeekTarget()) s.timeMs = time }
            }
        }
        return s.timeMs.coerceAtLeast(0L)
    }

    /**
     * VLC exposes a cache fill level, not how far ahead it has buffered, so this reports only what
     * is certain: the duration for a local source (all of it is there), the playhead for a remote
     * one (at least that much was downloaded).
     */
    override fun bufferedPositionMs(): Long {
        val s: Session = session ?: return 0L
        if (s.closed || !s.loaded) return 0L
        return if (s.media.isLocal) durationMs() else positionMs()
    }

    /** Ends the current session; the libvlc instance stays for the next [load] (see [dispose]). */
    override fun release() {
        closeSession(session)
        // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
        synchronized(frameLock) { frameFlow.value = null }
    }

    /**
     * Releases, then frees the libvlc instance — after every native player, on the [teardown]
     * thread. Final and idempotent: a [load] after it throws. Never waits: an instance still being
     * created by an abandoned load is freed by that creation (see [RuntimeHolder.acquire]).
     */
    override fun dispose() {
        release()
        cleanable.clean()
    }

    // --- internals ---------------------------------------------------------------------------

    /**
     * Resolves [source] on [Dispatchers.IO] in a coroutine the engine owns, which the caller only awaits. A resolution
     * may block without honouring cancellation (an asset copy from a slow stream); a `withContext` block cannot be
     * left before it returns, an awaiting caller can, so a cancelled load returns at once. Exactly one side owns what
     * the resolution produced: this caller when it takes the result, otherwise the resolution itself, which then
     * discards it, so a temporary asset copy is deleted whichever side lets go.
     */
    private suspend fun resolveMedia(source: VideoSource, loader: ClassLoader): ResolvedMedia {
        val resolver: (VideoSource, ClassLoader) -> ResolvedMedia = resolve // the job must not capture the engine
        val handoff: CompletableDeferred<ResolvedMedia> = CompletableDeferred()
        val job: Job = startGated {
            val media: ResolvedMedia = try {
                resolver(source, loader)
            } catch (@Suppress("TooGenericExceptionCaught") error: Throwable) {
                handoff.completeExceptionally(error)
                return@startGated
            }
            // The caller gave up first (its completeExceptionally won): nobody else will free the copy.
            if (!handoff.complete(media)) media.discard()
        }
        try {
            return handoff.await()
        } catch (error: Throwable) {
            job.cancel()
            if (!handoff.completeExceptionally(error)) {
                // The resolution handed its media over before this caller gave up (await throws on cancellation even
                // when the value is there): this caller owns it and frees it. The deferred is complete, so this await
                // does not suspend.
                withContext(NonCancellable) { runCatching { handoff.await() } }.getOrNull()?.discard()
            }
            throw error
        }
    }

    /**
     * Runs [block], which blocks and may ignore cancellation (libvlc discovery), on a
     * resolution thread, which the caller only awaits: a `withContext` block cannot be left before it returns, an
     * awaiting caller can, so a cancelled load (skip, unload, release, the player's load deadline) returns at once. The
     * abandoned block finishes on its own thread and its result is dropped; discovery publishes nothing.
     */
    private suspend fun <T> abandonable(block: () -> T): T {
        val work: Deferred<T> = startGated(block)
        try {
            return work.await()
        } catch (error: Throwable) {
            work.cancel()
            throw error
        }
    }

    /**
     * Takes a permit of this engine's share, then one of the process family, waiting (cancellably) for each, and starts
     * [block] in the engine-owned scope. The permits go back when the job completes: when [block] returns, or at once if
     * the job was cancelled before it ran. Nothing suspends between the second acquire and the handler's registration.
     * [block] must not capture the engine.
     */
    private suspend fun <T> startGated(block: () -> T): Deferred<T> {
        val engine: Semaphore = engineShare
        engine.acquire()
        try {
            PROCESS_SHARE.acquire()
        } catch (failure: Throwable) {
            engine.release()
            throw failure
        }
        val work: Deferred<T> = resolutions.async { block() }
        work.invokeOnCompletion {
            PROCESS_SHARE.release()
            engine.release()
        }
        return work
    }

    /** Runs [block] under [lock] with the current session, if there is one and it is still open. */
    private inline fun withOpenSession(block: (Session) -> Unit) {
        // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
        synchronized(lock) {
            val s: Session = session ?: return
            if (s.closed) return
            block(s)
        }
    }

    /**
     * Whether this thread must not wait for [Session.nativeCalls]: one of VLC's own threads, or a
     * thread inside a listener call ([listenerLock] held, e.g. the load's size report). A callback
     * that a native call waits for, on libvlc's input thread or raised synchronously on the calling
     * thread, may be waiting for [listenerLock], so waiting for that call here would be a cycle.
     */
    private fun inCallbackContext(): Boolean = onVlcThread.get() || Thread.holdsLock(listenerLock)

    /** [lock] held. Whether [s] is the current session and still open. */
    private fun isOpen(s: Session): Boolean = session === s && !s.closed

    /**
     * What an ordered call does once [inOrder] has decided it: [nativeWork] is the native calls, made
     * outside [lock]; [commit] records the outcome under [lock], with whether [nativeWork] returned.
     */
    private class Plan(val nativeWork: () -> Unit, val commit: (applied: Boolean) -> Unit = {})

    /**
     * Runs the call of [s] that [decide] describes after every call of [s] made before it, whichever
     * threads made them. [atCall] and [decide] run under [lock] and make no native call; [decide]
     * reads and writes state and returns what to do natively, or `null` for nothing.
     *
     * Off VLC's threads and with nothing of [s] waiting on VLCJ's task thread, the call is decided
     * and made at once, inside [Session.nativeCalls], with [lock] released around the native work: the
     * monitor keeps the order and the teardown barrier, [lock] stays free for the callbacks (libvlc 3
     * makes `set_time` wait for a running one). Otherwise it is submitted to VLCJ's task thread, one
     * thread, first in first out, behind what is waiting, and decided when it starts. A VLC thread, or
     * a thread inside a listener call (see [inCallbackContext]), only counts and submits, under
     * [lock] alone: it must not call into libvlc, and must never wait
     * for `nativeCalls`. The count is changed only under [lock] and decremented inside `nativeCalls`,
     * so a caller sees it above 0 until the earlier call has actually run.
     */
    private fun inOrder(s: Session, atCall: () -> Unit = {}, decide: () -> Plan?) {
        if (inCallbackContext()) {
            // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
            synchronized(lock) {
                if (!isOpen(s)) return
                atCall()
                enqueueLocked(s, decide)
            }
            return
        }
        // low-level-sync: blocking-thread - orders native calls off VLC's threads; set_time may wait for a running callback
        synchronized(s.nativeCalls) {
            // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
            val plan: Plan = synchronized(lock) {
                if (!isOpen(s)) return
                atCall()
                if (s.queued > 0) {
                    enqueueLocked(s, decide)
                    return
                }
                decide()
            } ?: return
            runPlan(plan)
        }
    }

    /** [lock] held. Submits [decide] behind what [s] has waiting on VLCJ's task thread. */
    private fun enqueueLocked(s: Session, decide: () -> Plan?) {
        val player: VlcNativePlayer = s.player ?: return
        s.queued++
        // VLCJ's submit only hands the task to its executor: plain Java, not a native call.
        player.submit {
            // low-level-sync: blocking-thread - orders native calls off VLC's threads; set_time may wait for a running callback
            synchronized(s.nativeCalls) {
                // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
                val plan: Plan? = synchronized(lock) {
                    s.queued--
                    if (isOpen(s)) decide() else null
                }
                if (plan != null) runPlan(plan)
            }
        }
    }

    /** Makes a decided call's native calls with [lock] free, then records the outcome under it. */
    private fun runPlan(plan: Plan) {
        var applied = false
        try {
            plan.nativeWork()
            applied = true
        } finally {
            // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
            synchronized(lock) { plan.commit(applied) }
        }
    }

    private fun closeSession(s: Session?) {
        if (s == null || !s.closing.compareAndSet(false, true)) return
        // 1. No listener call can start after this, and none is in flight once the lock is ours.
        // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
        synchronized(listenerLock) { s.closed = true }
        // 2. Barrier: every native call under [lock] checks `closed`, so none can run on this
        //    session after this block.
        // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
        synchronized(lock) { if (session === s) session = null }
        // 2b. Waits for the one native call that may be in flight, which can itself wait for at most
        //     one running callback, and no callback waits for anything held here. Not on a VLC thread:
        //     a set_time in flight on another thread waits for this very thread to leave its callback
        //     (releasing from inside a callback is supported). Nor from inside a listener call
        //     (listenerLock held): the callback that set_time waits for could be waiting for it. The
        //     teardown thread waits for the call in flight in both cases, before it frees anything.
        // low-level-sync: blocking-thread - orders native calls off VLC's threads; set_time may wait for a running callback
        if (!inCallbackContext()) synchronized(s.nativeCalls) {}
        s.parsed.cancel()
        // 3. No frame of this session can be published after this block (see publishFrame).
        // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
        synchronized(frameLock) { frameFlow.value = null }
        // 4. The native teardown itself may block for as long as libvlc takes to give up on an
        //    input — never on the caller's thread, and never on a VLC thread (it would wait for
        //    that very thread).
        teardown.execute { s.teardown() }
    }

    private inline fun onVlcCallback(block: () -> Unit) {
        val previous: Boolean = onVlcThread.get()
        onVlcThread.set(true)
        try {
            block()
        } finally {
            onVlcThread.set(previous)
        }
    }

    private fun notify(s: Session, event: (VideoPlaybackEngineListener) -> Unit) {
        // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
        synchronized(listenerLock) {
            if (s.closed || session !== s) return
            val current: VideoPlaybackEngineListener = listener ?: return
            event(current)
        }
    }

    private fun publishFrame(s: Session, frame: VideoFrame) {
        // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
        synchronized(frameLock) {
            if (!s.closed) frameFlow.value = frame
        }
    }

    /** One loaded source on its own native media player. */
    private inner class Session(val media: ResolvedMedia) {

        // One-shot CAS: closeSession is reached from the synchronous release()/dispose() as well as
        // from load (D-21).
        // low-level-sync: non-suspending-spi - one-shot CAS reached from the synchronous release()/dispose()
        val closing: AtomicBoolean = AtomicBoolean(false)

        /**
         * Orders and guards this session's native calls (a monitor and not a `Mutex`: the synchronous
         * SPI and VLCJ's task thread take it, and neither can suspend, D-21). Separate from [lock]
         * because libvlc's callbacks take [lock], and libvlc 3's `set_time` waits for a running
         * callback: a native call must never be made under a monitor a callback can wait for.
         *
         * - Taken only off VLC's threads and never by a thread holding [listenerLock] (callers, VLCJ's
         *   task thread, the teardown thread, the load's IO thread outside a listener call); callbacks
         *   never take it.
         * - Lock order is `nativeCalls`, then [lock]; nothing that holds [lock] or [listenerLock]
         *   waits for it.
         * - Every native call on this session's player is made inside it and outside [lock].
         */
        val nativeCalls: Any = Any()
        val parsed: CompletableDeferred<VlcParseStatus> = CompletableDeferred()

        private val playerCell: MutableStateFlow<VlcNativePlayer?> = MutableStateFlow(null)
        var player: VlcNativePlayer?
            get() = playerCell.value
            set(value) {
                playerCell.value = value
            }
        // Written by the loading thread under [lock], read by the teardown thread without it; both
        // are blocking threads outside any coroutine, so a state cell is the whole need (D-21).
        private val nativeSessionCell: MutableStateFlow<NativeSession?> = MutableStateFlow(null)
        var nativeSession: NativeSession?
            get() = nativeSessionCell.value
            set(value) {
                nativeSessionCell.value = value
            }
        private val closedCell: MutableStateFlow<Boolean> = MutableStateFlow(false)
        var closed: Boolean
            get() = closedCell.value
            set(value) {
                closedCell.value = value
            }
        private val loadedCell: MutableStateFlow<Boolean> = MutableStateFlow(false)
        var loaded: Boolean
            get() = loadedCell.value
            set(value) {
                loadedCell.value = value
            }
        private val startedCell: MutableStateFlow<Boolean> = MutableStateFlow(false)
        var started: Boolean
            get() = startedCell.value
            set(value) {
                startedCell.value = value
            }
        /** Whether the last transport call was a start rather than a pause; written under [lock] at the call. */
        private val playIntentCell: MutableStateFlow<Boolean> = MutableStateFlow(false)
        var playIntent: Boolean
            get() = playIntentCell.value
            set(value) {
                playIntentCell.value = value
            }
        private val endedCell: MutableStateFlow<Boolean> = MutableStateFlow(false)
        var ended: Boolean
            get() = endedCell.value
            set(value) {
                endedCell.value = value
            }

        /**
         * Whether libvlc reported Playing since the last start from rest (the first start, a start
         * from the end, or the replay of a looping source at its end); written inside [inOrder]
         * actions under [lock].
         */
        private val outputBegunCell: MutableStateFlow<Boolean> = MutableStateFlow(false)
        var outputBegun: Boolean
            get() = outputBegunCell.value
            set(value) {
                outputBegunCell.value = value
            }
        private val pendingSeekMsCell: MutableStateFlow<Long> = MutableStateFlow(-1L)
        var pendingSeekMs: Long
            get() = pendingSeekMsCell.value
            set(value) {
                pendingSeekMsCell.value = value
            }
        private val lengthMsCell: MutableStateFlow<Long> = MutableStateFlow(0L)
        var lengthMs: Long
            get() = lengthMsCell.value
            set(value) {
                lengthMsCell.value = value
            }
        private val timeMsCell: MutableStateFlow<Long> = MutableStateFlow(0L)
        var timeMs: Long
            get() = timeMsCell.value
            set(value) {
                timeMsCell.value = value
            }
        private val bufferingReportedCell: MutableStateFlow<Boolean> = MutableStateFlow(false)
        var bufferingReported: Boolean
            get() = bufferingReportedCell.value
            set(value) {
                bufferingReportedCell.value = value
            }
        private val reportedSizeCell: MutableStateFlow<VideoSize?> = MutableStateFlow(null)
        var reportedSize: VideoSize?
            get() = reportedSizeCell.value
            set(value) {
                reportedSizeCell.value = value
            }

        /** This session's calls submitted by [inOrder] that have not started yet. Guarded by [lock]. */
        var queued: Int = 0

        /**
         * Seeks [seekTo] has accepted whose `setTime` has not run yet, and the target of the latest.
         * Guarded by [lock], like [seekHoldUntilNanos].
         */
        var seeksInFlight: Int = 0

        /** Those of [seeksInFlight] not decided yet: still waiting on VLCJ's task thread. Guarded by [lock]. */
        var seeksWaiting: Int = 0
        var seekTargetMs: Long = 0L

        /**
         * `System.nanoTime()` until which the target is still held after `setTime` ran (from seekTo, or
         * from the pending seek applied at Playing); 0 for none.
         */
        var seekHoldUntilNanos: Long = 0L

        /**
         * Whether the playhead is the latest seek's target rather than a clock reading: from the
         * call until libvlc reports a time near the target, or [SEEK_HOLD_NANOS] after `setTime`
         * ran (from seekTo, or from the pending seek applied at Playing), whichever comes first. [lock] held.
         */
        fun holdsSeekTarget(): Boolean =
            seeksInFlight > 0 || (seekHoldUntilNanos != 0L && nanoTime() - seekHoldUntilNanos < 0L)

        /** The displayed size parsing found; when known, the decoder's buffer size never replaces it. */
        private val parsedSizeCell: MutableStateFlow<VideoSize?> = MutableStateFlow(null)
        var parsedSize: VideoSize?
            get() = parsedSizeCell.value
            set(value) {
                parsedSizeCell.value = value
            }

        private val callbacks: Callbacks = Callbacks(this)

        /** Creates the native player and starts parsing. Blocking; call off the main thread. */
        fun open() {
            val libvlc: VlcRuntime = runtime.acquire()
            // low-level-sync: blocking-thread - orders native calls off VLC's threads; set_time may wait for a running callback
            synchronized(nativeCalls) {
                // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
                synchronized(lock) { if (closed) throw CancellationException("The load was abandoned") }
                // The native side gets only a weak forwarder: whatever libvlc, VLCJ or JNA hold must
                // not keep this engine reachable, or the Cleaner could never run (see RuntimeHolder).
                val created: VlcNativePlayer = libvlc.newPlayer(WeakVlcCallbacks(callbacks))
                val opened = NativeSession(created, media)
                // Published before nativeCalls is left, so a teardown that waits for it sees them.
                // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
                synchronized(lock) {
                    player = created
                    nativeSession = opened
                    runtime.track(opened)
                }
                created.setRepeat(looping)
                if (!created.prepare(media.mrl, media.options)) {
                    throw VlcPlaybackException("VLC rejected the media locator")
                }
                if (!created.parse()) {
                    throw VlcPlaybackException("VLC could not start opening the source")
                }
            }
        }

        /**
         * Reads what parsing learned: the duration, and the displayed picture size of the first
         * video track. A local source with no track at all is not media VLC can play.
         */
        fun inspectParsedMedia(): VideoSize? {
            var size: VideoSize? = null
            // low-level-sync: blocking-thread - orders native calls off VLC's threads; set_time may wait for a running callback
            synchronized(nativeCalls) {
                // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
                val current: VlcNativePlayer? = synchronized(lock) {
                    val open: Session = session ?: return@synchronized null
                    if (open.closed) return@synchronized null
                    if (open !== this) throw CancellationException("The load was abandoned")
                    player
                }
                val info: VlcParsedInfo? = current?.parsedInfo()
                if (info != null) {
                    // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
                    synchronized(lock) {
                        if (info.durationMs > 0L) lengthMs = info.durationMs
                        if (info.trackCount == 0 && media.isLocal) {
                            throw VlcPlaybackException("VLC found no playable track in the source")
                        }
                        size = info.videoSize
                    }
                }
            }
            if (closed) throw CancellationException("The load was abandoned")
            return size
        }

        /**
         * Re-applies the latest volume and rate, which libvlc only accepts once an output exists.
         * Never on a VLC thread: callers go through [inOrder].
         */
        fun applySettings() {
            val current: VlcNativePlayer = player ?: return
            current.setVolume(volumePercent(volume))
            current.setRate(speed)
        }

        // Events whose change is decided and not yet delivered, oldest first; guarded by its own monitor.
        private val decided: ArrayDeque<(VideoPlaybackEngineListener) -> Unit> = ArrayDeque()

        /**
         * Delivers the event [decide] returns, or nothing for `null` ("no change"). The decision is made and queued
         * at once, under a monitor held for nothing else; whoever then holds [listenerLock] delivers in the queue's
         * order, so overlapping callbacks report each change once and never a later one first. Returns when the
         * event it queued has been delivered.
         */
        private fun announce(decide: () -> ((VideoPlaybackEngineListener) -> Unit)?) {
            // low-level-sync: native-callback - taken on VLC's event and video-output threads, which cannot suspend (D-21)
            synchronized(decided) { decided.addLast(decide() ?: return) }
            // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
            synchronized(listenerLock) {
                while (true) {
                    // low-level-sync: native-callback - the queue's own monitor, inside listenerLock and never around it
                    val next: (VideoPlaybackEngineListener) -> Unit = synchronized(decided) { decided.removeFirstOrNull() } ?: break
                    notify(this, next)
                }
            }
        }

        fun setBuffering(buffering: Boolean) {
            announce {
                if (bufferingReported == buffering) return@announce null
                bufferingReported = buffering
                val event: (VideoPlaybackEngineListener) -> Unit = { it.onBufferingChanged(buffering) }
                event
            }
        }

        /** [fromDecoder]: a buffer size, which never replaces a size parsing found. */
        fun reportVideoSize(size: VideoSize, fromDecoder: Boolean = false) {
            announce {
                if ((fromDecoder && parsedSize != null) || reportedSize == size) return@announce null
                reportedSize = size
                val event: (VideoPlaybackEngineListener) -> Unit = { it.onVideoSizeChanged(size) }
                event
            }
        }

        /**
         * Runs on the [teardown] thread: native player first, then the media it had open. The
         * [RuntimeHolder] may have claimed the native session already: [dispose] queues the
         * holder's own close of every open session right behind this task, and whichever of the two
         * runs first wins [RuntimeHolder.claim]. (Not because the engine was collected: this queued
         * task holds the session, and so the engine.)
         */
        fun teardown() {
            // Waits for the native call in flight (also when the release came from a VLC thread, which
            // does not wait for it itself), so the native player is freed only after it returned.
            // Never held across NativeSession.close(): stop() can take libvlc's whole network timeout.
            // low-level-sync: blocking-thread - orders native calls off VLC's threads; set_time may wait for a running callback
            synchronized(nativeCalls) {}
            val opened: NativeSession? = nativeSession
            if (opened == null) {
                media.discard()
            } else if (runtime.claim(opened)) {
                opened.close()
            }
        }
    }

    private inner class Callbacks(private val s: Session) : VlcPlayerCallbacks {

        override fun playing() = onVlcCallback {
            s.ended = false
            // libvlc accepts a volume and a seek only once the output exists — i.e. now. Not from
            // this thread, though: VLCJ's task thread may call into libvlc.
            // Through the same ordered queue as the transport calls, so a seek the app makes once
            // output began cannot be overtaken, and then undone, by the pending one applied here.
            inOrder(s) {
                s.outputBegun = true
                val seek: Long = s.pendingSeekMs
                Plan({
                    // Best effort: a volume or rate libvlc refuses must not leave the pending seek unapplied (and
                    // the playhead frozen on it); the next setVolume or setSpeed applies the latest values again.
                    try {
                        s.applySettings()
                    } catch (@Suppress("TooGenericExceptionCaught") ignored: Exception) {
                        // see above
                    }
                    if (seek >= 0L) s.player?.setTime(seek)
                }) { applied: Boolean ->
                    if (applied && seek >= 0L) {
                        // A seek made meanwhile from a VLC thread has recorded a newer target already.
                        if (s.seeksInFlight == 0) {
                            s.timeMs = seek
                            s.seekTargetMs = seek
                        }
                        // As for a seek during playback: libvlc 3 applies set_time asynchronously (see
                        // seekTo). The hold fields come first, then pendingSeekMs is cleared, so a
                        // timeChanged that finds no pending seek always finds the hold.
                        s.seekHoldUntilNanos = nanoTime() + SEEK_HOLD_NANOS
                        s.pendingSeekMs = -1L
                    }
                }
            }
        }

        override fun paused() = onVlcCallback { s.setBuffering(false) }

        override fun stopped() = onVlcCallback { s.setBuffering(false) }

        override fun finished() = onVlcCallback {
            s.setBuffering(false)
            if (s.player?.repeat() == true) {
                // While looping VLCJ's own handler replays the media: the end is not an end, but the
                // replay is a start from rest. libvlc has no running input until it reports Playing
                // again, so a seek made in that gap is parked like one made between start() and the
                // first Playing. Through the ordered queue: a Playing of the cycle that just ended
                // may still be waiting there, and must not set outputBegun back after this.
                // The playhead restarted at 0 while libvlc's last reading is the end: until the restart reports
                // a time the position is the start (set at once, under the lock), unless a seek made
                // meanwhile holds its target.
                // A seek not applied yet may reach the ended input, where libvlc ignores it: it is also
                // parked, and applied once the replay reports Playing. A seek to the end is not: this end
                // may be its own result, and applied again it would end the replay a second time.
                inOrder(s, atCall = {
                    val targetBeforeEnd: Boolean = s.lengthMs <= 0L || s.seekTargetMs < s.lengthMs
                    if (s.seeksInFlight > 0 && targetBeforeEnd) s.pendingSeekMs = s.seekTargetMs
                    if (!s.holdsSeekTarget()) s.timeMs = 0L
                }) {
                    s.outputBegun = false
                    null
                }
                return@onVlcCallback
            }
            // `ended` and the ordering marker are set in one [lock] region, before the listener hears
            // of the end, so no caller can see `ended` without also seeing a call waiting on the task
            // thread: its restart is then submitted behind the marker. The marker does no work; it
            // only orders. VLCJ 4.12.1 resets an ended media itself: EventApi registers
            // ResetMediaEventHandler before any listener of ours (so, as NativeEventManager raises
            // events to its CopyOnWriteArrayList in registration order, it runs first) and on
            // `finished` submits `controls().stop()` to the task thread; libvlc 3.0.21 ignores a
            // play() on an ended player until then, and that stop would stop a play() that overtook
            // it (probe order2.c). Not copied to error(): after an error the core needs a new
            // prepare, which is a new session.
            // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
            // Held from the decision to the report: a seek called meanwhile returns only after it (see seekTo).
            // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
            synchronized(listenerLock) {
                var superseded = false
                synchronized(lock) {
                    if (!isOpen(s)) return@synchronized
                    // A seek called and still waiting moves away from this end (unless it goes to the end). One
                    // already inside libvlc is handled when it commits.
                    superseded = s.seeksWaiting > 0 && (s.lengthMs <= 0L || s.seekTargetMs < s.lengthMs)
                    s.ended = true
                    // An unknown length (0) is not an end position: the last reported time stays.
                    if (!superseded && s.lengthMs > 0L) s.timeMs = s.lengthMs
                    val resume: Boolean = superseded
                    enqueueLocked(s) {
                        // Behind the seek (which parks its target, the source having ended) and behind VLCJ's
                        // reset of the ended media: a source that was playing goes on from the target.
                        if (!resume || !s.playIntent || !s.ended) return@enqueueLocked null
                        s.outputBegun = false
                        s.ended = false
                        // The settings go with the start, as the player gives its speed right after a start.
                        Plan({
                            s.player?.play()
                            s.applySettings()
                        })
                    }
                }
                if (!superseded) notify(s) { it.onCompleted() }
            }
        }

        override fun error() = onVlcCallback {
            s.setBuffering(false)
            s.ended = true
            notify(s) { it.onFailed(VlcPlaybackException("VLC reported an error while playing the source")) }
        }

        override fun buffering(cachePercent: Float) = onVlcCallback {
            if (s.loaded) s.setBuffering(cachePercent < FULL_CACHE_PERCENT)
        }

        override fun lengthChanged(lengthMs: Long) = onVlcCallback {
            if (lengthMs > 0L) s.lengthMs = lengthMs
        }

        override fun timeChanged(timeMs: Long) = onVlcCallback {
            if (timeMs < 0L || s.pendingSeekMs >= 0L) return@onVlcCallback
            // low-level-sync: native-callback - taken on VLC's event/output threads and by the synchronous SPI, neither can suspend (D-21)
            synchronized(lock) {
                if (s.holdsSeekTarget()) {
                    // A reading taken before the seek was applied lands after it: not the playhead.
                    if (s.seeksInFlight > 0 || abs(timeMs - s.seekTargetMs) > SEEK_SETTLED_TOLERANCE_MS) {
                        return@onVlcCallback
                    }
                    s.seekHoldUntilNanos = 0L
                }
                s.timeMs = timeMs
            }
        }

        override fun parsed(status: VlcParseStatus) = onVlcCallback {
            s.parsed.complete(status)
        }

        override fun durationChanged(durationMs: Long) = onVlcCallback {
            if (durationMs > 0L) s.lengthMs = durationMs
        }

        /**
         * The buffer is the *stored* picture — for an anamorphic source narrower than it is shown,
         * since VLC hands pictures over without applying the sample aspect ratio. It is the
         * reported size only when parsing found none (some network streams).
         */
        override fun bufferFormat(width: Int, height: Int) = onVlcCallback {
            if (width > 0 && height > 0) s.reportVideoSize(VideoSize(width, height), fromDecoder = true)
        }

        /**
         * Copies into a fresh array per picture: the frame flow is conflated and its consumer may
         * hold a frame for any length of time, so no buffer can be reused safely.
         */
        override fun display(pixels: ByteBuffer, width: Int, height: Int) {
            if (s.closed || width <= 0 || height <= 0) return
            // A picture of more than Int.MAX_VALUE pixels cannot have an array: the product would wrap to a wrong
            // (possibly zero or negative) size. It is dropped like any picture the engine cannot hold.
            val pixelCount: Long = width.toLong() * height.toLong()
            if (pixelCount > Int.MAX_VALUE) return
            val argb = IntArray(pixelCount.toInt())
            copyRv32ToArgb(pixels, argb, pixelCount.toInt())
            publishFrame(s, VideoFrame(width, height, argb))
        }
    }

    /**
     * Owns the libvlc instance and every native player still open. Also the [Cleaner] action, so
     * it must never reference the engine; that is also what keeps the native players, and the JNA
     * callbacks inside them, strongly reachable until they are released.
     */
    private class RuntimeHolder(
        private val create: () -> VlcRuntime,
        private val teardown: Executor,
    ) : Runnable {

        // Monitors: shared with the Cleaner action, which cannot suspend (D-21). [creation] is taken only by
        // [acquire]; [state] guards the two fields below and is never held across a libvlc call.
        private val creation = Any()
        private val state = Any()
        private var runtime: VlcRuntime? = null
        private var disposed: Boolean = false
        // A concurrent set: written by loading threads, read by the Cleaner thread or the dispose()
        // caller (which only iterate it and queue claim tasks), emptied by the teardown thread.
        // None of them is a coroutine or may suspend, so a Mutex does not fit; `remove` returning
        // true is what makes [claim] an atomic one-winner guard (D-21).
        private val openSessions: MutableSet<NativeSession> = ConcurrentHashMap.newKeySet()

        /** Registers a native player created from this holder's libvlc instance. */
        fun track(session: NativeSession) {
            openSessions += session
        }

        /** Takes [session] over for its teardown; `false` when someone else already did. */
        fun claim(session: NativeSession): Boolean = openSessions.remove(session)

        /**
         * The libvlc instance, created on first use. Blocking; call off the main thread. One creation at
         * a time, made outside [state], so [run] never waits for it: an instance that arrives after [run]
         * is freed here.
         */
        fun acquire(): VlcRuntime {
            // low-level-sync: blocking-thread - one creation at a time; creating libvlc blocks
            synchronized(creation) {
                // low-level-sync: blocking-thread - shared with the Cleaner action, which cannot suspend
                synchronized(state) {
                    check(!disposed) { "The engine was disposed" }
                    runtime?.let { return it }
                }
                val created: VlcRuntime = create()
                // low-level-sync: blocking-thread - shared with the Cleaner action, which cannot suspend
                synchronized(state) {
                    if (disposed) {
                        teardown.execute { val _ = runCatching { created.release() } }
                        throw IllegalStateException("The engine was disposed")
                    }
                    runtime = created
                }
                return created
            }
        }

        /**
         * Frees what is left on [teardown]: every native player still open (an engine collected
         * without `release()`), then the instance, after every session teardown queued before it.
         */
        override fun run() {
            // Iterated directly, not copied with toList(): that checks the size and then reads the
            // first element, and throws NoSuchElementException when the teardown thread claims the
            // last session in between. The set's iterator is weakly consistent and never throws.
            for (session: NativeSession in openSessions) {
                teardown.execute { if (claim(session)) session.close() }
            }
            // low-level-sync: blocking-thread - shared with the Cleaner action, which cannot suspend
            val released: VlcRuntime = synchronized(state) {
                disposed = true
                runtime.also { runtime = null }
            } ?: return
            teardown.execute { val _ = runCatching { released.release() } }
        }
    }

    internal companion object {
        private const val FULL_CACHE_PERCENT = 100f
        private const val MIN_VLC_RATE = 1f / 32f
        private const val MAX_VLC_RATE = 32f
        private const val MAX_SEEK_MS = Long.MAX_VALUE / 1_000L

        /** The most threads the source resolutions of one engine can hold, abandoned ones included. */
        internal const val RESOLUTIONS_PER_ENGINE: Int = 16

        /** The most threads the source resolutions of all vlcj engines of the process can hold together. */
        internal const val RESOLUTIONS_PER_PROCESS: Int = 64

        private val PROCESS_SHARE: Semaphore = Semaphore(RESOLUTIONS_PER_PROCESS)

        private val RESOLUTION_FAMILY: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(RESOLUTIONS_PER_PROCESS)

        /** How long a seek's target is held after `setTime` ran, if libvlc reports no time near it. */
        private const val SEEK_HOLD_NANOS = 500_000_000L

        /** A reported time this close to the target (a keyframe may round it) ends the hold. */
        private const val SEEK_SETTLED_TOLERANCE_MS = 1_000L
        private const val TEARDOWN_KEEP_ALIVE_SECONDS = 5L
        private val CLEANER: Cleaner = Cleaner.create()

        /** One serial daemon thread per engine, started on demand and gone when idle. */
        fun newTeardownExecutor(): ExecutorService = ThreadPoolExecutor(
            1,
            1,
            TEARDOWN_KEEP_ALIVE_SECONDS,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
        ) { task: Runnable -> Thread(task, "kmptoolkit-vlcj-teardown").apply { isDaemon = true } }
            .apply { allowCoreThreadTimeOut(true) }
    }
}

/** A native player and the media it has open: what must be freed together. */
internal class NativeSession(private val player: VlcNativePlayer, private val media: ResolvedMedia) {

    /** Stops and releases the native player, then discards the media. Call once, after claiming. */
    fun close() {
        val _ = runCatching { player.stopParsing() }
        val _ = runCatching { player.stop() }
        val _ = runCatching { player.release() }
        media.discard()
    }
}

/**
 * Forwards to [target] while it is alive and does nothing after. What libvlc's event and render
 * callbacks reach, so that no native-side structure keeps the engine reachable.
 */
internal class WeakVlcCallbacks(target: VlcPlayerCallbacks) : VlcPlayerCallbacks {

    private val reference: WeakReference<VlcPlayerCallbacks> = WeakReference(target)

    private inline fun forward(block: VlcPlayerCallbacks.() -> Unit) {
        reference.get()?.block()
    }

    override fun playing() = forward { playing() }
    override fun paused() = forward { paused() }
    override fun stopped() = forward { stopped() }
    override fun finished() = forward { finished() }
    override fun error() = forward { error() }
    override fun buffering(cachePercent: Float) = forward { buffering(cachePercent) }
    override fun lengthChanged(lengthMs: Long) = forward { lengthChanged(lengthMs) }
    override fun timeChanged(timeMs: Long) = forward { timeChanged(timeMs) }
    override fun parsed(status: VlcParseStatus) = forward { parsed(status) }
    override fun durationChanged(durationMs: Long) = forward { durationChanged(durationMs) }
    override fun bufferFormat(width: Int, height: Int) = forward { bufferFormat(width, height) }
    override fun display(pixels: ByteBuffer, width: Int, height: Int) = forward { display(pixels, width, height) }
}

/**
 * VLC's volume scale is `0..200` percent, where `100` is the source's own level and above it is
 * software amplification. `1f` maps to `100`, never beyond: full volume means what it means on
 * Android and iOS, and amplifying would clip.
 */
internal fun volumePercent(volume: Float): Int = (volume.coerceIn(0f, 1f) * 100f).roundToInt()

/**
 * Copies [pixelCount] RV32 pixels into [target] as opaque ARGB. RV32 is one native-endian 32-bit
 * word per pixel holding `0x??RRGGBB` — the top byte is padding, not alpha, so it is forced opaque.
 */
internal fun copyRv32ToArgb(source: ByteBuffer, target: IntArray, pixelCount: Int) {
    val words: IntBuffer = source.duplicate().order(ByteOrder.nativeOrder()).also { it.rewind() }.asIntBuffer()
    words.get(target, 0, pixelCount)
    for (index: Int in 0 until pixelCount) {
        target[index] = target[index] or OPAQUE_ALPHA
    }
}

private const val OPAQUE_ALPHA: Int = -0x1000000 // 0xFF000000
