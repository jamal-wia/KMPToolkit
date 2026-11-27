package io.github.jamal_wia.kmptoolkit.audio.player.vlcj

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Round 4, unit B, resource-starvation: `isVlcAudioPlayerAvailable()` "Never throws, and remembers a success". Eighty
 * threads start probing at one instant, five times each, while the first answer is still being computed: none may throw
 * (an `UnsatisfiedLinkError` from a racing native load would be the failure), every call gives the same answer as a
 * sequential probe, and the probing threads end.
 */
class VlcProbeStormAdvB4Test {

    @Test
    fun `eighty concurrent probes never throw and all agree`() {
        val barrier = CyclicBarrier(THREADS)
        val failures: ConcurrentLinkedQueue<Throwable> = ConcurrentLinkedQueue()
        val answers: ConcurrentLinkedQueue<Boolean> = ConcurrentLinkedQueue()
        val done = CountDownLatch(THREADS)
        val threads: List<Thread> = List(THREADS) { index: Int ->
            Thread({
                try {
                    barrier.await(BOUND_MS, TimeUnit.MILLISECONDS)
                    repeat(CALLS) { answers += isVlcAudioPlayerAvailable() }
                } catch (failure: Throwable) {
                    failures += failure
                } finally {
                    done.countDown()
                }
            }, "vlc-probe-storm-$index").apply { isDaemon = true }
        }
        threads.forEach { it.start() }
        assertTrue(done.await(BOUND_MS * 3, TimeUnit.MILLISECONDS), "probing threads did not finish (${done.count} left)")
        assertTrue(failures.isEmpty(), "a probe threw: ${failures.firstOrNull()}")
        assertEquals(THREADS * CALLS, answers.size, "control: every call answered")
        val sequential: Boolean = isVlcAudioPlayerAvailable()
        assertTrue(answers.all { it == sequential }, "concurrent probes disagreed with the sequential answer ($sequential): ${answers.groupingBy { it }.eachCount()}")
        threads.forEach { it.join(BOUND_MS) }
        assertTrue(threads.none { it.isAlive }, "a probing thread is still alive")
    }

    private companion object {
        const val THREADS: Int = 80
        const val CALLS: Int = 5
        const val BOUND_MS: Long = 20_000L
    }
}
