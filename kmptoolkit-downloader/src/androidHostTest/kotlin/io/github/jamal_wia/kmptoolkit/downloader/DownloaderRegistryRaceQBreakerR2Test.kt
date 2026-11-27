package io.github.jamal_wia.kmptoolkit.downloader

import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout

/**
 * Unit Q round 2 breaker (attack characters contract-lawyer + concurrency-storm) against the round 1 holder fix of
 * [DownloaderRegistry]. Contracts (KDoc of [DownloaderRegistry]): "Registering again replaces whatever was there",
 * `current`: "Always the downloader passed to the most recent [register], also when it is `equals()` to the one it replaced",
 * `await`: "Awaits the registered Downloader, giving up after [timeout] and returning `null`", "Safe to call from any thread".
 */
class DownloaderRegistryRaceQBreakerR2Test {

    private open class Stub : Downloader {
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
    }

    /** Every instance equals every other, and nothing in it is safe to ask. */
    private class Hostile : Stub() {
        override fun equals(other: Any?): Boolean = throw IllegalStateException("equals of a consumer downloader")
        override fun hashCode(): Int = throw IllegalStateException("hashCode of a consumer downloader")
        override fun toString(): String = throw IllegalStateException("toString of a consumer downloader")
    }

    private class EqualStub : Stub() {
        override fun equals(other: Any?): Boolean = other is EqualStub
        override fun hashCode(): Int = 1
    }

    @AfterTest
    fun tearDown() {
        DownloaderRegistry.clear()
    }

    @Test
    fun awaitersRacingRegisterClearRegisterAlwaysGetOneOfTheTwoNeverNullNeverAStranger() {
        val seed: Long = 20_261_128L
        val random: Random = Random(seed)
        runBlocking {
            withTimeout(120.seconds) {
                repeat(150) { round: Int ->
                    DownloaderRegistry.clear()
                    val first: Downloader = EqualStub()
                    val second: Downloader = EqualStub()
                    val clearBetween: Boolean = random.nextBoolean()
                    val awaiters: List<Deferred<Downloader?>> = List(3) {
                        async(Dispatchers.Default) { DownloaderRegistry.await(30.seconds) }
                    }
                    val writer: Deferred<Unit> = async(Dispatchers.Default) {
                        DownloaderRegistry.register(first)
                        if (clearBetween) DownloaderRegistry.clear()
                        DownloaderRegistry.register(second)
                    }
                    writer.await()
                    val found: List<Downloader?> = awaiters.map { it.await() }
                    found.forEachIndexed { index: Int, answer: Downloader? ->
                        assertNotNull(answer, "seed=$seed round=$round awaiter=$index clearBetween=$clearBetween: a registration landed, await must not time out")
                        assertTrue(answer === first || answer === second, "seed=$seed round=$round awaiter=$index: await returned a downloader nobody registered")
                    }
                    assertSame(second, DownloaderRegistry.current, "seed=$seed round=$round: current is the most recent registration, equal or not")
                }
            }
        }
    }

    @Test
    fun aRegistrationRacingAnEqualOneNeverLeavesTheOlderOneCurrentOnceBothReturned() {
        val seed: Long = 20_261_129L
        runBlocking {
            withTimeout(120.seconds) {
                repeat(200) { round: Int ->
                    DownloaderRegistry.clear()
                    val a: Downloader = EqualStub()
                    val b: Downloader = EqualStub()
                    coroutineScope {
                        launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { DownloaderRegistry.register(a) }
                        launch(Dispatchers.Default) { DownloaderRegistry.register(b) }
                    }
                    val now: Downloader? = DownloaderRegistry.current
                    assertTrue(now === a || now === b, "seed=$seed round=$round: current is one of the two registrations")
                    assertSame(now, DownloaderRegistry.await(Duration.ZERO), "seed=$seed round=$round: a zero-budget await reads what current reads")
                }
            }
        }
    }

    @Test
    fun aHostileDownloaderIsRegisteredAwaitedReplacedAndClearedWithoutTheRegistryAskingItAnything() = runTest {
        val hostile: Downloader = Hostile()
        DownloaderRegistry.register(hostile)
        assertSame(hostile, DownloaderRegistry.current, "control: registered")
        assertSame(hostile, DownloaderRegistry.await(Duration.ZERO), "a zero-budget await finds a registered downloader")
        assertSame(hostile, DownloaderRegistry.await(Duration.INFINITE), "an infinite budget returns at once for a registered downloader")
        assertSame(hostile, DownloaderRegistry.await((-1).seconds), "a negative budget still finds a registered downloader")
        val other: Downloader = Hostile()
        DownloaderRegistry.register(other)
        assertSame(other, DownloaderRegistry.current, "the second hostile downloader replaces the first")
        DownloaderRegistry.clear()
        assertNull(DownloaderRegistry.current)
        assertNull(DownloaderRegistry.await(Duration.ZERO), "a zero-budget await on an empty slot answers null")
        assertNull(DownloaderRegistry.await((-1).seconds), "a negative budget on an empty slot answers null")
    }

    @Test
    fun aPendingAwaitSurvivesRegisterClearAndAnEqualRegisterBeforeItResumes() = runTest(timeout = 30.seconds) {
        val scheduler = StandardTestDispatcher(testScheduler)
        val first: Downloader = EqualStub()
        val second: Downloader = EqualStub()
        var answer: Downloader? = null
        var finished = false
        launch(scheduler) {
            answer = DownloaderRegistry.await(60.seconds)
            finished = true
        }
        runCurrent() // the awaiter is parked on the slot now
        assertTrue(!finished, "control: the awaiter is pending while the slot is empty")
        DownloaderRegistry.register(first)
        DownloaderRegistry.clear()
        DownloaderRegistry.register(second)
        runCurrent()
        assertTrue(finished, "the awaiter resumed after the registrations")
        assertTrue(answer === first || answer === second, "the awaiter got one of the registered downloaders")
        assertEquals(second, DownloaderRegistry.current)
        assertSame(second, DownloaderRegistry.current, "current is the latest registration")
    }
}
