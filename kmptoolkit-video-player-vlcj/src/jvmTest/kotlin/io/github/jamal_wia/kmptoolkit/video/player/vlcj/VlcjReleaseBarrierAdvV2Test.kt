package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Unit V round 2, concurrency-storm: the release barrier of [VlcjVideoEngine] against transport threads, a poller and
 * callback threads that keep queueing work on VLCJ's task thread.
 *
 * Contract sentence (KDoc of [VlcjVideoEngine], Threading): "After [release] returns, no native call starts on that
 * session". Every transport or clock call on the native player takes a stamp from one global counter at entry; the
 * stamp taken after `release()` returned must be older than every later entry (the teardown's own stop and release are
 * not transport calls). Controls: calls were made before the release in every round (so the check can fail), and the
 * native player was released exactly once per round.
 */
@OptIn(ToolkitInternalApi::class)
class VlcjReleaseBarrierAdvV2Test {

    private val fake = FakeVlcRuntime()
    private val stamps = AtomicLong(0L)
    private val entries: MutableList<Pair<String, Long>> = CopyOnWriteArrayList()
    private val handedOut: MutableList<VlcPlayerCallbacks> = CopyOnWriteArrayList()

    private inner class StampedPlayer(private val delegate: VlcNativePlayer) : VlcNativePlayer by delegate {
        private fun enter(name: String) { entries += name to stamps.incrementAndGet() }
        override fun play() { enter("play"); delegate.play() }
        override fun pause() { enter("pause"); delegate.pause() }
        override fun setTime(timeMs: Long) { enter("setTime"); delegate.setTime(timeMs) }
        override fun time(): Long { enter("time"); return delegate.time() }
        override fun setRate(rate: Float) { enter("setRate"); delegate.setRate(rate) }
        override fun setVolume(percent: Int) { enter("setVolume"); delegate.setVolume(percent) }
    }

    private val runtime: VlcRuntime = object : VlcRuntime {
        override fun newPlayer(callbacks: VlcPlayerCallbacks): VlcNativePlayer {
            handedOut += callbacks
            return StampedPlayer(fake.newPlayer(callbacks))
        }

        override fun release() = fake.release()
    }
    private val teardownThread: ExecutorService =
        Executors.newSingleThreadExecutor { Thread(it, "advv2d-teardown").apply { isDaemon = true } }
    private val engine: VlcjVideoEngine = VlcjVideoEngine(
        vlcArgs = emptyList(),
        discover = { true },
        createRuntime = { runtime },
        teardown = teardownThread,
        nanoTime = { FROZEN_NANOS },
    )

    @AfterTest
    fun tearDown() {
        engine.dispose()
        teardownThread.submit {}.get(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS)
        fake.shutdown()
        teardownThread.shutdownNow()
    }

    @Test
    fun `no transport or clock call starts on a session after release returned under a storm of callers and callbacks`() {
        val seed = 20_261_127L
        val violations: MutableList<String> = CopyOnWriteArrayList()
        repeat(ROUNDS) { round: Int ->
            runBlocking { engine.load(VideoSource.File(TestClip.file.path)) }
            val callbacks: VlcPlayerCallbacks = handedOut.last()
            val player: FakeVlcPlayer = fake.player
            engine.start()
            callbacks.playing()
            fake.drainTasks()
            val mark: Int = entries.size
            val stop = AtomicBoolean(false)
            val busy = AtomicInteger(0)
            val random = Random(seed + round)
            val workers: List<Thread> = (0 until WORKERS).map { w: Int ->
                thread(name = "advv2d-$round-$w", isDaemon = true) {
                    val rng = Random(seed + round * 31L + w)
                    while (!stop.get()) {
                        busy.incrementAndGet()
                        when (w % 3) {
                            0 -> when (rng.nextInt(6)) {
                                0 -> engine.start()
                                1 -> engine.pause()
                                2 -> engine.seekTo(rng.nextLong(0L, 2_000L))
                                3 -> engine.setSpeed(0.5f + rng.nextFloat())
                                4 -> engine.setVolume(rng.nextFloat())
                                else -> engine.setLooping(rng.nextBoolean())
                            }
                            1 -> { engine.positionMs(); engine.durationMs() }
                            else -> when (rng.nextInt(4)) {
                                0 -> callbacks.playing()
                                1 -> callbacks.timeChanged(rng.nextLong(0L, 2_000L))
                                2 -> callbacks.finished()
                                else -> callbacks.buffering(rng.nextFloat() * 120f)
                            }
                        }
                    }
                }
            }
            // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
            val until: Long = System.nanoTime() + FakeVlcRuntime.WAIT_SECONDS * 1_000_000_000L
            // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
            while (busy.get() < WARMUP + random.nextInt(WARMUP) && System.nanoTime() < until) Thread.onSpinWait()
            // The control below needs a native call before the release; whether the storm threads made one in the warm-up
            // depends on the scheduler, so wait for it (a hang bound, never a verdict on speed).
            // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
            val firstCall: Long = System.nanoTime() + FakeVlcRuntime.WAIT_SECONDS * 1_000_000_000L
            // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
            while (entries.size <= mark && System.nanoTime() < firstCall) Thread.onSpinWait()
            engine.release()
            val returned: Long = stamps.incrementAndGet()
            val atRelease: Int = entries.size
            // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
            val settle: Long = System.nanoTime() + FakeVlcRuntime.WAIT_SECONDS * 1_000_000_000L
            val afterMark: Int = busy.get()
            // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
            while (busy.get() < afterMark + WARMUP && System.nanoTime() < settle) Thread.onSpinWait()
            stop.set(true)
            workers.forEach { it.join(JOIN_MS) }
            assertTrue(workers.none { it.isAlive }, "round $round: a storm thread did not finish")
            teardownThread.submit {}.get(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS)
            fake.drainTasks()
            assertTrue(atRelease > mark, "round $round: control: no native call was made before the release (seed $seed)")
            val late: List<Pair<String, Long>> = entries.drop(mark).filter { it.second > returned }
            if (late.isNotEmpty()) violations += "round $round: ${late.size} native call(s) started after release returned, first ${late.first().first} (seed $seed)"
            assertEquals(1, player.calls.count { it == "release" }, "round $round: the native player is released exactly once")
        }
        assertEquals(emptyList(), violations.take(5), "a native call started on a released session")
    }

    private companion object {
        const val FROZEN_NANOS: Long = 1_000_000_000L
        const val JOIN_MS: Long = 20_000L
        const val ROUNDS: Int = 25
        const val WORKERS: Int = 6
        const val WARMUP: Int = 200
    }
}
