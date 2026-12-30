package io.github.jamal_wia.kmptoolkit.downloader

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.downloader.spi.DownloadDispatchers
import io.github.jamal_wia.kmptoolkit.downloader.spi.DownloadStateStore
import io.github.jamal_wia.kmptoolkit.logging.NoopLogger
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith

/**
 * What the process keeps after the work is done: the registry of per-unit commit locks, the
 * coroutines of the engine's own scope, and the entries of the engine's per-unit registry.
 */
@RunWith(AndroidJUnit4::class)
class AndroidDownloaderResourcesRound4Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val config = DownloaderStorageConfig(baseDirectoryName = "resources_round4")
    private val root: File get() = File(context.filesDir, config.baseDirectoryName)

    @BeforeTest
    fun setUp() {
        root.deleteRecursively()
        LegacyTempMigrations.resetForTests()
    }

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    private class Group(override val key: String) : ResourceGroup {
        override var units: List<DownloadUnit> = emptyList()
    }

    private class TestUnit(
        override val id: String,
        override val relativePath: String,
        override val group: ResourceGroup,
        override val format: ResourceFormat = ResourceFormat.Opaque,
    ) : DownloadUnit {
        override val apiPath: String = "test/$id"
    }

    private class MapStateStore : DownloadStateStore {
        private val ints: ConcurrentHashMap<String, Int> = ConcurrentHashMap()
        override fun readInt(key: String, default: Int): Int = ints[key] ?: default
        override fun writeInt(key: String, value: Int) {
            ints[key] = value
        }

        override fun remove(key: String) {
            ints.remove(key)
        }
    }

    /** Accepts every transfer and never reports anything: a connection that hangs. */
    private class SilentService : BackgroundResourceDownloader {
        val enqueues: AtomicInteger = AtomicInteger()
        override fun enqueueDownload(unit: DownloadUnit) {
            enqueues.incrementAndGet()
        }

        override fun isDownloadInProgress(unit: DownloadUnit): Boolean = false
        override fun cancelDownload(unit: DownloadUnit) = Unit
        override fun observeProgress(unit: DownloadUnit): Flow<BackgroundDownloadEvent> = flow { awaitCancellation() }
    }

    private fun engine(storage: DownloaderStorage, port: BackgroundResourceDownloader, group: ResourceGroup): Downloader =
        createDownloader(
            storage = storage,
            backgroundDownloader = port,
            groups = listOf(group),
            stateStore = MapStateStore(),
            dispatchers = DownloadDispatchers.Default,
            logger = NoopLogger,
        )

    private fun lockRegistrySize(): Int = UnitCommitLocks.activeKeyCount

    private fun engineScopeChildren(engine: Downloader): Int {
        val field = engine.javaClass.getDeclaredField("scope")
        field.isAccessible = true
        val scope = field.get(engine) as CoroutineScope
        return scope.coroutineContext[Job]!!.children.count()
    }

    @Test
    fun `the commit lock registry is empty after throwing actions and probes`() = runBlocking {
        withTimeout(60_000) {
            assertFailsWith<IllegalStateException> { UnitCommitLocks.withUnitLock("base", "a") { error("boom") } }
            assertFailsWith<IllegalStateException> { UnitCommitLocks.tryWithUnitLock("base", "b") { error("boom") } }
            assertFailsWith<IllegalStateException> {
                UnitCommitLocks.tryDetachThenDispose<Int>("base", "c", detach = { error("boom") }, dispose = { })
            }
            assertFailsWith<IllegalStateException> {
                UnitCommitLocks.tryDetachThenDispose("base", "c", detach = { 1 }, dispose = { error("boom") })
            }
            assertEquals(0, lockRegistrySize())
        }
    }

    @Test
    fun `fifty commits cancelled while they wait for a held unit leave no registry entry behind`() = runBlocking {
        withTimeout(60_000) {
            val holding = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val holder: Job = launch(Dispatchers.Default) {
                UnitCommitLocks.withUnitLock("base", "k") {
                    holding.complete(Unit)
                    release.await()
                }
            }
            holding.await()
            assertFalse(UnitCommitLocks.tryWithUnitLock("base", "k") { }, "a held unit was claimed")
            val waiters: List<Job> = (0 until 50).map {
                launch(Dispatchers.Default) { UnitCommitLocks.withUnitLock("base", "k") { } }
            }
            delay(100)
            waiters.forEach { it.cancel() }
            waiters.joinAll()
            release.complete(Unit)
            holder.join()
            assertEquals(0, lockRegistrySize())
            assertTrue(UnitCommitLocks.tryWithUnitLock("base", "k") { }, "the unit is still reported as held")
        }
    }

    @Test
    fun `after cancelAllDownloads no coroutine of the engine scope is left, however many retries were launched`() = runBlocking {
        withTimeout(60_000) {
            val storage: DownloaderStorage = createDownloaderStorage(context, config)
            val group = Group("g")
            val unit = TestUnit("u1", "files/u1.bin", group)
            group.units = listOf(unit)
            val service = SilentService()
            val engine: Downloader = engine(storage, service, group)
            repeat(30) { engine.retryDownload(group) }
            delay(300)
            engine.cancelAllDownloads()
            var children: Int = engineScopeChildren(engine)
            var waited = 0
            while (children > 0 && waited < 100) {
                delay(50)
                waited++
                children = engineScopeChildren(engine)
            }
            assertEquals(0, children, "coroutines of the engine scope outlived cancelAllDownloads")
            assertFalse(engine.hasActiveUnitDownload())
            assertEquals(GroupDownloadState.Idle, engine.downloadState(group).first())
        }
    }

    @Test
    fun `a notification Retry tapped many times while the first one is still starting runs one download`() = runBlocking {
        withTimeout(60_000) {
            val storage: DownloaderStorage = createDownloaderStorage(context, config)
            val group = Group("g")
            val unit = TestUnit("u2", "files/u2.bin", group)
            group.units = listOf(unit)
            val service = SilentService()
            val engine: Downloader = engine(storage, service, group)
            repeat(40) { engine.retryDownload(group) }
            delay(500)
            assertEquals(1, service.enqueues.get())
            engine.cancelAllDownloads()
            delay(300)
            assertEquals(1, service.enqueues.get(), "a queued retry started its own transfer after the cancel")
        }
    }
}
