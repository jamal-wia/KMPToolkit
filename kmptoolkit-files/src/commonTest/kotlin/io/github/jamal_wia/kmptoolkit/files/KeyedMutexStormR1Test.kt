package io.github.jamal_wia.kmptoolkit.files

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A key whose hash code is the same for every instance: the registry must tell keys apart by equals alone. */
private data class CollidingKey(val id: Int) {
    override fun hashCode(): Int = 42
}

/** Round 1 of the breaker for unit G: KeyedMutex and PathLocks under cancellation. */
@OptIn(ExperimentalAtomicApi::class)
class KeyedMutexStormR1Test {

    @Test
    fun `a waiter cancelled in the instant the holder releases never strands the key`() = runTest(timeout = 60.seconds) {
        val mutex: KeyedMutex<String> = KeyedMutex()
        val holding: CompletableDeferred<Unit> = CompletableDeferred()
        val release: CompletableDeferred<Unit> = CompletableDeferred()
        var waiters: List<Job> = emptyList()
        // The cancel runs right after the release, before the resumed waiter gets to run.
        val holder: Job = launch {
            mutex.withLock("k") { holding.complete(Unit); release.await() }
            waiters.first().cancel()
        }
        holding.await()
        waiters = List(3) { launch(start = CoroutineStart.UNDISPATCHED) { mutex.withLock("k") { yield() } } }
        release.complete(Unit)
        holder.join()
        waiters.forEach { it.join() }
        assertEquals(0, mutex.activeKeyCount, "the key leaked")
        assertTrue(mutex.tryWithLock("k") { }, "the key was left held")
    }

    @Test
    fun `waiters of one key acquire in arrival order and a cancelled waiter does not reorder the rest`() = runTest(timeout = 60.seconds) {
        val mutex: KeyedMutex<String> = KeyedMutex()
        val order: MutableList<Int> = ArrayList()
        val holding: CompletableDeferred<Unit> = CompletableDeferred()
        val release: CompletableDeferred<Unit> = CompletableDeferred()
        val holder: Job = launch { mutex.withLock("k") { holding.complete(Unit); release.await() } }
        holding.await()
        val waiters: List<Job> = List(10) { index: Int ->
            // UNDISPATCHED: the coroutine runs up to its first suspension, which is the wait for the lock, so the
            // arrival order is the loop order.
            launch(start = CoroutineStart.UNDISPATCHED) { mutex.withLock("k") { order += index } }
        }
        waiters[3].cancel()
        waiters[7].cancel()
        release.complete(Unit)
        holder.join()
        waiters.forEach { it.join() }
        assertEquals(listOf(0, 1, 2, 4, 5, 6, 8, 9), order)
        assertEquals(0, mutex.activeKeyCount)
    }

    @Test
    fun `keys with one hash code are all held at once`() = runTest(timeout = 120.seconds) {
        val mutex: KeyedMutex<CollidingKey> = KeyedMutex()
        val total: Int = 3
        val arrived: AtomicInt = AtomicInt(0)
        val gate: CompletableDeferred<Unit> = CompletableDeferred()
        val proceed: CompletableDeferred<Unit> = CompletableDeferred()
        withContext(Dispatchers.Default) {
            withTimeout(60.seconds) {
                val holders: List<Job> = List(total) { id: Int ->
                    launch { mutex.withLock(CollidingKey(id)) { if (arrived.addAndFetch(1) == total) gate.complete(Unit); proceed.await() } }
                }
                gate.await()
                assertEquals(total, mutex.activeKeyCount)
                assertFalse(mutex.tryWithLock(CollidingKey(total - 1)) { }, "a held key must refuse")
                assertTrue(mutex.tryWithLock(CollidingKey(total + 1)) { }, "a fresh key with the same hash code must run")
                proceed.complete(Unit)
                holders.forEach { it.join() }
            }
        }
        assertEquals(0, mutex.activeKeyCount)
    }

    @Test
    fun `an Error thrown by the action releases the key and propagates`() = runTest(timeout = 30.seconds) {
        val mutex: KeyedMutex<String> = KeyedMutex()
        assertFailsWith<AssertionError> { mutex.withLock("k") { throw AssertionError("boom") } }
        assertEquals(0, mutex.activeKeyCount)
        assertFailsWith<AssertionError> { mutex.tryWithLock("k") { throw AssertionError("boom") } }
        assertEquals(0, mutex.activeKeyCount)
        assertTrue(mutex.tryWithLock("k") { })
    }

    @Test
    fun `a CancellationException thrown by the action itself releases the key without cancelling the caller`() = runTest(timeout = 30.seconds) {
        val mutex: KeyedMutex<String> = KeyedMutex()
        val outcome: Result<Unit> = runCatching { mutex.withLock("k") { throw kotlinx.coroutines.CancellationException("self") } }
        assertTrue(outcome.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(0, mutex.activeKeyCount)
        mutex.withLock("k") { }
    }

    @Test
    fun `PathLocks treats spellings of one path as held and lets another path through`() = runTest(timeout = 60.seconds) {
        val spellings: List<String> = listOf("/d/File.txt", "/d/file.TXT", "/d/x/../File.txt", "/d//FILE.txt", "/d/./file.txt", "/d/Café.txt")
        // The sixth spelling is a different file: it must not wait for a holder of the first five.
        PathLocks.withLock(spellings[0]) {
            assertTrue(PathLocks.tryWithLock(spellings[5]) { }, "a different path must not wait")
            for (spelling: String in spellings.subList(1, 5)) {
                assertFalse(PathLocks.tryWithLock(spelling) { }, "a spelling of the held path must wait: $spelling")
            }
        }
        assertTrue(PathLocks.tryWithLock(spellings[0]) { }, "the registry of PathLocks leaked a key")
    }
}
