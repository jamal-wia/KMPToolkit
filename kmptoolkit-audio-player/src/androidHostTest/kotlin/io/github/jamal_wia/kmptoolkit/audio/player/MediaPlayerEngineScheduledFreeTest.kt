package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * The native free of `MediaPlayerEngine.release()` runs on the engine's IO view and is always run: exactly once, also
 * when the dispatcher refuses the task (PlaybackEngine KDoc: "release() frees the loaded source"). The engine counts
 * the frees it scheduled and the frees that finished; these tests also prove that count is a real barrier, because
 * "freed exactly once" and "not freed" checks lean on it.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [ReleaseCountingShadowMediaPlayer::class])
class MediaPlayerEngineScheduledFreeTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val toClose: MutableList<ExecutorCoroutineDispatcher> = mutableListOf()

    @Before
    fun registerMedia() {
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun closeExecutors() {
        toClose.forEach { it.close() }
    }

    /** Runs tasks on the shared IO pool, except while [refusing] is set: then `dispatch` throws, as a shut-down pool does. */
    private class RefusingDispatcher(val refusing: AtomicBoolean) : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (refusing.get()) throw RejectedExecutionException("refused by the test")
            Dispatchers.IO.dispatch(context, block)
        }
    }

    /** Holds every task until the test drains it, so "scheduled but not yet run" is a state the test controls. */
    private class HeldDispatcher : CoroutineDispatcher() {
        val tasks: ConcurrentLinkedQueue<Runnable> = ConcurrentLinkedQueue()
        val holding: AtomicBoolean = AtomicBoolean(false)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (holding.get()) tasks += block else Dispatchers.IO.dispatch(context, block)
        }

        fun runHeld() {
            while (true) (tasks.poll() ?: return).run()
        }
    }

    private suspend fun awaitScheduledFrees(engine: MediaPlayerEngine) {
        pumpLooperUntil("the engine's scheduled frees to finish") { engine.queuedFrees == 0 }
    }

    private suspend fun load(engine: MediaPlayerEngine): MediaPlayer = coroutineScope {
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load") { loading.isCompleted }
        assertNull(loading.await())
        assertNotNull(engine.livePlayer)
    }

    @Test
    fun `a dispatcher that throws out of the dispatch still gets the handle freed exactly once`() = runBlocking {
        val refusing = AtomicBoolean(false)
        val engine = MediaPlayerEngine(context, ioView = RefusingDispatcher(refusing))
        val player: MediaPlayer = load(engine)

        refusing.set(true)
        engine.release()
        awaitScheduledFrees(engine)

        assertEquals(1, player.releaseCount(), "the free of a refused dispatch must run, in place")
        assertEquals(0, engine.queuedFrees)
    }

    @Test
    fun `an executor that refuses the task still gets the handle freed exactly once`() = runBlocking {
        val refusing = AtomicBoolean(false)
        val pool = Executors.newCachedThreadPool()
        val view: ExecutorCoroutineDispatcher = Executor { task: Runnable ->
            if (refusing.get()) throw RejectedExecutionException("refused by the test")
            pool.execute(task)
        }.asCoroutineDispatcher() as ExecutorCoroutineDispatcher
        toClose += view
        val engine = MediaPlayerEngine(context, ioView = view)
        val player: MediaPlayer = load(engine)

        // The library cancels the job of a refused task and hands the task to a fallback thread; the body must still run.
        refusing.set(true)
        engine.release()
        awaitScheduledFrees(engine)

        assertEquals(1, player.releaseCount(), "the free of a refused task must run on the fallback thread")
        assertEquals(0, engine.queuedFrees)
        pool.shutdown()
    }

    @Test
    fun `the barrier waits for a scheduled free and a second release adds none`() = runBlocking {
        val view = HeldDispatcher()
        val engine = MediaPlayerEngine(context, ioView = view)
        val player: MediaPlayer = load(engine)

        view.holding.set(true)
        engine.release()
        assertEquals(1, engine.queuedFrees, "control: the free is scheduled and has not run")
        assertEquals(0, player.releaseCount(), "control: nothing is freed while the task is held")

        engine.release()
        assertEquals(1, engine.queuedFrees, "a second release has no handle and schedules nothing")

        view.runHeld()
        awaitScheduledFrees(engine)
        assertEquals(1, player.releaseCount(), "the held free ran once")
        assertEquals(0, engine.queuedFrees)
    }

    private companion object {
        const val URL: String = "https://example.test/scheduled-free.mp3"
    }
}
