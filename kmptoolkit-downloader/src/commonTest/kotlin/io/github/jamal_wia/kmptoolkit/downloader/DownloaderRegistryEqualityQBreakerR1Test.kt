// SUSPECT file, not committed. Copy to kmptoolkit-downloader/src/commonTest/kotlin/io/github/jamal_wia/kmptoolkit/downloader/DownloaderRegistryEqualityQBreakerR1Test.kt
// then, from the worktree: ANDROID_HOME=$HOME/Library/Android/sdk timeout 300 ./gradlew --console=plain :kmptoolkit-downloader:testAndroidHostTest --tests '*DownloaderRegistryEqualityQBreakerR1Test' --rerun
package io.github.jamal_wia.kmptoolkit.downloader

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertSame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest

/**
 * Unit Q round 1 breaker, D-9 sweep beyond the SYNC files: the downloader registry's slot. Contract (KDoc of
 * [DownloaderRegistry]): "Registering again replaces whatever was there"; [DownloaderRegistry.current] is the published
 * downloader. A decorator (a wrapper whose equality is value-based) is the ordinary way to put a downloader there.
 */
class DownloaderRegistryEqualityQBreakerR1Test {

    private class EqualDownloader(val inner: Downloader, val name: String) : Downloader by inner {
        override fun equals(other: Any?): Boolean = other is EqualDownloader
        override fun hashCode(): Int = 1
        override fun toString(): String = "EqualDownloader($name)"
    }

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

    @AfterTest
    fun tearDown() {
        DownloaderRegistry.clear()
    }

    @Test
    fun registeringAnEqualButDistinctDownloaderReplacesTheFirst() = runTest {
        val inner: Downloader = StubDownloader()
        val first: Downloader = EqualDownloader(inner, "first")
        val second: Downloader = EqualDownloader(inner, "second")
        DownloaderRegistry.register(first)
        assertSame(first, DownloaderRegistry.await(), "control: the first registration is found")

        DownloaderRegistry.register(second)

        assertSame(second, DownloaderRegistry.current.value, "Registering again replaces whatever was there (current)")
        assertSame(second, DownloaderRegistry.await(), "Registering again replaces whatever was there (await)")
    }
}
