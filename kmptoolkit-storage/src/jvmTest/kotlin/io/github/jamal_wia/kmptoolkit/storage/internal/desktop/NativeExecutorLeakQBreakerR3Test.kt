package io.github.jamal_wia.kmptoolkit.storage.internal.desktop

import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

/**
 * Unit Q round 3 breaker (resource-starvation + lifecycle-chaos) of [NativeExecutor]'s `thread` cell. Contracts (KDoc of the
 * class and `close`): [NativeExecutor.close] ends the one native thread and refuses what is queued, a closed executor makes no
 * thread, and a thread that ended is never counted on. Over 200 create/call/close cycles no native thread may outlive its
 * executor and no executor may stay reachable after its thread ended.
 */
class NativeExecutorLeakQBreakerR3Test {

    private class CountingFactory : ThreadFactory {
        val made: AtomicInteger = AtomicInteger()
        val joined: AtomicInteger = AtomicInteger()
        val threads: MutableList<Thread> = java.util.Collections.synchronizedList(ArrayList())
        override fun newThread(runnable: Runnable): Thread {
            made.incrementAndGet()
            return Thread(runnable, "q-r3-native").apply { isDaemon = true; threads += this }
        }
    }

    private fun gcUntil(condition: () -> Boolean): Boolean {
        val pressure: MutableList<ByteArray> = ArrayList()
        repeat(600) {
            System.gc()
            if (condition()) return true
            runCatching { pressure += ByteArray(4 * 1024 * 1024) }
            if (pressure.size > 8) pressure.clear()
            Thread.yield()
        }
        return condition()
    }

    private fun oneCycle(factory: CountingFactory, keep: Thread, round: Int, refs: MutableList<WeakReference<NativeExecutor>>) = runBlocking {
        val executor = NativeExecutor(factory)
        refs += WeakReference(executor)
        when (round % 4) {
            0 -> assertEquals(7, (withTimeout(20.seconds) { executor.call(null) { 7 } } as NativeOutcome.Completed).value)
            1 -> { /* closed without ever being used: must make no thread */ }
            2 -> { // closed while a call is running: the running call finishes, the thread ends afterwards
                val started = CountDownLatch(1)
                val release = CountDownLatch(1)
                val running = async(Dispatchers.Default) {
                    executor.call(null) { started.countDown(); release.await(20, TimeUnit.SECONDS); 9 }
                }
                assertTrue(started.await(20, TimeUnit.SECONDS), "the call started")
                executor.close()
                release.countDown()
                val outcome = withTimeout(20.seconds) { running.await() }
                assertTrue(outcome is NativeOutcome.Completed || outcome is NativeOutcome.Threw, "round $round: $outcome")
            }
            else -> { // queued behind a running call, then closed: the queued call is refused, not left behind
                val started = CountDownLatch(1)
                val release = CountDownLatch(1)
                val first = async(Dispatchers.Default) {
                    executor.call(null) { started.countDown(); release.await(20, TimeUnit.SECONDS); 1 }
                }
                assertTrue(started.await(20, TimeUnit.SECONDS))
                val second = async(Dispatchers.Default) { executor.call(null) { 2 } }
                while (executor.pendingCalls < 2) kotlinx.coroutines.yield()
                executor.close()
                val refused = withTimeout(20.seconds) { second.await() }
                assertIs<NativeOutcome.Threw>(refused, "round $round: the queued call of a closed executor is refused")
                release.countDown()
                withTimeout(20.seconds) { first.await() }
            }
        }
        executor.close()
        executor.close() // idempotent
        val madeBefore: Int = factory.made.get()
        val after = withTimeout(20.seconds) { executor.call(null) { 5 } }
        assertIs<NativeOutcome.Threw>(after, "round $round: a call on a closed executor is refused")
        assertEquals(madeBefore, factory.made.get(), "round $round: a closed executor made another thread")
        // Joined and forgotten right here: the test must not be what keeps an executor reachable through its dead thread.
        val mine: List<Thread> = synchronized(factory.threads) { factory.threads.filter { it !== keep }.also { factory.threads.removeAll(it.toSet()) } }
        mine.forEach { it.join(20_000) }
        val alive: List<String> = mine.filter { it.isAlive }.map { it.name }
        assertEquals(emptyList(), alive, "round $round: native threads outlived their closed executor")
        factory.joined.addAndGet(mine.size)
    }

    @Test
    fun executorsClosedInEveryStateLeaveNoLiveThreadAndNoReachableExecutor() {
        val factory = CountingFactory()
        val refs: MutableList<WeakReference<NativeExecutor>> = ArrayList()
        // Control: an open executor that served a call holds a live thread, so the liveness check can fail.
        val open = NativeExecutor(factory)
        runBlocking { assertEquals(3, (open.call(null) { 3 } as NativeOutcome.Completed).value) }
        val controlThread: Thread = assertNotNull(factory.threads.singleOrNull())
        assertTrue(controlThread.isAlive, "control: the open executor's thread is alive")

        repeat(4) { oneCycle(factory, controlThread, it, refs) } // one executor per state it can be closed in

        assertTrue(factory.joined.get() >= 3 && factory.made.get() >= 4, "control: threads were really made and joined (${factory.joined.get()})")
        assertTrue(controlThread.isAlive, "control: the unclosed executor's thread is untouched")
        assertTrue(gcUntil { refs.all { it.get() == null } }, "closed executors still reachable: ${refs.count { it.get() != null }} of ${refs.size}")
        open.close()
        controlThread.join(20_000)
        assertFalse(controlThread.isAlive, "closing the control executor ended its thread")
    }
}
