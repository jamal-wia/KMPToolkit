package io.github.jamal_wia.kmptoolkit.audio.player

import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable

/**
 * A dispatcher that runs nothing by itself: dispatched blocks wait in a queue until the test calls [runQueued] on its own
 * thread. It lets a test decide exactly when a resumed load coroutine continues relative to a thread parked inside the
 * platform.
 */
internal class ManualDispatcher : CoroutineDispatcher() {
    private val queue: ConcurrentLinkedQueue<Runnable> = ConcurrentLinkedQueue()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        queue.add(block)
    }

    /** Runs every block queued so far, and those they queue, on the calling thread. Returns how many ran. */
    fun runQueued(): Int {
        var ran = 0
        while (true) {
            val next: Runnable = queue.poll() ?: return ran
            next.run()
            ran++
        }
    }
}
