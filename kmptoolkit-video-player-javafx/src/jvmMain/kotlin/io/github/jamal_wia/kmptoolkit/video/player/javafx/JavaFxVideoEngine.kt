package io.github.jamal_wia.kmptoolkit.video.player.javafx

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoFrame
import io.github.jamal_wia.kmptoolkit.video.player.VideoFrameSource
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.video.player.VideoSize
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [VideoPlaybackEngine] over JavaFX Media, rendering into memory as a [VideoFrameSource].
 *
 * Holds no JavaFX type itself — those live in `JavaFxNativePlayer.kt` and [FxThread] — so the class loads, and
 * [load] reports [JavaFxVideoPlayerException.RuntimeUnavailable], on a classpath without OpenJFX.
 *
 * Each [load] opens a [Session]; [release] (or the next [load]) closes it. Every listener call and
 * frame goes through the session under [lock] and is dropped once the session is closed, so nothing
 * reaches the listener after [release] returns, even an event JavaFX had already queued.
 *
 * Keeps the SPI's no-op `dispose()`: everything this engine holds belongs to one source and is freed
 * by [release], and the JavaFX toolkit is process-wide — not this engine's to shut down.
 *
 * @param runtime starts the JavaFX toolkit; a test seam.
 * @param classLoader resolves [VideoSource.Asset] paths as classpath resources.
 * @param maxFrameRate the most snapshots per second copied into [frames] while playing.
 * @param readyTimeoutMs how long [load] waits for JavaFX to report the source ready or failed.
 * @param backend builds the native players; a lambda, not a value, so it is evaluated by [load] after the toolkit has
 *   started and the class still loads without OpenJFX; a test seam.
 * @param transientRetryBudgetMs how long [load] builds the player again after a failure the backend calls transient (on
 *   Windows the random `ERROR_MEDIA_INVALID` of the H.264 decoder); 0 turns the retry off. Not public API.
 * @param onTransientRetry told each such retry, with the attempt that failed and its error; a test seam.
 */
