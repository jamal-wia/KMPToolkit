package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Round 4, unit B, resource-starvation: the temporary copies of a full resolution pool (16 per engine, 64 per process).
 *
 * Sentences: vlcj guide "the copy finishes in the background and its temporary file is deleted", "A queued resolution
 * whose load was cancelled never starts" (so it makes no copy), and the engine's "an abandoned resolution still has to
 * finish and free its temporary copy". Consequence checked here: the copies on disk never exceed the threads that can
 * make them, and none is left once the stuck resolutions end.
 */
@OptIn(ToolkitInternalApi::class)
class VlcjPoolAccountingAdvB4Test {

    private val inline: Executor = Executor { it.run() }

    private fun waitUntil(condition: () -> Boolean): Boolean {
        val settle = CountDownLatch(1)
        var waited = 0L
        while (!condition() && waited < BOUND_MS) {
            settle.await(10, TimeUnit.MILLISECONDS)
            waited += 10
        }
        return condition()
    }

    private fun ownCopiesOnDisk(): Int {
        // timing-hygiene-ignore: TH4 private-dir the library makes its copies in the system temp directory; only this test's own extension is listed, nothing is created or deleted here
        val tmp = File(System.getProperty("java.io.tmpdir"))
        return tmp.listFiles { file: File -> file.name.startsWith("kmptoolkit-video-") && file.name.endsWith(OWN_SUFFIX) }?.size ?: 0
    }

    private class Stuck(val gate: CountDownLatch) {
        val entered: AtomicInteger = AtomicInteger()
        val peakLive: AtomicInteger = AtomicInteger()

        fun resolve(): ResolvedMedia {
            entered.incrementAndGet()
            val file: File = AssetCopies.create(OWN_SUFFIX)
            peakLive.accumulateAndGet(AssetCopies.liveCount, ::maxOf)
            var tries = 0
            while (tries++ < 3) {
                try {
                    if (gate.await(BOUND_MS, TimeUnit.MILLISECONDS)) break
                } catch (_: InterruptedException) {
                    // a blocking stream read does not see the interrupt
                }
            }
            return ResolvedMedia(file.absolutePath, emptyList(), isLocal = true, temporaryFile = file)
        }
    }

    private fun engineOver(resolve: () -> ResolvedMedia): VlcjVideoEngine =
        VlcjVideoEngine(
            vlcArgs = emptyList(),
            discover = { false },
            createRuntime = { FakeVlcRuntime() },
            teardown = inline,
            resolve = { _, _ -> resolve() },
        )

    /**
     * Six engines (more than the process bound can serve) each start 18 stuck copying resolutions and abandon them, a
     * healthy engine is asked 100 times and cancels every time: the copies alive at once never exceed the process bound,
     * the queued healthy resolutions make no copy, and once the stuck ones finish every copy is deleted (registry and
     * disk), also the ones whose callers had gone.
     */
    @Test
    fun `copies of a full pool never exceed the bound and none is left after the stuck resolutions end`() {
        val perEngine: Int = VlcjVideoEngine.RESOLUTIONS_PER_ENGINE
        val perProcess: Int = VlcjVideoEngine.RESOLUTIONS_PER_PROCESS
        val gate = CountDownLatch(1)
        val stuck = Stuck(gate)
        val baselineLive: Int = AssetCopies.liveCount
        val baselineDisk: Int = ownCopiesOnDisk()
        val healthyCopies = AtomicInteger()
        val engines: List<VlcjVideoEngine> = List(perProcess / perEngine + 2) { engineOver(stuck::resolve) }
        val healthy: VlcjVideoEngine = engineOver {
            healthyCopies.incrementAndGet()
            ResolvedMedia("x.mp3", emptyList(), isLocal = true, temporaryFile = null)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val loads: List<Deferred<Unit>> = engines.flatMap { engine: VlcjVideoEngine ->
                List(perEngine + 2) { index: Int -> scope.async { engine.load(VideoSource.File("s$index")) } }
            }
            assertTrue(waitUntil { stuck.entered.get() == perProcess }, "control: the pool never filled (${stuck.entered.get()})")
            val queued: List<Deferred<Unit>> = List(100) { index: Int -> scope.async { healthy.load(VideoSource.File("h$index")) } }
            val settle = CountDownLatch(1)
            settle.await(200, TimeUnit.MILLISECONDS)
            assertEquals(perProcess, stuck.entered.get(), "a resolution beyond the process bound started")
            assertEquals(0, healthyCopies.get(), "a healthy resolution ran while the family was exhausted")
            (loads + queued).forEach { it.cancel() }
            val left: Boolean = runBlocking { withTimeoutOrNull(BOUND_MS) { (loads + queued).forEach { it.join() }; true } } ?: false
            assertTrue(left, "cancel hung")
            assertTrue(AssetCopies.liveCount - baselineLive <= perProcess, "more copies alive than the pool has threads: ${AssetCopies.liveCount - baselineLive}")
            assertEquals(perProcess, ownCopiesOnDisk() - baselineDisk, "control: each stuck resolution should hold exactly one copy on disk")
            gate.countDown()
            assertTrue(waitUntil { AssetCopies.liveCount == baselineLive }, "copies leaked in the registry: ${AssetCopies.liveCount - baselineLive}")
            assertTrue(waitUntil { ownCopiesOnDisk() == baselineDisk }, "copies leaked on disk: ${ownCopiesOnDisk() - baselineDisk}")
            assertEquals(0, healthyCopies.get(), "a cancelled queued resolution of the healthy engine started")
            assertEquals(perProcess, stuck.peakLive.get() - baselineLive, "peak of live copies should equal the pool bound")
        } finally {
            gate.countDown()
            scope.cancel()
            (engines + healthy).forEach { it.dispose() }
        }
    }

    private companion object {
        const val BOUND_MS: Long = 10_000L
        const val OWN_SUFFIX: String = ".b4pool"
    }
}
