package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Adversarial round 3, unit B, concurrency-storm. Suspect R3-S2: stuck abandoned resolutions of the vlcj video engine
 * occupy the process-wide Dispatchers.IO threads without a bound.
 */
@OptIn(ToolkitInternalApi::class)
class VlcjStarvationSuspectsAdvB3Test {
    // Control re-pinned to the engine bound by advisor ruling round 3 (D-24): IO's size described the pre-fix mechanism.


    private val inline: Executor = Executor { it.run() }

    private fun engineWith(resolve: (VideoSource, ClassLoader) -> ResolvedMedia): VlcjVideoEngine =
        VlcjVideoEngine(
            vlcArgs = emptyList(),
            discover = { false },
            createRuntime = { FakeVlcRuntime() },
            teardown = inline,
            resolve = resolve,
        )

    private fun copyMedia(): ResolvedMedia {
        val file = AssetCopies.create(".mp3")
        return ResolvedMedia(file.absolutePath, emptyList(), isLocal = true, temporaryFile = file)
    }

    /**
     * Abandoned stuck resolutions do not take the process-wide I/O threads: after 72 cancelled loads whose resolution
     * ignores interrupts, a healthy engine in the same process still gets its resolution run (it reaches
     * `discover`, which refuses without libVLC, instead of waiting for a pool thread).
     */
    @Test
    fun `abandoned stuck resolutions do not stop a healthy engine from resolving`() {
        val limit: Int = System.getProperty("kotlinx.coroutines.io.parallelism")?.toIntOrNull()
            ?: maxOf(64, Runtime.getRuntime().availableProcessors())
        val expected: Int = VlcjVideoEngine.RESOLUTIONS_PER_ENGINE
        val gate = CountDownLatch(1)
        val parked = AtomicInteger()
        val stuck: VlcjVideoEngine = engineWith { _, _ ->
            parked.incrementAndGet()
            var tries = 0
            while (tries++ < 3) {
                try {
                    if (gate.await(BOUND_MS, TimeUnit.MILLISECONDS)) break
                } catch (_: InterruptedException) {
                    // a blocking stream read does not see the interrupt
                }
            }
            parked.decrementAndGet()
            copyMedia()
        }
        val healthy: VlcjVideoEngine = engineWith { _, _ -> ResolvedMedia("x.mp3", emptyList(), isLocal = true, temporaryFile = null) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val loads: List<Deferred<Unit>> = List(limit + 8) { index: Int ->
                scope.async { stuck.load(VideoSource.File("stuck-$index")) }
            }
            var tries = 0
            val settle = CountDownLatch(1)
            while (parked.get() < expected && tries++ < SETTLE_TRIES) settle.await(10, TimeUnit.MILLISECONDS)
            assertEquals(expected, parked.get(), "control: the stuck resolutions did not occupy $expected threads")
            settle.await(200, TimeUnit.MILLISECONDS)
            assertEquals(expected, parked.get(), "control: the stuck resolutions exceeded the engine bound $expected")
            loads.forEach { it.cancel() }
            val outcome: Throwable? = runBlocking {
                withTimeoutOrNull(5_000L) { runCatching { healthy.load(VideoSource.File("fine")) }.exceptionOrNull() }
                    ?: TimeoutMarker
            }
            assertTrue(outcome is VlcUnavailableException, "a healthy engine did not get its resolution run: $outcome")
        } finally {
            gate.countDown()
            scope.cancel()
            stuck.dispose()
            healthy.dispose()
        }
    }

    private object TimeoutMarker : RuntimeException("healthy engine load did not return within 5 s")

    private companion object {
        const val BOUND_MS: Long = 10_000L
        const val SETTLE_TRIES: Int = 1_000
    }
}
