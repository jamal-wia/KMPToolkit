package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackRefusedException
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.PlaybackRefusedException as VideoRefusedException
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSize
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.net.URL
import java.util.Collections
import java.util.IdentityHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore

/**
 * A [PlaybackEngine] over a [VideoPlaybackEngine]: the audio adapters of the desktop video engines (JavaFX, vlcj)
 * are this class plus a factory and a failure mapping. Not for consumers: the artifact carries no compatibility
 * promise.
 *
 * The returned engine owns [video]: its `dispose()` forwards to [video] exactly once, however often it is called.
 * Everything the contract of [PlaybackEngine] asks of the engine itself (never call the listener after `release()`
 * returns, tolerate the wrong state, any thread) is inherited from [video], whose contract is the same; this
 * adapter adds only the mapping below.
 *
 * - `load` refuses an [AudioSource.Asset] path that is blank once its leading `/` are stripped with an
 *   [IllegalArgumentException] (through `mapFailure`), without reaching the class path or the video engine. Any other
 *   path is resolved on a thread of `Dispatchers.IO`, in a lookup the caller can abandon: cancelling `load` (or the
 *   player's load timeout) ends it promptly even when the class loader ignores interrupts; the abandoned lookup
 *   finishes on its own and its result is dropped. Lookups run on views of `Dispatchers.IO` that
 *   are not its own limit: at most 16 threads per engine and 64 per process for all bridge engines together (the JavaFX
 *   and vlcj audio engines; stuck lookups of disposed engines still count until they return; four engines stuck at
 *   their share exhaust the process bound, after which loads of every such engine queue), so lookups stuck in a class loader that never
 *   returns cannot grow without bound however many engines come and go, and never starve the application's own use of
 *   `Dispatchers.IO`. Past the bound a lookup waits in the queue until a thread frees; its caller ends the load by
 *   cancelling or by the load timeout, and a queued lookup that was cancelled never starts and is dropped from the queue at once, with
 *   everything it captured. A leading `/` is stripped, then `path`, then
 *   `"$dir/$path"` for each of [assetDirectories] in order are tried as classpath resources of [classLoader]; the
 *   first that exists is opened, and when none does the stripped path is passed on so that the video engine reports
 *   the missing file. A failure thrown by the video engine's `load` is rethrown as `mapFailure(it)`; a
 *   [CancellationException] of the video engine is rethrown as it is only when the caller itself was cancelled, and
 *   is otherwise the engine's own and goes through `mapFailure` like any failure. A [CancellationException] from the
 *   asset lookup is rethrown as it is.
 * - `seekTo` caps the target at `Long.MAX_VALUE / 1_000_000`, which the player does already.
 * - `durationMs` and `positionMs` never answer a negative value: one the video engine reports is `0`.
 * - A `load` that fails or is cancelled does not let the source loaded before survive it. Before it reaches the video
 *   engine (a refused blank path, a failed or cancelled asset lookup) it releases the video engine first; when the
 *   video engine's own `load` throws, it releases the video engine if an earlier load succeeded and was not released
 *   since, because the video engine may give up before it drops that source.
 * - `setListener` switches the replaced forwarder off even when the video engine throws from the install, and
 *   switches off the forwarder of the call that threw too, whatever the video engine stored before it threw; the
 *   exception propagates and the engine holds no live forwarder until a later call installs one.
 * - A video-size report is ignored; completion, buffering and failure (through [mapFailure]) are forwarded.
 *
 * @param video the engine to adapt; the returned engine disposes it.
 * @param classLoader resolves asset paths.
 * @param assetDirectories directories tried, in order, in front of an asset path that is not found as given.
 * @param supportedSpeedRange reported as `PlaybackEngine.supportedSpeedRange`.
 * @param mapFailure maps any throwable the video engine produces to the exception the audio engine reports; it
 *   must not throw (when it does, what it threw is reported instead, through the listener and from `load` alike,
 *   so a video type never reaches the audio side).
 * @return the adapting engine.
 * @since 7.0.0
 */
@ToolkitInternalApi
public fun videoBackedPlaybackEngine(
    video: VideoPlaybackEngine,
    classLoader: ClassLoader,
    assetDirectories: List<String>,
    supportedSpeedRange: ClosedFloatingPointRange<Float>,
    mapFailure: (Throwable) -> Throwable,
): PlaybackEngine = videoBackedPlaybackEngine(
    video = video,
    classLoader = classLoader,
    assetDirectories = assetDirectories,
    supportedSpeedRange = supportedSpeedRange,
    onAssetResolved = { _: String, _: URL? -> },
    mapFailure = mapFailure,
)

