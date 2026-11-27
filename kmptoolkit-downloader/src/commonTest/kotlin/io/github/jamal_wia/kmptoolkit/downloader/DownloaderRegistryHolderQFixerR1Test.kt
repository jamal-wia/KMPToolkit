package io.github.jamal_wia.kmptoolkit.downloader

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Unit Q round 1 fixer, adjacent to the breaker's equal-but-distinct case: a downloader whose `equals` throws never
 * breaks a register or a clear, and the public `current` flow follows a replacement by an equal downloader. Contract
 * (KDoc of [DownloaderRegistry]): "Registering again replaces whatever was there".
 */
class DownloaderRegistryHolderQFixerR1Test {

    private class StubDownloader : Downloader {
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

    private class ThrowingEqualsDownloader(val inner: Downloader) : Downloader by inner {
        var armed: Boolean = true
        override fun equals(other: Any?): Boolean = if (armed) throw IllegalStateException("equals of a consumer downloader") else super.equals(other)
        override fun hashCode(): Int = 7
    }

    private class EqualDownloader(val inner: Downloader) : Downloader by inner {
        override fun equals(other: Any?): Boolean = other is EqualDownloader
        override fun hashCode(): Int = 1
    }

    @AfterTest
    fun tearDown() {
        DownloaderRegistry.clear()
    }

    @Test
    fun aDownloaderWhoseEqualsThrowsCanBeReplacedAndCleared() = runTest {
        val hostile: ThrowingEqualsDownloader = ThrowingEqualsDownloader(StubDownloader())
        DownloaderRegistry.register(hostile)
        assertSame(hostile, DownloaderRegistry.await(), "control: the hostile downloader is registered")

        val replacement: Downloader = StubDownloader()
        DownloaderRegistry.register(replacement) // must not call the old downloader's equals
        assertSame(replacement, DownloaderRegistry.current, "the replacement is current")

        DownloaderRegistry.register(hostile)
        DownloaderRegistry.clear() // must not call equals either
        assertNull(DownloaderRegistry.current, "clear empties the slot")
        hostile.armed = false
    }

    @Test
    fun registeringAgainReplacesWhateverWasThereAlsoAnEqualDownloader() = runTest {
        val first: Downloader = EqualDownloader(StubDownloader())
        val second: Downloader = EqualDownloader(StubDownloader())
        DownloaderRegistry.register(first)
        DownloaderRegistry.register(second)

        assertSame(second, DownloaderRegistry.current, "current is the downloader registered last")
        assertSame(second, DownloaderRegistry.await(Duration.ZERO), "await finds the downloader registered last")
    }

    @Test
    fun aPendingAwaitResumesOnTheFirstRegistrationNotTheEqualOneAfterClear() = runTest {
        val first: Downloader = EqualDownloader(StubDownloader())
        val second: Downloader = EqualDownloader(StubDownloader())
        var awaited: Downloader? = null
        val waiter = launch { awaited = DownloaderRegistry.await(10.seconds) }
        runCurrent()

        DownloaderRegistry.register(first)
        runCurrent() // the awaiter resumes on the first registration before anything replaces it
        DownloaderRegistry.clear()
        DownloaderRegistry.register(second)
        waiter.join()

        assertSame(first, awaited, "the awaiter resumed on the first registration")
        assertSame(second, DownloaderRegistry.current, "current is the equal downloader registered after clear")
    }
}
