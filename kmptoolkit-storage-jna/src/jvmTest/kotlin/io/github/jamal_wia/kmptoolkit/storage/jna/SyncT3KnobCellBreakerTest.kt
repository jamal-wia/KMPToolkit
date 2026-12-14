package io.github.jamal_wia.kmptoolkit.storage.jna

import com.sun.jna.Pointer
import io.github.jamal_wia.kmptoolkit.storage.internal.desktop.RawResult
import io.github.jamal_wia.kmptoolkit.storage.internal.desktop.RawStatus
import io.github.jamal_wia.kmptoolkit.storage.internal.desktop.SecretLookup
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Breaker round 1 of sync-t3: the storage-jna test fakes now keep their knobs in `MutableStateFlow` cells instead of
 * `@Volatile` fields. A cell drops an equal-value write and is read through `.value`, so each case below would turn red if a
 * converted knob lost a write, kept a stale value, or stopped being read by the fake, i.e. if the converted tests that rely on
 * that knob had silently lost their power. Every knob write happens on one thread and its effect is observed on another.
 */
class SyncT3KnobCellBreakerTest {

    private val key: ByteArray = ByteArray(16) { (it + 1).toByte() }
    private val lookupAttributes: Map<String, String> = linkedMapOf("service" to "svc.kmptoolkit.securestorage", "directory" to "0123456789abcdef0123456789abcdef")

    /** Runs [block] on a fresh thread, with a hard 30 s bound, and returns its result or rethrows its failure. */
    private fun <T> onWorker(block: () -> T): T {
        val result: AtomicReference<Result<T>?> = AtomicReference(null)
        val thread = Thread { result.set(runCatching(block)) }.also { it.isDaemon = true; it.start() }
        thread.join(TimeUnit.SECONDS.toMillis(30))
        assertFalse(thread.isAlive, "the worker hung")
        return checkNotNull(result.get()) { "the worker produced no result" }.getOrThrow()
    }

    // ---- JnaTestSupport.RecordingMemory.wipedAtClose: the wipe proof every Calls test ends with ------------------------

    @Test
    fun `the wipe proof still fails for a block freed with bytes left in it, also when another thread frees it`() {
        val dirty = RecordingScratch()
        val block = dirty.allocate(8L).also { it.clear() } // fresh native memory is whatever the heap held
        block.setByte(3L, 0x11)
        onWorker { block.close() }
        assertFalse((block as RecordingMemory).wipedAtClose.value, "a block freed with a non-zero byte is not wiped")
        assertFailsWith<AssertionError>("the wipe proof must reject an unwiped block") { dirty.assertAllFreedAndWiped("dirty") }

        val clean = RecordingScratch()
        val zeroed = clean.allocate(8L).also { it.clear() }
        zeroed.setByte(3L, 0x11)
        zeroed.setByte(3L, 0)
        onWorker { zeroed.close() }
        clean.assertAllFreedAndWiped("control: a zeroed block passes")
    }

    @Test
    fun `the wipe verdict is taken at the first free only, a later free of a since-dirtied block does not change it`() {
        val scratch = RecordingScratch()
        val block = scratch.allocate(4L) as RecordingMemory
        block.clear()
        onWorker { block.close() }
        assertTrue(block.wipedAtClose.value, "control: the zero block was wiped at its first free")
        assertFailsWith<AssertionError>("a second free is still caught by the exactly-once rule") {
            block.close()
            scratch.assertAllFreedAndWiped("double free")
        }
        assertTrue(block.wipedAtClose.value, "the verdict of the first free stays")
    }

    // ---- DpapiCallsTest.FakeWindowsLibraries knobs --------------------------------------------------------------------

