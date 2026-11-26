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
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Breaker tests of review sync-7 round 1 (ticket 7.0.0): the VLCJ engine's volatile fields became
 * MutableStateFlow cells (VL-2..18) and one lost its annotation for [VlcjVideoEngine]'s listenerLock (VL-1).
 * A cell differs from a volatile in two ways a translation can trip over: an equal-value write stores
 * nothing, and a cell is a separate object an accessor can point at wrongly (a shared or engine-level
 * cell where a per-session one stood). Each test here turns red on one such mistake.
 */
@OptIn(ToolkitInternalApi::class)
class VlcjSync7BreakerR1Test {

    private val runtime = FakeVlcRuntime()
    private val teardownThread: ExecutorService =
        Executors.newSingleThreadExecutor { Thread(it, "s7-teardown").apply { isDaemon = true } }
    private val listener = RecordingListener()

    private val engine: VlcjVideoEngine = VlcjVideoEngine(
        vlcArgs = emptyList(),
        discover = { true },
        createRuntime = { runtime },
        teardown = teardownThread,
        nanoTime = { FROZEN_NANOS },
    ).also { it.setListener(listener) }

    @AfterTest
    fun tearDown() {
        engine.dispose()
        teardownThread.submit {}.get(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS)
        runtime.shutdown()
        teardownThread.shutdownNow()
    }

    private suspend fun loadClip() {
        engine.load(VideoSource.File(TestClip.file.path))
    }

    /**
     * Listeners that are all equal to each other but are different objects. If VL-1 had become a cell
     * (or anything that dedups by equals), setting the second one would keep the first, and the first
     * would go on receiving events after it was replaced (the D-9 failure of sync-1).
     */
    private class EqualListener(val name: String, val log: MutableList<String>) : VideoPlaybackEngineListener {
        override fun onCompleted() { log += "$name:completed" }
        override fun onFailed(cause: Throwable) { log += "$name:failed" }
        override fun onBufferingChanged(isBuffering: Boolean) { log += "$name:buffering=$isBuffering" }
        override fun onVideoSizeChanged(size: VideoSize?) { log += "$name:size=$size" }
        override fun equals(other: Any?): Boolean = other is EqualListener
        override fun hashCode(): Int = 0
    }

    @Test
    fun `an equal but distinct listener set later receives every event and the one it replaced none`() = runBlocking<Unit> {
        val log: MutableList<String> = CopyOnWriteArrayList()
        val first = EqualListener("first", log)
        val second = EqualListener("second", log)
        engine.setListener(first)
        loadClip()
        val player: FakeVlcPlayer = runtime.player

        player.fire { buffering(10f) }
        engine.setListener(second)
        player.fire { buffering(100f) }
        engine.setListener(first)
        player.fire { buffering(20f) }

        assertEquals(
            listOf("first:buffering=true", "second:buffering=false", "first:buffering=true"),
            log.toList(),
            "an equal listener written later must replace the earlier instance, not be dropped as equal",
        )
    }

    @Test
    fun `every per-session cell starts fresh on the next load`() = runBlocking<Unit> {
        runtime.parsedInfo = VlcParsedInfo(durationMs = 2_000L, trackCount = 1, videoSize = VideoSize(64, 48))
        loadClip()
        val first: FakeVlcPlayer = runtime.player
        engine.seekTo(700L)
        assertEquals(700L, engine.positionMs(), "a seek before the first start is remembered (pendingSeekMs)")
        engine.start()
        first.fire { playing() } // applies the pending seek on the task thread and clears it
        runtime.drainTasks()
        first.fire { finished() }
        assertEquals(2_000L, engine.positionMs(), "the end of the first session (ended, lengthMs)")
        // Left reported as buffering when the session closes: the next session must report it again.
        first.fire { buffering(50f) }

        runtime.parsedInfo = VlcParsedInfo(durationMs = 3_000L, trackCount = 1, videoSize = VideoSize(64, 48))
        loadClip()
        val second: FakeVlcPlayer = runtime.player
        assertTrue(first !== second, "a load opens a new native player")
        assertEquals(0L, engine.positionMs(), "pendingSeekMs, ended and timeMs belong to the old session")
        assertEquals(3_000L, engine.durationMs(), "lengthMs belongs to the new session")
        second.fire { buffering(50f) }

        assertEquals(
            listOf(
                "size=${VideoSize(64, 48)}", "completed", "buffering=true",
                "size=${VideoSize(64, 48)}", "buffering=true",
            ),
            listener.events.filter { it != "buffering=false" },
            "reportedSize and bufferingReported are per session: the same size and buffering are reported again",
        )
    }

