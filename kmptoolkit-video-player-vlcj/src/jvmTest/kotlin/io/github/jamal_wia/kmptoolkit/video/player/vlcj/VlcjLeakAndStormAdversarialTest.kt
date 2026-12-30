package io.github.jamal_wia.kmptoolkit.video.player.vlcj

import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import java.io.File
import java.lang.ref.WeakReference
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Adversarial resource tests for [VlcjVideoEngine] against [FakeVlcRuntime]: temporary asset copies
 * of jar-packed sources, an engine dropped without release, events of a replaced source and a dispose
 * from inside a callback. Every wait is bounded.
 */
@OptIn(ToolkitInternalApi::class)
class VlcjLeakAndStormAdversarialTest {

    private val runtime = FakeVlcRuntime()
    private val listener = RecordingListener()
    private val runtimeCreations = AtomicInteger()
    private val tempFiles: MutableList<File> = CopyOnWriteArrayList()
    private val loaders: MutableList<URLClassLoader> = CopyOnWriteArrayList()

    private companion object {
        /** Ends a hang only; a loaded machine is slow, not wrong. */
        const val HANG_BOUND_MS: Long = 300_000L
    }

    @AfterTest
    fun tearDown() {
        runtime.shutdown()
        loaders.forEach { it.close() }
        tempFiles.forEach { it.delete() }
    }

    private fun newEngine(
        discover: () -> Boolean = { true },
        classLoader: ClassLoader? = null,
    ): VlcjVideoEngine = VlcjVideoEngine(
        vlcArgs = emptyList(),
        discover = discover,
        classLoader = classLoader,
        createRuntime = { runtimeCreations.incrementAndGet(); runtime },
    ).also { it.setListener(listener) }

