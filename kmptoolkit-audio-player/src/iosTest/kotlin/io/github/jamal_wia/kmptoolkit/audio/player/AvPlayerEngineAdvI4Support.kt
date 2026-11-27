package io.github.jamal_wia.kmptoolkit.audio.player

import kotlin.concurrent.AtomicInt
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

// Unit I round 4 helpers: a caller dispatcher the test drains by hand, which makes the window between the engine's
// main-thread work finishing and the caller of `load` resuming as long as the test wants.

/** Holds every dispatched block until [drain] runs it on the calling thread. A cell, nothing collects it. */
internal class ManualDispatcher : CoroutineDispatcher() {
    private val queue: MutableStateFlow<List<Runnable>> = MutableStateFlow(emptyList())

    val pending: Int get() = queue.value.size

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        queue.update { current: List<Runnable> -> current + block }
    }

    fun drain() {
        while (true) {
            val next: Runnable = queue.getAndUpdate { current: List<Runnable> -> current.drop(1) }.firstOrNull() ?: return
            next.run()
        }
    }
}

/** One engine whose `load` runs on a [ManualDispatcher]; teardowns are counted. */
internal class DoneWindowRig(val engine: AvPlayerEngine, private val path: String) {
    val dispatcher = ManualDispatcher()
    val scope = CoroutineScope(SupervisorJob() + dispatcher)
    val tearDowns = AtomicInt(0)
    val outcome: MutableStateFlow<Result<Unit>?> = MutableStateFlow(null)
    lateinit var load: Deferred<Unit>

    init {
        engine.tearDownObserver = { tearDowns.addAndGet(1) }
    }

    /** Runs the load until its body finished on main and the caller's resumption is queued (not run). */
    fun runLoadToTheDoneWindow() {
        load = scope.async {
            outcome.value = runCatching { engine.load(AudioSource.File(path)) }
        }
        dispatcher.drain()
        assertFalse(load.isCompleted, "control: the load is parked on its hop to main")
        pumpMainUntil("the body to finish and queue the caller's resumption") { dispatcher.pending > 0 }
        assertTrue(engine.hasPlayer, "control: the body published its session")
        assertEquals(null, outcome.value, "control: the caller has not resumed yet")
    }

    fun finish() {
        dispatcher.drain()
        engine.release()
        scope.cancel()
        pumpMainSlices(slices = 3) { }
    }
}

/** Calls `engine.release()` on a background thread and waits (bounded) for it to return. */
internal fun releaseFromAnotherThread(engine: AvPlayerEngine) {
    val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
        runBlocking { withTimeout(5_000L) { background.async { engine.release() }.await() } }
    } finally {
        background.cancel()
    }
}