/**
 * [videoBackedPlaybackEngine] for a video engine that asks the class loader about the asset again: [onAssetResolved]
 * hands it what the bridge's lookup was answered, so the caller can give the video engine a class loader that repeats
 * that answer and never asks [classLoader] a second time, outside the abandonable lookup.
 *
 * @param onAssetResolved called once for every asset load whose lookup ended, on the loading coroutine, before the
 *   video engine's `load`: `name` is the path the video engine is given, `url` is what [classLoader] answered for
 *   exactly that name (`null` when no candidate exists). Never called for a refused, failed or cancelled lookup, nor
 *   for a file or remote source. What it throws fails the load like a failed lookup.
 * @return the adapting engine; every other parameter and behaviour is that of the overload without the hook.
 * @since 7.0.0
 */
@ToolkitInternalApi
public fun videoBackedPlaybackEngine(
    video: VideoPlaybackEngine,
    classLoader: ClassLoader,
    assetDirectories: List<String>,
    supportedSpeedRange: ClosedFloatingPointRange<Float>,
    onAssetResolved: (name: String, url: URL?) -> Unit,
    mapFailure: (Throwable) -> Throwable,
): PlaybackEngine = VideoBackedPlaybackEngine(
    video = video,
    classLoader = classLoader,
    assetDirectories = assetDirectories.toList(),
    supportedSpeedRange = supportedSpeedRange,
    onAssetResolved = onAssetResolved,
    mapFailure = mapFailure,
)

