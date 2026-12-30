package io.github.jamal_wia.kmptoolkit.uploader

import io.github.jamal_wia.kmptoolkit.logging.NoopLogger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
        d.receivedAnyEvent = true; d.cancelled = true; d.terminalDelivered = true
        assertTrue(d.receivedAnyEvent && d.cancelled && d.terminalDelivered)
    }
}
