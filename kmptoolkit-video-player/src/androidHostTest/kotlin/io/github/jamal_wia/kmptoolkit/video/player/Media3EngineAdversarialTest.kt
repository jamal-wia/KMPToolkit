package io.github.jamal_wia.kmptoolkit.video.player

import android.content.Context
import android.os.Looper
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.test.utils.FakeMediaSource
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import io.github.jamal_wia.kmptoolkit.video.player.Media3TestSupport.launchOnMain
import io.github.jamal_wia.kmptoolkit.video.player.Media3TestSupport.runMainLooperUntil
import io.github.jamal_wia.kmptoolkit.video.player.Media3TestSupport.runSuspending
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Main-thread confinement and re-initialisation of the Media3 engine under adversarial callers.
 *
 * ExoPlayer lives on the main looper; the engine promises that any thread may call it, that calls
 * keep each caller's order, that nothing waits for the main thread, and that nothing is reported
 * once the engine has been released. Every wait on another thread here is bounded and fails with a
 * filtered thread dump, so a deadlock is a quick, readable failure.
 */
@OptIn(ToolkitInternalApi::class)
@RunWith(AndroidJUnit4::class)
class Media3EngineAdversarialTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val source: VideoSource = VideoSource.Asset("clips/intro.mp4")

    /** An ExoPlayer that records, in the order they reach it on the looper, the positions it was asked to seek to. */
    private class SeekRecordingPlayer(
        private val delegate: ExoPlayer,
        val seeks: MutableList<Long>,
    ) : ExoPlayer by delegate {
        override fun seekTo(positionMs: Long) {
            seeks += positionMs
            delegate.seekTo(positionMs)
        }
    }

    private fun recordingEngine(
        seeks: MutableList<Long>,
        created: (ExoPlayer) -> Unit = {},
    ): Media3VideoEngine = Media3VideoEngine(
        context = context,
        looper = Looper.getMainLooper(),
        playerFactory = { playerContext: Context, looper: Looper ->
            val real: ExoPlayer = TestExoPlayerBuilder(playerContext).setLooper(looper).build()
            created(real)
            SeekRecordingPlayer(real, seeks)
        },
        mediaSourceFactory = { _, _ -> Media3TestSupport.fakeSource() },
    )

    private fun dump(): String = Thread.getAllStackTraces().entries
        .filter { (thread: Thread, _) ->
            DUMP_PREFIXES.any { thread.name.startsWith(it) }
        }
        .joinToString("\n") { (thread: Thread, frames: Array<StackTraceElement>) ->
            "${thread.name} [${thread.state}]\n" + frames.take(DUMP_FRAMES).joinToString("\n") { "    at $it" }
        }

    private fun joinOrFail(what: String, vararg threads: Thread) {
        val deadline: Long = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(JOIN_MS)
        for (worker: Thread in threads) {
            worker.join(((deadline - System.nanoTime()) / 1_000_000L).coerceAtLeast(1L))
            if (worker.isAlive) fail("$what: ${worker.name} is still blocked after ${JOIN_MS} ms\n${dump()}")
        }
    }

    // --- Main-thread confinement ---

    // --- Release against queued and off-looper callers ---

    @Test
    fun `release on the looper thread behind queued off-looper calls returns at once and nothing is reported after it`() {
        repeat(CYCLES) { cycle: Int ->
            val listener = RecordingEngineListener()
            var exo: ExoPlayer? = null
            val engine: Media3VideoEngine = recordingEngine(mutableListOf()) { exo = it }
            engine.setListener(listener)
            runSuspending { engine.load(source) }.getOrThrow()

            val caller: Thread = thread(name = "queued-$cycle") {
                repeat(QUEUED_CALLS) { step: Int ->
                    engine.seekTo(step * 10L)
                    engine.start()
                    engine.pause()
                }
                engine.start()
            }
            joinOrFail("cycle $cycle queueing", caller)

            // The main looper has not run any of it: release and dispose queue behind the calls.
            engine.release()
            engine.dispose()
            ShadowLooper.idleMainLooper()

            assertTrue(requireNotNull(exo).isReleased, "cycle $cycle: the ExoPlayer was not released")
            assertEquals(0L, engine.positionMs(), "cycle $cycle: position after release")
            assertNull(engine.playerForSurface(), "cycle $cycle: a disposed engine handed out a player")
            val settledCompletions: Int = listener.completions.size
            val settledFailures: Int = listener.failures.size
            val settledBuffering: Int = listener.buffering.size
            repeat(10) { ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS) }
            assertEquals(settledCompletions, listener.completions.size, "cycle $cycle: completion after release")
            assertEquals(settledFailures, listener.failures.size, "cycle $cycle: failure after release")
            assertEquals(settledBuffering, listener.buffering.size, "cycle $cycle: buffering after release")
            assertTrue(listener.completions.isEmpty(), "cycle $cycle: the source ended although it was released first")
        }
    }

    @Test
    fun `release from another thread while the main looper is paused does not wait for it`() {
        repeat(CYCLES) { cycle: Int ->
            var exo: ExoPlayer? = null
            val engine: Media3VideoEngine = recordingEngine(mutableListOf()) { exo = it }
            val player: VideoPlayer = createVideoPlayer(engine = engine, coroutineContext = Dispatchers.Unconfined)
            runSuspending { player.prepare(source) }.getOrThrow()
            player.play()

            // Main is not pumping; a deadlock against it would never return.
            val releaser: Thread = thread(name = "releaser-$cycle") {
                player.release()
                player.release()
                player.play()
                player.seekTo(1_000L)
            }
            joinOrFail("cycle $cycle release", releaser)
            ShadowLooper.idleMainLooper()

            assertTrue(requireNotNull(exo).isReleased, "cycle $cycle: the ExoPlayer was not released")
            assertEquals(VideoPlayerState.Idle, player.stateFlow.value, "cycle $cycle: state after release")
            assertNull(player.media3PlayerOrNull(), "cycle $cycle: a released player still has a Media3 player")
        }
    }

    @Test
    fun `release on the main thread while a prepare is parked on the looper unwinds the prepare and releases once`() {
        repeat(CYCLES) { cycle: Int ->
            var exo: ExoPlayer? = null
            val neverPrepares = FakeMediaSource().apply { setAllowPreparation(false) }
            val engine: Media3VideoEngine = Media3TestSupport.newEngine(
                context,
                created = { exo = it },
                mediaSources = { _, _ -> neverPrepares },
            )
            val player: VideoPlayer = createVideoPlayer(engine = engine, coroutineContext = Dispatchers.Unconfined)
            val loading: Job = launchOnMain { player.prepare(source) }
            runMainLooperUntil { exo?.mediaItemCount == 1 }

            player.release()
            runMainLooperUntil { loading.isCompleted }
            ShadowLooper.idleMainLooper()

            assertTrue(requireNotNull(exo).isReleased, "cycle $cycle: the ExoPlayer was not released")
            assertEquals(VideoPlayerState.Idle, player.stateFlow.value, "cycle $cycle: state after release")
        }
    }

    // --- Re-initialisation ---

    @Test
    fun `a create prepare play release cycle releases the ExoPlayer and leaves no playback thread behind`() {
        val created: MutableList<ExoPlayer> = mutableListOf()
        val baseline: Int = playbackThreads()

        repeat(CYCLES_REINIT) { cycle: Int ->
            val engine: Media3VideoEngine = Media3TestSupport.newEngine(context, created = { created += it })
            val player: VideoPlayer = createVideoPlayer(engine = engine, coroutineContext = Dispatchers.Unconfined)
            assertTrue(player.media3PlayerOrNull() != null, "cycle $cycle: no surface player before prepare")
            runSuspending { player.prepare(source) }.getOrThrow()
            player.play()
            player.release()
            ShadowLooper.idleMainLooper()
            assertNull(player.media3PlayerOrNull(), "cycle $cycle: a Media3 player survived release")
        }

        assertEquals(CYCLES_REINIT, created.size, "one ExoPlayer per player: created")
        assertEquals(CYCLES_REINIT, created.count { it.isReleased }, "ExoPlayers released")

        // A player that is released before anything asked for its ExoPlayer must not build one.
        repeat(CYCLES_REINIT) {
            val engine: Media3VideoEngine = Media3TestSupport.newEngine(context, created = { created += it })
            val player: VideoPlayer = createVideoPlayer(engine = engine, coroutineContext = Dispatchers.Unconfined)
            player.release()
            ShadowLooper.idleMainLooper()
        }
        assertEquals(CYCLES_REINIT, created.size, "releasing an untouched player built an ExoPlayer")

        // ExoPlayer's playback thread exits asynchronously after release; allow it a bounded settle.
        val deadline: Long = System.nanoTime() + TimeUnit.SECONDS.toNanos(SETTLE_S)
        while (playbackThreads() > baseline && System.nanoTime() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20L)
        }
        assertTrue(
            playbackThreads() <= baseline,
            "playback threads ${playbackThreads()} did not return to the baseline $baseline\n${dump()}",
        )
    }

    // --- More attacks ---

    @Test
    fun `dispose while a load is parked ends the load and a later load fails fast`() {
        repeat(CYCLES) { cycle: Int ->
            var exo: ExoPlayer? = null
            val neverPrepares = FakeMediaSource().apply { setAllowPreparation(false) }
            val engine: Media3VideoEngine = Media3TestSupport.newEngine(
                context,
                created = { exo = it },
                mediaSources = { _, _ -> neverPrepares },
            )
            val loading: Job = launchOnMain { engine.load(source) }
            runMainLooperUntil { exo?.mediaItemCount == 1 }

            engine.release()
            engine.dispose()
            runMainLooperUntil { loading.isCompleted }
            ShadowLooper.idleMainLooper()

            assertTrue(requireNotNull(exo).isReleased, "cycle $cycle: not released")
            assertTrue(
                runSuspending { engine.load(source) }.exceptionOrNull() is IllegalStateException,
                "cycle $cycle: a load on a disposed engine did not fail fast",
            )
        }
    }

    private fun playbackThreads(): Int =
        Thread.getAllStackTraces().keys.count { it.isAlive && it.name.startsWith("ExoPlayer:") }

    private companion object {
        const val JOIN_MS: Long = 5_000L
        const val CYCLES: Int = 1
        const val CYCLES_REINIT: Int = 1
        const val QUEUED_CALLS: Int = 40
        const val SETTLE_S: Long = 5L
        const val DUMP_FRAMES: Int = 12
        val DUMP_PREFIXES: List<String> =
            listOf("kmptoolkit-", "main", "DefaultDispatcher-", "JavaFX", "ExoPlayer", "storm-", "queued-", "releaser-")
    }
}
