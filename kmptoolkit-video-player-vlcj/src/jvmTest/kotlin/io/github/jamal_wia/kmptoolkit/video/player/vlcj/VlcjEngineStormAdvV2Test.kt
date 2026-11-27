package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSize
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Unit V round 2, attack character concurrency-storm, on [VlcjVideoEngine] through [FakeVlcRuntime].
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

    /**
     * Sentence: setListener "Installs the event sink, replacing any previous one". Equal but distinct listeners are
     * installed one after another while a callback thread reports one new size after the other: an event that starts
     * after `setListener(Li)` returned reaches Li or a later one. Control: events were heard by more than one listener.
     */
    @Test
    fun `equal but distinct listeners installed while sizes are reported never let an older one hear a later size`() {
        val callbacks: VlcPlayerCallbacks = loadClip()
        val installed = AtomicInteger(0)
        val events = AtomicInteger(0)
        val heardBy: MutableList<Int> = CopyOnWriteArrayList()
        val violations: MutableList<String> = CopyOnWriteArrayList()
        val stop = CountDownLatch(1)
        val reporter: Thread = daemon("advv2-reporter") {
            var width = 1
            while (stop.count != 0L) {
                val floor: Int = installed.get()
                val before: Int = heardBy.size
                callbacks.bufferFormat(width++, 24)
                events.incrementAndGet()
                if (heardBy.size > before && heardBy[before] < floor) {
                    violations += "an event reported after setListener #$floor returned was heard by #${heardBy[before]}"
                }
            }
        }
        repeat(INSTALLS) { i: Int ->
            engine.setListener(Tagged(i + 1, heardBy))
            installed.set(i + 1)
            val target: Int = events.get() + 1
            // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
            val until: Long = System.nanoTime() + FakeVlcRuntime.WAIT_SECONDS * 1_000_000_000L
            // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
            while (events.get() < target && System.nanoTime() < until) Thread.onSpinWait()
        }
        stop.countDown()
        reporter.join(JOIN_MS)
        assertTrue(events.get() > 0 && heardBy.isNotEmpty(), "control: nothing was reported or heard")
        assertTrue(heardBy.toSet().size > 1, "control: only one listener ever heard anything")
        assertEquals(emptyList(), violations.take(5), "a replaced listener heard an event that began after its replacement")
    }

    /**
     * Sentence (closeSession step 3): "No frame of this session can be published after this block". Display threads keep
     * delivering pictures while another thread releases; once `release()` returned the frame flow is empty and stays
     * empty. Control: a picture before the release is published.
     */
    @Test
    fun `no picture is published after release returned while display threads keep delivering`() {
        val callbacks: VlcPlayerCallbacks = loadClip()
        // Large pictures: the copy between the callback's `closed` check and the publication is then a long window, so a
        // release is likely to land inside it (the publication's own check under the frame lock is what closes it).
        fun picture(): ByteBuffer = ByteBuffer.allocateDirect(PICTURE_W * PICTURE_H * 4)
        callbacks.display(picture(), PICTURE_W, PICTURE_H)
        assertTrue(engine.frames.value != null, "control: a picture before the release must be published")
        val go = CountDownLatch(1)
        val stop = CountDownLatch(1)
        val shown = AtomicInteger(0)
        val displayers: List<Thread> = (0 until DISPLAYERS).map { index ->
            daemon("advv2-display-$index") {
                val buffer: ByteBuffer = picture()
                go.await(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS)
                while (stop.count != 0L) {
                    callbacks.display(buffer, PICTURE_W, PICTURE_H)
                    shown.incrementAndGet()
                }
            }
        }
        go.countDown()
        // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
        val until: Long = System.nanoTime() + FakeVlcRuntime.WAIT_SECONDS * 1_000_000_000L
        // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
        while (shown.get() < DISPLAYERS && System.nanoTime() < until) Thread.onSpinWait()
        assertTrue(shown.get() >= DISPLAYERS, "control: the display threads did not run")
        engine.release()
        val atRelease: Any? = engine.frames.value
        assertNull(atRelease, "a picture was still published when release returned")
        val afterMark: Int = shown.get()
        // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
        while (shown.get() < afterMark + DISPLAYERS && System.nanoTime() < until) Thread.onSpinWait()
        assertTrue(shown.get() >= afterMark + DISPLAYERS, "control: the display threads stopped delivering after the release")
        assertNull(engine.frames.value, "a picture was published after release returned")
        stop.countDown()
        displayers.forEach { it.join(JOIN_MS) }
        assertNull(engine.frames.value)
    }

    private companion object {
        const val FROZEN_NANOS: Long = 1_000_000_000L
        const val JOIN_MS: Long = 20_000L
        const val INSTALLS: Int = 150
        const val DISPLAYERS: Int = 4
        const val PICTURE_W: Int = 1_280
        const val PICTURE_H: Int = 720
    }
}
