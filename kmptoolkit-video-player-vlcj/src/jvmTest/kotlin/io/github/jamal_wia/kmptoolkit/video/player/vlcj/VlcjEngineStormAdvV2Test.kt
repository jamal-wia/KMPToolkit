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
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Unit V round 2, attack on calls in flight, on [VlcjVideoEngine] through [FakeVlcRuntime].
 *
 * Contract sentences: KDoc of [VlcjVideoEngine] "The listener is only invoked under listenerLock for the current, open
 * session; closing a session takes that lock first, so no callback - queued or in flight - reaches the listener after
 * release returns"; `VideoPlaybackEngine.release` "a call already running on another thread has returned before
 * release returns"; `setListener` "Installs the event sink, replacing any previous one"; `VideoFrameSource.frames`
 * "no frame of this session can be published after" the session closed (KDoc step 3 of closeSession).
 */
@OptIn(ToolkitInternalApi::class)
class VlcjEngineStormAdvV2Test {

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
        Executors.newSingleThreadExecutor { Thread(it, "advv2-teardown").apply { isDaemon = true } }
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

    private fun daemon(name: String, block: () -> Unit): Thread = thread(name = name, isDaemon = true) { block() }.also { threads += it }

    private fun loadClip(): VlcPlayerCallbacks {
        runBlocking { engine.load(VideoSource.File(TestClip.file.path)) }
        return handedOut.last()
    }

    /** Parks inside the first `onBufferingChanged` until [gate] opens (bounded). */
    private class ParkingListener(val entered: CountDownLatch, val gate: CountDownLatch) : VideoPlaybackEngineListener {
        val left: CountDownLatch = CountDownLatch(1)
        val events: MutableList<String> = CopyOnWriteArrayList()
        override fun onCompleted() { events += "completed" }
        override fun onFailed(cause: Throwable) { events += "failed" }
        override fun onVideoSizeChanged(size: VideoSize?) { events += "size=$size" }
        override fun onBufferingChanged(isBuffering: Boolean) {
            events += "buffering=$isBuffering"
            if (left.count == 0L) return
            entered.countDown()
            gate.await(FakeVlcRuntime.WAIT_SECONDS * 4, TimeUnit.SECONDS)
            left.countDown()
        }
    }

    /**
     * Sentence: "a call already running on another thread has returned before release returns". A callback thread is held
     * inside the listener; one closing thread (`release()` or `dispose()`, one at a time: the player never makes two calls
     * at once) must wait for it (the thread is observed BLOCKED or WAITING) and not return while the call runs. Controls:
     * the listener is observed inside the call first; after the gate opens the call leaves and the closer returns; a
     * later callback reaches nobody.
     */
    private fun closerWaitsForTheRunningCall(close: () -> Unit) {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val listener = ParkingListener(entered, gate)
        engine.setListener(listener)
        val callbacks: VlcPlayerCallbacks = loadClip()
        val eventThread: Thread = daemon("advv2-event") { callbacks.buffering(10f) }
        assertTrue(entered.await(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS), "control: the listener call did not start")

        val returned = CountDownLatch(1)
        val closer: Thread = daemon("advv2-closer") { close(); returned.countDown() }
        // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
        val deadline: Long = System.nanoTime() + FakeVlcRuntime.WAIT_SECONDS * 1_000_000_000L
        // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
        while (closer.state == Thread.State.RUNNABLE && System.nanoTime() < deadline) Thread.onSpinWait()
        val returnedEarly: Boolean = returned.count == 0L && listener.left.count != 0L
        gate.countDown()
        assertTrue(listener.left.await(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS), "control: the call must leave once the gate opens")
        assertTrue(returned.await(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS), "the closer never returned")
        assertTrue(!returnedEarly, "release or dispose returned on another thread while a listener call was still running")
        eventThread.join(JOIN_MS)
        val heard: Int = listener.events.size
        callbacks.error()
        assertEquals(heard, listener.events.size, "an event reached the listener after the close returned")
    }

    @Test
    fun `release waits for a listener call that is already running on a callback thread`() = closerWaitsForTheRunningCall { engine.release() }

    @Test
    fun `dispose waits for a listener call that is already running on a callback thread`() = closerWaitsForTheRunningCall { engine.dispose() }

    /** Equal to every other instance, a different object each time (D-9). */
    private class Tagged(val index: Int, val heard: MutableList<Int>) : VideoPlaybackEngineListener {
        override fun onCompleted() = Unit
        override fun onFailed(cause: Throwable) = Unit
        override fun onBufferingChanged(isBuffering: Boolean) = Unit
        override fun onVideoSizeChanged(size: VideoSize?) { heard += index }
        override fun equals(other: Any?): Boolean = other is Tagged
        override fun hashCode(): Int = 0
    }

    private companion object {
        const val FROZEN_NANOS: Long = 1_000_000_000L
        const val JOIN_MS: Long = 20_000L
    }
}
