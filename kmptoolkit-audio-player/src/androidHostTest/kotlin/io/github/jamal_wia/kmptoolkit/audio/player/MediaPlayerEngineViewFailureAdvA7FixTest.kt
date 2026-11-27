package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Round 7 fix of unit A: adjacent tests of the invariants behind A7-1..A7-5. Contract sources: PlaybackEngine
 * "release() ... exactly once", "[load] reports failure by throwing", PLAN 6.2 (a handle that left the cell is freed
 * once), the engine's `queuedFrees` barrier. The engine's IO view is the internal constructor seam.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA7ShadowMediaPlayer::class])
class MediaPlayerEngineViewFailureAdvA7FixTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()
    private val toClose: MutableList<ExecutorCoroutineDispatcher> = mutableListOf()

    @Before
    fun setUp() {
        AdvA7ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        toClose.forEach { it.close() }
        AdvA7ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA7ShadowMediaPlayer = Shadow.extract(this)

    /** Runs tasks on the IO pool, or keeps them for the test while [holding], or throws [failure] after taking one while [armed]. */
    private class SwitchView : CoroutineDispatcher() {
        val holding: AtomicBoolean = AtomicBoolean(false)
        val armed: AtomicBoolean = AtomicBoolean(false)
        var failure: Throwable = IllegalStateException("the view failed after it took the task")
        val held: ConcurrentLinkedQueue<Runnable> = ConcurrentLinkedQueue()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (holding.get() || armed.get()) held += block else Dispatchers.IO.dispatch(context, block)
            if (armed.get()) throw failure
        }

        fun runHeld() {
            while (true) (held.poll() ?: return).run()
        }
    }

    private suspend fun kotlinx.coroutines.CoroutineScope.loadOk(engine: MediaPlayerEngine): MediaPlayer {
        val loading: Deferred<Throwable?> = async { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load") { loading.isCompleted }
        assertNull(loading.await())
        return assertNotNull(engine.livePlayer)
    }

    /** A view that takes the free task and then throws an `Error`: the handle is freed once, whether or not the coroutine library lets the Error out of the launch. */
    @Test
    fun `a view that takes the free task and then throws an error still frees the handle once`() =
        runTest(timeout = 60.seconds) {
            val view = SwitchView()
            val engine = MediaPlayerEngine(context, ioView = view)
            val player: MediaPlayer = loadOk(engine)
            val error = AssertionError("the view died after it took the task")
            view.failure = error
            view.armed.set(true)
            val thrown: Throwable? = runCatching { engine.release() }.exceptionOrNull()
            assertTrue(thrown == null || thrown === error, "release() may only throw the view's own Error, not another: $thrown")
            assertEquals(1, view.held.size, "control: the view holds the one free task it took")
            view.runHeld()
            letQueuedFreesRun(engine)
            assertEquals(1, player.shadow().releases.get())
            assertEquals(0, engine.queuedFrees)
        }

    /** A platform whose listener setter throws a RuntimeException: release() returns normally and the handle is freed once. */
    @Test
    fun `a runtime exception from a listener setter during release still frees the handle once`() =
        runTest(timeout = 60.seconds) {
            val engine = MediaPlayerEngine(context)
            val player: MediaPlayer = loadOk(engine)
            val detachesBefore: Int = player.shadow().preparedDetaches.get()
            AdvA7ShadowMediaPlayer.detachFailure.set(IllegalStateException("refused"))
            engine.release()
            AdvA7ShadowMediaPlayer.reset()
            letQueuedFreesRun(engine)
            assertEquals(1, player.shadow().releases.get())
            assertEquals(detachesBefore + 1, player.shadow().preparedDetaches.get(), "control: the failing setter was reached")
            assertEquals(0, engine.queuedFrees)
        }

    /** An Error from a listener setter reaches the caller of release() after the handle's free was scheduled. */
    @Test
    fun `an error from a listener setter during release reaches the caller but the handle is freed once`() =
        runTest(timeout = 60.seconds) {
            val engine = MediaPlayerEngine(context)
            val player: MediaPlayer = loadOk(engine)
            val error = AssertionError("the platform refuses to detach")
            AdvA7ShadowMediaPlayer.detachFailure.set(error)
            val thrown: Throwable? = runCatching { engine.release() }.exceptionOrNull()
            AdvA7ShadowMediaPlayer.reset()
            assertSame(error, thrown)
            letQueuedFreesRun(engine)
            assertEquals(1, player.shadow().releases.get())
            assertEquals(0, engine.queuedFrees)
            // control: a second release has nothing left to free
            engine.release()
            letQueuedFreesRun(engine)
            assertEquals(1, player.shadow().releases.get())
        }

    /** The count of a free held in the view stays up until it ran: a count read right after release() is not final (A7-5 deterministic form). */
    @Test
    fun `a release count read right after release is final only after the barrier`() =
        runTest(timeout = 60.seconds) {
            val view = SwitchView()
            val engine = MediaPlayerEngine(context, ioView = view)
            val player: MediaPlayer = loadOk(engine)
            view.holding.set(true)
            engine.release()
            assertEquals(0, player.shadow().releases.get(), "control: the free is scheduled, not run")
            assertEquals(1, engine.queuedFrees)
            view.runHeld()
            letQueuedFreesRun(engine)
            assertEquals(1, player.shadow().releases.get())
            assertEquals(0, engine.queuedFrees)
        }

    /** A view whose dispatch throws on the open: load throws, no platform work, nothing leaks as an uncaught exception, the engine is reusable. */
    @Test
    fun `an open whose dispatch throws fails the load without an uncaught exception and the engine stays usable`() =
        runTest(timeout = 60.seconds) {
            val view = SwitchView()
            val engine = MediaPlayerEngine(context, ioView = view)
            view.armed.set(true)
            val thrown: Throwable? = runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull()
            assertNotNull(thrown, "a load whose open the view refused must fail")
            assertTrue(created.isEmpty(), "no platform handle may be created for a refused open")
            assertNull(engine.livePlayer)
            view.armed.set(false)
            view.held.clear()
            loadOk(engine)
            engine.release()
            letQueuedFreesRun(engine)
            assertEquals(0, engine.queuedFrees)
        }

    /** An executor view that rejects the open: load fails with the rejection, never runs the blocking open itself. */
    @Test
    fun `an open that an executor view rejects fails the load with the rejection and creates no handle`() =
        runTest(timeout = 60.seconds) {
            val pool = Executors.newCachedThreadPool()
            val refusing = AtomicBoolean(true)
            val view: ExecutorCoroutineDispatcher = Executor { task: Runnable ->
                if (refusing.get()) throw RejectedExecutionException("refused by the test") else pool.execute(task)
            }.asCoroutineDispatcher() as ExecutorCoroutineDispatcher
            toClose += view
            val engine = MediaPlayerEngine(context, ioView = view)
            val loading: Deferred<Throwable?> = async(Dispatchers.Default) {
                runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull()
            }
            pumpLooperUntil("a load whose open the view refused to end", bound = 10.seconds) { loading.isCompleted }
            assertIs<RejectedExecutionException>(loading.await())
            assertTrue(created.isEmpty(), "control: the refused open never ran")
            refusing.set(false)
            loadOk(engine)
            engine.release()
            letQueuedFreesRun(engine)
            assertEquals(1, created.single().shadow().releases.get())
            pool.shutdown()
        }

    private companion object {
        const val URL: String = "https://example.test/view-failure-a7fix.mp3"
    }
}