    @Test
    fun `dpapi knobs written on the test thread are what the fake sees on a worker, and equal re-writes keep them`() {
        val fake = FakeWindowsLibraries()
        val calls = JnaDpapiCalls(lazyOf(fake.platform), RecordingScratch())

        fake.failWith.value = 1312
        fake.failWith.value = 1312
        assertEquals(RawStatus(1312), assertIs<RawResult.Failure>(onWorker { calls.protect(key, null) }).status)

        fake.failWith.value = 5
        assertEquals(RawStatus(5), assertIs<RawResult.Failure>(onWorker { calls.protect(key, null) }).status, "a changed code is seen, not the old one")

        fake.failWith.value = null
        fake.failWith.value = null
        assertIs<RawResult.Success<ByteArray>>(onWorker { calls.protect(key, null) }, "a cleared knob runs the transformation")

        fake.failWithoutError.value = true
        assertEquals(JnaDpapiCalls.ERROR_GEN_FAILURE, assertIs<RawResult.Failure>(onWorker { calls.protect(key, null) }).status.code)
        fake.failWithoutError.value = false

        fake.staleErrorButSucceeds.value = 183
        assertIs<RawResult.Success<ByteArray>>(onWorker { calls.protect(key, null) })
        fake.staleErrorButSucceeds.value = null

        fake.allocateThenFail.value = true
        assertEquals(RawStatus(13), assertIs<RawResult.Failure>(onWorker { calls.protect(key, null) }).status)
        fake.allocateThenFail.value = false

        val first = UnsatisfiedLinkError("crypt32")
        val second = UnsatisfiedLinkError("crypt32")
        fake.throwLinkage.value = first
        assertTrue(first === assertFailsWith<UnsatisfiedLinkError> { onWorker { calls.protect(key, null) } })
        fake.throwLinkage.value = second
        assertTrue(second === assertFailsWith<UnsatisfiedLinkError> { onWorker { calls.protect(key, null) } }, "a distinct throwable replaces the first")
        assertEquals(0, fake.liveAllocations)
    }

    // ---- MacKeychainCallsTest.FakeMacLibraries knobs (accessor form) ---------------------------------------------------

    @Test
    fun `keychain knobs written on the test thread are what the fake sees on a worker, and a replaced script is never the old one`() {
        val fake = FakeMacLibraries()
        val calls = JnaMacKeychainCalls(lazyOf(fake.platform), RecordingScratch())

        fake.copyScript = { -25300 to null }
        assertIs<RawResult.Failure>(onWorker { calls.copyGenericPassword("svc", "acct", true) }, "the not-found script is used")
        fake.copyScript = { 0 to ByteArray(4) { 9 } }
        val found = assertIs<RawResult.Success<ByteArray?>>(onWorker { calls.copyGenericPassword("svc", "acct", true) })
        assertEquals(listOf<Byte>(9, 9, 9, 9), found.value?.toList(), "the replacing script is used")

        fake.addStatus = -25299
        fake.addStatus = -25299
        assertEquals(-25299, onWorker { calls.addGenericPassword("svc", "acct", "l", key, true) })
        fake.addStatus = 0
        assertTrue(onWorker { calls.addGenericPassword("svc", "acct", "l", key, true) } == 0)

        fake.deleteStatus = -25300
        assertEquals(-25300, onWorker { calls.deleteGenericPassword("svc", "acct", true) })

        fake.throwFromSecurity = NoSuchMethodError("SecItemAdd")
        assertFailsWith<NoSuchMethodError> { onWorker { calls.addGenericPassword("svc", "acct", "l", key, true) } }
        fake.throwFromSecurity = null
        assertTrue(onWorker { calls.addGenericPassword("svc", "acct", "l", key, true) } == 0, "a cleared throwable is not thrown again")
        assertEquals(0, fake.live)
    }

    // ---- SecretServiceCallsTest.FakeLinuxLibraries knobs and FakeContext.pushedBy --------------------------------------

    @Test
    fun `the collection lock follows every toggle across threads, equal re-writes included`() {
        val fake = FakeLinuxLibraries()
        val calls = JnaSecretServiceCalls(lazyOf(fake.platform), RecordingScratch())
        for (locked: Boolean in listOf(true, true, false, false, true, false)) {
            fake.collectionLocked.value = locked
            assertEquals(locked, assertIs<RawResult.Success<Boolean>>(onWorker { calls.defaultCollectionLocked() }).value, "after writing $locked")
        }
        assertEquals("", fake.leaks)
    }

