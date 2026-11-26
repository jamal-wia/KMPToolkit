package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerReleasedException
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.testing.FakeVideoPlaybackEngine
import java.io.File
import java.lang.ref.WeakReference
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Breaker review round 1 of group grp-e (ticket 7.0.0): attacks on `VideoBackedPlaybackEngine` derived from PLAN
 * § 3.2.2 (the `PlaybackEngine` contract), § 3.6 (mapping table, asset resolution, mapFailure), § 6.3 and § 6.6.
 *
 * Every wait on another thread has a hard real-time bound ([HANG_BOUND_MS]); a hang is the failure.
 */
class VideoBackedPlaybackEngineBreakerR1Test {

    private val dirs: MutableList<File> = mutableListOf()

    @AfterTest
    fun cleanUp() {
        dirs.forEach { dir: File -> dir.deleteRecursively() }
    }

    private fun newDir(): File = privateDir().also { dir: File -> dirs += dir }

    // ---------------------------------------------------------------------------------------------------------------
    // G4: load() returns promptly after cancellation, whatever it is waiting on.
    // ---------------------------------------------------------------------------------------------------------------

    /**
     * PLAN 3.2.2: "load() honours cancellation and returns promptly after cancellation". The asset lookup is the
     * bridge's own work; a class loader whose lookup blocks (a remote or network-mounted class path) must not keep a
     * cancelled load from returning, or the player's next prepare waits behind it. The lookup here waits in an
     * interruptible wait that is released only after the assertion, so the load can return only by abandoning it.
     * Red on `withContext(Dispatchers.IO) { resolveAsset(...) }`, which resumes only after its block finished.
     */
    @Test
    fun `a load cancelled while the class loader lookup blocks returns without waiting for the lookup`() = runBlocking {
        val video = ScriptedVideoEngine()
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val blocking = object : ClassLoader(null) {
            override fun getResource(name: String): URL? {
                entered.countDown()
                unblock.await()
                return null
            }
        }
        val engine: PlaybackEngine = bridgeOver(video, blocking)
        try {
            val job = launch(Dispatchers.Default) { engine.load(AudioSource.Asset("slow.mp3")) }
            assertTrue(entered.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "the lookup never started")
            job.cancel()
            val returned: Boolean? = withTimeoutOrNull(HANG_BOUND_MS) {
                job.join()
                true
            }
            assertEquals(
                true,
                returned,
                "a cancelled load did not return within ${HANG_BOUND_MS} ms while the class loader lookup was blocked",
            )
            assertTrue(video.loaded.isEmpty(), "a cancelled load reached the video engine: ${video.loaded}")
        } finally {
            unblock.countDown()
        }
    }

