package io.github.jamal_wia.kmptoolkit.video.player.javafx

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Unit V round 2, concurrency-storm: [FxQueue]'s ordering rule with a real thread as the FX thread and several real
 * producer threads (the unit tests of the rule use one thread and a manual queue).
 *
 * Contract sentence (KDoc of [FxQueue]): "a block handed over runs after every block queued before it, whichever thread
 * handed it over. Inline when the caller is already on the FX thread and nothing is queued; queued behind the rest
 * otherwise." Formally: if `post` of A returned before `post` of B was called (a global atomic stamp taken after the
 * one call and before the other), A runs before B, also for blocks that FX-thread blocks hand over themselves (which
 * run inline when nothing is queued).
 */
class FxQueueStormAdvV2Test {

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "advv2-fx").apply { isDaemon = true } }
    private val fxThread: AtomicReference<Thread?> = AtomicReference(null)
    private val queue: FxQueue = FxQueue(
        runLater = { block -> executor.execute(block) },
        isFxThread = { Thread.currentThread() === fxThread.get() },
        onEdge = { },
    )
    private val stamps = AtomicLong(0L)

    @AfterTest
    fun tearDown() {
        executor.shutdownNow()
    }

    private class Record(val id: Int, var start: Long = 0L, var end: Long = 0L, var ranAt: Int = -1)

    @Test
    fun `a block handed over after another returned never runs before it whichever threads and inline paths are involved`() {
        executor.submit { fxThread.set(Thread.currentThread()) }.get(WAIT_S, TimeUnit.SECONDS)
        val records: MutableList<Record> = CopyOnWriteArrayList()
        val runOrder: AtomicInteger = AtomicInteger(0)
        val remaining = CountDownLatch(PRODUCERS * PER_PRODUCER + PRODUCERS * PER_PRODUCER / NESTED_EVERY)
        val go = CountDownLatch(1)
        val ids = AtomicInteger(0)

        fun submit(parent: Boolean) {
            val record = Record(ids.getAndIncrement())
            records += record
            val body: () -> Unit = {
                record.ranAt = runOrder.getAndIncrement()
                if (parent) {
                    // an FX-thread block that hands over a block itself: inline when nothing is queued
                    val child = Record(ids.getAndIncrement())
                    records += child
                    child.start = stamps.incrementAndGet()
                    queue.post {
                        child.ranAt = runOrder.getAndIncrement()
                        remaining.countDown()
                    }
                    child.end = stamps.incrementAndGet()
                }
                remaining.countDown()
            }
            record.start = stamps.incrementAndGet()
            queue.post(body)
            record.end = stamps.incrementAndGet()
        }

        val producers: List<Thread> = (0 until PRODUCERS).map { p ->
            thread(name = "advv2-producer-$p", isDaemon = true) {
                go.await(WAIT_S, TimeUnit.SECONDS)
                repeat(PER_PRODUCER) { k -> submit(parent = k % NESTED_EVERY == 0) }
            }
        }
        go.countDown()
        producers.forEach { it.join(WAIT_S * 1_000L) }
        assertTrue(remaining.await(WAIT_S, TimeUnit.SECONDS), "control: not every block ran (${remaining.count} left)")
        val all: List<Record> = records.toList()
        assertTrue(all.all { it.ranAt >= 0 }, "control: a block never ran")
        assertTrue(all.map { it.ranAt }.toSet().size == all.size, "control: two blocks share a run position")

        // For every block B: no block that ran later than B may have returned from post before B's post was called.
        val byRun: List<Record> = all.sortedBy { it.ranAt }
        val suffixMinEnd = LongArray(byRun.size + 1) { Long.MAX_VALUE }
        for (i in byRun.indices.reversed()) suffixMinEnd[i] = minOf(suffixMinEnd[i + 1], byRun[i].end)
        val violations: MutableList<String> = mutableListOf()
        for (i in byRun.indices) {
            if (suffixMinEnd[i + 1] < byRun[i].start) violations += "block ${byRun[i].id} (start ${byRun[i].start}) ran before a block that had been handed over completely earlier (end ${suffixMinEnd[i + 1]})"
        }
        assertEquals(emptyList(), violations.take(5), "the ordering rule was broken ${violations.size} times in ${all.size} blocks")
        assertTrue(all.count { it.id >= 0 } > PRODUCERS * PER_PRODUCER, "control: no nested block was handed over from the FX thread")
    }

    private companion object {
        const val WAIT_S: Long = 30L
        const val PRODUCERS: Int = 4
        const val PER_PRODUCER: Int = 3_000
        const val NESTED_EVERY: Int = 3
    }
}
