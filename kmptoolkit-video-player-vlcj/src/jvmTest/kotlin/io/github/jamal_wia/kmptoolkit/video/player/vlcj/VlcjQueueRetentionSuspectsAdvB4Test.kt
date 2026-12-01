package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.lang.ref.WeakReference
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
 * Round 4, unit B: a cancelled queued resolution "never starts" and must hold nothing. SUSPECT: the queue of the
 * engine's limited-parallelism view keeps every cancelled task (and the source it captured) until a thread frees.
 */
@OptIn(ToolkitInternalApi::class)
class VlcjQueueRetentionSuspectsAdvB4Test {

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

    private fun survivors(references: List<WeakReference<*>>): Int {
        val step = CountDownLatch(1)
        var tries = 0
        while (references.any { it.get() != null } && tries++ < 60) {
            System.gc()
            step.await(50L, TimeUnit.MILLISECONDS)
        }
        return references.count { it.get() != null }
    }

    private fun uniquePath(index: Int): String = String("queued-$index.mp3".toCharArray())

    @Test
    fun `cancelled resolutions queued behind a saturated engine do not stay reachable`() {
        val perEngine: Int = VlcjVideoEngine.RESOLUTIONS_PER_ENGINE
        val gate = CountDownLatch(1)
        val entered = AtomicInteger()
        val holding = AtomicInteger()
        val engine = VlcjVideoEngine(
            vlcArgs = emptyList(),
            discover = { false },
            createRuntime = { FakeVlcRuntime() },
            teardown = inline,
            resolve = { _, _ ->
                entered.incrementAndGet()
                holding.incrementAndGet()
                var tries = 0
                while (tries++ < 3) {
                    try {
                        if (gate.await(BOUND_MS, TimeUnit.MILLISECONDS)) break
                    } catch (_: InterruptedException) {
                        // a blocking stream read does not see the interrupt
                    }
                }
                holding.decrementAndGet()
                ResolvedMedia("x.mp3", emptyList(), isLocal = true, temporaryFile = null)
            },
        )
        val paths: MutableList<WeakReference<String>> = mutableListOf()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val running: List<Deferred<Unit>> = List(perEngine) { index: Int -> scope.async { engine.load(VideoSource.Asset("run-$index.mp3")) } }
            assertTrue(waitUntil { holding.get() == perEngine }, "control: the engine never saturated (${holding.get()})")
            val queued: List<Deferred<Unit>> = List(50) { index: Int ->
                val path: String = uniquePath(index)
                paths += WeakReference(path)
                scope.async { engine.load(VideoSource.Asset(path)) }
            }
            val settle = CountDownLatch(1)
            settle.await(100, TimeUnit.MILLISECONDS)
            assertEquals(perEngine, entered.get(), "control: a queued resolution started")
            queued.forEach { it.cancel() }
            val left: Boolean = runBlocking { withTimeoutOrNull(BOUND_MS) { queued.forEach { it.join() }; true } } ?: false
            assertTrue(left, "cancel hung")
            val aliveWhileSaturated: Int = survivors(paths)
            // control: once the stuck resolutions end the queue drains and nothing in this test pins the strings
            gate.countDown()
            running.forEach { it.cancel() }
            assertTrue(waitUntil { holding.get() == 0 }, "control: the stuck resolutions did not finish")
            val aliveAfterDrain: Int = survivors(paths)
            assertEquals(0, aliveAfterDrain, "control: $aliveAfterDrain strings are pinned by the test itself")
            assertEquals(0, aliveWhileSaturated, "$aliveWhileSaturated of ${paths.size} cancelled queued resolutions are still reachable while the engine is saturated")
        } finally {
            gate.countDown()
            scope.cancel()
            engine.dispose()
        }
    }

    private companion object {
        const val BOUND_MS: Long = 10_000L
    }
}
