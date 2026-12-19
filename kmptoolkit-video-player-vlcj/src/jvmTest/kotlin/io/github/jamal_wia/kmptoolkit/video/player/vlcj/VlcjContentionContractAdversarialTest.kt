package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Contention against [FakeVlcRuntime]: calls made while libvlc is still busy, and the documented
 * ordering and hold guarantees checked literally. Every wait is bounded.
 */
@OptIn(ToolkitInternalApi::class)
class VlcjContentionContractAdversarialTest {

    private val errors: MutableList<String> = CopyOnWriteArrayList()
    private var previousHandler: Thread.UncaughtExceptionHandler? = null
    private val runtimes: MutableList<FakeVlcRuntime> = CopyOnWriteArrayList()

    @BeforeTest
    fun setUp() {
        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e -> errors += "${t.name}: $e" }
    }

    @AfterTest
    fun tearDown() {
        Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        runtimes.forEach { it.shutdown() }
    }

    private fun newRuntime(): FakeVlcRuntime = FakeVlcRuntime().also { runtimes += it }

    private fun newEngine(runtime: FakeVlcRuntime, nanoTime: () -> Long = System::nanoTime): VlcjVideoEngine =
        VlcjVideoEngine(vlcArgs = emptyList(), discover = { true }, createRuntime = { runtime }, nanoTime = nanoTime)

    private fun loadClip(engine: VlcjVideoEngine) = runBlocking {
        withTimeout(5_000L) { engine.load(VideoSource.File(TestClip.file.path)) }
    }

    @Test
    fun `release returns at once while another thread is still creating libvlc`() {
        val runtime: FakeVlcRuntime = newRuntime()
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val engine = VlcjVideoEngine(
            vlcArgs = emptyList(),
            discover = { true },
            createRuntime = {
                entered.countDown()
                gate.await(2_500L, TimeUnit.MILLISECONDS)
                runtime
            },
        )
        val loader = thread(name = "first-load") {
            runCatching { loadClip(engine) }
        }
        try {
            assertTrue(entered.await(5L, TimeUnit.SECONDS), "libvlc creation never started")
            val startedAt: Long = System.nanoTime()
            engine.release()
            val tookMs: Long = (System.nanoTime() - startedAt) / 1_000_000L
            assertTrue(tookMs < 800L, "release() took $tookMs ms while libvlc was being created")
        } finally {
            gate.countDown()
            loader.join(10_000L)
        }
        assertTrue(!loader.isAlive, "the first load never ended")
        engine.dispose()
    }

    @Test
    fun `a player released while its first prepare is still creating libvlc returns at once and the prepare ends`() {
        val runtime: FakeVlcRuntime = newRuntime()
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val engine = VlcjVideoEngine(
            vlcArgs = emptyList(),
            discover = { true },
            createRuntime = {
                entered.countDown()
                gate.await(2_500L, TimeUnit.MILLISECONDS)
                runtime
            },
        )
        val player = createVlcjVideoPlayer(
            engine,
            io.github.jamal_wia.kmptoolkit.video.player.VideoPlayerConfig(),
            kotlinx.coroutines.Dispatchers.Default,
        )
        val preparer = thread(name = "first-prepare") {
            runBlocking { withTimeout(10_000L) { runCatching { player.prepare(VideoSource.File(TestClip.file.path)) } } }
        }
        try {
            assertTrue(entered.await(5L, TimeUnit.SECONDS), "libvlc creation never started")
            val startedAt: Long = System.nanoTime()
            player.release()
            val tookMs: Long = (System.nanoTime() - startedAt) / 1_000_000L
            assertTrue(tookMs < 800L, "release() took $tookMs ms while libvlc was being created")
        } finally {
            gate.countDown()
            preparer.join(10_000L)
        }
        assertTrue(!preparer.isAlive, "the prepare never ended")
        val deadline: Long = System.nanoTime() + 10_000_000_000L
        while (runtime.released == 0 && runtime.players.isNotEmpty() && System.nanoTime() < deadline) Thread.sleep(20L)
        assertEquals(runtime.players.size, runtime.players.count { it.calls.count { c -> c == "release" } == 1 }, "a native player was not freed once")
    }

    @Test
    fun `a duration learned late replaces the unknown one and a later zero never erases it`() {
        val runtime: FakeVlcRuntime = newRuntime()
        runtime.parsedInfo = VlcParsedInfo(durationMs = 0L, trackCount = 1, videoSize = null)
        val engine: VlcjVideoEngine = newEngine(runtime)
        loadClip(engine)
        engine.start()
        val player: FakeVlcPlayer = runtime.player
        player.fire { playing() }
        assertEquals(0L, engine.durationMs())
        player.fire { lengthChanged(5_000L) }
        assertEquals(5_000L, engine.durationMs())
        player.fire { lengthChanged(0L) }
        player.fire { durationChanged(0L) }
        assertEquals(5_000L, engine.durationMs())
        engine.dispose()
    }
}
