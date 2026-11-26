package io.github.jamal_wia.kmptoolkit.uploader

import io.github.jamal_wia.kmptoolkit.logging.NoopLogger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSFileManager
import platform.Foundation.NSLock
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID

/**
 * Breaker review of SYNC-3 (ticket 7.0.0): the three `UploadSessionDelegate` flags moved from `@Volatile` fields
 * to state cells behind accessors. Tries to prove a behaviour change: an accessor wired to the wrong cell, a flag
 * that falls back to false, a write from one thread another thread never sees, or the order of `complete()`'s two
 * writes (receivedAnyEvent, then terminalDelivered) seen reversed by an unlocked reader.
 */
@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
class UploadSessionDelegateFlagsSync3BreakerR1Test {

    // timing-hygiene-ignore: TH4 create a unique directory of this test, deleted in cleanUp
    private val dir: String = NSTemporaryDirectory() + "/kmptoolkit-s3-breaker-" + NSUUID().UUIDString() + "/outcomes"
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun cleanUp() {
        scope.cancel()
        NSFileManager.defaultManager.removeItemAtPath(dir, error = null)
    }

    private fun delegate(name: String): UploadSessionDelegate =
        UploadSessionDelegate(name, scope, NoopLogger, OutcomeJournal(IosOutcomeStorage(dir), UploaderClock.System), NSLock(), {})

    @Test
    fun `each flag accessor reads and writes its own cell only`() {
        val d: UploadSessionDelegate = delegate("s3-own-cell")
        assertFalse(d.receivedAnyEvent); assertFalse(d.cancelled); assertFalse(d.terminalDelivered)
        d.cancelled = true
        assertTrue(d.cancelled); assertFalse(d.receivedAnyEvent, "cancelled leaked into receivedAnyEvent"); assertFalse(d.terminalDelivered, "cancelled leaked into terminalDelivered")
        d.receivedAnyEvent = true
        assertTrue(d.receivedAnyEvent); assertFalse(d.terminalDelivered, "receivedAnyEvent leaked into terminalDelivered")
        d.terminalDelivered = true
        assertTrue(d.terminalDelivered)
        // An equal re-write (every progress event re-writes receivedAnyEvent) keeps the flag set.
        repeat(1_000) { d.receivedAnyEvent = true; d.cancelled = true; d.terminalDelivered = true }
        assertTrue(d.receivedAnyEvent && d.cancelled && d.terminalDelivered)
    }

    @Test
    fun `an unlocked reader that sees terminalDelivered also sees receivedAnyEvent and no flag ever falls back`() {
        val seed = 70_006
        repeat(400) { round ->
            val d: UploadSessionDelegate = delegate("s3-order-$round")
            val go = CompletableDeferred<Unit>()
            val done = MutableStateFlow(false)
            val violations = MutableStateFlow(0)
            runBlocking {
                withTimeout(15_000L) {
                    val reader = async(Dispatchers.Default) {
                        go.await()
                        var seenEvent = false
                        var seenTerminal = false
                        var seenCancelled = false
                        while (!done.value) {
                            // Read in the reverse order of the writes, as startUpload's unlocked checks do.
                            val terminal: Boolean = d.terminalDelivered
                            val event: Boolean = d.receivedAnyEvent
                            val cancelled: Boolean = d.cancelled
                            if (terminal && !event) violations.update { it + 1 }
                            if ((seenEvent && !event) || (seenTerminal && !terminal) || (seenCancelled && !cancelled)) {
                                violations.update { it + 1 }
                            }
                            seenEvent = event; seenTerminal = terminal; seenCancelled = cancelled
                        }
                    }
                    val progress = async(Dispatchers.Default) {
                        go.await()
                        repeat(200) { d.receivedAnyEvent = true } // progress events re-write an equal value
                    }
                    val completer = async(Dispatchers.Default) {
                        go.await()
                        // complete()'s order: receivedAnyEvent, then terminalDelivered.
                        d.receivedAnyEvent = true
                        d.terminalDelivered = true
                    }
                    val canceller = async(Dispatchers.Default) {
                        go.await()
                        d.cancelled = true
                    }
                    go.complete(Unit)
                    listOf(progress, completer, canceller).awaitAll()
                    done.value = true
                    reader.await()
                }
            }
            assertEquals(0, violations.value, "round $round seed=$seed: a flag fell back to false or terminalDelivered was seen without receivedAnyEvent")
            assertTrue(d.receivedAnyEvent && d.terminalDelivered && d.cancelled, "round $round seed=$seed: a write from another thread was lost")
        }
    }
}
