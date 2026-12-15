package io.github.jamal_wia.kmptoolkit.storage.internal.desktop.ffm

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.lang.management.ManagementFactory
import java.lang.reflect.Constructor
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Breaker round 1 of group sync-4 (ticket 7.0.0, plans/volatile-replacement.md § 2.5 ST-2 as corrected by ruling 4): attacks on the
 * libsecret `secret_backend_get` callback state after its `@Volatile fired` became a `MutableStateFlow<Boolean>` cell with plain
 * `backend` and `failure` fields written before it.
 *
 * Contract (FfmSecretService.BackendWait KDoc, ruling 4): the callback runs inside an FFM upcall, so it must never let anything escape
 * (an exception escaping an upcall ends the JVM) and must allocate nothing after the `finish` call returned (an `OutOfMemoryError`
 * thrown there would escape it); a failure of `finish` is recorded and rethrown by the caller outside the upcall; a second delivery
 * does nothing; the plain `backend` and `failure` are published to the polling thread through the false-to-true write of `fired`.
 *
 * The callback object is driven directly (reflection on the private class, the same object the production upcall stub binds), with a
 * `finish` stand-in that is a plain Java method: then the only code between the end of `finish` and the end of `onReady` is the
 * binding's own, and the per-thread allocation counter measures exactly that window. No real libsecret here (Linux only).
 *
 * Mutation by reading: an immutable outcome object built in the callback (the plan's original `BackendOutcome`), a boxed or wrapped
 * value in the cell, or any allocation after `finish` turns the first test red; dropping the `catch` turns the second red (an
 * `InvocationTargetException` here, a JVM crash in the upcall); dropping `if (fired) return` turns the third red (finish called twice);
 * writing `fired` before `backend`/`failure`, or a cell write that does not store (an equal-value no-op), can make the fourth red on a
 * weakly ordered CPU (the poller sees `fired` and a stale `NULL` backend or `null` failure).
 */
class FfmSecretServiceBackendWaitS4BreakerR1Test {

    private val arena: Arena = Arena.ofShared()
    private val answer: MemorySegment = arena.allocate(16)
    private val errorSlot: MemorySegment = arena.allocate(8)
    private val callbackResult: MemorySegment = arena.allocate(16)

    @AfterTest
    fun tearDown() {
        arena.close()
    }

    private val threads: com.sun.management.ThreadMXBean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private val waitClass: Class<*> =
        Class.forName("io.github.jamal_wia.kmptoolkit.storage.internal.desktop.ffm.FfmSecretService\$BackendWait")
    private val construct: Constructor<*> =
        waitClass.getDeclaredConstructor(Downcall::class.java, MemorySegment::class.java).apply { isAccessible = true }
    private val onReady: Method =
        waitClass.getDeclaredMethod("onReady", MemorySegment::class.java, MemorySegment::class.java, MemorySegment::class.java)
            .apply { isAccessible = true }
    private val getFired: Method = waitClass.getDeclaredMethod("getFired").apply { isAccessible = true }
    private val getBackend: Method = waitClass.getDeclaredMethod("getBackend").apply { isAccessible = true }
    private val getFailure: Method = waitClass.getDeclaredMethod("getFailure").apply { isAccessible = true }

    /**
     * The `secret_backend_get_finish` stand-in. Records the thread's allocated bytes as its very last action (after that only the
     * binding's code runs until `onReady` returns), then answers [answer] or throws [thrown]. [allocateAfterMark] is the control:
     * it allocates inside the measured window so the meter is shown to see an allocation there.
     */
    class Finish(
        private val meter: com.sun.management.ThreadMXBean,
        private val answer: MemorySegment,
        private val thrown: Throwable?,
        private val allocateAfterMark: Boolean = false,
    ) {
        var calls: Int = 0
            private set
        var markBytes: Long = -1L
            private set
        var sink: ByteArray? = null
            private set

        @Suppress("unused", "UNUSED_PARAMETER")
        fun finish(result: MemorySegment, error: MemorySegment): MemorySegment {
            calls++
            val failure: Throwable? = thrown
            markBytes = meter.currentThreadAllocatedBytes
            if (allocateAfterMark) sink = ByteArray(CONTROL_BYTES)
            if (failure != null) throw failure
            return answer
        }
    }

    private fun downcall(finish: Finish): Downcall = Downcall(
        "secret_backend_get_finish",
        MethodHandles.lookup()
            .findVirtual(
                Finish::class.java, "finish",
                MethodType.methodType(MemorySegment::class.java, MemorySegment::class.java, MemorySegment::class.java),
            ).bindTo(finish),
    )

    private fun newWait(finish: Finish): Any = construct.newInstance(downcall(finish), errorSlot)

    /** Delivers the callback once and answers the bytes the thread allocated between the end of `finish` and the end of `onReady`. */
    private fun deliverMeasured(wait: Any, finish: Finish): Long {
        try {
            onReady.invoke(wait, MemorySegment.NULL, callbackResult, MemorySegment.NULL)
        } catch (escaped: InvocationTargetException) {
            fail("an exception escaped the backend callback (in an upcall this ends the JVM): ${escaped.targetException}")
        }
        val after: Long = threads.currentThreadAllocatedBytes
        assertTrue(finish.markBytes >= 0L, "finish was never called")
        return after - finish.markBytes
    }

    @Test
    fun `the backend callback allocates nothing after finish returned, on the first delivery and on every later one`() {
        assertTrue(threads.isThreadAllocatedMemorySupported && threads.isThreadAllocatedMemoryEnabled, "precondition: the JVM counts allocated bytes")
        // Control: the meter sees an allocation made in exactly this window.
        val control = Finish(threads, answer, null, allocateAfterMark = true)
        val controlBytes: Long = deliverMeasured(newWait(control), control)
        assertTrue(controlBytes >= CONTROL_BYTES, "control: an allocation of $CONTROL_BYTES bytes in the window measured $controlBytes")

        // Success deliveries only: when finish THROWS, the exception unwinds through the binding's call frames (Downcall's varargs,
        // invokeWithArguments) and a compiled frame on that path may be deoptimized, which re-materializes its scalar-replaced objects
        // on the Java heap (seen: 184 bytes once in a few hundred throws). That is the JVM's unwinding, the same before and after the
        // cell, and not code of the callback; the failure path is pinned for "no escape" by the next test instead.
        // A delivery that measured bytes is delivered again on a fresh object, up to RETRIES times: code of the callback that
        // allocates does so on every delivery, whereas the JVM's own work inside the window (a deoptimization that
        // re-materializes a scalar-replaced object when the JIT replaces a compiled frame, seen once as 896 bytes in delivery 36)
        // happens once per compiled method and is gone on the next delivery. The verdict is therefore the least of the tries,
        // never one lucky or unlucky sample, and the control above shows that the meter sees a real allocation.
        val firstBytes: MutableList<Long> = ArrayList()
        for (iteration: Int in 0 until DELIVERIES) {
            var least: Long = Long.MAX_VALUE
            var wait: Any? = null
            var tries: Int = 0
            while (least != 0L && tries < RETRIES) {
                val finish = Finish(threads, answer, null)
                val delivered: Any = newWait(finish)
                least = minOf(least, deliverMeasured(delivered, finish))
                wait = delivered
                tries++
            }
            if (iteration < 3) firstBytes += least
            assertEquals(
                0L, least,
                "delivery $iteration: the callback allocated $least bytes after finish returned on each of $tries tries (first deliveries: " +
                    "$firstBytes); an OutOfMemoryError there escapes the upcall and ends the JVM (ruling 4)",
            )
            assertEquals(true, getFired.invoke(wait), "delivery $iteration: fired is not set")
        }
    }

    @Test
    fun `an Error thrown by finish is recorded and the callback still returns normally with fired set`() {
        val thrown = OutOfMemoryError("finish failed (breaker sync-4 R1)")
        val finish = Finish(threads, answer, thrown)
        val wait: Any = newWait(finish)
        try {
            onReady.invoke(wait, MemorySegment.NULL, callbackResult, MemorySegment.NULL)
        } catch (escaped: InvocationTargetException) {
            fail("the Error escaped the callback (in an upcall this ends the JVM): ${escaped.targetException}")
        }
        assertEquals(true, getFired.invoke(wait), "fired must be set on the failure path too, or the caller spins on a context nothing wakes")
        assertSame(thrown, getFailure.invoke(wait), "the failure must be the very Error finish threw, for the caller to rethrow")
        assertEquals(MemorySegment.NULL, getBackend.invoke(wait), "no backend on the failure path")
    }

    @Test
    fun `a second delivery of the callback neither calls finish again nor changes the recorded answer`() {
        val finish = Finish(threads, answer, null)
        val wait: Any = newWait(finish)
        onReady.invoke(wait, MemorySegment.NULL, callbackResult, MemorySegment.NULL)
        onReady.invoke(wait, MemorySegment.NULL, callbackResult, MemorySegment.NULL)
        assertEquals(1, finish.calls, "finish ran twice: the GAsyncResult is valid only during the first callback")
        assertEquals(answer, getBackend.invoke(wait), "the second delivery changed the answer")
        assertNull(getFailure.invoke(wait), "the second delivery recorded a failure")
    }

    /**
     * The plain `backend` and `failure` reach a thread that saw `fired` turn true. Each request is handed to the poller BEFORE its
     * callback runs, so only the write of `fired` can publish the two plain fields. Alternating success and failure requests.
     */
    @Test
    fun `a poller on another thread that sees fired also sees the backend or the failure written before it`() {
        val failure = IllegalStateException("finish failed (breaker sync-4 R1 publication)")
        val handed: MutableStateFlow<Pair<Int, Any>?> = MutableStateFlow(null)
        val acknowledged: MutableStateFlow<Int> = MutableStateFlow(-1)
        val problem: MutableStateFlow<String?> = MutableStateFlow(null)
        val stop: MutableStateFlow<Boolean> = MutableStateFlow(false)

        val poller = Thread({
            var expected = 0
            while (expected < PUBLICATIONS && !stop.value) {
                val request: Pair<Int, Any> = handed.value?.takeIf { it.first == expected } ?: continue
                val wait: Any = request.second
                while (getFired.invoke(wait) != true) {
                    if (stop.value) return@Thread
                    Thread.onSpinWait()
                }
                val backend: Any? = getBackend.invoke(wait)
                val recorded: Any? = getFailure.invoke(wait)
                val failing: Boolean = expected % 2 == 1
                val consistent: Boolean = if (failing) recorded === failure else recorded == null && backend == answer
                if (!consistent) {
                    problem.compareAndSet(null, "request $expected (${if (failing) "failure" else "success"}): fired was seen with backend=$backend failure=$recorded")
                }
                acknowledged.value = expected
                expected++
            }
        }, "sync4-breaker-poller").apply { isDaemon = true }

        val writer = Thread({
            for (index: Int in 0 until PUBLICATIONS) {
                val finish = Finish(threads, answer, if (index % 2 == 1) failure else null)
                val wait: Any = newWait(finish)
                handed.value = index to wait
                onReady.invoke(wait, MemorySegment.NULL, callbackResult, MemorySegment.NULL)
                while (acknowledged.value != index) {
                    if (stop.value) return@Thread
                    Thread.onSpinWait()
                }
            }
        }, "sync4-breaker-writer").apply { isDaemon = true }

        poller.start()
        writer.start()
        writer.join(TimeUnit.SECONDS.toMillis(HANG_BOUND_SECONDS))
        poller.join(TimeUnit.SECONDS.toMillis(HANG_BOUND_SECONDS))
        val hung: Boolean = writer.isAlive || poller.isAlive
        stop.value = true
        if (hung) fail("the publication storm did not finish within $HANG_BOUND_SECONDS s (acknowledged ${acknowledged.value} of $PUBLICATIONS)")
        problem.value?.let { fail(it) }
        assertEquals(PUBLICATIONS - 1, acknowledged.value, "control: every request was polled")
    }

    private companion object {
        const val CONTROL_BYTES: Int = 4_096
        const val DELIVERIES: Int = 20_000
        const val RETRIES: Int = 5
        const val PUBLICATIONS: Int = 20_000
        const val HANG_BOUND_SECONDS: Long = 60L
    }
}
