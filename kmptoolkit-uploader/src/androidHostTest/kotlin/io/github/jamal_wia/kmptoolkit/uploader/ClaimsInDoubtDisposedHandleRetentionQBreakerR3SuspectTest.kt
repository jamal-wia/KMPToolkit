// Path to copy to: kmptoolkit-uploader/src/androidHostTest/kotlin/io/github/jamal_wia/kmptoolkit/uploader/ClaimsInDoubtDisposedHandleRetentionQBreakerR3SuspectTest.kt
// Command: cd <worktree> && ANDROID_HOME=$HOME/Library/Android/sdk timeout 300 ./gradlew --console=plain :kmptoolkit-uploader:testAndroidHostTest --tests '*ClaimsInDoubtDisposedHandleRetentionQBreakerR3SuspectTest' --rerun
package io.github.jamal_wia.kmptoolkit.uploader

import java.lang.ref.WeakReference
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.DisposableHandle

/**
 * Contract: `ClaimsInDoubt.onRelease` "Registers [wake] ... until the handle is disposed" and the D-9 holder note "a handle removes
 * exactly its own entry". After dispose nothing of the registration may stay reachable from a retained handle: the engine's
 * callback (a closure over the whole engine) must be collectable once the registration ended, whoever still holds the handle.
 */
class ClaimsInDoubtDisposedHandleRetentionQBreakerR3SuspectTest {

    private fun gcUntil(condition: () -> Boolean): Boolean {
        // timing-hygiene-ignore: TH2 bound hang bound of the GC wait only, not a measured quantity
        val deadline: Long = System.nanoTime() + 30_000_000_000L
        val pressure: MutableList<ByteArray> = ArrayList()
        // timing-hygiene-ignore: TH2 bound hang bound of the GC wait only, not a measured quantity
        while (System.nanoTime() < deadline) {
            System.gc()
            if (condition()) return true
            runCatching { pressure += ByteArray(4 * 1024 * 1024) }
            if (pressure.size > 8) pressure.clear()
            Thread.yield()
        }
        return condition()
    }

    /** Registers [count] wakes and disposes them all; the handles are returned only when [keepHandles]. */
    private fun registerAndDispose(count: Int, keepHandles: Boolean, refs: MutableList<WeakReference<() -> Unit>>): List<DisposableHandle> {
        val handles: MutableList<DisposableHandle> = ArrayList()
        repeat(count) {
            val ballast = ByteArray(2048)
            val wake: () -> Unit = { ballast.size }
            refs += WeakReference(wake)
            handles += ClaimsInDoubt.onRelease(wake)
        }
        handles.forEach { it.dispose() }
        return if (keepHandles) handles else emptyList()
    }

    @Test
    fun aDisposedHandleDoesNotKeepItsCallbackReachable() {
        // Control: with the handles dropped after dispose the callbacks ARE collected, so the GC helper can succeed.
        val dropped: MutableList<WeakReference<() -> Unit>> = ArrayList()
        registerAndDispose(200, keepHandles = false, refs = dropped)
        assertTrue(gcUntil { dropped.all { it.get() == null } }, "control: callbacks of disposed, dropped handles are collectable")

        val refs: MutableList<WeakReference<() -> Unit>> = ArrayList()
        val kept: List<DisposableHandle> = registerAndDispose(200, keepHandles = true, refs = refs)
        assertTrue(gcUntil { refs.all { it.get() == null } }, "disposed handles (still held) retain ${refs.count { it.get() != null }} of 200 callbacks; kept=${kept.size}")
    }
}
