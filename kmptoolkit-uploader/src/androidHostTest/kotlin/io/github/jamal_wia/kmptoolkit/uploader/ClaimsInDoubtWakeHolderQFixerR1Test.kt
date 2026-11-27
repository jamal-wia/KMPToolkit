package io.github.jamal_wia.kmptoolkit.uploader

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Unit Q round 1 fixer, adjacent to the breaker's shared-callback case for the release-wake list of [ClaimsInDoubt]:
 * wake callbacks that are `equals()` to each other, and a wake whose `equals` throws, each keep a registration of their
 * own: a handle ends its own registration and no foreign `equals` runs.
 */
class ClaimsInDoubtWakeHolderQFixerR1Test {

    private class EqualWake(val calls: MutableStateFlow<Int>) : () -> Unit {
        override fun invoke() {
            calls.update { it + 1 }
        }

        override fun equals(other: Any?): Boolean = other is EqualWake
        override fun hashCode(): Int = 1
    }

    private class ThrowingEqualsWake(val calls: MutableStateFlow<Int>) : () -> Unit {
        override fun invoke() {
            calls.update { it + 1 }
        }

        override fun equals(other: Any?): Boolean = throw IllegalStateException("equals of a consumer wake")
        override fun hashCode(): Int = 3
    }

    private val handles: MutableList<DisposableHandle> = ArrayList()
    private val calls: MutableStateFlow<Int> = MutableStateFlow(0)
    private val baseline: Int = ClaimsInDoubt.wakeCount

    @AfterTest
    fun cleanUp() {
        handles.forEach { it.dispose() }
    }

    private fun announced(): Int {
        calls.value = 0
        ClaimsInDoubt.announceRelease()
        return calls.value
    }

    @Test
    fun equalButDistinctWakesAreTwoRegistrationsWithTheirOwnHandles() {
        val first: DisposableHandle = ClaimsInDoubt.onRelease(EqualWake(calls)).also { handles += it }
        ClaimsInDoubt.onRelease(EqualWake(calls)).also { handles += it }
        assertEquals(2, announced(), "control: both equal wakes are called")

        first.dispose()

        assertEquals(baseline + 1, ClaimsInDoubt.wakeCount, "the first handle removed only its own entry")
        assertEquals(1, announced(), "the second wake is still called")
    }

    @Test
    fun aWakeWhoseEqualsThrowsIsRegisteredCalledAndDisposed() {
        val hostile: DisposableHandle = ClaimsInDoubt.onRelease(ThrowingEqualsWake(calls)).also { handles += it }
        val other: DisposableHandle = ClaimsInDoubt.onRelease(EqualWake(calls)).also { handles += it }
        assertEquals(2, announced(), "control: both are called")

        other.dispose()
        assertEquals(1, announced(), "disposing another registration does not run the hostile wake's equals")
        hostile.dispose()

        assertEquals(baseline, ClaimsInDoubt.wakeCount, "the hostile registration is removed")
        assertEquals(0, announced(), "nothing is called after both handles are disposed")
    }
}
