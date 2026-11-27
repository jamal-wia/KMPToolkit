package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import java.lang.ref.WeakReference
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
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
 * Round 4, unit B, character resource-starvation + contract-lawyer: the accounting of the shared lookup pool
 * (16 per engine, 64 per process, D-24/D-25).
 *
 * Contract sentences: VideoBackedPlaybackEngine KDoc "at most 16 threads per engine and 64 per process for all bridge
 * engines together ... a queued lookup that was cancelled never starts"; PlaybackEngine "Work it abandons frees its own
 * resources when it finishes".
 */
class BridgeQueueRetentionSuspectsAdvB4Test {

    /**
     * Names decide the outcome: `park*` ignores interrupts until [gate] opens; `throw*` throws a RuntimeException;
     * `error*` a StackOverflowError; `flag*` returns with the interrupt flag set; everything else returns at once.
     */
    private class MixedLoader(val gate: CountDownLatch) : ClassLoader(null) {
        val holding: AtomicInteger = AtomicInteger()
        val highest: AtomicInteger = AtomicInteger()
        val entered: AtomicInteger = AtomicInteger()

        override fun getResource(name: String): URL? {
            entered.incrementAndGet()
            when {
                name.startsWith("park") -> {
                    highest.accumulateAndGet(holding.incrementAndGet(), ::maxOf)
                    var tries = 0
                    while (tries++ < 3) {
                        try {
                            if (gate.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)) break
                        } catch (_: InterruptedException) {
                            // a blocking call does not see the interrupt
                        }
                    }
                    holding.decrementAndGet()
                }
                name.startsWith("throw") -> throw IllegalStateException("loader failure $name")
                name.startsWith("error") -> throw StackOverflowError("loader error $name")
                name.startsWith("flag") -> Thread.currentThread().interrupt()
            }
            return null
        }
    }

    private fun waitUntil(condition: () -> Boolean): Boolean {
        val settle = CountDownLatch(1)
        var waited = 0L
        while (!condition() && waited < HANG_BOUND_MS) {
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

    /** Fresh, unshared path objects, created where no local keeps them alive after return. */
    private fun uniquePath(label: String, index: Int): String = String(("$label-$index.mp3").toCharArray())

    /**
     * A cancelled lookup that never started "never starts" and so holds nothing: the strings it was asked to resolve (and
     * the engine behind its lambda) must not stay reachable from the queue the lookup sat in. A retry loop (skip, prepare
     * again, load timeout) against a saturated engine otherwise grows memory by one retained task per attempt, for as long
     * as the stuck lookups last.
     */
    @Test
    fun `cancelled lookups queued behind a saturated engine do not stay reachable`() {
        val perEngine: Int = VideoBackedPlaybackEngine.LOOKUPS_PER_ENGINE
        val gate = CountDownLatch(1)
        val loader = MixedLoader(gate)
        val engine: PlaybackEngine = bridgeOver(ScriptedVideoEngine(), classLoader = loader)
        val queuedPaths: MutableList<WeakReference<String>> = mutableListOf()
        try {
            runBlocking {
                val parked: List<Job> = List(perEngine) { i: Int ->
                    launch(Dispatchers.Default) { engine.load(AudioSource.Asset(uniquePath("park-run", i))) }
                }
                assertTrue(waitUntil { loader.holding.get() == perEngine }, "control: the engine never saturated (${loader.holding.get()})")
                // Undispatched: each load has reached its wait before the test goes on.
                val queued: List<Job> = List(50) { i: Int ->
                    val path: String = uniquePath("park-queued", i)
                    queuedPaths += WeakReference(path)
                    launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { engine.load(AudioSource.Asset(path)) }
                }
                val settle = CountDownLatch(1)
                settle.await(100, TimeUnit.MILLISECONDS)
                assertEquals(perEngine, loader.entered.get(), "control: a queued lookup started")
                queued.forEach { it.cancel() }
                assertTrue(withTimeoutOrNull(HANG_BOUND_MS) { queued.forEach { it.join() }; true } ?: false, "cancel hung")
                // control: the running (parked) lookups' paths are still reachable from the stuck threads; the check can fail
                val stillStuck: Int = loader.holding.get()
                assertEquals(perEngine, stillStuck, "control: the stuck lookups ended")
                val aliveWhileSaturated: Int = survivors(queuedPaths)
                // control: once the stuck lookups end, the queue drains and nothing in this test pins the strings
                gate.countDown()
                parked.forEach { it.cancel() }
                assertTrue(waitUntil { loader.holding.get() == 0 }, "control: the stuck lookups did not finish")
                val aliveAfterDrain: Int = survivors(queuedPaths)
                assertEquals(0, aliveAfterDrain, "control: $aliveAfterDrain strings are pinned by the test itself")
                assertEquals(0, aliveWhileSaturated, "$aliveWhileSaturated of ${queuedPaths.size} cancelled queued lookups are still reachable while the engine is saturated")
            }
        } finally {
            gate.countDown()
            engine.dispose()
        }
    }
}