    private fun awaitTrue(timeoutMs: Long = 10_000L, message: () -> String, condition: () -> Boolean) {
        val deadline: Long = System.nanoTime() + timeoutMs * 1_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("Timed out after $timeoutMs ms: ${message()}")
            Thread.sleep(20L)
        }
    }

    private suspend fun loadClip(engine: VlcjVideoEngine) {
        withTimeout(HANG_BOUND_MS) { engine.load(VideoSource.File(TestClip.file.path)) }
    }

    /** A jar with one asset, behind a loader that sees nothing else: the asset URL is `jar:` not `file:`. */
    private fun jarLoader(extension: String): URLClassLoader {
        val jar: File = Files.createTempFile("d2-assets-", ".jar").toFile().also { tempFiles += it }
        JarOutputStream(jar.outputStream()).use { out ->
            out.putNextEntry(JarEntry("assets/clip.$extension"))
            out.write(ByteArray(2_048) { it.toByte() })
            out.closeEntry()
        }
        return URLClassLoader(arrayOf(jar.toURI().toURL()), null).also { loaders += it }
    }

    private fun copiesOnDisk(extension: String): List<File> =
        File(System.getProperty("java.io.tmpdir")).listFiles { f -> f.name.startsWith("kmptoolkit-video-") && f.name.endsWith(".$extension") }
            .orEmpty().toList()

    // D2-01 ---------------------------------------------------------------------------------------

    // D2-02 ---------------------------------------------------------------------------------------

    @Test
    fun `jar asset loads that are replaced, fail or are cancelled leave no temporary copy behind`() = runBlocking<Unit> {
        val ext = "d2leakmixed"
        val loader: URLClassLoader = jarLoader(ext)
        val liveBefore: Int = AssetCopies.liveCount
        val asset = VideoSource.Asset("assets/clip.$ext")

        // replaced without a release in between
        val replacing: VlcjVideoEngine = newEngine(classLoader = loader)
        repeat(2) { withTimeout(HANG_BOUND_MS) { replacing.load(asset) } }
        replacing.release()

        // parser fails / times out / finds no track
        for (status: VlcParseStatus in listOf(VlcParseStatus.FAILED, VlcParseStatus.TIMEOUT)) {
            runtime.parseResult = status
            val engine: VlcjVideoEngine = newEngine(classLoader = loader)
            runCatching { withTimeout(HANG_BOUND_MS) { engine.load(asset) } }
            engine.dispose()
        }
        runtime.parseResult = VlcParseStatus.DONE
        runtime.parsedInfo = VlcParsedInfo(durationMs = 2_000L, trackCount = 0, videoSize = null)
        newEngine(classLoader = loader).let { engine ->
            runCatching { withTimeout(HANG_BOUND_MS) { engine.load(asset) } }
            engine.dispose()
        }
        runtime.parsedInfo = VlcParsedInfo(durationMs = 2_000L, trackCount = 1, videoSize = null)

        // libvlc not found
        newEngine(discover = { false }, classLoader = loader).let { engine ->
            runCatching { withTimeout(HANG_BOUND_MS) { engine.load(asset) } }
            engine.dispose()
        }

        // cancelled while the parser never answers
        runtime.parseResult = null
        val parked: VlcjVideoEngine = newEngine(classLoader = loader)
        run {
            val round = 0
            val before: Int = runtime.players.size
            val job = launch(Dispatchers.Default) { parked.load(asset) }
            awaitTrue(message = { "round $round: the load never reached the native player" }) { runtime.players.size > before }
            job.cancelAndJoin()
        }
        parked.dispose()

        awaitTrue(message = { "copies=${copiesOnDisk(ext)} live=${AssetCopies.liveCount}" }) {
            copiesOnDisk(ext).isEmpty() && AssetCopies.liveCount <= liveBefore
        }
        awaitTrue(message = { "players not all released" }) { runtime.players.all { p -> p.calls.count { it == "release" } == 1 } }
    }

    // D2-03 ---------------------------------------------------------------------------------------

    private fun loadJarAssetAndDrop(ext: String): WeakReference<VlcjVideoEngine> {
        val engine: VlcjVideoEngine = newEngine(classLoader = jarLoader(ext))
        runBlocking { withTimeout(HANG_BOUND_MS) { engine.load(VideoSource.Asset("assets/clip.$ext")) } }
        // While the engine is still referenced: once it is dropped the Cleaner may run at any moment.
        assertEquals(1, copiesOnDisk(ext).size, "the loaded session owns one temporary copy")
        return WeakReference(engine)
    }

    @Test
    fun `an engine dropped after a jar asset load frees the native player and deletes the copy (GC dependent)`() {
        val ext = "d2leakdrop"
        val liveBefore: Int = AssetCopies.liveCount
        val reference: WeakReference<VlcjVideoEngine> = loadJarAssetAndDrop(ext)
        var rounds = 0
        while (reference.get() != null && rounds < 100) {
            System.gc()
            Thread.sleep(50L)
            rounds++
        }
        assertTrue(reference.get() == null, "the engine was never collected after $rounds rounds (not a defect by itself)")
        awaitTrue(message = { "player release=${runtime.players.map { it.calls }} copies=${copiesOnDisk(ext)}" }) {
            runtime.players.single().calls.count { it == "release" } == 1 && runtime.released == 1 &&
                copiesOnDisk(ext).isEmpty() && AssetCopies.liveCount <= liveBefore
        }
    }

    // D2-04 ---------------------------------------------------------------------------------------

    // D2-05 ---------------------------------------------------------------------------------------

    @Test
    fun `every event of a replaced source is dropped after a reload`() = runBlocking<Unit> {
        val engine: VlcjVideoEngine = newEngine()
        loadClip(engine)
        run {
            val round = 0
            val old: FakeVlcPlayer = runtime.player
            loadClip(engine) // replaces the session of [old]
            val current: FakeVlcPlayer = runtime.player
            current.fire { lengthChanged(2_000L) }
            val eventsBefore: Int = listener.events.size
            old.fire { timeChanged(999L) }
            old.fire { lengthChanged(77_000L) }
            old.fire { buffering(10f) }
            old.fire { finished() }
            old.fire { error() }
            old.displayFrame(4, 4, 0x445566)
            old.fire { bufferFormat(320, 240) }
            old.fire { playing() }
            runtime.drainTasks()
            assertEquals(eventsBefore, listener.events.size, "round $round: the replaced source reached the listener: ${listener.events.drop(eventsBefore)}")
            assertEquals(null, engine.frames.value, "round $round: a frame of the replaced source was published")
            assertEquals(2_000L, engine.durationMs(), "round $round: the replaced source changed the duration")
            assertEquals(0L, engine.positionMs(), "round $round: the replaced source moved the playhead")
            assertTrue(old.calls.none { it == "play" || it.startsWith("setTime") }, "round $round: ${old.calls}")
        }
        engine.dispose()
    }

    // D2-08 ---------------------------------------------------------------------------------------

    // player level: release mid-load, storms ------------------------------------------------------

    @Test
    fun `an engine disposed from inside the completion callback frees everything once and refuses a later load`() = runBlocking<Unit> {
        val engine: VlcjVideoEngine = newEngine()
        loadClip(engine)
        engine.start()
        val player: FakeVlcPlayer = runtime.player
        player.fire { playing() }
        listener.reaction = { event -> if (event == "completed") engine.dispose() }
        player.fire { finished() }
        awaitTrue(message = { "calls ${player.calls} released ${runtime.released}" }) {
            player.calls.count { it == "release" } == 1 && runtime.released == 1
        }
        val failure: Throwable? = runCatching { withTimeout(HANG_BOUND_MS) { engine.load(VideoSource.File(TestClip.file.path)) } }.exceptionOrNull()
        assertTrue(failure != null, "a load after dispose must fail")
        assertEquals(1, runtime.players.size, "no second native player after dispose")
    }
}
