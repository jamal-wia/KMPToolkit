package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Adversarial round 1, unit B, character catalogue (breaker `b-r1`). Derived from `VideoBackedPlaybackEngine` KDoc
 * (asset resolution order, `File` and `Remote` passed on, mapper called once per failure, dispose exactly once) and
 * the `PlaybackEngine.setListener` contract ("replacing any previous one").
 */
class BridgeEdgesAdvB1Test {

    private val dirs: MutableList<File> = mutableListOf()

    @AfterTest
    fun cleanUp() {
        dirs.forEach { dir: File -> dir.deleteRecursively() }
    }

    private fun newDir(): File = privateDir().also { dirs += it }

    /** Two listeners that are `equals()`-equal and distinct instances (D-9 listener-cell rule). */
    private data class EqualListener(val tag: String, val log: MutableList<String>) : PlaybackEngineListener {
        override fun onCompleted() {
            log += "completed:${System.identityHashCode(this)}"
        }
        override fun onFailed(cause: Throwable) {
            log += "failed"
        }
        override fun onBufferingChanged(isBuffering: Boolean) {
            log += "buffering"
        }
    }

    /** `setListener` KDoc: "replacing any previous one"; D-9: only the second of two equal listeners may hear. */
    @Test
    fun `two equal but distinct listeners - only the second one hears`() {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        val shared: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
        val first = EqualListener("x", shared)
        val second = EqualListener("x", shared)
        assertEquals(first, second, "control: the two listeners are equal")
        assertFalse(first === second, "control: and distinct")

        engine.setListener(first)
        val firstForwarder = video.current!!
        engine.setListener(second)
        val secondForwarder = video.current!!
        assertFalse(firstForwarder === secondForwarder, "the engine installs a fresh forwarder")

        firstForwarder.onCompleted()
        assertEquals(emptyList(), shared.toList(), "the replaced listener's forwarder must be silent")
        secondForwarder.onCompleted()
        assertEquals(listOf("completed:${System.identityHashCode(second)}"), shared.toList())
    }

    /** Installing the same instance twice leaves exactly one live forwarder: one event, one delivery. */
    @Test
    fun `the same listener installed twice hears each event once`() {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        val listener = RecordingListener()
        engine.setListener(listener)
        val stale = video.current!!
        engine.setListener(listener)
        val live = video.current!!

        stale.onBufferingChanged(true)
        assertEquals(emptyList(), listener.events.toList(), "stale forwarder delivered")
        live.onBufferingChanged(true)
        assertEquals(listOf("buffering=true"), listener.events.toList())
    }

    /** KDoc: the mapper maps every failure; one failure is mapped once, on the listener path and on `load` alike. */
    @Test
    fun `the mapper runs exactly once per failure on both paths`() {
        val calls = AtomicInteger()
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video, mapFailure = { cause: Throwable ->
            calls.incrementAndGet()
            Mapped(cause)
        })
        val listener = RecordingListener()
        engine.setListener(listener)
        val boom = IllegalStateException("boom")
        video.current!!.onFailed(boom)
        assertEquals(1, calls.get(), "listener path")
        assertSame(boom, (listener.failures.single() as Mapped).original)

        video.onLoad = { throw boom }
        val thrown: Throwable = runCatching { runBlocking { engine.load(AudioSource.File("/x")) } }.exceptionOrNull()!!
        assertEquals(2, calls.get(), "load path")
        assertSame(boom, (thrown as Mapped).original)
    }

    /** KDoc: only an `Asset` is resolved; `File` and `Remote` reach the video engine byte for byte. */
    @Test
    fun `file and remote locations are passed on untouched`() = runBlocking {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video, assetDirectories = listOf("sounds"))
        val file = "//double/ leading and trailing /x.mp3 "
        val url = "/not-a-resource.mp3?a=1#frag "
        engine.load(AudioSource.File(file))
        engine.load(AudioSource.Remote(url))
        assertEquals(VideoSource.File(file), video.loaded[0])
        assertEquals(VideoSource.Remote(url), video.loaded[1])
    }

    /** KDoc: "`path`, then `$dir/$path` for each of assetDirectories in order": the bare path wins, then list order. */
    @Test
    fun `the bare path wins over every prefix and prefixes win in list order`() = runBlocking {
        val root: File = newDir()
        root.writeResource("tone.mp3")
        root.writeResource("a/tone.mp3")
        root.writeResource("b/tone.mp3")
        root.writeResource("b/only-b.mp3")
        root.writeResource("a/only-ab.mp3")
        root.writeResource("b/only-ab.mp3")
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video, isolatedLoader(root), listOf("b", "a"))
        engine.load(AudioSource.Asset("tone.mp3"))
        engine.load(AudioSource.Asset("only-ab.mp3"))
        engine.load(AudioSource.Asset("only-b.mp3"))
        engine.load(AudioSource.Asset("nowhere.mp3"))
        assertEquals(
            listOf("tone.mp3", "b/only-ab.mp3", "b/only-b.mp3", "nowhere.mp3"),
            video.loaded.map { (it as VideoSource.Asset).path },
        )
    }

    /** KDoc: dispose "forwards to video exactly once, however often it is called"; the other calls still forward. */
    @Test
    fun `calls after dispose still reach the video engine and dispose stays once`() {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        engine.dispose()
        engine.dispose()
        engine.release()
        engine.start()
        engine.seekTo(5L)
        engine.dispose()
        assertEquals(1, video.disposeCount.get(), "dispose forwarded once")
        assertEquals(1, video.releaseCount.get(), "control: release is not swallowed by the dispose gate")
        assertEquals(listOf(5L), video.seekTargets)
        assertEquals(listOf("dispose", "release", "start", "seekTo(5)"), video.calls.toList())
    }

    /** `release()` and `dispose()` interleaved from threads: dispose once, every release forwarded. */
    @Test
    fun `release and dispose from two threads forward every release and one dispose`() {
        repeat(ROUNDS) { round: Int ->
            val video = ScriptedVideoEngine()
            val engine: PlaybackEngine = bridgeOver(video)
            val gate = CountDownLatch(1)
            val done = CountDownLatch(THREADS)
            repeat(THREADS) { index: Int ->
                Thread {
                    gate.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)
                    if (index % 2 == 0) engine.release() else engine.dispose()
                    done.countDown()
                }.start()
            }
            gate.countDown()
            assertTrue(done.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "round $round hang")
            assertEquals(1, video.disposeCount.get(), "round $round dispose")
            assertEquals(THREADS / 2, video.releaseCount.get(), "round $round releases")
        }
    }

    /** `null` detaches; a later listener hears again (the engine stays reusable after `setListener(null)`). */
    @Test
    fun `detach then attach hears only through the new forwarder`() {
        val video = ScriptedVideoEngine()
        val engine: PlaybackEngine = bridgeOver(video)
        val first = RecordingListener()
        engine.setListener(first)
        val old = video.current!!
        engine.setListener(null)
        assertEquals(null, video.current)
        old.onCompleted()
        val second = RecordingListener()
        engine.setListener(second)
        old.onCompleted()
        video.current!!.onCompleted()
        assertEquals(emptyList(), first.events.toList())
        assertEquals(listOf("completed"), second.events.toList())
    }

    private companion object {
        const val ROUNDS: Int = 50
        const val THREADS: Int = 8
    }
}
