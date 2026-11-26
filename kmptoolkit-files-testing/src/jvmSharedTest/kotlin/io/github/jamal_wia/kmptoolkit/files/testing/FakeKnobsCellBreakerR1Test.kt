package io.github.jamal_wia.kmptoolkit.files.testing

import io.github.jamal_wia.kmptoolkit.files.FileResult
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Breaker round 1 of group SYNC-2 (ticket 7.0.0, plan rows FT-1..3): the knobs `nowMillis`, `hardLinksSupported` and
 * `beforeOperation` of [FakeFileAccess] moved from `@Volatile` fields to state cells. Contract (KDoc of
 * [FakeFileAccess.beforeOperation]): the hook runs before every low-level operation, "also those of other threads", on
 * the calling thread, outside the fake's lock. These tests swap the knobs while another thread is parked inside the old
 * hook, and re-write an equal hook (a cell drops an equal write), to prove neither a swap nor an equal re-write is lost
 * and that a hook parked outside the lock does not block the knobs.
 */
class FakeKnobsCellBreakerR1Test {

    private fun <T> awaitBounded(deferred: CompletableDeferred<T>): T = runBlocking { withTimeout(10.seconds) { deferred.await() } }

    @Test
    fun `knobs swapped while another thread is parked inside the old hook take effect at once`() {
        val fake: FakeFileAccess = FakeFileAccess()
        fake.createFile("/d/a", ByteArray(1))
        val firstSeen: MutableStateFlow<List<Pair<FakeOperation, String>>> = MutableStateFlow(emptyList())
        val secondSeen: MutableStateFlow<List<Pair<FakeOperation, String>>> = MutableStateFlow(emptyList())
        val parked: CompletableDeferred<Unit> = CompletableDeferred()
        val release: CompletableDeferred<Unit> = CompletableDeferred()
        val first: (FakeOperation, String) -> Unit = { operation: FakeOperation, path: String ->
            firstSeen.update { it + (operation to path) }
            if (parked.complete(Unit)) awaitBounded(release)
        }
        fake.beforeOperation = first
        val reader: Thread = thread { fake.readBytes("/d/a", 10) }
        awaitBounded(parked)

        // The reader is inside `first`, outside the fake's lock. Swap every knob from this thread.
        val second: (FakeOperation, String) -> Unit = { operation: FakeOperation, path: String ->
            secondSeen.update { it + (operation to path) }
        }
        fake.beforeOperation = second
        fake.nowMillis = 42L
        fake.hardLinksSupported = false
        assertTrue(fake.writeAtomically("/d/b", byteArrayOf(7)) is FileResult.Success, "the write must not wait for the parked hook")
        assertEquals(42L, fake.metadata("/d/b")?.lastModifiedMillis, "the new clock is what the next operation reads")
        assertEquals(1, firstSeen.value.size, "only the parked operation ran the old hook: ${firstSeen.value}")
        val afterSwap: Int = secondSeen.value.size
        assertTrue(afterSwap > 0, "control: the new hook ran for this thread's operations")

        // An equal re-write (the same instance) is dropped by the cell; the hook must still be installed.
        fake.beforeOperation = second
        fake.metadata("/d/a")
        assertTrue(secondSeen.value.size > afterSwap, "re-installing the same hook must keep it running")

        release.complete(Unit)
        reader.join(10_000)
        assertTrue(!reader.isAlive, "the parked reader finished")
        assertEquals(1, firstSeen.value.size, "the old hook never ran again after the swap: ${firstSeen.value}")

        // A swap made on another thread (and joined) is what the restarted fake carries over.
        thread { fake.nowMillis = 99L }.join(10_000)
        fake.crashAfter(FakeOperation.OpenForRead)
        assertFailsWith<SimulatedCrash> { fake.readBytes("/d/a", 10) }
        val restarted: FakeFileAccess = fake.restartAfterCrash()
        assertEquals(99L, restarted.nowMillis, "the restarted fake carries the clock over")
        assertEquals(false, restarted.hardLinksSupported, "the restarted fake carries hardLinksSupported over")
    }

    @Test
    fun `clearing the hook to null and re-installing an equal one alternate without loss`() {
        val fake: FakeFileAccess = FakeFileAccess()
        fake.createFile("/d/a", ByteArray(1))
        val calls: MutableStateFlow<Int> = MutableStateFlow(0)
        val hook: (FakeOperation, String) -> Unit = { _: FakeOperation, _: String -> calls.update { it + 1 } }
        repeat(50) { round: Int ->
            fake.beforeOperation = hook
            fake.beforeOperation = hook
            val before: Int = calls.value
            fake.metadata("/d/a")
            assertTrue(calls.value > before, "round $round: the installed hook ran")
            fake.beforeOperation = null
            fake.beforeOperation = null
            val cleared: Int = calls.value
            fake.metadata("/d/a")
            assertEquals(cleared, calls.value, "round $round: a cleared hook never runs")
        }
    }
}