internal class VideoBackedPlaybackEngine(
    private val video: VideoPlaybackEngine,
    private val classLoader: ClassLoader,
    private val assetDirectories: List<String>,
    override val supportedSpeedRange: ClosedFloatingPointRange<Float>,
    private val onAssetResolved: (name: String, url: URL?) -> Unit,
    private val mapFailure: (Throwable) -> Throwable,
) : PlaybackEngine {

    // State flows instead of @Volatile / AtomicBoolean (D-6): compareAndSet makes dispose once-only, and the
    // listener callbacks arrive on foreign threads through a non-suspending API where only reads and writes are needed.
    // Owns the asset lookups so that a caller can abandon one (see resolveOffCallingThread). SupervisorJob: a failed
    // lookup is reported through its own deferred only. Two-level bound (D-24): an engine holds at most
    // LOOKUPS_PER_ENGINE of the LOOKUPS_PER_PROCESS permits that all bridge engines (JavaFX and vlcj audio) share, disposed
    // ones included while their lookups are stuck; a lookup runs on a view of Dispatchers.IO of its own only while it holds
    // both, so it never waits for a thread. Lookups stuck in a loader that never returns, abandoned by their callers,
    // therefore pin at most 16 threads of one engine and 64 of the process however many engines come and go, on a view
    // that is not Dispatchers.IO's own limit, so they never starve the application's use of Dispatchers.IO. Four engines
    // stuck at their share exhaust the process bound; after that loads of every bridge engine queue until the caller
    // cancels or the load timeout ends them (stuck work of a disposed engine counts until it returns). The queue is the
    // permits' waiting list, held by the callers: a caller that is cancelled while it waits leaves the list, and with it
    // everything it captured (the path, this engine), so a cancelled lookup never starts and is not retained.
    private val lookups: CoroutineScope = CoroutineScope(SupervisorJob() + LOOKUP_FAMILY)

    private val engineShare: Semaphore = Semaphore(LOOKUPS_PER_ENGINE)

    private val disposed: MutableStateFlow<Boolean> = MutableStateFlow(false)

    // True from a video load that succeeded until the source is released: a later load that fails inside the video
    // engine then has a source to drop.
    private val holdsSource: MutableStateFlow<Boolean> = MutableStateFlow(false)

    // The forwarder currently installed in the video engine. A detached forwarder drops callbacks that start after
    // the swap; a call already running on another thread is the video engine's to fence (release() inherits that).
    private val forwarder: MutableStateFlow<Forwarder?> = MutableStateFlow(null)

    // The cell is the single truth of "the current listener"; the video engine is made to hold what the cell holds.
    // Each call publishes its forwarder (a fresh object per call, so an equal listener still replaces: D-9), then
    // installs the cell's value in the video engine and repeats while another call changed the cell meanwhile. The
    // last `video.setListener` of any interleaving is therefore followed by a check that it installed the current
    // value, so the engine ends up holding the cell's value however the calls overlap. The replaced forwarder is
    // switched off only after the new one is installed: an event the video engine reports on the old forwarder
    // during the swap still reaches the listener instead of vanishing between the two. When the video engine throws
    // from `setListener`, the replaced forwarder is switched off all the same and the exception propagates: the engine
    // then holds no live forwarder (the cell's one never reached it) until a later call installs one.
    override fun setListener(listener: PlaybackEngineListener?) {
        val published: Forwarder? = listener?.let { target: PlaybackEngineListener -> Forwarder(target, mapFailure) }
        val replaced: Forwarder? = forwarder.getAndUpdate { published }
        var returned = false
        try {
            var wanted: Forwarder? = published
            while (true) {
                video.setListener(wanted)
                val current: Forwarder? = forwarder.value
                if (current === wanted) break
                wanted = current
            }
            returned = true
        } finally {
            // Also when the video engine refused the install: the replaced forwarder has left the cell, so no later call
            // could find it to switch it off, and it may still be the one the video engine holds.
            replaced?.active?.value = false
            // A call that does not return normally leaves no live forwarder of its own behind, whatever the video engine
            // stored before it threw (the install is not required to be atomic). Only this call's own forwarder: one that
            // another call published is that call's to answer for, and it installs it itself.
            if (!returned) published?.active?.value = false
        }
    }

    override suspend fun load(source: AudioSource) {
        val mapped: VideoSource = try {
            when (source) {
                is AudioSource.Asset -> VideoSource.Asset(lookUpAsset(source.path))
                is AudioSource.File -> VideoSource.File(source.path)
                is AudioSource.Remote -> VideoSource.Remote(source.url)
            }
        } catch (cancelled: CancellationException) {
            discardEarlierSource()
            throw cancelled
        } catch (failure: Throwable) {
            discardEarlierSource()
            throw mapFailure(failure)
        }
        try {
            video.load(mapped)
            holdsSource.value = true
        } catch (failure: Throwable) {
            // The video engine may give up (a missing file, a cancel) before it replaces the source it holds.
            if (holdsSource.value) discardEarlierSource()
            // Only the caller's own cancellation (a cancelled load, the load timeout) stays a CancellationException. One
            // the video engine throws while the caller is still active is the engine's own and a failure like any other
            // (PlaybackEngine.load): it goes through the mapper, so no video type survives in its cause chain.
            if (failure is CancellationException && !currentCoroutineContext().isActive) throw failure
            throw mapFailure(failure)
        }
    }

    // A load that fails or is cancelled, before it reaches the video engine (a refused path, a failed or cancelled
    // lookup) or inside the engine's own load, must discard the source loaded before (PlaybackEngine.load: "discarding
    // anything loaded before", "leave nothing playable behind", "Cancelled, it leaves nothing loaded"). What release()
    // itself throws is dropped: the failure of the load is what the caller needs to see.
    private fun discardEarlierSource() {
        holdsSource.value = false
        try {
            video.release()
        } catch (ignored: Throwable) {
            // see above
        }
    }

    // runInterruptible turns every InterruptedException of its block into a CancellationException. Only a real
    // cancellation of the caller stays one; a loader's own InterruptedException becomes the failure it is and goes
    // through the mapper in `load`. Kept out of load's catch: the video engine's own CancellationException passes.
    private suspend fun lookUpAsset(path: String): String {
        // Blank is decided here, for every video engine alike: the engines answer it differently (JavaFX with an
        // IllegalArgumentException, vlcj with a FileNotFoundException), the audio contract says IllegalArgumentException.
        require(path.trimStart('/').isNotBlank()) { "AudioSource.Asset path is blank" }
        val found: ResolvedAsset = resolveOffCallingThread(path)
        // Here, not in the lookup: an abandoned lookup publishes nothing, however late it returns.
        onAssetResolved(found.name, found.url)
        return found.name
    }

    // The lookup runs as a child of the engine's own scope, not of the caller, and the caller only awaits it. A class
    // loader may block without honouring an interrupt (a network or file system call), and a `withContext` block
    // cannot be left before it returns; an awaiting caller can. Cancelling the caller (a cancelled load, the load
    // timeout) therefore ends `load` at once; the lookup is cancelled too (interrupted where the loader allows it) and
    // abandoned otherwise. An abandoned lookup publishes nothing: its result goes to a deferred that nobody reads, it
    // never reaches the video engine, and it frees its pool thread when the loader finally returns.
    private suspend fun resolveOffCallingThread(path: String): ResolvedAsset {
        val lookup: Deferred<ResolvedAsset> = startLookup(path)
        try {
            return lookup.await()
        } catch (interrupted: CancellationException) {
            lookup.cancel()
            currentCoroutineContext().ensureActive()
            // await may wrap the conversion again (stack-trace recovery): look down the cause chain.
            throw findInterrupt(interrupted) ?: interrupted
        }
    }

    // Takes a permit of the engine's share, then one of the process family, waiting (cancellably) for each, and starts the
    // lookup. The permits go back when the lookup's job completes: when the loader returns, or at once if the lookup was
    // cancelled before it ran. Nothing suspends between the second acquire and the handler's registration.
    private suspend fun startLookup(path: String): Deferred<ResolvedAsset> {
        val engine: Semaphore = engineShare
        engine.acquire()
        try {
            PROCESS_SHARE.acquire()
        } catch (failure: Throwable) {
            engine.release()
            throw failure
        }
        val lookup: Deferred<ResolvedAsset> = lookups.async { runInterruptible { resolveAsset(path) } }
        lookup.invokeOnCompletion {
            PROCESS_SHARE.release()
            engine.release()
        }
        return lookup
    }

    // Bounded by identity like Throwable.printStackTrace: a hostile loader may hand over a cyclic cause chain.
    private fun findInterrupt(start: Throwable): Throwable? {
        val seen: MutableSet<Throwable> = Collections.newSetFromMap(IdentityHashMap())
        var current: Throwable? = start
        while (current != null && seen.add(current)) {
            if (current is InterruptedException) return current
            current = current.cause
        }
        return null
    }

    private fun resolveAsset(path: String): ResolvedAsset {
        val stripped: String = path.trimStart('/')
        val candidates: Sequence<String> = sequenceOf(stripped) + assetDirectories.asSequence()
            .map { directory: String -> directory.trim('/') }
            .filter { directory: String -> directory.isNotEmpty() }
            .map { directory: String -> "$directory/$stripped" }
        return candidates.firstNotNullOfOrNull { candidate: String ->
            classLoader.getResource(candidate)?.let { url: URL -> ResolvedAsset(candidate, url) }
        } ?: ResolvedAsset(stripped, null)
    }

    override fun start(): Unit = video.start()

    override fun pause(): Unit = video.pause()

    override fun seekTo(positionMs: Long): Unit = video.seekTo(positionMs.coerceIn(0L, MAX_SEEK_MS))

    override fun setSpeed(speed: Float): Unit = video.setSpeed(speed)

    override fun setVolume(volume: Float): Unit = video.setVolume(volume)

    override fun setLooping(looping: Boolean): Unit = video.setLooping(looping)

    // Never negative (PlaybackEngine: "0 when unknown"): a video engine may answer -1 for "unknown".
    override fun durationMs(): Long = video.durationMs().coerceAtLeast(0L)

    override fun positionMs(): Long = video.positionMs().coerceAtLeast(0L)

    override fun release() {
        holdsSource.value = false
        video.release()
    }

    override fun dispose() {
        if (disposed.compareAndSet(false, true)) video.dispose()
    }

    private class ResolvedAsset(val name: String, val url: URL?)

    private class Forwarder(
        private val target: PlaybackEngineListener,
        private val mapFailure: (Throwable) -> Throwable,
    ) : VideoPlaybackEngineListener {

        val active: MutableStateFlow<Boolean> = MutableStateFlow(true)

        override fun onCompleted() {
            if (active.value) target.onCompleted()
        }

        override fun onFailed(cause: Throwable) {
            if (!active.value) return
            val mapped: Throwable = try {
                mapFailure(cause)
            } catch (fault: Throwable) {
                // Never the raw video cause: the consumer has no video type on its compile classpath. Same as
                // `load`, which surfaces what the mapper threw. A CancellationException is only delivered, never
                // rethrown onto the reporting thread.
                fault
            }
            target.onFailed(mapped)
        }

        override fun onBufferingChanged(isBuffering: Boolean) {
            if (active.value) target.onBufferingChanged(isBuffering)
        }

        override fun onVideoSizeChanged(size: VideoSize?) {
            // An audio source has no picture.
        }

        override fun onStartRefused(refusal: VideoRefusedException) {
            // The video type stays out: the consumer has no video type on its compile classpath.
            if (!active.value) return
            target.onStartRefused(PlaybackRefusedException(refusal.domain, refusal.code, refusal.cause))
        }
    }

    internal companion object {
        private const val MAX_SEEK_MS: Long = Long.MAX_VALUE / 1_000_000L

        /** The most threads the lookups of one engine can hold, abandoned ones included. */
        internal const val LOOKUPS_PER_ENGINE: Int = 16

        /** The most threads the lookups of all bridge engines of the process can hold together, abandoned ones included. */
        internal const val LOOKUPS_PER_PROCESS: Int = 64

        private val PROCESS_SHARE: Semaphore = Semaphore(LOOKUPS_PER_PROCESS)

        private val LOOKUP_FAMILY: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(LOOKUPS_PER_PROCESS)
    }
}
