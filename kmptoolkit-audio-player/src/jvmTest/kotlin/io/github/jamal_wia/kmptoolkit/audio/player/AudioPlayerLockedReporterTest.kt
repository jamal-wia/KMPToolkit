package io.github.jamal_wia.kmptoolkit.audio.player

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * The lock-order inversion between an engine that reports while it holds a lock of its own and a player that calls the
 * engine while it holds its own, forced once: the platform thread holds the engine lock, `play()` is parked on it, and only
 * then does the platform thread report. A player that waits for its lock inside the report deadlocks here.
 */
class AudioPlayerLockedReporterTest {

    private class LockedEngine : PlaybackEngine {
        // low-level-sync: native-callback - test engine modelling a native engine that holds a lock of its own while it reports
        val lock: ReentrantLock = ReentrantLock()
        val listener: AtomicReference<PlaybackEngineListener?> = AtomicReference(null)

        private fun <T> locked(block: () -> T): T {
            lock.lock()
            try {
                return block()
            } finally {
                lock.unlock()
            }
        }

        override fun setListener(listener: PlaybackEngineListener?) = locked { this.listener.set(listener) }
        override suspend fun load(source: AudioSource) = Unit
        override fun start() = locked { }
        override fun pause() = locked { }
        override fun seekTo(positionMs: Long) = locked { }
        override fun setSpeed(speed: Float) = locked { }
        override fun setVolume(volume: Float) = locked { }
        override fun setLooping(looping: Boolean) = locked { }
        override fun durationMs(): Long = locked { 10_000L }
        override fun positionMs(): Long = locked { 1_234L }
        override fun release() = locked { }
    }

    @Test
    fun `an engine reporting under its own lock while the player holds its lock never deadlocks`() {
        val engine = LockedEngine()
        val player: AudioPlayer = createAudioPlayer(engine = engine, coroutineContext = Dispatchers.Default)
        runBlocking { player.prepare(AudioSource.Remote("https://example.test/locked.mp3")) }

        val held = CountDownLatch(1)
        val caller: AtomicReference<Thread> = AtomicReference()
        val platform: Thread = thread(isDaemon = true) {
            engine.lock.lock()
            try {
                held.countDown()
                while (caller.get() == null || !engine.lock.hasQueuedThread(caller.get())) Thread.yield()
                engine.listener.get()!!.onCompleted()
            } finally {
                engine.lock.unlock()
            }
        }
        assertTrue(held.await(BOUND_S, TimeUnit.SECONDS), "control: the platform thread holds the engine lock")
        val playing: Thread = thread(isDaemon = true, start = false) { player.play() }
        caller.set(playing)
        playing.start()

        platform.join(BOUND_S * 1_000L)
        playing.join(BOUND_S * 1_000L)
        assertTrue(!platform.isAlive && !playing.isAlive, "deadlock between the engine lock and the player lock")
        player.release()
    }

    private companion object {
        const val BOUND_S: Long = 30L
    }
}
