package io.github.jamal_wia.kmptoolkit.audio.player.bridge

import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngine
import io.github.jamal_wia.kmptoolkit.audio.player.PlaybackEngineListener
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Adversarial round 1, unit B (breaker b-r1, character catalogue): `PlaybackEngine.setListener` "replacing any previous one",
 * under a natural storm of concurrent calls (no gate). After the storm, the forwarder the video engine holds must
 * be live: exactly one of the listeners hears a completion.
 */
class BridgeStormAdvB1Test {

    private class Counting : PlaybackEngineListener {
        val completed: AtomicInteger = AtomicInteger()
        override fun onCompleted() {
            completed.incrementAndGet()
        }
        override fun onFailed(cause: Throwable) = Unit
        override fun onBufferingChanged(isBuffering: Boolean) = Unit
    }

    @Test
    fun `a storm of concurrent setListener calls leaves a live listener installed`() {
        val rounds = 300
        var silent = 0
        repeat(rounds) { round: Int ->
            val video = ScriptedVideoEngine()
            val engine: PlaybackEngine = bridgeOver(video)
            val listeners: List<Counting> = List(4) { Counting() }
            val barrier = CyclicBarrier(listeners.size)
            val done = CountDownLatch(listeners.size)
            listeners.forEach { listener: Counting ->
                Thread {
                    barrier.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)
                    repeat(200) { engine.setListener(listener) }
                    done.countDown()
                }.start()
            }
            assertTrue(done.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "round $round hang")
            video.current!!.onCompleted()
            if (listeners.sumOf { it.completed.get() } == 0) silent++
        }
        assertEquals(0, silent, "$silent of $rounds storms ended with an installed forwarder that nobody hears")
    }
}
