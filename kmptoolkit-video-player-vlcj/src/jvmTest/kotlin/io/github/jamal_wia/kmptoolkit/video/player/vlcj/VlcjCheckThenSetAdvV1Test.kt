package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSize
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Unit V round 1 (catalogue + translation-equivalence): the named targets VL-16 (`bufferingReported`) and VL-17
 * (`reportedSize`) of [VlcjVideoEngine], the check-then-set kept 1:1 under D-7. The callbacks are driven from threads
 * of the test (libvlc's event thread and its video-output thread are different threads), through a runtime that hands
 * the engine's callback object out.
 *
 * Contract sentences (VideoPlaybackEngineListener KDoc): "Playback started or stopped waiting for data" and "The
 * decoded picture size became known or changed". A listener that is told the same state twice was told of a change
 * that did not happen; a listener whose last word differs from the engine's own last decision stays wrong for good,
 * because the next report of the engine's state is dropped as "no change".
 *
 * All five tests are red on 6.0.0 and 7.0.0 alike and drive the callbacks concurrently in ways libvlc 3 does not (its
 * input thread serializes the buffering events, and one video output reports sizes). The behaviour is pre-existing in
 * the vlcj engine and not yet fixed: the change decision is made before the listener lock is taken, so overlapping
 * callbacks could report a duplicate or reversed buffering or size change. The fix removes the annotations and must
 * turn the tests green.
 */
@OptIn(ToolkitInternalApi::class)
class VlcjCheckThenSetAdvV1Test {

    private val fake = FakeVlcRuntime()
    private val handedOut: MutableList<VlcPlayerCallbacks> = CopyOnWriteArrayList()
    /** While closed, [HookedPlayer.parsedInfo] parks the load thread (inside the engine's native-call monitor, which callbacks never take). */
    private val parsedInfoHold = CountDownLatch(1)
    private val inParsedInfo = CountDownLatch(1)
    private var holdParsedInfo: Boolean = false

    private inner class HookedPlayer(private val delegate: VlcNativePlayer) : VlcNativePlayer by delegate {
        override fun parsedInfo(): VlcParsedInfo {
            if (holdParsedInfo) {
                inParsedInfo.countDown()
                parsedInfoHold.await(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS)
            }
            return delegate.parsedInfo()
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
        Executors.newSingleThreadExecutor { Thread(it, "advv1-teardown").apply { isDaemon = true } }
    private val listener = GatedListener()
    private val engine: VlcjVideoEngine = VlcjVideoEngine(
        vlcArgs = emptyList(),
        discover = { true },
        createRuntime = { runtime },
        teardown = teardownThread,
        nanoTime = { FROZEN_NANOS },
    ).also { it.setListener(listener) }
    private val threads: MutableList<Thread> = CopyOnWriteArrayList()

    @AfterTest
    fun tearDown() {
        listener.release.countDown()
        threads.forEach { it.join(JOIN_MS) }
        engine.dispose()
        teardownThread.submit {}.get(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS)
        fake.shutdown()
        teardownThread.shutdownNow()
    }

    /** Records every event; the first one it hears blocks (inside the engine's listener lock) until [release] opens. */
    private class GatedListener : VideoPlaybackEngineListener {
        val events: MutableList<String> = CopyOnWriteArrayList()
        val buffering: MutableList<Boolean> = CopyOnWriteArrayList()
        val sizes: MutableList<VideoSize?> = CopyOnWriteArrayList()
        val bufferingCalls = AtomicInteger()
        val sizeCalls = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        private val gateArmed = AtomicInteger(0)
        var gated: Boolean = false

        private fun heard(event: String) {
            events += event
            if (gated && gateArmed.getAndIncrement() == 0) {
                entered.countDown()
                release.await(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS)
            }
        }

        override fun onCompleted() = heard("completed")
        override fun onFailed(cause: Throwable) = heard("failed")
        override fun onBufferingChanged(isBuffering: Boolean) {
            bufferingCalls.incrementAndGet()
            if (!gated) { buffering += isBuffering; return }
            buffering += isBuffering
            heard("buffering=$isBuffering")
        }

        override fun onVideoSizeChanged(size: VideoSize?) {
            sizeCalls.incrementAndGet()
            sizes += size
            if (gated) heard("size=$size")
        }
    }

    private fun loadClip(): VlcPlayerCallbacks {
        runBlocking { engine.load(VideoSource.File(TestClip.file.path)) }
        return handedOut.last()
    }

    private fun daemon(block: () -> Unit): Thread = Thread(block).apply { isDaemon = true; threads += this; start() }

    /** Busy-waits (all racers leave within nanoseconds of each other) for [counter] to reach [target]; bounded by a spin cap. */
    private fun spinUntil(counter: AtomicInteger, target: Int) {
        var spins = 0L
        while (counter.get() < target) {
            if (++spins > SPIN_CAP) throw AssertionError("the round was never released")
            Thread.onSpinWait()
        }
    }

    private fun awaitBlocked(thread: Thread) {
        repeat(WAIT_TICKS) {
            if (thread.state == Thread.State.BLOCKED) return
            thread.join(1L)
        }
        throw AssertionError("thread ${thread.name} never reached the listener lock (state ${thread.state})")
    }

    /**
     * One round of the gated interleaving: the listener is held inside an earlier event, then call [first] and call
     * [second] arrive one after the other (each is parked at the listener lock once it has made its own decision).
     */
    private fun gatedRound(gate: VlcPlayerCallbacks.() -> Unit, first: VlcPlayerCallbacks.() -> Unit, second: VlcPlayerCallbacks.() -> Unit) {
        listener.gated = true
        val callbacks: VlcPlayerCallbacks = loadClip()
        val holder: Thread = daemon { callbacks.gate() }
        assertTrue(listener.entered.await(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS), "the gate event never reached the listener")
        val a: Thread = daemon { callbacks.first() }
        awaitBlocked(a)
        val b: Thread = daemon { callbacks.second() }
        awaitBlocked(b)
        listener.release.countDown()
        listOf(holder, a, b).forEach { it.join(JOIN_MS) }
        assertTrue(listOf(holder, a, b).none { it.isAlive }, "a callback thread did not finish")
    }

    @Ignore("Pre-existing in the vlcj engine and not yet fixed: the change decision is made outside the listener lock, so two overlapping native callbacks could report a duplicate or reversed buffering or size change.")
    @Test
    fun `VL-16 two concurrent buffering callbacks tell the listener one stall not two`() {
        val callbacks: VlcPlayerCallbacks = loadClip()
        val go = AtomicInteger(0)
        val end = CyclicBarrier(PARTIES)
        val workers: List<Thread> = (0 until RACERS).map {
            daemon {
                repeat(ROUNDS) { round ->
                    spinUntil(go, round + 1)
                    callbacks.buffering(10f)
                    end.await(BARRIER_S, TimeUnit.SECONDS)
                }
            }
        }
        var duplicates = 0
        var stallsHeard = 0
        repeat(ROUNDS) {
            callbacks.paused() // the stall ends: reported = false (control: this one is always a real change)
            listener.bufferingCalls.set(0)
            go.incrementAndGet()
            end.await(BARRIER_S, TimeUnit.SECONDS)
            val heard: Int = listener.bufferingCalls.get()
            stallsHeard += heard
            if (heard != 1) duplicates++
        }
        workers.forEach { it.join(JOIN_MS) }
        assertTrue(stallsHeard >= ROUNDS, "control: every round must have told the listener at least once ($stallsHeard in $ROUNDS rounds)")
        assertEquals(0, duplicates, "$duplicates of $ROUNDS rounds reported one stall more than once (onBufferingChanged(true) twice for one change)")
    }

    @Ignore("Pre-existing in the vlcj engine and not yet fixed: the change decision is made outside the listener lock, so two overlapping native callbacks could report a duplicate or reversed buffering or size change.")
    @Test
    fun `VL-17 two concurrent size callbacks for one new size tell the listener once`() {
        val callbacks: VlcPlayerCallbacks = loadClip()
        val go = AtomicInteger(0)
        val end = CyclicBarrier(PARTIES)
        val workers: List<Thread> = (0 until RACERS).map {
            daemon {
                repeat(ROUNDS) { round ->
                    spinUntil(go, round + 1)
                    callbacks.bufferFormat(SIZE_BASE + round, SIZE_HEIGHT)
                    end.await(BARRIER_S, TimeUnit.SECONDS)
                }
            }
        }
        var duplicates = 0
        var heardTotal = 0
        repeat(ROUNDS) { round ->
            listener.sizeCalls.set(0)
            go.incrementAndGet()
            end.await(BARRIER_S, TimeUnit.SECONDS)
            val heard: Int = listener.sizeCalls.get()
            heardTotal += heard
            if (heard != 1) duplicates++
        }
        workers.forEach { it.join(JOIN_MS) }
        assertTrue(heardTotal >= ROUNDS, "control: every round has a new size and must be heard at least once ($heardTotal in $ROUNDS rounds)")
        assertEquals(0, duplicates, "$duplicates of $ROUNDS rounds reported one size change more than once")
    }

    @Ignore("Pre-existing in the vlcj engine and not yet fixed: the change decision is made outside the listener lock, so two overlapping native callbacks could report a duplicate or reversed buffering or size change.")
    @Test
    fun `VL-16 a stall decided later is never delivered earlier`() {
        val rounds: MutableList<String> = mutableListOf()
        repeat(ORDER_ROUNDS) { round ->
            val l = GatedListener()
            // fresh engine per round: the gate is the first event of the listener
            val e = VlcjVideoEngine(
                vlcArgs = emptyList(), discover = { true }, createRuntime = { runtime },
                teardown = teardownThread, nanoTime = { FROZEN_NANOS },
            )
            l.gated = true
            e.setListener(l)
            runBlocking { e.load(VideoSource.File(TestClip.file.path)) }
            val callbacks: VlcPlayerCallbacks = handedOut.last()
            val holder: Thread = daemon { callbacks.buffering(10f) } // reported = true, listener held
            assertTrue(l.entered.await(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS), "round $round: the gate event never arrived")
            val a: Thread = daemon { callbacks.paused() } // decides: false
            awaitBlocked(a)
            val b: Thread = daemon { callbacks.buffering(10f) } // decides: true (it saw a's false)
            awaitBlocked(b)
            l.release.countDown()
            listOf(holder, a, b).forEach { it.join(JOIN_MS) }
            callbacks.buffering(50f) // the engine believes "buffering" already: nothing to say
            val heard: List<Boolean> = l.buffering.toList()
            if (heard != listOf(true, false, true)) rounds += "round $round: heard $heard, the engine decided [true, false, true]"
            e.dispose()
        }
        assertEquals(emptyList(), rounds, "the listener's last word must equal the engine's last decision")
    }

    @Ignore("Pre-existing in the vlcj engine and not yet fixed: the change decision is made outside the listener lock, so two overlapping native callbacks could report a duplicate or reversed buffering or size change.")
    @Test
    fun `VL-17 a size decided later is never delivered earlier`() {
        gatedRound(
            gate = { buffering(10f) },
            first = { bufferFormat(32, 24) },
            second = { bufferFormat(40, 30) },
        )
        val callbacks: VlcPlayerCallbacks = handedOut.last()
        callbacks.bufferFormat(40, 30) // the engine's last decision: dropped as "no change"
        assertEquals(
            listOf<VideoSize?>(VideoSize(32, 24), VideoSize(40, 30)),
            listener.sizes.toList(),
            "the engine decided 32x24 then 40x30; the listener's last size must be 40x30",
        )
    }

    @Ignore("Pre-existing in the vlcj engine and not yet fixed: the change decision is made outside the listener lock, so two overlapping native callbacks could report a duplicate or reversed buffering or size change.")
    @Test
    fun `VL-17 the decoder buffer size never replaces a parsed size that became known meanwhile`() {
        val parsed = VideoSize(64, 48) // what parsing finds: the displayed size
        fake.parsedInfo = VlcParsedInfo(durationMs = 2_000L, trackCount = 1, videoSize = parsed)
        listener.gated = true
        holdParsedInfo = true
        val loader: Thread = daemon { runBlocking { engine.load(VideoSource.File(TestClip.file.path)) } }
        assertTrue(inParsedInfo.await(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS), "the load never reached parsedInfo()")
        val callbacks: VlcPlayerCallbacks = handedOut.last()
        // The listener is held inside an earlier event (an error report, which also ends no load).
        val holder: Thread = daemon { callbacks.error() }
        assertTrue(listener.entered.await(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS), "the gate event never reached the listener")
        // libvlc's output reports its stored size while parsing's answer is still unknown to the engine: reported = 100x50.
        val output: Thread = daemon { callbacks.bufferFormat(100, 50) }
        awaitBlocked(output)
        parsedInfoHold.countDown() // the load goes on: parsedSize = 64x48, which it reports next (reported = 64x48)
        awaitBlocked(loader)
        listener.release.countDown()
        listOf(holder, output, loader).forEach { it.join(JOIN_MS) }
        assertEquals(
            listOf<VideoSize?>(VideoSize(100, 50), parsed),
            listener.sizes.toList(),
            "the engine decided 100x50 then the parsed 64x48; once parsing's size is known the listener's last size must be it",
        )
    }

    private companion object {
        const val FROZEN_NANOS: Long = 1_000_000_000L
        const val RACERS: Int = 4
        const val PARTIES: Int = RACERS + 1
        const val SPIN_CAP: Long = 4_000_000_000L
        const val ROUNDS: Int = 40_000
        const val ORDER_ROUNDS: Int = 12
        const val BARRIER_S: Long = 20L
        const val JOIN_MS: Long = 20_000L
        const val WAIT_TICKS: Int = 5_000
        const val SIZE_BASE: Int = 100
        const val SIZE_HEIGHT: Int = 50
    }
}
