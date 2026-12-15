package io.github.jamal_wia.kmptoolkit.storage.internal.desktop

import java.nio.channels.ClosedByInterruptException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * Keeps the reads of one process from starving its own writes of one store file on a host where an open file cannot be
 * replaced (Windows: the atomic rename of a write is refused with access-denied while any handle is open on the file).
 *
 * A reader that reopens the file without a pause (a poll loop, four of them) always has a handle open, so a retried
 * rename never gets its moment: measured on Windows, 19 of 60 puts against four non-stop readers answered
 * `AccessDenied` after about 2.6 s each, with no other process involved. Here the write holds the write side of one
 * fair read-write lock per file while it runs and a read holds the read side while it has the file open: the writer waits
 * only for the reads that already started, and the reads that come after it wait for the write, so the rename finds no
 * handle of this process. Foreign handles are still the business of the rename retry of `kmptoolkit-files`.
 *
 * A read never waits for long: after [readerWaitMillis] it reads without the gate, as it did before, so a write held
 * up by another process (up to the rename retry budget of about 2 s) cannot hold this process's reads for that long.
 * Where [enabled] is false (every host that can replace an open file) there is no lock, no wait and no state.
 */
internal class StoreReadGate(
    private val enabled: Boolean = hostRefusesReplacingOpenFiles(),
    private val readerWaitMillis: Long = READ_WAIT_MILLIS,
) {

    /** Runs [block], a read of the file named by [key], under the read side. */
    fun <T> read(key: String, block: () -> T): T {
        if (!enabled) return block()
        // low-level-sync: blocking-thread - store reads and writes run in non-suspending blocks on the store dispatcher; a fair gate holds later reads behind a waiting write
        val lock: ReentrantReadWriteLock.ReadLock = lockOf(key).readLock()
        val held: Boolean = try {
            lock.tryLock(readerWaitMillis, TimeUnit.MILLISECONDS)
        } catch (interrupted: InterruptedException) {
            // The same answer as an interrupted open (see JvmKeyValueStorage.openStore): an IOException, the status put back.
            Thread.currentThread().interrupt()
            InterruptHygiene.noteRestored()
            throw ClosedByInterruptException().apply { initCause(interrupted) }
        }
        try {
            return block()
        } finally {
            if (held) lock.unlock()
        }
    }

    /** Runs [block], a write that replaces the file named by [key], under the write side. */
    fun <T> write(key: String, block: () -> T): T {
        if (!enabled) return block()
        // low-level-sync: blocking-thread - store reads and writes run in non-suspending blocks on the store dispatcher; a fair gate holds later reads behind a waiting write
        val lock: ReentrantReadWriteLock.WriteLock = lockOf(key).writeLock()
        // The wait is for the reads that already hold the read side, each of which is one open and one read of a small file.
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    // low-level-sync: blocking-thread - store reads and writes run in non-suspending blocks on the store dispatcher; a fair gate holds later reads behind a waiting write
    private fun lockOf(key: String): ReentrantReadWriteLock = GATES.computeIfAbsent(key) {
        // low-level-sync: blocking-thread - reads and writes of a store run in non-suspending blocks on the store's own dispatcher; fair, so a waiting write holds off later reads
        ReentrantReadWriteLock(true)
    }

    internal companion object {
        /** How long a read waits for a running write before it reads without the gate. */
        const val READ_WAIT_MILLIS: Long = 250L

        // One entry per store file this process has used; the same key as the store's in-process lock.
        // low-level-sync: blocking-thread - store reads and writes run in non-suspending blocks on the store dispatcher; a fair gate holds later reads behind a waiting write
        private val GATES: ConcurrentHashMap<String, ReentrantReadWriteLock> = ConcurrentHashMap()

        /** Windows is the host this exists for: the answer is the separator, as the store's own open retry decides it. */
        fun hostRefusesReplacingOpenFiles(): Boolean =
            // path-hygiene-ignore: PH1 a host fact, not a path: only Windows refuses to replace a file that is open
            java.io.File.separatorChar == '\\'
    }
}
