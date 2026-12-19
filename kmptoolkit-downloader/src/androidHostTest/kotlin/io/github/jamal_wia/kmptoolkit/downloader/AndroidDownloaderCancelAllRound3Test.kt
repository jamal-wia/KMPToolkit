package io.github.jamal_wia.kmptoolkit.downloader

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.downloader.spi.DownloadDispatchers
import io.github.jamal_wia.kmptoolkit.downloader.spi.DownloadStateStore
import io.github.jamal_wia.kmptoolkit.logging.NoopLogger
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith

/** What a caller sees the instant cancelAllDownloads returns, with a request racing it. */
@RunWith(AndroidJUnit4::class)
class AndroidDownloaderCancelAllRound3Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val config = DownloaderStorageConfig(baseDirectoryName = "cancel_all_round3")
    private val root: File get() = File(context.filesDir, config.baseDirectoryName)

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    private class Group(override val key: String) : ResourceGroup {
        override var units: List<DownloadUnit> = emptyList()
    }

    private class FileUnit(override val id: String, override val group: ResourceGroup) : DownloadUnit {
        override val apiPath: String = "test/$id"
        override val relativePath: String = "files/$id.bin"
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

    /** A port that accepts a transfer and never finishes it. [inProgress] follows the port contract. */
    private class HangingPort : BackgroundResourceDownloader {
        val inProgress: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val enqueues: AtomicInteger = AtomicInteger()
        override fun enqueueDownload(unit: DownloadUnit) {
            enqueues.incrementAndGet()
            inProgress.add(unit.id)
        }

        override fun isDownloadInProgress(unit: DownloadUnit): Boolean = unit.id in inProgress
        override fun cancelDownload(unit: DownloadUnit) {
            inProgress.remove(unit.id)
        }

        override fun observeProgress(unit: DownloadUnit): Flow<BackgroundDownloadEvent> =
            MutableSharedFlow<BackgroundDownloadEvent>()
    }

    @Test
    fun `right after cancelAllDownloads returns no unit shows Downloading and the port holds no transfer, 3000 races`() {
        val group = Group("g")
        val unit = FileUnit("model", group).also { group.units = listOf(it) }
        val port = HangingPort()
        val engine: Downloader = createDownloader(
            storage = createDownloaderStorage(context, config),
            backgroundDownloader = port,
            groups = listOf(group),
            stateStore = MapStateStore(),
            dispatchers = DownloadDispatchers.Default,
            logger = NoopLogger,
        )
        var activeAfterCancel = 0
        var portBusyAfterCancel = 0
        var reached = 0
        var reachedMidRequest = 0
        // How long the last observed request took from its call to its transfer, on this machine.
        var requestNanos = 0L
        repeat(3000) { round: Int ->
            val calling = CountDownLatch(1)
            val enqueuedBefore: Int = port.enqueues.get()
            // timing-hygiene-ignore: TH2 producer measures a request to place the cancel inside the next one
            val calledAt: Long = System.nanoTime()
            val caller = thread(name = "caller") {
                calling.countDown()
                runCatching { runBlocking { engine.ensureAvailable(unit) } }
            }
            assertTrue(calling.await(10, TimeUnit.SECONDS), "round $round: the caller never started")
            if (round % 2 == 0) {
                // The request has its transfer, so this cancel certainly has a request to reach.
                awaitProgress("round $round: the request never reached the port") { port.enqueues.get() > enqueuedBefore }
                // timing-hygiene-ignore: TH2 producer measures a request to place the cancel inside the next one
                requestNanos = System.nanoTime() - calledAt
            } else {
                // The cancel lands at different points of the request, scaled to how long one takes here.
                // timing-hygiene-ignore: TH2 producer the moment of the cancel
                val until: Long = System.nanoTime() + requestNanos * (round % 60) / 50
                // timing-hygiene-ignore: TH2 producer the moment of the cancel
                while (System.nanoTime() < until) Thread.onSpinWait()
            }
            runBlocking { engine.cancelAllDownloads() }
            val enqueuedAtReturn: Int = port.enqueues.get()
            val active: Boolean = runBlocking { engine.hasActiveUnitDownload() }
            val portBusy: Boolean = unit.id in port.inProgress
            // A request the cancel reached ends by itself and never enqueues after it. One that only started after
            // the cancel is a new request and enqueues its own transfer: its state says nothing about the cancel,
            // so it is not counted. One of the two always happens, so neither is judged by how long it takes.
            awaitProgress("round $round: the request neither ended nor started its transfer") {
                !caller.isAlive || port.enqueues.get() > enqueuedAtReturn
            }
            if (port.enqueues.get() == enqueuedAtReturn) {
                reached++
                if (round % 2 != 0) reachedMidRequest++
                if (active) activeAfterCancel++
                if (portBusy) portBusyAfterCancel++
            } else {
                runBlocking { engine.cancelAllDownloads() }
                caller.join(10_000)
                assertTrue(!caller.isAlive, "round $round: a request never ended after its cancel")
            }
        }
        // Only the timed cancels explore the race: the other half reaches its request by construction.
        assertTrue(reachedMidRequest > 100, "only $reachedMidRequest timed cancels reached a request: the race is not exercised")
        assertEquals(
            0 to 0,
            activeAfterCancel to portBusyAfterCancel,
            "of $reached races: hasActiveUnitDownload true after the cancel in $activeAfterCancel, port still holding the transfer in $portBusyAfterCancel",
        )
    }

    /** Yields until [done]; the bound only turns a request that never moves into a failure. */
    private fun awaitProgress(stuck: String, done: () -> Boolean) {
        // timing-hygiene-ignore: TH2 bound the wait ends on [done]; this is the hang bound only
        val deadline: Long = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!done()) {
            // timing-hygiene-ignore: TH2 bound the wait ends on [done]; this is the hang bound only
            assertTrue(System.nanoTime() < deadline, stuck)
            Thread.yield()
        }
    }

    /** A port whose enqueueDownload parks inside the call until [release] is counted down. */
    private class BlockingEnqueuePort : BackgroundResourceDownloader {
        val inProgress: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        override fun enqueueDownload(unit: DownloadUnit) {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
            inProgress.add(unit.id)
        }

        override fun isDownloadInProgress(unit: DownloadUnit): Boolean = unit.id in inProgress
        override fun cancelDownload(unit: DownloadUnit) {
            inProgress.remove(unit.id)
        }

        override fun observeProgress(unit: DownloadUnit): Flow<BackgroundDownloadEvent> =
            MutableSharedFlow<BackgroundDownloadEvent>()
    }

    private fun engineOver(port: BackgroundResourceDownloader, group: Group): Downloader = createDownloader(
        storage = createDownloaderStorage(context, config),
        backgroundDownloader = port,
        groups = listOf(group),
        stateStore = MapStateStore(),
        dispatchers = DownloadDispatchers.Default,
        logger = NoopLogger,
    )

    private fun startingRequestIsAwaitedByCancelAll(
        request: suspend (Downloader, Group, DownloadUnit) -> Unit,
        assertIdle: suspend (Downloader, Group, DownloadUnit) -> Unit,
    ) {
        val group = Group("g")
        val unit = FileUnit("model", group).also { group.units = listOf(it) }
        val port = BlockingEnqueuePort()
        val engine: Downloader = engineOver(port, group)
        val outcome = AtomicReference<Throwable?>(null)
        val caller = thread(name = "caller") {
            outcome.set(runCatching { runBlocking { request(engine, group, unit) } }.exceptionOrNull())
        }
        assertTrue(port.entered.await(10, TimeUnit.SECONDS), "the request never reached the port")
        val canceller = thread(name = "canceller") { runBlocking { engine.cancelAllDownloads() } }
        canceller.join(300)
        val returnedEarly: Boolean = !canceller.isAlive
        port.release.countDown()
        canceller.join(10_000)
        caller.join(10_000)
        assertFalse(returnedEarly, "cancelAllDownloads returned while a request was still starting its transfer")
        assertTrue(!canceller.isAlive && !caller.isAlive, "a thread is stuck")
        runBlocking { assertIdle(engine, group, unit) }
        assertTrue(port.inProgress.isEmpty(), "the port still holds the cancelled transfer: ${port.inProgress}")
        assertTrue(outcome.get() is DownloadCancelledException, "the request ended as ${outcome.get()}")
    }

    @Test
    fun `cancelAllDownloads waits for a unit request that is inside enqueueDownload and leaves nothing behind`() {
        startingRequestIsAwaitedByCancelAll(
            request = { engine, _, unit -> engine.ensureAvailable(unit) },
            assertIdle = { engine, _, _ -> assertFalse(engine.hasActiveUnitDownload()) },
        )
    }

    @Test
    fun `cancelAllDownloads waits for a group request that is inside enqueueDownload and leaves the group Idle`() {
        startingRequestIsAwaitedByCancelAll(
            request = { engine, group, _ -> engine.ensureAvailable(group) },
            assertIdle = { engine, group, _ ->
                assertEquals(GroupDownloadState.Idle, engine.downloadState(group).first())
            },
        )
    }

    @Test
    fun `a request made after cancelAllDownloads returned is neither waited for nor cancelled`() {
        val group = Group("g")
        val unit = FileUnit("model", group).also { group.units = listOf(it) }
        val port = BlockingEnqueuePort().also { it.release.countDown() }
        val engine: Downloader = engineOver(port, group)
        runBlocking { engine.cancelAllDownloads() }
        val caller = thread(name = "caller") { runCatching { runBlocking { engine.ensureAvailable(unit) } } }
        assertTrue(port.entered.await(10, TimeUnit.SECONDS), "the new request never started its transfer")
        assertTrue(runBlocking { engine.hasActiveUnitDownload() }, "the new request must be running, not cancelled")
        runBlocking { engine.cancelAllDownloads() }
        caller.join(10_000)
        assertFalse(caller.isAlive)
    }
}
