package io.github.jamal_wia.kmptoolkit.core.audio.ffm.win

import io.github.jamal_wia.kmptoolkit.core.StateMachineLock
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking

/**
 * Keeps COM objects out of single-threaded apartments. A call from a thread that is in one (a UI thread, or one on
 * which a library initialized COM that way) is made on a thread of the host, which is in the multithreaded apartment,
 * while the caller waits. The objects then do not depend on the caller's thread.
 */
internal class ComThread(private val singleThreaded: () -> Boolean) {
    private val own: CoroutineDispatcher by lazy {
        Executors.newSingleThreadExecutor { task -> Thread(task, "kmptoolkit-win-com").apply { isDaemon = true } }
            .asCoroutineDispatcher()
    }

    // low-level-sync: blocking-thread - the caller cannot suspend and must have the result before it goes on
    fun <T> run(block: () -> T): T = if (singleThreaded()) runBlocking(own) { block() } else block()
}

/**
 * The waiting places of asynchronous activations, one for each activation that is out. A place is used again only when
 * its completion has arrived, so a late one can never wake another activation, and the one who gave up does not have
 * to guess whether it still will.
 */
internal class ActivationSlots<S : Any>(private val create: () -> S) {
    private enum class State { WAITING, COMPLETED, ABANDONED }

    private val lock: StateMachineLock = StateMachineLock()

    // Guarded by [lock].
    private val free: ArrayDeque<S> = ArrayDeque()
    private val out: HashMap<S, State> = HashMap()

    fun take(): S = lock.exclusive { (free.removeFirstOrNull() ?: create()).also { out[it] = State.WAITING } }

    /**
     * The completion of [slot] arrived: [wake] is run when someone still waits for it. `false` when nobody does, and
     * the caller has to dispose of the result and then [recycle] the slot.
     */
    fun completed(slot: S, wake: () -> Unit): Boolean = lock.exclusive {
        if (out[slot] != State.WAITING) return@exclusive false
        out[slot] = State.COMPLETED
        wake()
        true
    }

    /** The waiter gives up. `false` when the completion is in already, so the result is there to be taken. */
    fun abandon(slot: S): Boolean = lock.exclusive {
        if (out[slot] != State.WAITING) return@exclusive false
        out[slot] = State.ABANDONED
        true
    }

    fun recycle(slot: S) {
        lock.exclusive { if (out.remove(slot) != null) free.addLast(slot) }
    }
}
