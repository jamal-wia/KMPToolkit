package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Adversarial round 3, unit B, concurrency-storm. Every cancelled asset load whose class loader ignores interrupts
 * leaves its lookup parked on a thread of the process-wide `Dispatchers.IO`, and nothing bounds how many.
 *
 * Contract sentences: PlaybackEngine KDoc "Work it abandons frees its own resources when it finishes" and the
 * promise that one engine's trouble stays its own: a healthy engine in the same process, with a healthy class loader,
 * must still load ("load honors cancellation and returns promptly ... whatever the native side does": the fix for
 * S1/S2 is allowed to abandon work, not to take the host application's I/O threads with it).
 */
class BridgeStarvationSuspectsAdvB3Test {
    // Control re-pinned to the engine bound by advisor ruling round 3 (D-24): IO's size described the pre-fix mechanism.


    private fun ioLimit(): Int =
        System.getProperty("kotlinx.coroutines.io.parallelism")?.toIntOrNull()
            ?: maxOf(64, Runtime.getRuntime().availableProcessors())

    /** A hung class loader whose retries (cancel, prepare again) park one thread each; a healthy engine must still load. */
    @Test
    fun `abandoned lookups of a hung loader do not stop a healthy engine from loading`() {
        val limit: Int = ioLimit()
        val expected: Int = VideoBackedPlaybackEngine.LOOKUPS_PER_ENGINE
        val gate = CountDownLatch(1)
        val parked = AtomicInteger()
        val hung = object : ClassLoader(null) {
            override fun getResource(name: String): URL? {
                parked.incrementAndGet()
                var tries = 0
                while (tries++ < 3) {
                    try {
                        if (gate.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)) break
                    } catch (_: InterruptedException) {
                        // a blocking socket or file system call does not see the interrupt
                    }
                }
                parked.decrementAndGet()
                return null
            }
        }
        val healthyDir = privateDir()
        try {
            healthyDir.writeResource("tone.mp3")
            val stuck: PlaybackEngine = bridgeOver(ScriptedVideoEngine(), classLoader = hung)
            val video = ScriptedVideoEngine()
            val healthy: PlaybackEngine = bridgeOver(video, classLoader = isolatedLoader(healthyDir))
            runBlocking {
                // Undispatched: each load has reached its wait before the test goes on.
                val jobs: List<Job> = List(limit + 8) { index: Int ->
                    launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { stuck.load(AudioSource.Asset("retry$index.mp3")) }
                }
                val settle = CountDownLatch(1)
                var waited = 0L
                while (parked.get() < expected && waited < HANG_BOUND_MS) {
                    settle.await(20, TimeUnit.MILLISECONDS)
                    waited += 20
                }
                assertEquals(expected, parked.get(), "control: the hung loader did not occupy $expected threads")
                settle.await(200, TimeUnit.MILLISECONDS)
                assertEquals(expected, parked.get(), "control: the hung loader exceeded the engine bound $expected")
                jobs.forEach { it.cancel() }
                assertTrue(withTimeoutOrNull(HANG_BOUND_MS) { jobs.forEach { it.join() }; true } ?: false, "cancel hung")
                val loaded: Boolean = withTimeoutOrNull(5_000L) {
                    healthy.load(AudioSource.Asset("tone.mp3"))
                    true
                } ?: false
                assertTrue(loaded, "a healthy engine could not even look up its asset while $limit lookups of another engine were parked")
                assertEquals(1, video.loaded.size)
            }
        } finally {
            gate.countDown()
            healthyDir.deleteRecursively()
        }
    }
}
