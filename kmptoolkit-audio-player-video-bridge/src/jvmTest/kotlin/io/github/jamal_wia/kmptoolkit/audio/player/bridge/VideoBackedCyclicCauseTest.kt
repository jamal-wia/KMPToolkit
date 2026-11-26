package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import java.net.URL
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

class VideoBackedCyclicCauseTest {

    /**
     * A class loader that throws a CancellationException whose cause chain is a cycle (and holds no
     * InterruptedException) must not make the bridge walk the chain forever: the load ends, with that exception.
     */
    @Test
    fun `a cyclic cause chain from the loader ends the load instead of spinning`() = runBlocking {
        val first = CancellationException("first")
        val second = CancellationException("second")
        first.initCause(second)
        second.initCause(first)
        val hostile = object : ClassLoader(null) {
            override fun getResource(name: String): URL? = throw first
        }
        val engine: PlaybackEngine = bridgeOver(ScriptedVideoEngine(), hostile)

        // Own daemon thread: a spin must fail the bound, not hang the test JVM.
        val result = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val done = java.util.concurrent.CountDownLatch(1)
        val worker = Thread {
            result.set(runBlocking { runCatching { engine.load(AudioSource.Asset("x.mp3")) }.exceptionOrNull() })
            done.countDown()
        }
        worker.isDaemon = true
        worker.start()
        val finished: Boolean = done.await(BOUND_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        if (!finished) worker.interrupt()
        val ended: Throwable? = if (finished) result.get() else null

        assertNotNull(ended, "the load did not end within $BOUND_MS ms: the cause walk spins on a cycle")
        assertTrue(ended is CancellationException, "expected the loader's cancellation, got $ended")
    }

    private companion object {
        const val BOUND_MS: Long = 10_000L
    }
}
