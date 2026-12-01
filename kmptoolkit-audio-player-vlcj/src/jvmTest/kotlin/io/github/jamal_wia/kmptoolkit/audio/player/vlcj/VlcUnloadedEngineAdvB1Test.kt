package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial round 1, unit B, character catalogue. PlaybackEngine contract: "Transport and settings calls tolerate
 * the wrong state and do not throw", "Every method except load returns without waiting for native work",
 * "durationMs and positionMs return 0 when unknown", "release ... must be idempotent and safe after a failed load",
 * "load after release must work". The real engine, before any source and after a failed load, on a machine where the
 * platform may be missing.
 */
class VlcUnloadedEngineAdvB1Test {

    private fun onWorker(block: () -> Unit) {
        val failure = AtomicReference<Throwable?>(null)
        val done = CountDownLatch(1)
        Thread {
            try {
                block()
            } catch (t: Throwable) {
                failure.set(t)
            }
            done.countDown()
        }.also { it.isDaemon = true }.start()
        assertTrue(done.await(HANG_MS, TimeUnit.MILLISECONDS), "a call did not return within $HANG_MS ms")
        assertNull(failure.get(), "a call threw ${failure.get()}")
    }

    private fun exercise(engine: PlaybackEngine) = onWorker {
        engine.start()
        engine.pause()
        engine.seekTo(0L)
        engine.seekTo(Long.MAX_VALUE / 1_000_000L)
        engine.setSpeed(1f)
        engine.setSpeed(engine.supportedSpeedRange.endInclusive)
        engine.setSpeed(engine.supportedSpeedRange.start.coerceAtLeast(Float.MIN_VALUE))
        engine.setVolume(0f)
        engine.setVolume(1f)
        engine.setLooping(true)
        engine.setLooping(false)
        assertEquals(0L, engine.durationMs(), "duration of nothing")
        assertEquals(0L, engine.positionMs(), "position of nothing")
        engine.release()
        engine.release()
    }

    @Test
    fun `an engine with nothing loaded tolerates every transport and settings call`() {
        val engine: PlaybackEngine = vlcjAudioEngine(emptyList(), null, emptyList())
        try {
            exercise(engine)
        } finally {
            engine.release()
            engine.dispose()
        }
    }

    @Test
    fun `after a failed load the same calls are tolerated and a later load fails the same way`() {
        val engine: PlaybackEngine = vlcjAudioEngine(emptyList(), null, emptyList())
        try {
            val missing = AudioSource.File("/nonexistent/kmptoolkit/b1-unloaded.mp3")
            val first: Throwable? = runCatching { runBlocking { withTimeout(HANG_MS) { engine.load(missing) } } }.exceptionOrNull()
            assertTrue(first is java.io.FileNotFoundException, "first load: $first")
            exercise(engine)
            val second: Throwable? = runCatching { runBlocking { withTimeout(HANG_MS) { engine.load(missing) } } }.exceptionOrNull()
            assertTrue(second is java.io.FileNotFoundException, "load after release: $second")
            assertEquals(first.message, second.message, "same failure twice")
        } finally {
            engine.release()
            engine.dispose()
        }
    }
}