@OptIn(ToolkitInternalApi::class)
internal class JavaFxVideoEngine(
    private val runtime: JavaFxRuntime = SystemJavaFxRuntime,
    private val classLoader: ClassLoader = defaultClassLoader(),
    private val maxFrameRate: Int = DEFAULT_MAX_FRAME_RATE,
    private val readyTimeoutMs: Long = DEFAULT_READY_TIMEOUT_MS,
    private val backend: () -> NativeBackend = { JavaFxBackend },
    private val transientRetryBudgetMs: Long = DEFAULT_TRANSIENT_RETRY_BUDGET_MS,
    private val onTransientRetry: (attempt: Int, error: Throwable) -> Unit = { _, _ -> },
) : VideoPlaybackEngine, VideoFrameSource {

    init {
        require(maxFrameRate > 0) { "maxFrameRate must be positive, was $maxFrameRate" }
        require(readyTimeoutMs > 0L) { "readyTimeoutMs must be positive, was $readyTimeoutMs" }
        require(transientRetryBudgetMs >= 0L) { "transientRetryBudgetMs must not be negative, was $transientRetryBudgetMs" }
    }

    // A monitor, not a Mutex: it is taken on the JavaFX application thread (every Sink callback) and by
    // the synchronous SPI calls, none of which can suspend (D-21). The session state it guards is written
    // under it; the cells listed below are written without it where noted.
    private val lock = Any()

    // State cells (listener, volume, speed, looping): set through the synchronous SPI from any thread and
    // read on the FX thread and by the getters (D-21).
    // The accessor setters carry @JvmName: their JVM names would clash with the SPI setters of the same name.
    // The listener cell holds a fresh [ListenerSlot] per set call, never the listener itself: a state flow drops a
    // write equal to its value, so an equal-but-distinct listener would otherwise leave the replaced one in place.
    private val listenerCell: MutableStateFlow<ListenerSlot> = MutableStateFlow(ListenerSlot(null))
    @set:JvmName("storeListener")
    private var listener: VideoPlaybackEngineListener?
        get() = listenerCell.value.listener
        set(value) {
            listenerCell.value = ListenerSlot(value)
        }

    /** The current source; guarded by [lock]. */
    private var session: Session? = null

    private val volumeCell: MutableStateFlow<Float> = MutableStateFlow(1f)
    @set:JvmName("storeVolume")
    private var volume: Float
        get() = volumeCell.value
        set(value) {
            volumeCell.value = value
        }
    private val speedCell: MutableStateFlow<Float> = MutableStateFlow(1f)
    @set:JvmName("storeSpeed")
    private var speed: Float
        get() = speedCell.value
        set(value) {
            speedCell.value = value
        }
    private val loopingCell: MutableStateFlow<Boolean> = MutableStateFlow(false)
    @set:JvmName("storeLooping")
    private var looping: Boolean
        get() = loopingCell.value
        set(value) {
            loopingCell.value = value
        }

    private val mutableFrames: MutableStateFlow<VideoFrame?> = MutableStateFlow(null)
    override val frames: StateFlow<VideoFrame?> = mutableFrames.asStateFlow()

    override fun setListener(listener: VideoPlaybackEngineListener?) {
        this.listener = listener
    }

    override suspend fun load(source: VideoSource) {
        // Both may block: resolving touches the disk, and the first start of the toolkit waits up to
        // FxThread's start timeout for the FX thread. The player calls load() from whatever
        // dispatcher prepare() runs on — in a Compose app, the UI thread — so neither runs there.
        val uri: String = withContext(Dispatchers.IO) {
            resolveSourceUri(source, classLoader).also { runtime.ensureStarted() }
        }
        currentCoroutineContext().ensureActive()
        val nativeBackend: NativeBackend = backend()

        // A new source replaces the loaded one, which stops talking to the listener right here.
        currentSession()?.close()
        val session = Session()
        // low-level-sync: native-callback - the FX thread's Sink callbacks take this same lock and cannot suspend (D-21), so the session swap must use the monitor, not a Mutex
        synchronized(lock) { this.session = session }

        try {
            FxPlayback.open(
                uri, session, maxFrameRate, readyTimeoutMs, nativeBackend, onCreated = session::attach,
                transientRetryBudgetMs = transientRetryBudgetMs, onRetry = onTransientRetry,
            )
        } catch (e: Throwable) {
            val releasedMeanwhile: Boolean = session.releasedWhileLoading
            session.close()
            // release() disposing the half-built player cancels the wait inside open(); report that
            // as what it is — unless the caller's own coroutine was cancelled, which wins.
            if (releasedMeanwhile && e is CancellationException && currentCoroutineContext().isActive) {
                throw VideoPlayerReleasedException()
            }
            throw e
        }
        // low-level-sync: native-callback - short non-suspending section on the lock the FX thread's Sink callbacks also take (D-21); it cannot become a Mutex
        val playback: FxPlayback = synchronized(lock) {
            session.loading = false
            if (!session.active) null else session.playback
        } ?: throw VideoPlayerReleasedException()
        // Settings may have changed while the player was being built; apply the latest.
        playback.setVolume(volume)
        playback.setSpeed(speed)
        playback.setLooping(looping)
    }

    override fun start() {
        activePlayback()?.start()
    }

    override fun pause() {
        activePlayback()?.pause()
    }

    override fun seekTo(positionMs: Long) {
        // low-level-sync: non-suspending-spi - seekTo is a non-suspending SPI method; the session lock guards the in-flight seek count
        val playback: FxPlayback? = synchronized(lock) {
            val current: Session = session ?: return
            // Reported at once, and held until the seek reaches the FX thread (see onTimes).
            current.positionMs = positionMs
            current.playback?.also { current.seeksInFlight++ }
        }
        playback?.seekTo(positionMs)
        // An end being reported right now was decided without this seek: it finishes first, so the player above
        // takes it as made before the seek. See Session.endGate.
        // low-level-sync: non-suspending-spi - seekTo is a non-suspending SPI method; a barrier on the session lock
        synchronized(lock) {}
    }

    override fun setSpeed(speed: Float) {
        // The player clamps into a finite range; this is the boundary guard for any other caller.
        // Checked before the value is stored, so a re-apply after the load never resurrects it.
        if (!speed.isFinite() || speed <= 0f) return
        this.speed = speed
        activePlayback()?.setSpeed(speed)
    }

    override fun setVolume(volume: Float) {
        // Out-of-range values stay (JavaFX clamps volume itself); NaN is not a volume.
        if (volume.isNaN()) return
        this.volume = volume
        activePlayback()?.setVolume(volume)
    }

    override fun setLooping(looping: Boolean) {
        this.looping = looping
        activePlayback()?.setLooping(looping)
    }

    override fun durationMs(): Long = currentSession()?.durationMs ?: 0L

    override fun positionMs(): Long = currentSession()?.positionMs ?: 0L

    override fun bufferedPositionMs(): Long = currentSession()?.bufferedMs ?: 0L

    override fun release() {
        // low-level-sync: non-suspending-spi - release is a non-suspending SPI method; the session lock makes close() final: no listener event is delivered once it returns
        synchronized(lock) { session }?.close()
    }

    /** The loaded player's settings and status as JavaFX holds them, or `null`; a test seam. */
    internal suspend fun inspectPlayback(): FxPlayback.Inspection? = activePlayback()?.inspect()

    // low-level-sync: non-suspending-spi - called from non-suspending SPI getters; a short read under the session lock
    private fun currentSession(): Session? = synchronized(lock) { session }

    private fun activePlayback(): FxPlayback? = currentSession()?.playback

    /** One set call's listener; deliberately without `equals`, so every write to the cell is a new value. */
    private class ListenerSlot(val listener: VideoPlaybackEngineListener?)

    /** One source's lifetime, and the gate every event from it passes through. */
    private inner class Session : FxPlayback.Sink {

        /** Guarded by [lock]. */
        var active: Boolean = true

        /** Whether [load] is still building this session's player. Guarded by [lock]. */
        var loading: Boolean = true

        /** Set when [close] ran while [loading]. A state cell: [load] reads it without [lock]. */
        private val releasedWhileLoadingCell: MutableStateFlow<Boolean> = MutableStateFlow(false)
        var releasedWhileLoading: Boolean
            get() = releasedWhileLoadingCell.value
            set(value) {
                releasedWhileLoadingCell.value = value
            }

        // State cells: read without [lock] by [activePlayback] and the getters ([load] reads playback under
        // it; its unlocked read is releasedWhileLoading). Written by [attach] and by the FX thread's reading
        // callback; positionMs is also written by seekTo on the caller's thread.
        private val playbackCell: MutableStateFlow<FxPlayback?> = MutableStateFlow(null)
        var playback: FxPlayback?
            get() = playbackCell.value
            set(value) {
                playbackCell.value = value
            }
        private val durationMsCell: MutableStateFlow<Long> = MutableStateFlow(0L)
        var durationMs: Long
            get() = durationMsCell.value
            set(value) {
                durationMsCell.value = value
            }
        private val positionMsCell: MutableStateFlow<Long> = MutableStateFlow(0L)
        var positionMs: Long
            get() = positionMsCell.value
            set(value) {
                positionMsCell.value = value
            }
        private val bufferedMsCell: MutableStateFlow<Long> = MutableStateFlow(0L)
        var bufferedMs: Long
            get() = bufferedMsCell.value
            set(value) {
                bufferedMsCell.value = value
            }

        /**
         * Seeks posted to the FX thread that have not run there yet; guarded by [lock]. JavaFX
         * polls the native playhead every 100 ms and queues each reading with `Platform.runLater`,
         * so a reading taken before a seek can run on the FX thread after [seekTo] returned — and
         * would put the old playhead back over the target it published, which a `seekForward()`
         * right after would then step from.
         */
        var seeksInFlight: Int = 0

        /** Called on the FX thread once the player exists; disposes it if already closed. */
        fun attach(playback: FxPlayback) {
            // low-level-sync: native-callback - called on the FX thread; the session lock makes close() final: no listener event is delivered once it returns
            val open: Boolean = synchronized(lock) {
                if (active) this.playback = playback
                active
            }
            if (!open) playback.dispose()
        }

        /** Closes this session if still open: no event from it is delivered after this returns. */
        fun close() {
            // low-level-sync: non-suspending-spi - close() runs on SPI threads (release, load) and races FX-thread callbacks; the session lock makes close() final: no listener event is delivered once it returns
            val toDispose: FxPlayback? = synchronized(lock) {
                if (!active) return
                active = false
                if (loading) releasedWhileLoading = true
                if (session === this) {
                    session = null
                    mutableFrames.value = null
                }
                playback
            }
            toDispose?.dispose()
        }

        private inline fun deliver(block: (VideoPlaybackEngineListener) -> Unit) {
            // low-level-sync: native-callback - FX-thread callback delivery under the session lock, so close() is final
            synchronized(lock) {
                if (active) listener?.let(block)
            }
        }

        override fun onTimes(durationMs: Long, positionMs: Long, bufferedMs: Long) {
            this.durationMs = durationMs
            this.bufferedMs = bufferedMs
            // low-level-sync: native-callback - FX-thread callback; published under the session lock like every other event
            synchronized(lock) {
                // Read before a seek still queued behind it: the target stands until that seek runs.
                if (seeksInFlight == 0) this.positionMs = positionMs
            }
        }

        override fun onSeekApplied() {
            // low-level-sync: native-callback - FX-thread callback; the in-flight seek count is guarded by the session lock
            synchronized(lock) { seeksInFlight-- }
        }

        override fun onVideoSize(size: VideoSize?) = deliver { it.onVideoSizeChanged(size) }

        override fun onBuffering(isBuffering: Boolean) = deliver { it.onBufferingChanged(isBuffering) }

        override fun onCompleted() = deliver { it.onCompleted() }

        override fun endGate(block: () -> Unit) {
            // low-level-sync: native-callback - FX-thread callback; the end is decided and reported under the session lock
            synchronized(lock) { block() }
        }

        override fun onFailed(cause: Throwable) = deliver { it.onFailed(cause) }

        override fun onFrame(frame: VideoFrame) {
            // low-level-sync: native-callback - FX-thread frame callback; delivered under the session lock, so close() is final
            synchronized(lock) {
                if (active) mutableFrames.value = frame
            }
        }
    }

    internal companion object {

        /** Enough for smooth motion; every snapshot costs a render and a full-frame copy. */
        const val DEFAULT_MAX_FRAME_RATE: Int = 30

        /** Generous for a slow network; only a source JavaFX silently cannot open ever hits it. */
        const val DEFAULT_READY_TIMEOUT_MS: Long = 30_000L

        /**
         * How long a load that fails with the transient decoder error of OpenJFX on Windows (see [NativeBackend.isTransientLoadFailure])
         * is built again: measured bursts of that error at test-like pacing last under 3 s. A source that really cannot be
         * decoded reports its error this much later on Windows, and at once elsewhere.
         */
        const val DEFAULT_TRANSIENT_RETRY_BUDGET_MS: Long = 3_000L

        private fun defaultClassLoader(): ClassLoader =
            Thread.currentThread().contextClassLoader ?: JavaFxVideoEngine::class.java.classLoader
    }
}