    @Test
    fun `a callback dispatched on a thread that did not push its context is still reported as a violation`() {
        val fake = FakeLinuxLibraries()
        val context: Pointer = checkNotNull(fake.glib.g_main_context_new())
        val delivered: AtomicReference<Thread?> = AtomicReference(null)
        val callback = GAsyncReadyCallback { _, _, _ -> delivered.set(Thread.currentThread()) }

        onWorker {
            fake.glib.g_main_context_push_thread_default(context)
            fake.secret.secret_backend_get(0, null, callback, null)
            fake.glib.g_main_context_pop_thread_default(context)
        }
        assertEquals(emptyList(), fake.violations, "control: queueing on a pushed context is legal")
        assertTrue(fake.glib.g_main_context_iteration(context, false), "control: the answer was queued and is dispatched")
        assertTrue(delivered.get() === Thread.currentThread(), "control: the callback ran")
        assertEquals(1, fake.violations.size, "an iteration on a thread that never pushed the context is caught: ${fake.violations}")
        fake.glib.g_main_context_unref(context)
    }

    @Test
    fun `the latest pusher of a context is the one that may dispatch it, and a re-push by the same thread keeps it`() {
        val fake = FakeLinuxLibraries()
        val context: Pointer = checkNotNull(fake.glib.g_main_context_new())
        val callback = GAsyncReadyCallback { _, _, _ -> }

        fake.glib.g_main_context_push_thread_default(context)
        fake.glib.g_main_context_pop_thread_default(context)
        onWorker {
            fake.glib.g_main_context_push_thread_default(context)
            fake.secret.secret_backend_get(0, null, callback, null)
            fake.glib.g_main_context_pop_thread_default(context)
        }
        assertTrue(fake.glib.g_main_context_iteration(context, false))
        assertEquals(1, fake.violations.size, "the worker pushed last, so the test thread may no longer dispatch: ${fake.violations}")

        fake.violations.clear()
        fake.glib.g_main_context_push_thread_default(context)
        fake.glib.g_main_context_push_thread_default(context)
        fake.secret.secret_backend_get(0, null, callback, null)
        assertTrue(fake.glib.g_main_context_iteration(context, false))
        fake.glib.g_main_context_pop_thread_default(context)
        fake.glib.g_main_context_pop_thread_default(context)
        assertEquals(emptyList(), fake.violations, "the test thread pushed last (twice, an equal write): its dispatch is legal")
        fake.glib.g_main_context_unref(context)
    }

    @Test
    fun `backend knobs written on the test thread are what the fake sees on a worker`() {
        val portal = FakeLinuxLibraries()
        portal.backendTypeName.value = "SecretFileBackend"
        portal.noiseIterations.value = 2
        assertEquals(true, assertIs<RawResult.Success<Boolean>>(onWorker { JnaSecretServiceCalls(lazyOf(portal.platform), RecordingScratch()).backendIsPortal() }).value)
        assertEquals(3, portal.blockingIterations.get(), "two unrelated sources were dispatched first")

        val failing = FakeLinuxLibraries()
        failing.backendError.value = FakeGError("g-io-error-quark", 1)
        assertEquals(RawStatus(1, "g-io-error-quark"), assertIs<RawResult.Failure>(onWorker { JnaSecretServiceCalls(lazyOf(failing.platform), RecordingScratch()).backendIsPortal() }).status)

        val search = FakeLinuxLibraries()
        val calls = JnaSecretServiceCalls(lazyOf(search.platform), RecordingScratch())
        search.searchResults.value = listOf(FakeRetrievable(locked = true))
        assertTrue(assertIs<RawResult.Success<SecretLookup>>(onWorker { calls.lookup(lookupAttributes, true) }).value === SecretLookup.LockedMatch)
        search.searchResults.value = emptyList()
        assertTrue(assertIs<RawResult.Success<SecretLookup>>(onWorker { calls.lookup(lookupAttributes, true) }).value !== SecretLookup.LockedMatch, "a replaced result list is seen")
        for (fake: FakeLinuxLibraries in listOf(portal, failing, search)) assertEquals(emptyList(), fake.violations)
    }
}
