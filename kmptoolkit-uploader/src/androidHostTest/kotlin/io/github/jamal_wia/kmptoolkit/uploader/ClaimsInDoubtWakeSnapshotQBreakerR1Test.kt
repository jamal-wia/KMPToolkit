package io.github.jamal_wia.kmptoolkit.uploader

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Unit Q round 1 breaker, Passing controls for the release-wake list of [ClaimsInDoubt] (the `wakes` cell). Contract (KDoc of
 * `ClaimsInDoubt.onRelease`): "Registers [wake] to be called whenever a claim is released ([announceRelease]), until the
 * handle is disposed" - each handle ends its own registration. A raw callback in the list makes disposal match by
 * identity of the callback, so registering one callback instance twice and disposing one handle removes both.
 */
class ClaimsInDoubtWakeSnapshotQBreakerR1Test {

    private val handles: MutableList<DisposableHandle> = ArrayList()
    private val calls: MutableStateFlow<Int> = MutableStateFlow(0)
    private val baseline: Int = ClaimsInDoubt.wakeCount

    @AfterTest
    fun cleanUp() {
        handles.forEach { it.dispose() }
    }

    private fun register(wake: () -> Unit): DisposableHandle = ClaimsInDoubt.onRelease(wake).also { handles += it }

    private fun announced(): Int {
        calls.value = 0
        ClaimsInDoubt.announceRelease()
        return calls.value
    }

    @Test
    fun distinctCallbacksAreIndependentAndDisposingTwiceIsHarmless() {
        val a: DisposableHandle = register { calls.update { it + 1 } }
        register { calls.update { it + 10 } }
        assertEquals(11, announced(), "control: both distinct callbacks run")
        a.dispose()
        a.dispose()
        assertEquals(10, announced(), "only the disposed callback stopped, and a second dispose changed nothing")
    }

    @Test
    fun aWakeThatDisposesItselfAndOneThatRegistersDuringAnnouncementSeeASnapshot() {
        lateinit var selfHandle: DisposableHandle
        val late: () -> Unit = { calls.update { it + 100 } }
        selfHandle = register {
            calls.update { it + 1 }
            selfHandle.dispose()
            register(late)
        }
        assertEquals(1, announced(), "the announcement walks the registrations that existed when it began")
        assertEquals(100, announced(), "the next announcement reaches the callback registered during the first, not the disposed one")
    }
}
