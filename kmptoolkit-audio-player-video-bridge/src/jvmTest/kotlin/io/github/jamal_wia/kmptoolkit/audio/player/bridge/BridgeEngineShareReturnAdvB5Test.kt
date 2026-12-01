package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.AudioSource
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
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
 * Adversarial round 5, unit B, character hostile-engine (a class loader that never returns), found by mutant M5: a caller
 * that is cancelled while it waits for a process-wide lookup permit returns the engine permit it already took.
 *
 * Sentence checked (bridge KDoc): "at most 16 threads per engine and 64 per process ... Past the bound a lookup waits in
 * the queue until a thread frees; its caller ends the load by cancelling ..., and a queued lookup that was cancelled never
 * starts and is dropped from the queue at once, with everything it captured". Consequence: after sixteen loads of an
 * engine were cancelled while they queued, the engine still has its whole share of sixteen.
 */
class BridgeEngineShareReturnAdvB5Test {

    /** `park*` names block until their own gate opens, ignoring interrupts. */
    private class GatedLoader : ClassLoader(null) {
        val gates: ConcurrentHashMap<String, CountDownLatch> = ConcurrentHashMap()
        val holding: AtomicInteger = AtomicInteger()
        val queuedEntered: AtomicInteger = AtomicInteger()

        fun gate(name: String): CountDownLatch = gates.computeIfAbsent(name) { CountDownLatch(1) }

        override fun getResource(name: String): URL? {
            if (name.startsWith("queued")) queuedEntered.incrementAndGet()
            holding.incrementAndGet()
            var tries = 0
            while (tries++ < 3) {
                try {
                    if (gate(name).await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)) break
                } catch (_: InterruptedException) {
                    // a blocking call does not see the interrupt
                }
            }
            holding.decrementAndGet()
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

    @Test
    fun `an engine whose queued loads were all cancelled still has its whole share afterwards`() {
        val perEngine: Int = VideoBackedPlaybackEngine.LOOKUPS_PER_ENGINE
        val perProcess: Int = VideoBackedPlaybackEngine.LOOKUPS_PER_PROCESS
        val loader = GatedLoader()
        val stuckEngines: List<PlaybackEngine> = List(perProcess / perEngine) { bridgeOver(ScriptedVideoEngine(), classLoader = loader) }
        val fifth: PlaybackEngine = bridgeOver(ScriptedVideoEngine(), classLoader = loader)
        try {
            runBlocking {
                val stuck: List<Job> = stuckEngines.flatMapIndexed { e: Int, engine: PlaybackEngine ->
                    List(perEngine) { i: Int -> launch(Dispatchers.Default) { engine.load(AudioSource.Asset("park-$e-$i.mp3")) } }
                }
                assertTrue(waitUntil { loader.holding.get() == perProcess }, "control: the process family never filled (${loader.holding.get()})")
                // the fifth engine queues a whole share of loads behind the exhausted process bound, then gives up on all of them
                // Undispatched: each load has reached its wait before the test goes on.
                val queued: List<Job> = List(perEngine) { i: Int ->
                    launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { fifth.load(AudioSource.Asset("queued-$i.mp3")) }
                }
                val settle = CountDownLatch(1)
                settle.await(150, TimeUnit.MILLISECONDS)
                assertEquals(0, loader.queuedEntered.get(), "control: a queued lookup ran while the family was exhausted")
                queued.forEach { it.cancel() }
                assertTrue(withTimeoutOrNull(HANG_BOUND_MS) { queued.forEach { it.join() }; true } ?: false, "cancel hung")
                // sixteen threads of the first engine free up
                repeat(perEngine) { i: Int -> loader.gate("park-0-$i.mp3").countDown() }
                assertTrue(waitUntil { loader.holding.get() == perProcess - perEngine }, "control: the freed threads never returned (${loader.holding.get()})")
                // the fifth engine now takes its whole share of sixteen at once
                val fresh: List<Job> = List(perEngine) { i: Int -> launch(Dispatchers.Default) { fifth.load(AudioSource.Asset("park-fresh-$i.mp3")) } }
                assertTrue(
                    waitUntil { loader.holding.get() == perProcess },
                    "the fifth engine got ${loader.holding.get() - (perProcess - perEngine)} of its $perEngine permits back after its queued loads were cancelled",
                )
                assertEquals(perProcess, loader.holding.get(), "the process bound must never be exceeded")
                loader.gates.values.forEach { it.countDown() }
                (stuck + fresh).forEach { it.cancel() }
            }
        } finally {
            loader.gates.values.forEach { it.countDown() }
            (stuckEngines + fifth).forEach { it.dispose() }
        }
    }
}