    @Test
    fun `buffering and size are reported once per change, also for an equal but distinct size`() = runBlocking<Unit> {
        loadClip()
        val player: FakeVlcPlayer = runtime.player

        player.fire { buffering(10f) }
        player.fire { buffering(20f) }
        player.fire { buffering(100f) }
        player.fire { buffering(100f) }
        player.fire { bufferFormat(32, 24) }
        player.fire { bufferFormat(32, 24) } // a new VideoSize(32, 24): equal, not the same object
        player.fire { bufferFormat(40, 30) }

        assertEquals(
            listOf("buffering=true", "buffering=false", "size=${VideoSize(32, 24)}", "size=${VideoSize(40, 30)}"),
            listener.events.toList(),
        )
    }

    @Test
    fun `the setting written last is the one applied after a storm of writes from many threads`() = runBlocking<Unit> {
        val seed = 7_007L
        loadClip()
        val player: FakeVlcPlayer = runtime.player
        // Before the first start (only stored) and again while playing (each write also applies natively).
        for (phase: String in listOf("stored", "applied")) {
            if (phase == "applied") {
                engine.start()
                player.fire { playing() }
                runtime.drainTasks()
            }
            val go = CountDownLatch(1)
            val threads: List<Thread> = (0 until THREADS).map { index: Int ->
                val random = Random(seed + index)
                Thread {
                    go.await(FakeVlcRuntime.WAIT_SECONDS, TimeUnit.SECONDS)
                    repeat(WRITES) {
                        engine.setSpeed(SPEEDS[random.nextInt(SPEEDS.size)])
                        engine.setVolume(VOLUMES[random.nextInt(VOLUMES.size)])
                    }
                }.apply { isDaemon = true; start() }
            }
            go.countDown()
            threads.forEach { it.join(TimeUnit.SECONDS.toMillis(JOIN_SECONDS)) }
            assertTrue(threads.none { it.isAlive }, "seed $seed, $phase: a writer did not finish in $JOIN_SECONDS s")

            // The same values twice in a row, then the final ones: an equal value written again changes nothing.
            engine.setSpeed(1.5f)
            engine.setVolume(0.25f)
            engine.setSpeed(1.5f)
            engine.setVolume(0.25f)
            if (phase == "stored") {
                engine.start()
                player.fire { playing() }
            }
            runtime.drainTasks()
            assertEquals(1.5f, player.rate(), "seed $seed, $phase: the rate applied last")
            assertEquals(25, player.volume(), "seed $seed, $phase: the volume applied last")
        }
    }

    @Test
    fun `a listener that calls back into the engine from every VLC callback never deadlocks`() = runBlocking<Unit> {
        loadClip()
        engine.start()
        val player: FakeVlcPlayer = runtime.player
        player.fire { playing() }
        runtime.drainTasks()
        listener.reaction = {
            // On VLC's event thread, under listenerLock: every one of these writes or reads a cell.
            engine.setSpeed(2f)
            engine.setVolume(0.5f)
            engine.setLooping(false)
            engine.seekTo(100L)
            engine.positionMs()
            engine.durationMs()
            engine.bufferedPositionMs()
        }

        // Each fire waits at most WAIT_SECONDS and throws a TimeoutException on a hang.
        player.fire { buffering(10f) }
        player.fire { bufferFormat(32, 24) }
        player.fire { buffering(100f) }
        player.fire { finished() }
        runtime.drainTasks()

        assertEquals(
            listOf("buffering=true", "size=${VideoSize(32, 24)}", "buffering=false", "completed"),
            listener.events.toList(),
        )
        assertEquals(2f, player.rate())
        assertEquals(50, player.volume())
    }

    private companion object {
        const val FROZEN_NANOS: Long = 1_000_000_000L
        const val THREADS: Int = 8
        const val WRITES: Int = 200
        const val JOIN_SECONDS: Long = 30L
        val SPEEDS: FloatArray = floatArrayOf(0.5f, 1f, 2f, 4f)
        val VOLUMES: FloatArray = floatArrayOf(0f, -0f, 0.5f, 1f)
    }
}
