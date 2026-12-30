package io.github.jamal_wia.kmptoolkit.files.internal

import io.github.jamal_wia.kmptoolkit.files.CaseFolding
import io.github.jamal_wia.kmptoolkit.files.PathKey
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates the access of one process to paths, for the Windows ops: a rename cannot replace a target that is open,
 * and a name that is being removed or replaced refuses a new open or reports itself absent for a moment. So readers
 * hold a shared permit while their file is open (and a stat for its call), and a replace, a link or a removal holds an
 * exclusive permit on its paths. A second instance coordinates directories the other way round: renames share the
 * parents of their paths, a listing holds its directory exclusively, because NTFS can leave a name that is replaced
 * during a listing out of it. A thread takes permits of the path gate before those of the directory gate. Blocking, because FileAccess is blocking. The registry holds an entry only while somebody holds or awaits it,
 * so it does not grow with the paths ever used. Keys fold by [PathKey] with [CaseFolding.Always] (NTFS is
 * case-insensitive). Locks are fair: a waiting exclusive holder blocks later shared requests, so continuous readers
 * cannot starve a replace. A permit may be released by any thread: it is made of semaphore permits, which no thread
 * owns, so a close on another thread than the open can never leak it. The engine never asks for a permit while it holds
 * a shared one (an open ReadableFile) on that path, which keeps the gate free of deadlock. The waits are unbounded
 * (a holder inside the process is expected to finish). An interruptible wait that is interrupted leaves nothing held
 * and throws [InterruptedException] with the interrupt flag cleared, for the caller to turn into a failure.
 */
internal class PathAccessGate {

    /** A held permit; [release] is idempotent. */
    internal interface Permit {
        fun release()
    }

    private class Entry {
        // A fair semaphore: a shared holder takes one permit, an exclusive holder all of them, and the FIFO queue makes
        // a waiting exclusive holder block later shared requests.
        val permits: Semaphore = Semaphore(ALL_PERMITS, true)
        var users: Int = 0
    }

    private companion object {
        const val ALL_PERMITS: Int = Int.MAX_VALUE
    }

    private val entries: ConcurrentHashMap<String, Entry> = ConcurrentHashMap()

    /** How many keys are held or awaited right now; 0 when idle. */
    val activeKeyCount: Int
        get() = entries.size

    private fun join(key: String): Entry =
        entries.compute(key) { _, existing -> (existing ?: Entry()).also { it.users++ } }!!

    private fun leave(key: String) {
        entries.compute(key) { _, existing ->
            if (existing == null) null else {
                existing.users--
                if (existing.users <= 0) null else existing
            }
        }
    }

    /**
     * Waits until no exclusive permit is held or awaited on any of [paths] (distinct keys, taken in ascending key
     * order), then holds a shared one on each.
     * @throws InterruptedException when [interruptible] and the waiting thread is interrupted; nothing is held then.
     */
    fun shared(vararg paths: String, interruptible: Boolean = true): Permit = acquire(paths, 1, interruptible)

    /**
     * Waits for every holder of every one of [paths] (distinct keys, taken in ascending key order), then holds all.
     * @throws InterruptedException when [interruptible] and the waiting thread is interrupted; nothing is held then.
     */
    fun exclusive(vararg paths: String, interruptible: Boolean = true): Permit =
        acquire(paths, ALL_PERMITS, interruptible)

    /** How many threads wait for a permit on [path] right now: what a test waits on to know a caller has parked. */
    fun waitingOn(path: String): Int =
        entries[PathKey.of(path, CaseFolding.Always)]?.permits?.queueLength ?: 0

    private fun acquire(paths: Array<out String>, count: Int, interruptible: Boolean): Permit {
        val keys: List<String> = paths.map { PathKey.of(it, CaseFolding.Always) }.distinct().sorted()
        val taken: MutableList<Pair<String, Entry>> = mutableListOf()
        try {
            for (key: String in keys) {
                val entry: Entry = join(key)
                try {
                    // An uninterruptible wait leaves the interrupt flag of the thread as it was.
                    if (interruptible) entry.permits.acquire(count) else entry.permits.acquireUninterruptibly(count)
                } catch (t: Throwable) {
                    leave(key)
                    throw t
                }
                taken += key to entry
            }
        } catch (t: Throwable) {
            release(taken, count)
            throw t
        }
        return OncePermit { release(taken, count) }
    }

    private fun release(taken: List<Pair<String, Entry>>, count: Int) {
        for ((key: String, entry: Entry) in taken.asReversed()) {
            entry.permits.release(count)
            leave(key)
        }
    }

    private class OncePermit(private val action: () -> Unit) : Permit {
        private val released: AtomicBoolean = AtomicBoolean(false)

        override fun release() {
            if (!released.compareAndSet(false, true)) return
            action()
        }
    }
}