    /** A class loader whose lookup throws: the failure is a load failure and goes through the mapper. */
    @Test
    fun `a class loader that throws during the lookup fails the load through the mapper`() = runBlocking {
        val video = ScriptedVideoEngine()
        val boom = IllegalArgumentException("malformed name")
        val hostile = object : ClassLoader(null) {
            override fun getResource(name: String): URL? = throw boom
        }
        val engine: PlaybackEngine = bridgeOver(video, hostile, listOf("sounds"))

        val thrown: Throwable? = runCatching { engine.load(AudioSource.Asset("x.mp3")) }.exceptionOrNull()

        assertIs<Mapped>(thrown, "the lookup failure was not mapped: $thrown")
        // Not assertSame: the coroutines debug mode of a test JVM may hand over a stack-trace-recovered copy of an
        // exception that crossed the IO hop; the type and the message are what a mapper decides on.
        assertIs<IllegalArgumentException>(thrown.original)
        assertEquals(boom.message, thrown.original.message)
        assertTrue(video.loaded.isEmpty())
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Exception mapping: no video type reaches the audio side.
    // ---------------------------------------------------------------------------------------------------------------

    /**
     * PLAN 6.6 "exception mapping (no video type leaks)" and 6.3 ("no video type escapes"). When the mapper itself
     * throws, `load` surfaces the mapper's throwable (not a video type), but the listener path hands the raw video
     * cause to the audio player, which publishes it as `PlayerState.Error`: the same mapper fault gives two different
     * outcomes and one of them leaks a `…video.` type.
     */
    @Test
    fun `a throwing mapper never lets a video type reach the audio listener`() = runBlocking {
        val video = ScriptedVideoEngine()
        val videoCause = VideoPlayerReleasedException()
        val mapperFault = IllegalStateException("mapper fault")
        val engine: PlaybackEngine = bridgeOver(video, mapFailure = { throw mapperFault })
        val listener = RecordingListener()
        engine.setListener(listener)

        video.onLoad = { throw videoCause }
        val fromLoad: Throwable? = runCatching { engine.load(AudioSource.File("/x.mp3")) }.exceptionOrNull()
        video.current!!.onFailed(videoCause)
        val fromListener: Throwable = listener.failures.single()

        assertFalse(
            fromLoad!!::class.qualifiedName!!.startsWith(VIDEO_PACKAGE),
            "load leaked a video type: $fromLoad",
        )
        assertFalse(
            fromListener::class.qualifiedName!!.startsWith(VIDEO_PACKAGE),
            "the listener path leaked a video type when the mapper threw: $fromListener (load gave $fromLoad)",
        )
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Listener calls: inside release, foreign threads holding the engine lock, re-entrancy, swaps.
    // ---------------------------------------------------------------------------------------------------------------

    /**
     * D-5 / PLAN 3.2.2: "A call already running on another thread has returned before release() returns." The bridge
     * owns no lock, so it can only inherit this from the video engine; it keeps the inheritance only if it forwards on
     * the reporting thread, inside the video engine's own listener call. Here the video engine gives the guarantee (it
     * reports under its lock and `release()` takes that lock); the test proves the bridge's `release()` still waits
     * for a mapped failure that is being delivered. Red if the forwarder hands the call to another thread or queue.
     */
    @Test
    fun `release waits for a listener call already running on another thread when the video engine does`() {
        val video = LockingVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        val order: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        val inListener = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        engine.setListener(object : PlaybackEngineListener {
            override fun onCompleted() = Unit
            override fun onBufferingChanged(isBuffering: Boolean) = Unit
            override fun onFailed(cause: Throwable) {
                inListener.countDown()
                proceed.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)
                order += "listener returned"
            }
        })
        val reporter = Thread { video.reportFailure(IllegalStateException("late")) }.also { it.start() }
        assertTrue(inListener.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "the failure never reached the listener")

        val releaser = Thread {
            engine.release()
            order += "release returned"
        }.also { it.start() }
        awaitQueuedOrDone(video.lock, releaser)
        proceed.countDown()
        reporter.join(HANG_BOUND_MS)
        releaser.join(HANG_BOUND_MS)

        assertFalse(reporter.isAlive || releaser.isAlive, "hang: reporter=${reporter.state} releaser=${releaser.state}")
        assertEquals(listOf("listener returned", "release returned"), order.toList())
    }

    /**
     * Re-entrancy: a listener that calls back into the engine (detach, release, settings, dispose) from inside a
     * forwarded call, on the thread that holds the video engine's lock, must not deadlock.
     */
    @Test
    fun `a listener that calls back into the engine from inside a forwarded call does not deadlock`() {
        val video = LockingVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        val heard: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        engine.setListener(object : PlaybackEngineListener {
            override fun onCompleted() {
                heard += "completed"
                engine.setVolume(0.5f)
                engine.seekTo(Long.MAX_VALUE)
                engine.setListener(null)
                engine.release()
                engine.dispose()
            }
            override fun onFailed(cause: Throwable) = Unit
            override fun onBufferingChanged(isBuffering: Boolean) = Unit
        })
        val reporter = Thread { video.reportCompleted() }.also { it.start() }
        reporter.join(HANG_BOUND_MS)

        assertFalse(reporter.isAlive, "deadlock: reporter is ${reporter.state}")
        assertEquals(listOf("completed"), heard.toList())
        assertEquals(1, video.releaseCount.get())
        assertEquals(1, video.disposeCount.get())
        assertNull(video.installed)
    }

    /**
     * A foreign thread keeps reporting through whatever forwarder the video engine currently holds while the test
     * swaps listeners (seeded order, null included). No report may be delivered twice or to two listeners, nothing
     * may throw, and after the storm only the last listener hears.
     */
    @Test
    fun `listener swaps racing reports from a foreign thread never duplicate or misroute a report`() {
        val seed = 0x5EED_E1L
        val random = Random(seed)
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video, mapFailure = { cause: Throwable -> cause })
        val listeners: List<IdListener> = List(4) { IdListener() }
        val stop = CountDownLatch(1)
        val reporterError = AtomicReference<Throwable?>(null)
        val sent = AtomicInteger()
        val reporter = Thread {
            try {
                while (stop.count > 0L) {
                    val id: Int = sent.incrementAndGet()
                    video.current?.onFailed(Tagged(id))
                }
            } catch (failure: Throwable) {
                reporterError.set(failure)
            }
        }.also { it.start() }
        try {
            repeat(SWAPS) {
                val pick: Int = random.nextInt(listeners.size + 1)
                engine.setListener(if (pick == listeners.size) null else listeners[pick])
            }
        } finally {
            stop.countDown()
        }
        reporter.join(HANG_BOUND_MS)
        assertFalse(reporter.isAlive, "seed=$seed reporter hang: ${reporter.state}")
        assertNull(reporterError.get(), "seed=$seed reporter threw: ${reporterError.get()}")

        val all: List<Int> = listeners.flatMap { it.ids }
        assertEquals(all.size, all.toSet().size, "seed=$seed a report was delivered twice")

        val last = IdListener()
        engine.setListener(last)
        listeners.forEach { it.ids.clear() }
        video.current!!.onFailed(Tagged(-1))
        assertEquals(listOf(-1), last.ids.toList(), "seed=$seed")
        assertTrue(listeners.all { it.ids.isEmpty() }, "seed=$seed a replaced listener still hears")
    }

