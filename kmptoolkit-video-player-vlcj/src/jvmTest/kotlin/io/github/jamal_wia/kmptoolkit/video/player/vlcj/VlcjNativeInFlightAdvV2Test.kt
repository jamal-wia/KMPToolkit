package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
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
 * Unit V round 2, concurrency-storm: a native call in flight on a caller thread against `release()` on another.
 *
 * Contract sentences (KDoc of [VlcjVideoEngine]): "After release returns, no native call starts on that session; when
 * it ran off VLC's threads, the call that was in flight has finished too. The native player is freed only after every
 * call made on it has returned."
 */
@OptIn(ToolkitInternalApi::class)
class VlcjNativeInFlightAdvV2Test {

    private val fake = FakeVlcRuntime()
    private val order: MutableList<String> = CopyOnWriteArrayList()
    private val enteredSetTime = CountDownLatch(1)
    private val gate = CountDownLatch(1)
    private val handedOut: MutableList<VlcPlayerCallbacks> = CopyOnWriteArrayList()

    /** Parks inside the first `setTime` until [gate] opens (bounded) and records when it entered and left. */
    private inner class HookedPlayer(private val delegate: VlcNativePlayer) : VlcNativePlayer by delegate {
        override fun setTime(timeMs: Long) {
            order += "setTime:enter"
            enteredSetTime.countDown()
            gate.await(FakeVlcRuntime.WAIT_SECONDS * 4, TimeUnit.SECONDS)
            delegate.setTime(timeMs)
            order += "setTime:exit"
        }

        override fun release() {
            order += "release"
            delegate.release()
        }
    }

    private val runtime: VlcRuntime = object : VlcRuntime {
        override fun newPlayer(callbacks: VlcPlayerCallbacks): VlcNativePlayer {
            handedOut += callbacks
            return HookedPlayer(fake.newPlayer(callbacks))
        }

        override fun release() = fake.release()
    }
    private val teardownThread: ExecutorService =
        Executors.newSingleThreadExecutor { Thread(it, "advv2c-teardown").apply { isDaemon = true } }
    private val engine: VlcjVideoEngine = VlcjVideoEngine(
        vlcArgs = emptyList(),
        discover = { true },
        createRuntime = { runtime },
        teardown = teardownThread,
        nanoTime = { FROZEN_NANOS },
    )

    @AfterTest
    fun tearDown() {
        gate.countDown()
        engine.dispose()
        teardownThread.submit {}.get(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS)
        fake.shutdown()
        teardownThread.shutdownNow()
    }

    @Test
    fun `release waits for the native call in flight and the player is freed after it returned`() {
        runBlocking { engine.load(VideoSource.File(TestClip.file.path)) }
        val callbacks: VlcPlayerCallbacks = handedOut.last()
        engine.start()
        callbacks.playing()
        fake.drainTasks()
        val seeker: Thread = thread(name = "advv2c-seeker", isDaemon = true) { engine.seekTo(5_000L) }
        assertTrue(enteredSetTime.await(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS), "control: the native setTime did not start")

        val returned = CountDownLatch(1)
        val releaser: Thread = thread(name = "advv2c-releaser", isDaemon = true) { engine.release(); returned.countDown() }
        // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
        val deadline: Long = System.nanoTime() + FakeVlcRuntime.WAIT_SECONDS * 1_000_000_000L
        // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
        while (releaser.state == Thread.State.RUNNABLE && System.nanoTime() < deadline) Thread.onSpinWait()
        val returnedEarly: Boolean = returned.count == 0L && "setTime:exit" !in order
        gate.countDown()
        seeker.join(FakeVlcRuntime.WAIT_SECONDS * 1_000L)
        assertTrue(returned.await(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS), "release never returned")
        assertTrue(!returnedEarly, "release returned while a native call of the session was still in flight")
        teardownThread.submit {}.get(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS)
        assertEquals(listOf("setTime:enter", "setTime:exit", "release"), order.toList(), "the native player was freed before the call returned")
    }

    private companion object {
        const val FROZEN_NANOS: Long = 1_000_000_000L
    }
}
