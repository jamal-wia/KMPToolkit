package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Breaker review round 3 of group grp-e (ticket 7.0.0): attacks on the E-3 fix of `VideoBackedPlaybackEngine`
 * (a loader's own `InterruptedException` is mapped, a real cancellation stays a cancellation). PLAN § 3.6.
 */
class VideoBackedPlaybackEngineBreakerR3Test {

    /**
     * The caller is cancelled at the very moment the loader fails with its own `InterruptedException` (the loader
     * cancels the caller, then throws). The caller's cancellation wins: `load` ends as a cancellation and the mapper is
     * never called. Red if the unwrap maps the interrupt before checking whether the caller is still active.
     */
    @Test
    fun `a loader interrupt that coincides with the caller's cancellation stays a cancellation`() = runBlocking {
        val video = ScriptedVideoEngine()
        val caller = CompletableDeferred<Job>()
        val mapperCalls = AtomicInteger()
        val loader = object : ClassLoader(null) {
            override fun getResource(name: String): URL? {
                runBlocking { caller.await() }.cancel()
                throw InterruptedException("loader's own, while the caller is being cancelled")
            }
        }
        val engine: PlaybackEngine = bridgeOver(video, loader, mapFailure = { cause: Throwable ->
            mapperCalls.incrementAndGet()
            Mapped(cause)
        })

        val thrown = AtomicReference<Throwable?>(null)
        withTimeout(HANG_BOUND_MS) {
            val job = async(Dispatchers.Default) {
                thrown.set(runCatching { engine.load(AudioSource.Asset("x.mp3")) }.exceptionOrNull())
            }
            caller.complete(job)
            job.join()
        }
        val outcome: Throwable? = thrown.get()

        assertIs<CancellationException>(outcome, "a cancelled load ended as $outcome")
        assertEquals(0, mapperCalls.get())
        assertTrue(video.loaded.isEmpty())
    }

    /** The loader's own interrupt is mapped on every load, not only the first (no state is left behind). */
    @Test
    fun `a loader's own interrupt is mapped on every load of the same engine`() = runBlocking {
        val video = ScriptedVideoEngine()
        val loader = object : ClassLoader(null) {
            override fun getResource(name: String): URL? = throw InterruptedException("own")
        }
        val engine: PlaybackEngine = bridgeOver(video, loader, listOf("a"))

        repeat(REPEATS) { round: Int ->
            val thrown: Throwable? = runCatching { engine.load(AudioSource.Asset("x.mp3")) }.exceptionOrNull()
            assertIs<Mapped>(thrown, "round=$round: $thrown")
            assertIs<InterruptedException>(thrown.original, "round=$round")
        }
        assertTrue(video.loaded.isEmpty())
    }

    private companion object {
        const val REPEATS: Int = 64
    }
}