    /**
     * Leak: after `setListener(null)` the bridge keeps no strong reference to the audio listener (the player that
     * implements it would otherwise stay reachable from an engine kept for reuse). Control: the listener heard a report
     * while attached.
     */
    @Test
    fun `a detached listener is not retained by the bridge`() {
        val video = FakeVideoPlaybackEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        val ref: WeakReference<RecordingListener> = attachReportAndDetach(engine, video)

        val step = CountDownLatch(1)
        repeat(GC_ATTEMPTS) {
            if (ref.get() == null) return
            System.gc()
            step.await(GC_STEP_MS, TimeUnit.MILLISECONDS)
        }
        assertNull(ref.get(), "the bridge still holds the detached listener")
    }

    private fun attachReportAndDetach(engine: PlaybackEngine, video: FakeVideoPlaybackEngine): WeakReference<RecordingListener> {
        val listener = RecordingListener()
        engine.setListener(listener)
        video.reportBuffering(true)
        assertEquals(listOf("buffering=true"), listener.events.toList(), "control: the listener was attached")
        engine.setListener(null)
        assertFalse(video.hasListener)
        return WeakReference(listener)
    }

    // ---------------------------------------------------------------------------------------------------------------
    // dispose: exactly once under contention, repeatedly.
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    fun `dispose racing from many threads is forwarded exactly once in every round`() {
        repeat(DISPOSE_ROUNDS) { round: Int ->
            val video = ScriptedVideoEngine()
            val engine: PlaybackEngine = bridgeOver(video)
            val barrier = CyclicBarrier(DISPOSE_THREADS)
            val threads: List<Thread> = List(DISPOSE_THREADS) { index: Int ->
                Thread {
                    barrier.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)
                    if (index % 2 == 0) engine.release()
                    engine.dispose()
                }.also { it.start() }
            }
            threads.forEach { it.join(HANG_BOUND_MS) }
            assertTrue(threads.none { it.isAlive }, "round=$round hang")
            assertEquals(1, video.disposeCount.get(), "round=$round")
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Seek cap boundaries.
    // ---------------------------------------------------------------------------------------------------------------

    @Test
    fun `seek targets at and around the cap and the Long extremes are clamped exactly`() {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        val cap: Long = Long.MAX_VALUE / 1_000_000L

        listOf(Long.MIN_VALUE, -1L, 0L, cap - 1, cap, cap + 1, Long.MAX_VALUE).forEach { engine.seekTo(it) }

        assertEquals(listOf(0L, 0L, 0L, cap - 1, cap, cap, cap), video.seekTargets)
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Asset resolution: URL-special characters, prefix normalisation, jar and directory.
    // ---------------------------------------------------------------------------------------------------------------

    /**
     * Names with characters that are special in a URL (`%`, `+`, `#`, `;`, `&`, `=`, `@`, `[`) must be found under
     * a prefix in a directory and in a jar, and the chosen candidate must be one the video engine's own lookup (the same
     * `getResource`) opens.
     */
    @Test
    fun `names with URL special characters are found under a prefix in a directory and in a jar`() {
        val names: List<String> = listOf("100%.mp3", "a+b.mp3", "a#b.mp3", "semi;colon.mp3", "a&b=c.mp3", "at@[1].mp3")
        val root: File = newDir()
        names.forEach { root.writeResource("sounds/$it") }
        val jar = File(newDir(), "assets.jar")
        buildJar(jar, names.map { "sounds/$it" } + "sounds/q?.mp3")

        for ((label, loader) in listOf("dir" to isolatedLoader(root), "jar" to jarLoader(jar))) {
            val expectNames: List<String> = if (label == "jar") names + "q?.mp3" else names
            for (name in expectNames) {
                val opened: String = openedPath(loader, "/$name", listOf("missing/", "//sounds//"))
                assertEquals("sounds/$name", opened, "$label: $name")
                assertTrue(loader.getResource(opened) != null, "$label: the video engine could not open $opened")
            }
        }
    }

    /** A leading run of slashes and a prefix written with slashes on both ends still meet in exactly one `/`. */
    @Test
    fun `slashes on the path and on the prefix never produce a double slash candidate`() {
        val seen: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        val recording = object : ClassLoader(null) {
            override fun getResource(name: String): URL? {
                seen += name
                return null
            }
        }

        val opened: String = openedPath(recording, "///deep/tone.mp3", listOf("/a/", "b//", "/", ""))

        assertEquals("deep/tone.mp3", opened)
        assertEquals(listOf("deep/tone.mp3", "a/deep/tone.mp3", "b/deep/tone.mp3"), seen.toList())
    }

    private fun openedPath(loader: ClassLoader, path: String, directories: List<String>): String = runBlocking {
        val video = FakeVideoPlaybackEngine()
        bridgeOver(video, loader, directories).load(AudioSource.Asset(path))
        (video.loadedSources.single() as VideoSource.Asset).path
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Helpers.
    // ---------------------------------------------------------------------------------------------------------------

    /** Waits (bounded) until [thread] is queued on [lock] or has finished. */
    private fun awaitQueuedOrDone(lock: ReentrantLock, thread: Thread) {
        val step = CountDownLatch(1)
        repeat((HANG_BOUND_MS / QUEUE_STEP_MS).toInt()) {
            if (!thread.isAlive || lock.hasQueuedThread(thread)) return
            step.await(QUEUE_STEP_MS, TimeUnit.MILLISECONDS)
        }
    }

    private class Tagged(val id: Int) : Exception("tag $id")

    private class IdListener : PlaybackEngineListener {
        val ids: MutableList<Int> = java.util.Collections.synchronizedList(mutableListOf())
        override fun onCompleted() = Unit
        override fun onBufferingChanged(isBuffering: Boolean) = Unit
        override fun onFailed(cause: Throwable) {
            ids += (cause as Tagged).id
        }
    }

    /**
     * A video engine that keeps the strongest form of the contract: it reports while holding its own reentrant lock,
     * and every method, `release()` included, takes that lock, so `release()` returns only after a running listener
     * call returned (D-5).
     */
    private class LockingVideoEngine : VideoPlaybackEngine {
        val lock: ReentrantLock = ReentrantLock()
        val releaseCount: AtomicInteger = AtomicInteger()
        val disposeCount: AtomicInteger = AtomicInteger()

        // A fresh holder per write: an equal (equals()) listener must replace the old one, as the volatile field did.
        private class InstalledSlot(val listener: VideoPlaybackEngineListener?)
        private val installedCell: MutableStateFlow<InstalledSlot> = MutableStateFlow(InstalledSlot(null))
        var installed: VideoPlaybackEngineListener?
            get() = installedCell.value.listener
            set(value) { installedCell.value = InstalledSlot(value) }

        fun reportFailure(cause: Throwable): Unit = lock.withLock { installed?.onFailed(cause) }

        fun reportCompleted(): Unit = lock.withLock { installed?.onCompleted() }

        override fun setListener(listener: VideoPlaybackEngineListener?): Unit = lock.withLock { installed = listener }
        override suspend fun load(source: VideoSource) = Unit
        override fun start(): Unit = lock.withLock { }
        override fun pause(): Unit = lock.withLock { }
        override fun seekTo(positionMs: Long): Unit = lock.withLock { }
        override fun setSpeed(speed: Float): Unit = lock.withLock { }
        override fun setVolume(volume: Float): Unit = lock.withLock { }
        override fun setLooping(looping: Boolean): Unit = lock.withLock { }
        override fun durationMs(): Long = 0L
        override fun positionMs(): Long = 0L
        override fun bufferedPositionMs(): Long = 0L
        override fun release(): Unit = lock.withLock { releaseCount.incrementAndGet() }
        override fun dispose(): Unit = lock.withLock { disposeCount.incrementAndGet() }
    }

    private companion object {
        const val VIDEO_PACKAGE: String = "io.github.jamal_wia.kmptoolkit.video."
        const val SWAPS: Int = 20_000
        const val DISPOSE_ROUNDS: Int = 200
        const val DISPOSE_THREADS: Int = 8
        const val GC_ATTEMPTS: Int = 50
        const val GC_STEP_MS: Long = 20L
        const val QUEUE_STEP_MS: Long = 5L
    }
}
