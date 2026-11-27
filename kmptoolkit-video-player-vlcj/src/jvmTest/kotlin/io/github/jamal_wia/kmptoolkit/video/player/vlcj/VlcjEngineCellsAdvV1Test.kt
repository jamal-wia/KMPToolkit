package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSize
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Unit V round 1: translation-equivalence attacks on [VlcjVideoEngine] that are expected to hold (the 7.0.0 cells
 * against the pre-7.0.0 volatile fields) and whose controls prove each check can fail.
 *
 * Contract sentences: KDoc of [VlcjVideoEngine] "no callback - queued or in flight - reaches the listener after
 * release returns"; VideoPlaybackEngine.release "Idempotent"; VideoPlaybackEngine.dispose "Frees what the engine keeps
 * across sources"; setListener "Installs the event sink, replacing any previous one".
 */
@OptIn(ToolkitInternalApi::class)
class VlcjEngineCellsAdvV1Test {

    private val fake = FakeVlcRuntime()
    private val handedOut: MutableList<VlcPlayerCallbacks> = CopyOnWriteArrayList()
    private val runtime: VlcRuntime = object : VlcRuntime {
        override fun newPlayer(callbacks: VlcPlayerCallbacks): VlcNativePlayer {
            handedOut += callbacks
            return fake.newPlayer(callbacks)
        }

        override fun release() = fake.release()
    }
    private val teardownThread: ExecutorService =
        Executors.newSingleThreadExecutor { Thread(it, "advv1b-teardown").apply { isDaemon = true } }
    private val engine: VlcjVideoEngine = VlcjVideoEngine(
        vlcArgs = emptyList(),
        discover = { true },
        createRuntime = { runtime },
        teardown = teardownThread,
        nanoTime = { FROZEN_NANOS },
    )
    private val threads: MutableList<Thread> = CopyOnWriteArrayList()

    @AfterTest
    fun tearDown() {
        threads.forEach { it.join(JOIN_MS) }
        engine.dispose()
        teardownThread.submit {}.get(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS)
        fake.shutdown()
        teardownThread.shutdownNow()
    }

    private fun daemon(block: () -> Unit): Thread = Thread(block).apply { isDaemon = true; threads += this; start() }

    private fun loadClip(): VlcPlayerCallbacks {
        runBlocking { engine.load(VideoSource.File(TestClip.file.path)) }
        return handedOut.last()
    }

    private class CountingListener : VideoPlaybackEngineListener {
        val events: MutableList<String> = CopyOnWriteArrayList()
        override fun onCompleted() { events += "completed" }
        override fun onFailed(cause: Throwable) { events += "failed" }
        override fun onBufferingChanged(isBuffering: Boolean) { events += "buffering=$isBuffering" }
        override fun onVideoSizeChanged(size: VideoSize?) { events += "size=$size" }
    }

    /** Equal to every other instance, a different object each time (D-9). */
    private class EqualListener(val name: String, val log: MutableList<String>) : VideoPlaybackEngineListener {
        var onFirst: () -> Unit = {}
        override fun onCompleted() { log += "$name:completed" }
        override fun onFailed(cause: Throwable) { log += "$name:failed" }
        override fun onBufferingChanged(isBuffering: Boolean) {
            log += "$name:buffering=$isBuffering"
            onFirst()
        }
        override fun onVideoSizeChanged(size: VideoSize?) { log += "$name:size=$size" }
        override fun equals(other: Any?): Boolean = other is EqualListener
        override fun hashCode(): Int = 0
    }

    @Test
    fun `concurrent release and dispose with a callback storm free every native object once and silence the listener`() {
        val listener = CountingListener()
        engine.setListener(listener)
        val callbacks: VlcPlayerCallbacks = loadClip()
        val player: FakeVlcPlayer = fake.player
        callbacks.buffering(10f)
        val before: Int = listener.events.size
        assertTrue(before >= 1, "control: a callback before the release reaches the listener")

        val go = CountDownLatch(1)
        val storm: List<Thread> = (0 until STORM_THREADS).map { index ->
            daemon {
                go.await(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS)
                repeat(STORM_ROUNDS) {
                    when (index % 4) {
                        0 -> callbacks.buffering(10f)
                        1 -> callbacks.paused()
                        2 -> callbacks.bufferFormat(32 + it % 5, 24)
                        else -> callbacks.finished()
                    }
                }
            }
        }
        val closers: List<Thread> = (0 until CLOSERS).map {
            daemon {
                go.await(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS)
                engine.release()
                engine.dispose()
            }
        }
        go.countDown()
        closers.forEach { it.join(JOIN_MS) }
        assertTrue(closers.none { it.isAlive }, "a releasing thread did not return")
        val atRelease: Int = listener.events.size
        storm.forEach { it.join(JOIN_MS) }
        assertTrue(storm.none { it.isAlive }, "a callback thread did not finish")
        callbacks.error()
        assertEquals(atRelease, listener.events.size, "events reached the listener after release and dispose had returned")

        teardownThread.submit {}.get(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS)
        assertEquals(1, player.calls.count { it == "release" }, "the native player is released exactly once: ${player.calls}")
        assertEquals(1, fake.released, "the libvlc instance is released exactly once")
    }

    @Test
    fun `a listener replaced from inside a callback by an equal one hears the next event and the replaced one none`() {
        val log: MutableList<String> = CopyOnWriteArrayList()
        val first = EqualListener("first", log)
        val second = EqualListener("second", log)
        engine.setListener(first)
        val callbacks: VlcPlayerCallbacks = loadClip()
        first.onFirst = { engine.setListener(second) } // on the event thread, inside the listener call
        callbacks.buffering(10f)
        callbacks.bufferFormat(32, 24)
        callbacks.buffering(100f)
        assertEquals(
            listOf("first:buffering=true", "second:size=${VideoSize(32, 24)}", "second:buffering=false"),
            log.toList(),
            "an equal listener installed during a callback replaces the one that was calling",
        )
    }

    @Test
    fun `a listener detached from inside a callback hears nothing after it and a later one hears everything`() {
        val log: MutableList<String> = CopyOnWriteArrayList()
        val first = EqualListener("first", log)
        engine.setListener(first)
        val callbacks: VlcPlayerCallbacks = loadClip()
        first.onFirst = { engine.setListener(null) }
        callbacks.buffering(10f)
        callbacks.bufferFormat(32, 24)
        engine.setListener(EqualListener("late", log))
        callbacks.buffering(100f)
        assertEquals(listOf("first:buffering=true", "late:buffering=false"), log.toList())
    }

    private companion object {
        const val FROZEN_NANOS: Long = 1_000_000_000L
        const val STORM_THREADS: Int = 8
        const val STORM_ROUNDS: Int = 2_000
        const val CLOSERS: Int = 3
        const val JOIN_MS: Long = 20_000L
    }
}
