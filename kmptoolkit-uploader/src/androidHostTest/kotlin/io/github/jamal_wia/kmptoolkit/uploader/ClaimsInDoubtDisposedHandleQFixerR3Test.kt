package io.github.jamal_wia.kmptoolkit.uploader

import java.lang.ref.WeakReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Unit Q round 3 fixer, adjacent to the breaker's disposed-handle retention case. `ClaimsInDoubt.onRelease` registers a
 * wake "until the handle is disposed": disposing drops every reference to the callback, from the registry and from the
 * handle, while a live twin registration of an equal callback keeps working and keeps its own callback.
 */
class ClaimsInDoubtDisposedHandleQFixerR3Test {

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

    /** Registers one callback twice (the same instance); returns both handles and a weak reference to the callback. */
    private fun registerTwice(calls: MutableStateFlow<Int>): Triple<DisposableHandle, DisposableHandle, WeakReference<() -> Unit>> {
        val ballast = ByteArray(2048)
        val wake: () -> Unit = {
            ballast.size
            calls.update { it + 1 }
        }
        return Triple(ClaimsInDoubt.onRelease(wake), ClaimsInDoubt.onRelease(wake), WeakReference(wake))
    }

    @Test
    fun disposingOneOfTwoRegistrationsOfTheSameCallbackKeepsTheOtherCallingAndCollectsOnlyAfterBoth() {
        val calls: MutableStateFlow<Int> = MutableStateFlow(0)
        val (first, second, ref) = registerTwice(calls)

        calls.value = 0
        ClaimsInDoubt.announceRelease()
        assertEquals(2, calls.value, "control: both registrations are called")

        first.dispose()
        calls.value = 0
        ClaimsInDoubt.announceRelease()
        assertEquals(1, calls.value, "the disposed registration is no longer called, its twin is")
        assertTrue(!gcUntil { ref.get() == null }, "control: the live twin still holds the callback, so the GC helper does not over-collect")

        second.dispose()
        second.dispose()
        calls.value = 0
        ClaimsInDoubt.announceRelease()
        assertEquals(0, calls.value, "both disposed: nothing is called, a second dispose is harmless")

        // The handles are still held here (used below): the callback must be collectable anyway.
        assertTrue(gcUntil { ref.get() == null }, "callback still reachable through the disposed handles")
        assertEquals(2, listOf(first, second).size, "handles stayed referenced until after the GC check")
    }

    @Test
    fun aHandleDisposedTwiceAfterTheRegistryMovedOnStillReleasesTheCallback() {
        val baseline: Int = ClaimsInDoubt.wakeCount
        val refs: MutableList<WeakReference<() -> Unit>> = ArrayList()
        val kept: MutableList<DisposableHandle> = ArrayList()
        repeat(2) {
            val ballast = ByteArray(1024)
            val wake: () -> Unit = { ballast.size }
            refs += WeakReference(wake)
            kept += ClaimsInDoubt.onRelease(wake)
        }
        assertEquals(baseline + 2, ClaimsInDoubt.wakeCount, "control: both registrations are live")
        kept.forEach { it.dispose() }
        kept.forEach { it.dispose() }
        assertEquals(baseline, ClaimsInDoubt.wakeCount, "every registration ended")
        assertTrue(gcUntil { refs.all { it.get() == null } }, "disposed, retained handles pin ${refs.count { it.get() != null }} of ${refs.size} callbacks")
        assertEquals(2, kept.size)
    }
}
