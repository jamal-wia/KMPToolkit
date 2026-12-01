package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import java.io.FileNotFoundException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Exception mapping, cancellation, dispose and listener-detach rules of the bridge (PLAN 3.6, 6.3, 6.6). */
class VideoBackedFailureAndLifecycleTest {

    @Test
    fun `a throwing load is rethrown through the mapper`() = runBlocking {
        val video = ScriptedVideoEngine()
        val raw = FileNotFoundException("nope")
        video.onLoad = { throw raw }
        val engine: PlaybackEngine = bridgeOver(video)

        for (source in ALL_SOURCES) {
            val thrown = assertFailsWith<Mapped> { engine.load(source) }
            assertSame(raw, thrown.original)
        }
    }

    @Test
    fun `a missing asset reaches the mapper as the video engine's own failure`() = runBlocking {
        val video = ScriptedVideoEngine()
        video.onLoad = { throw FileNotFoundException("No classpath resource: ${(it as io.github.jamal_wia.kmptoolkit.video.player.VideoSource.Asset).path}") }
        val engine: PlaybackEngine = bridgeOver(video, ClassLoader.getPlatformClassLoader())

        val thrown = assertFailsWith<Mapped> { engine.load(AudioSource.Asset("/gone.mp3")) }

        assertIs<FileNotFoundException>(thrown.original)
        assertEquals("No classpath resource: gone.mp3", thrown.original.message)
    }

    @Test
    fun `a cancellation exception of the video engine while the caller is active is a failure through the mapper`() = runBlocking {
        val video = ScriptedVideoEngine()
        val own = CancellationException("engine says cancelled")
        video.onLoad = { throw own }
        var mapperCalls = 0
        val engine: PlaybackEngine = bridgeOver(video, mapFailure = { cause: Throwable ->
            mapperCalls++
            Mapped(cause)
        })

        // PlaybackEngine.load: a CancellationException while the caller is still active is a failure like any other.
        val thrown = assertFailsWith<Mapped> { engine.load(AudioSource.File("a")) }

        assertSame(own, thrown.original)
        assertEquals(1, mapperCalls)
    }

    @Test
    fun `cancelling a pending load returns promptly and does not map the cancellation`() = runBlocking {
        val video = ScriptedVideoEngine()
        val entered = CompletableDeferred<Unit>()
        val unwound = CompletableDeferred<Unit>()
        video.onLoad = {
            entered.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                unwound.complete(Unit)
            }
        }
        val mapperCalls = AtomicInteger()
        val engine: PlaybackEngine = bridgeOver(video, mapFailure = { cause: Throwable ->
            mapperCalls.incrementAndGet()
            Mapped(cause)
        })

        withTimeout(HANG_BOUND_MS) {
            val job = launch(Dispatchers.Default) { engine.load(AudioSource.Remote("https://example.test/x")) }
            entered.await()
            job.cancelAndJoin()
            unwound.await()
        }

