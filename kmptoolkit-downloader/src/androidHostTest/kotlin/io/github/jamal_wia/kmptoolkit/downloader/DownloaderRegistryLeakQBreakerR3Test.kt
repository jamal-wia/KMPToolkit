package io.github.jamal_wia.kmptoolkit.downloader

import java.lang.ref.WeakReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

/**
 * Unit Q round 3 breaker (resource-starvation + lifecycle-chaos) of [DownloaderRegistry]. Contracts (KDoc): "Registering
 * again replaces whatever was there", `clear` empties the slot, `await` "giving up after [timeout] and returning null". After
 * registrations, clears, expired and cancelled awaits, no subscriber and no replaced or cleared downloader may stay
 * behind, and parked awaiters are all served by one registration.
 */
class DownloaderRegistryLeakQBreakerR3Test {

    private class Stub : Downloader {
        val ballast: ByteArray = ByteArray(32 * 1024)
        override fun isAvailable(group: ResourceGroup): Boolean = false
        override fun isAvailable(unit: DownloadUnit): Boolean = false
        override fun pathOf(unit: DownloadUnit): String = ""
        override fun downloadState(group: ResourceGroup): StateFlow<GroupDownloadState> = MutableStateFlow(GroupDownloadState.Idle)
        override suspend fun ensureAvailable(group: ResourceGroup) = Unit
        override fun cancelDownload(group: ResourceGroup) = Unit
        override suspend fun cancelAllDownloads() = Unit
        override fun retryDownload(group: ResourceGroup) = Unit
        override suspend fun ensureAvailable(unit: DownloadUnit) = Unit
        override fun cancelDownload(unit: DownloadUnit) = Unit
        override suspend fun hasActiveUnitDownload(): Boolean = false
        override fun unitDownloadStateFlow(unit: DownloadUnit): Flow<UnitDownloadState> = emptyFlow()
        override fun equals(other: Any?): Boolean = other is Stub
        override fun hashCode(): Int = 1
    }

    @AfterTest
    fun tearDown() {
        DownloaderRegistry.clear()
    }

    private fun subscribers(): Int {
        val field = DownloaderRegistry::class.java.getDeclaredField("slot").apply { isAccessible = true }
        return (field.get(null) as MutableStateFlow<*>).subscriptionCount.value
    }

    private fun gcUntil(condition: () -> Boolean): Boolean {
        val pressure: MutableList<ByteArray> = ArrayList()
        repeat(600) {
            System.gc()
            if (condition()) return true
            runCatching { pressure += ByteArray(4 * 1024 * 1024) }
            if (pressure.size > 8) pressure.clear()
            Thread.yield()
        }
        return condition()
    }

    private suspend fun eventually(what: String, condition: () -> Boolean) {
        withTimeout(30.seconds) { while (!condition()) yield() }
        assertTrue(condition(), what)
    }

    private fun registerMany(count: Int, refs: MutableList<WeakReference<Stub>>) {
        repeat(count) {
            val stub = Stub()
            refs += WeakReference(stub)
            DownloaderRegistry.register(stub)
        }
    }

    @Test
    fun expiredAndCancelledAwaitsLeaveNoSubscriberAndParkedAwaitersAreAllServed() = runBlocking {
        val before: Int = subscribers()
        assertNull(DownloaderRegistry.await(1.milliseconds))
        assertEquals(before, subscribers(), "an expired await left a subscriber")
        val parked: Job = launch(Dispatchers.Default) { DownloaderRegistry.await(60.seconds) }
        eventually("control: a parked await subscribes") { subscribers() == before + 1 }
        parked.cancelAndJoin()
        assertEquals(before, subscribers(), "a cancelled await left its subscriber")

        val waiters: List<Deferred<Downloader?>> = List(3) { async(Dispatchers.Default) { DownloaderRegistry.await(60.seconds) } }
        eventually("3 awaiters parked (saw ${subscribers() - before})") { subscribers() >= before + 3 }
        val stub = Stub()
        DownloaderRegistry.register(stub)
        waiters.forEach { assertSame(stub, withTimeout(30.seconds) { it.await() }, "every parked awaiter gets the registered downloader") }
        eventually("subscribers drained after the registration") { subscribers() == before }
    }

    @Test
    fun replacedAndClearedDownloadersAreCollectedAcrossReinitialisation() {
        val refs: MutableList<WeakReference<Stub>> = ArrayList()
        registerMany(2, refs)
        assertTrue(gcUntil { refs.dropLast(1).all { it.get() == null } }, "replaced downloaders retained: ${refs.dropLast(1).count { it.get() != null }}")
        assertNotNull(refs.last().get(), "control: the registered downloader is reachable through the registry")
        assertSame(refs.last().get(), DownloaderRegistry.current)
        DownloaderRegistry.clear()
        assertTrue(gcUntil { refs.last().get() == null }, "a cleared downloader stays reachable from the registry")
        assertNull(DownloaderRegistry.current)
    }
}
