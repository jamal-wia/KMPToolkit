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
 * Adjacent to round 4 suspect R4-S1 (the fix: a cancelled queued lookup leaves the permits' waiting list).
 * Sentences checked: VideoBackedPlaybackEngine KDoc "a queued lookup that was cancelled never starts and is dropped from the
 * queue at once"; the engine share is returned exactly once per lookup, whichever way it ends.
 */
class BridgeQueueDropFixAdvB4Test {

    private class ParkingLoader(val gate: CountDownLatch) : ClassLoader(null) {
        val entered: AtomicInteger = AtomicInteger()
        val holding: AtomicInteger = AtomicInteger()
        val quick: AtomicInteger = AtomicInteger()

        override fun getResource(name: String): URL? {
            entered.incrementAndGet()
            if (name.startsWith("park")) {
                holding.incrementAndGet()
                var tries = 0
                while (tries++ < 3) {
                    try {
                        if (gate.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)) break
                    } catch (_: InterruptedException) {
                        // a blocking call does not see the interrupt
                    }
                }
                holding.decrementAndGet()
            } else {
                quick.incrementAndGet()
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

    /**
     * Control: the engine really is saturated and the live lookup really waits. Then many cancelled lookups sit in the queue
     * ahead of one live one; freeing a single stuck lookup must start the live one (the cancelled ones took no turn and
     * kept no share), and no cancelled one ever starts.
     */
    @Test
    fun `a freed share goes to the live lookup and never to the cancelled ones ahead of it`() {
        val perEngine: Int = VideoBackedPlaybackEngine.LOOKUPS_PER_ENGINE
        val gate = CountDownLatch(1)
        val loader = ParkingLoader(gate)
        val engine: PlaybackEngine = bridgeOver(ScriptedVideoEngine(), classLoader = loader)
        try {
            runBlocking {
                val parked: List<Job> = List(perEngine) { i: Int ->
                    launch(Dispatchers.Default) { engine.load(AudioSource.Asset("park-$i.mp3")) }
                }
                assertTrue(waitUntil { loader.holding.get() == perEngine }, "control: the engine never saturated")
                // Undispatched: each load has reached its wait before the test goes on.
                val cancelled: List<Job> = List(40) { i: Int ->
                    launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { engine.load(AudioSource.Asset("quick-cancelled-$i.mp3")) }
                }
                val live: Job = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    engine.load(AudioSource.Asset("quick-live.mp3"))
                }
                val settle = CountDownLatch(1)
                settle.await(100, TimeUnit.MILLISECONDS)
                assertEquals(0, loader.quick.get(), "control: a lookup beyond the share started")
                cancelled.forEach { it.cancel() }
                assertTrue(withTimeoutOrNull(HANG_BOUND_MS) { cancelled.forEach { it.join() }; true } ?: false, "cancel hung")
                assertEquals(0, loader.quick.get(), "a cancelled queued lookup started")
                gate.countDown()
                assertTrue(withTimeoutOrNull(HANG_BOUND_MS) { live.join(); parked.forEach { it.join() }; true } ?: false, "loads did not end")
                assertEquals(1, loader.quick.get(), "only the live lookup may have run (the cancelled ones never start)")
            }
        } finally {
            gate.countDown()
            engine.dispose()
        }
    }
}