        assertEquals(0, mapperCalls.get())
    }

    @Test
    fun `cancelling while the asset is being resolved never opens the video source`() = runBlocking {
        val video = ScriptedVideoEngine()
        val inResolve = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blocking = object : ClassLoader(null) {
            override fun getResource(name: String): java.net.URL? {
                inResolve.countDown()
                release.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)
                return null
            }
        }
        val engine: PlaybackEngine = bridgeOver(video, blocking)

        withTimeout(HANG_BOUND_MS) {
            val job = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Asset("x.mp3")) } }
            inResolve.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)
            job.cancel()
            release.countDown()
            job.join()
        }

        assertTrue(video.loaded.isEmpty(), "a load cancelled during resolution reached the video engine: ${video.loaded}")
    }

    @Test
    fun `dispose is forwarded exactly once however often it is called`() {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)

        engine.dispose()
        engine.dispose()
        engine.release()
        engine.dispose()

        assertEquals(1, video.disposeCount.get())
    }

    @Test
    fun `dispose from many threads at once is forwarded once`() {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        val start = CountDownLatch(1)
        val threads: List<Thread> = List(8) {
            Thread {
                start.await()
                engine.dispose()
            }.also { it.start() }
        }

        start.countDown()
        threads.forEach { it.join(HANG_BOUND_MS) }

        assertTrue(threads.none { it.isAlive })
        assertEquals(1, video.disposeCount.get())
    }

    @Test
    fun `dispose after release is safe and the order is release then dispose`() {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)

        engine.release()
        engine.release()
        engine.dispose()

        assertEquals(listOf("release", "release", "dispose"), video.calls.toList())
    }

    @Test
    fun `a throwing dispose reaches the caller and is not repeated`() {
        val video = object : io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine by ScriptedVideoEngine() {
            var disposes = 0
            override fun dispose() {
                disposes++
                throw IllegalStateException("dispose failed")
            }
        }
        val engine: PlaybackEngine = bridgeOver(video)

        assertFailsWith<IllegalStateException> { engine.dispose() }
        engine.dispose()

        assertEquals(1, video.disposes)
    }

    @Test
    fun `a stale callback of a detached listener is dropped`() {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        val listener = RecordingListener()
        engine.setListener(listener)
        val queued = video.lastInstalled!!

        engine.setListener(null)
        queued.onCompleted()
        queued.onFailed(RuntimeException("late"))
        queued.onBufferingChanged(true)

        assertTrue(listener.events.isEmpty(), "heard after detach: ${listener.events}")
    }

    @Test
    fun `a stale callback of a replaced listener is dropped`() {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        val first = RecordingListener()
        val second = RecordingListener()
        engine.setListener(first)
        val queuedForFirst = video.lastInstalled!!
        engine.setListener(second)

        queuedForFirst.onCompleted()

        assertTrue(first.events.isEmpty())
        assertTrue(second.events.isEmpty())
    }

    @Test
    fun `a report from a foreign thread while the video engine holds its lock reaches the listener`() {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        val listener = RecordingListener()
        engine.setListener(listener)
        val installed = video.lastInstalled!!
        val inRelease = CountDownLatch(1)
        val reported = CountDownLatch(1)
        val lock = Any()
        video.onRelease = {
            synchronized(lock) {
                inRelease.countDown()
                reported.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)
            }
        }
        val releasing = Thread { engine.release() }.also { it.start() }
        inRelease.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)

        // The reporter does not need the engine's lock: the adapter adds none of its own.
        val reporter = Thread {
            installed.onBufferingChanged(true)
            reported.countDown()
        }.also { it.start() }
        reporter.join(HANG_BOUND_MS)
        releasing.join(HANG_BOUND_MS)

        assertFalse(reporter.isAlive)
        assertFalse(releasing.isAlive)
        assertEquals(listOf("buffering=true"), listener.events.toList())
    }

    @Test
    fun `a report from inside release is delivered and does not deadlock`() {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        val listener = RecordingListener()
        engine.setListener(listener)
        video.onRelease = { video.current?.onBufferingChanged(false) }

        engine.release()

        assertEquals(listOf("buffering=false"), listener.events.toList())
    }

    @Test
    fun `a listener installed again after a detach hears again`() {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        val listener = RecordingListener()
        engine.setListener(listener)
        engine.setListener(null)
        engine.setListener(listener)

        video.current!!.onCompleted()

        assertEquals(listOf("completed"), listener.events.toList())
    }

    @Test
    fun `a failure with an unmapped video cause is mapped on every report not only the first`() {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        val listener = RecordingListener()
        engine.setListener(listener)

        video.current!!.onFailed(RuntimeException("one"))
        video.current!!.onFailed(RuntimeException("two"))

        assertEquals(2, listener.failures.size)
        assertTrue(listener.failures.all { it is Mapped })
    }
}
