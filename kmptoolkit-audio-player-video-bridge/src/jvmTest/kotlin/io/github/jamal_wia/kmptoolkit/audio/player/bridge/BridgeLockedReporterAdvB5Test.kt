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
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 5, unit B, character hostile-engine: a video engine that reports from its own thread WHILE HOLDING A
 * LOCK that its `setListener`, `start`, `pause`, `seekTo` and `release` also take, against a real player that is driven
 * from another thread. The inversion is forced once: the reporter holds the engine lock,
 * `play()` is parked on it, and only then does the reporter report.
 *
 * Sentences checked: PlaybackEngine "The listener may be called from any thread, including from inside one of these calls
 * and while the engine holds a lock of its own"; PlaybackEngineListener "Its methods must return without waiting for
 * another thread: an engine may call them while holding a lock of its own, and its release() waits for a call already
 * running". The player and the bridge together must not deadlock with such an engine.
 */
class BridgeLockedReporterAdvB5Test {

    private class LockedVideo : VideoPlaybackEngine {
        // low-level-sync: native-callback - test engine modelling a native engine that holds a lock of its own while it reports
        val lock: ReentrantLock = ReentrantLock()
        private val listener: AtomicReference<VideoPlaybackEngineListener?> = AtomicReference(null)

        private fun <T> locked(block: () -> T): T {
            lock.lock()
            try {
                return block()
            } finally {
                lock.unlock()
            }
        }

        fun reportCompleted() {
            listener.get()!!.onCompleted()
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
        val video = LockedVideo()
        val player: AudioPlayer = createAudioPlayer(
            engine = bridgeOver(video, mapFailure = { it }),
            config = AudioPlayerConfig(loadTimeout = Duration.INFINITE),
        )
        runBlocking { withTimeout(BOUND_MS) { player.prepare(AudioSource.Remote("https://example.test/locked.mp3")) } }

        val held = CountDownLatch(1)
        val caller: AtomicReference<Thread?> = AtomicReference(null)
        val reporter: Thread = thread(isDaemon = true) {
            video.lock.lock()
            try {
                held.countDown()
                while (caller.get().let { it == null || !video.lock.hasQueuedThread(it) }) Thread.yield()
                video.reportCompleted()
            } finally {
                video.lock.unlock()
            }
        }
        assertTrue(held.await(BOUND_MS, TimeUnit.MILLISECONDS), "control: the reporter holds the engine lock")
        val playing: Thread = thread(isDaemon = true, start = false) { player.play() }
        caller.set(playing)
        playing.start()

        reporter.join(BOUND_MS)
        playing.join(BOUND_MS)
        assertTrue(!reporter.isAlive && !playing.isAlive, "deadlock between the engine lock and the player lock")
        player.release()
    }

    private companion object {
        const val BOUND_MS: Long = 30_000L
    }
}
