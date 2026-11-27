package io.github.jamal_wia.kmptoolkit.flashlight

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.lang.ref.WeakReference
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * `Flashlight` contract: a caller "may re-arm freely". Every job the blinker installs waits for the one it replaced, so a
 * retained predecessor chain would grow with every re-arm.
 */
class TorchRearmRetentionQBreakerR7Test {

    private fun currentJob(blinker: TorchBlinker): Job {
        val cell: Any = TorchBlinker::class.java.getDeclaredField("current").apply { isAccessible = true }.get(blinker)!!
        val phase: Any = (cell as MutableStateFlow<*>).value!!
        return phase.javaClass.getDeclaredField("job").apply { isAccessible = true }.get(phase) as Job
    }

    @Test
    fun `two thousand re-arms keep only the latest jobs reachable`() = runBlocking {
        val jobs = Job()
        val blinker = TorchBlinker(CoroutineScope(Dispatchers.Default + jobs)) { }
        val replaced: MutableList<WeakReference<Job>> = mutableListOf()
        try {
            withTimeout(30.seconds) {
                repeat(2_000) { index: Int ->
                    if (index % 3 == 0) blinker.stop() else blinker.start(FlashPattern.Blink)
                    replaced += WeakReference(currentJob(blinker))
                    // Let the replaced job finish, as it does between two re-arms of a real caller.
                    while (jobs.children.count() > 1) yield()
                }
                // Control: the current job is held by the blinker, so a collection pass does not take it.
                val latest: WeakReference<Job> = replaced.last()
                var passes = 0
                while (replaced.count { it.get() != null } > 4 && passes < 400) {
                    System.gc()
                    yield()
                    passes++
                }
                assertNotNull(latest.get(), "control: the current job stays reachable")
            }
            val alive: Int = replaced.count { it.get() != null }
            assertTrue(alive <= 4, "$alive of ${replaced.size} jobs are still reachable")
        } finally {
            jobs.cancel()
        }
    }
}
