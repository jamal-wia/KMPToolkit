package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayer
import io.github.jamal_wia.kmptoolkit.audio.player.AudioPlayerConfig
import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.createAudioPlayer
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngine
import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 5, unit B, character hostile-engine: a video engine that reports from its own thread WHILE HOLDING A
 * LOCK that its `setListener`, `start`, `pause`, `seekTo` and `release` also take, against a real player that is driven
 * from another thread (prepare, play, seek, pause, unload, release).
 *
 * Sentences checked: PlaybackEngine "The listener may be called from any thread, including from inside one of these calls
 * and while the engine holds a lock of its own"; PlaybackEngineListener "Its methods must return without waiting for
 * another thread: an engine may call them while holding a lock of its own, and its release() waits for a call already
 * running". The player and the bridge together must not deadlock with such an engine.
 */
class BridgeLockedReporterAdvB5Test {

    private class LockedVideo : VideoPlaybackEngine {
        private val lock = Any()
        private val listener: AtomicReference<VideoPlaybackEngineListener?> = AtomicReference(null)
        val reports: AtomicInteger = AtomicInteger()

        // low-level-sync: native-callback - test engine modelling a native engine that holds a monitor of its own while it reports
        private fun <T> locked(block: () -> T): T = synchronized(lock, block)

        fun reportUnderLock(kind: Int) {
            locked {
                val l: VideoPlaybackEngineListener = listener.get() ?: return@locked
                reports.incrementAndGet()
                when (kind % 3) {
                    0 -> l.onBufferingChanged(kind % 2 == 0)
                    1 -> l.onCompleted()
                    else -> l.onFailed(IllegalStateException("late failure $kind"))
                }
            }
        }

        override fun setListener(listener: VideoPlaybackEngineListener?) = locked { this.listener.set(listener) }
        override suspend fun load(source: VideoSource) = Unit
        override fun start() = locked { Unit }
        override fun pause() = locked { Unit }
        override fun seekTo(positionMs: Long) = locked { Unit }
        override fun setSpeed(speed: Float) = locked { Unit }
        override fun setVolume(volume: Float) = locked { Unit }
        override fun setLooping(looping: Boolean) = locked { Unit }
        override fun durationMs(): Long = 5_000L
        override fun positionMs(): Long = 1_000L
        override fun bufferedPositionMs(): Long = 0L
        override fun release() = locked { Unit }
        override fun dispose() = locked { Unit }
    }

    @Test
    fun `a reporter that holds the engine lock never deadlocks the player`() {
        val seed = 5_005L
        val random = Random(seed)
        val video = LockedVideo()
        val player: AudioPlayer = createAudioPlayer(
            engine = bridgeOver(video, mapFailure = { it }),
            config = AudioPlayerConfig(loadTimeout = Duration.INFINITE, positionUpdateIntervalMs = 10L),
        )
        val stop = AtomicBoolean(false)
        val reporter = Thread({
            var n = 0
            while (!stop.get()) video.reportUnderLock(n++)
        }, "b5-reporter").also { it.isDaemon = true }
        val finished = CountDownLatch(1)
        val failure: AtomicReference<Throwable?> = AtomicReference(null)
        val worker = Thread({
            try {
                repeat(150) {
                    runBlocking { withTimeout(HANG_BOUND_MS) { player.prepare(AudioSource.Remote("https://example.test/$it.mp3")) } }
                    player.play()
                    repeat(random.nextInt(3)) { player.seekTo(random.nextLong(0L, 4_000L)) }
                    if (random.nextBoolean()) player.pause()
                    if (random.nextInt(4) == 0) player.unload()
                }
            } catch (t: Throwable) {
                failure.set(t)
            } finally {
                finished.countDown()
            }
        }, "b5-worker").also { it.isDaemon = true }
        reporter.start()
        worker.start()
        val done: Boolean = finished.await(60, TimeUnit.SECONDS)
        val dump: String = if (done) "" else worker.stackTrace.joinToString("\n") { "  at $it" }
        try {
            assertTrue(done, "seed $seed: the worker did not finish in 60 s (deadlock?). worker state ${worker.state}\n$dump")
            assertTrue(failure.get() == null, "seed $seed: the workload threw ${failure.get()}")
            assertTrue(video.reports.get() > 50, "control: the reporter delivered only ${video.reports.get()} reports")
            val released = CountDownLatch(1)
            Thread({ player.release(); released.countDown() }, "b5-release").also { it.isDaemon = true }.start()
            assertTrue(released.await(30, TimeUnit.SECONDS), "seed $seed: player.release() did not return while the reporter holds the lock")
        } finally {
            stop.set(true)
            reporter.join(10_000L)
        }
    }
}
