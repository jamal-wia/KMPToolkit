package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Round 2 (unit B, advisor ruling D-20): the source resolution of `VlcjVideoEngine.load` is owned by the engine and
 * only awaited by the caller. Sentences checked: the video contract "Honors cancellation - when the calling coroutine
 * is cancelled ... CancellationException propagates", and "the temporary asset copy [is] deleted" whichever side lets
 * go of it. Latches and bounded waits only, no sleeps.
 */
@OptIn(ToolkitInternalApi::class)
class VlcjAbandonedResolutionFixAdvB2Test {

    private val runtime = FakeVlcRuntime()
    private val teardown: ExecutorService =
        Executors.newSingleThreadExecutor { Thread(it, "vlcj-abandoned-teardown").apply { isDaemon = true } }
    private val tempFiles: MutableList<File> = CopyOnWriteArrayList()
    private val engines: MutableList<VlcjVideoEngine> = CopyOnWriteArrayList()
    private val uncaught: MutableList<Throwable> = CopyOnWriteArrayList()

    private fun engineWith(resolve: (VideoSource, ClassLoader) -> ResolvedMedia): VlcjVideoEngine =
        VlcjVideoEngine(
            vlcArgs = emptyList(),
            discover = { true },
            createRuntime = { runtime },
            teardown = teardown,
            resolve = resolve,
        ).also { engines += it }

    private fun temporaryMedia(): ResolvedMedia {
        val file: File = Files.createTempFile("kmptoolkit-vlcj-abandoned-", ".mp4").toFile()
        tempFiles += file
        return ResolvedMedia(file.absolutePath, emptyList(), isLocal = true, temporaryFile = file)
    }

    @AfterTest
    fun tearDown() {
        engines.forEach { it.dispose() }
        teardown.shutdownNow()
        tempFiles.forEach { it.delete() }
    }

    /** Parks ignoring interrupts until [gate] opens. */
    private fun parkIgnoringInterrupts(gate: CountDownLatch) {
        var tries = 0
        while (tries++ < 3) {
            try {
                if (gate.await(BOUND_MS, TimeUnit.MILLISECONDS)) return
            } catch (_: InterruptedException) {
                // ignores interrupts on purpose
            }
        }
    }

    private fun awaitGone(file: File): Boolean = awaitFileGone(file)

    /** A blocked resolution does not hold a cancelled load. */
    @Test
    fun `cancelling a load ends it while the resolution ignores interrupts`() = runBlocking<Unit> {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val engine: VlcjVideoEngine = engineWith { _, _ ->
            entered.countDown()
            parkIgnoringInterrupts(gate)
            temporaryMedia()
        }
        var outcome: Throwable? = null
        try {
            val job: Job = launch(Dispatchers.Default) {
                try {
                    engine.load(VideoSource.Asset("slow.mp4"))
                } catch (e: Throwable) {
                    outcome = e
                    throw e
                }
            }
            assertTrue(entered.await(BOUND_MS, TimeUnit.MILLISECONDS), "resolve was never entered")
            job.cancel()
            assertTrue(withTimeoutOrNull(BOUND_MS) { job.join(); true } ?: false, "the cancelled load did not return")
            assertTrue(outcome is CancellationException, "outcome: $outcome")
        } finally {
            gate.countDown()
        }
    }

    /** The abandoned resolution frees its own copy when it finishes; a load that is not cancelled keeps it. */
    @Test
    fun `an abandoned resolution deletes its temporary copy when it finishes`() = runBlocking<Unit> {
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val media: ResolvedMedia = temporaryMedia()
        val copy: File = assertNotNull(media.temporaryFile)
        val engine: VlcjVideoEngine = engineWith { _, _ ->
            entered.countDown()
            parkIgnoringInterrupts(gate)
            media
        }
        val job: Job = launch(Dispatchers.Default) { engine.load(VideoSource.Asset("slow.mp4")) }
        assertTrue(entered.await(BOUND_MS, TimeUnit.MILLISECONDS), "resolve was never entered")
        job.cancel()
        job.join()
        assertTrue(copy.exists(), "the copy is still there while the resolution has not finished")
        gate.countDown()
        assertTrue(awaitGone(copy), "the abandoned resolution left its temporary copy behind")
    }

    /** Control of the previous test: a load that is not cancelled keeps the copy until release. */
    @Test
    fun `a load that is not cancelled keeps its copy until release`() = runBlocking<Unit> {
        val media: ResolvedMedia = temporaryMedia()
        val copy: File = assertNotNull(media.temporaryFile)
        val engine: VlcjVideoEngine = engineWith { _, _ -> media }
        engine.load(VideoSource.Asset("packed.mp4"))
        assertTrue(copy.exists(), "the copy must live while the source is loaded")
        engine.release()
        assertTrue(awaitGone(copy), "release must delete the copy")
    }

    /** A resolution that fails after its caller left reports nowhere, and the engine stays usable. */
    @Test
    fun `a resolution failing after abandonment throws onto no thread and the engine still loads`() = runBlocking<Unit> {
        val previous: Thread.UncaughtExceptionHandler? = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error: Throwable -> uncaught += error }
        try {
            val entered = CountDownLatch(1)
            val gate = CountDownLatch(1)
            val failed = CountDownLatch(1)
            val calls = AtomicInteger()
            val media: ResolvedMedia = temporaryMedia()
            val engine: VlcjVideoEngine = engineWith { _, _ ->
                if (calls.incrementAndGet() == 1) {
                    entered.countDown()
                    parkIgnoringInterrupts(gate)
                    failed.countDown()
                    throw IllegalStateException("late failure")
                }
                media
            }
            val job: Job = launch(Dispatchers.Default) { engine.load(VideoSource.Asset("slow.mp4")) }
            assertTrue(entered.await(BOUND_MS, TimeUnit.MILLISECONDS), "resolve was never entered")
            job.cancel()
            job.join()
            gate.countDown()
            assertTrue(failed.await(BOUND_MS, TimeUnit.MILLISECONDS), "control: the resolution never failed")
            engine.load(VideoSource.Asset("next.mp4"))
            assertEquals(2, calls.get())
            assertTrue(uncaught.isEmpty(), "uncaught: $uncaught")
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    /** Cancellation landing after the resolution completed, before the caller resumed, still frees the copy. */
    @Test
    fun `a cancellation landing after the resolution completed deletes the copy`() = runBlocking<Unit> {
        val media: ResolvedMedia = temporaryMedia()
        val copy: File = assertNotNull(media.temporaryFile)
        lateinit var load: Job
        val engine: VlcjVideoEngine = engineWith { _, _ ->
            load.cancel()
            media
        }
        // Started only once `load` is assigned: the resolution cancels it, and may run at once.
        load = launch(Dispatchers.Default, CoroutineStart.LAZY) { engine.load(VideoSource.Asset("packed.mp4")) }
        load.start()
        load.join()
        assertTrue(load.isCancelled)
        assertTrue(awaitGone(copy), "the copy of a cancelled load was orphaned")
        assertFalse(copy.exists())
    }

    private companion object {
        const val BOUND_MS: Long = 10_000L
    }
}
