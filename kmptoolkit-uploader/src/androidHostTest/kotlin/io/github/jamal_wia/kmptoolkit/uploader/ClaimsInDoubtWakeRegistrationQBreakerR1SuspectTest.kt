// SUSPECT file, not committed. Copy to kmptoolkit-uploader/src/androidHostTest/kotlin/io/github/jamal_wia/kmptoolkit/uploader/ClaimsInDoubtWakeRegistrationQBreakerR1SuspectTest.kt
// then, from the worktree: ANDROID_HOME=$HOME/Library/Android/sdk timeout 300 ./gradlew --console=plain :kmptoolkit-uploader:testAndroidHostTest --tests '*ClaimsInDoubtWakeRegistrationQBreakerR1SuspectTest' --rerun
package io.github.jamal_wia.kmptoolkit.uploader

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Unit Q round 1 breaker, D-9 sweep of the release-wake list of [ClaimsInDoubt] (the `wakes` cell). Contract (KDoc of
 * `ClaimsInDoubt.onRelease`): "Registers [wake] to be called whenever a claim is released ([announceRelease]), until the
 * handle is disposed" - each handle ends its own registration. A raw callback in the list makes disposal match by
 * identity of the callback, so registering one callback instance twice and disposing one handle removes both.
 */
class ClaimsInDoubtWakeRegistrationQBreakerR1SuspectTest {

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
    fun disposingOneRegistrationOfASharedCallbackKeepsTheOther() {
        val shared: () -> Unit = { calls.update { it + 1 } }
        val first: DisposableHandle = register(shared)
        register(shared)
        assertEquals(baseline + 2, ClaimsInDoubt.wakeCount, "control: two registrations are two entries")
        assertEquals(2, announced(), "control: both registrations are called")

        first.dispose()

        assertEquals(baseline + 1, ClaimsInDoubt.wakeCount, "a handle ends its own registration only")
        assertEquals(1, announced(), "the second registration is still called after the first handle was disposed")
    }
}
