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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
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
 * Competition unit A, round 7 (concurrency-storm + resource-starvation), the engine's IO view misbehaving. Contract
 * sources: PlaybackEngine "release() ... frees [the source] ... exactly once", "[load] reports failure by throwing" and
 * "honors cancellation", PLAN 6.2 "the orphaned MediaPlayer is released exactly once". The view is the engine's own
 * dispatcher of opens and native frees (an internal constructor parameter, the seam the round-6c fixer added).
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [ReleaseCountingShadowMediaPlayer::class])
class MediaPlayerEngineRefusedOpenSuspectAdvA7Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()
    private val toClose: MutableList<ExecutorCoroutineDispatcher> = mutableListOf()

    @Before
    fun setUp() {
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        toClose.forEach { it.close() }
        ShadowMediaPlayer.setCreateListener(null)
    }

    /** Keeps every task for the test to run; while [armed], throws out of `dispatch` after it took the task. */
    private class HeldThenThrowDispatcher(val armed: AtomicBoolean) : CoroutineDispatcher() {
        val tasks: ConcurrentLinkedQueue<Runnable> = ConcurrentLinkedQueue()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks += block
            if (armed.get()) throw IllegalStateException("the view failed after it took the task")
        }

        fun runHeld() {
            while (true) (tasks.poll() ?: return).run()
        }
    }

    private suspend fun loadOk(engine: MediaPlayerEngine): MediaPlayer = coroutineScope {
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load", bound = 10.seconds) { loading.isCompleted }
        assertNull(loading.await())
        assertNotNull(engine.livePlayer)
    }

    /**
     * PlaybackEngine: "[load] reports failure by throwing" / "honors cancellation": a load whose open task the view
     * refuses (an executor that rejects, as a shut-down pool does) must end, with a failure, not wait for ever.
     */
    @Test
    fun `a load whose open task an executor view refuses ends instead of waiting for ever`() = runBlocking {
        val refusing = AtomicBoolean(true)
        val pool = Executors.newCachedThreadPool()
        val view: ExecutorCoroutineDispatcher = Executor { task: Runnable ->
            if (refusing.get()) throw RejectedExecutionException("refused by the test")
            pool.execute(task)
        }.asCoroutineDispatcher() as ExecutorCoroutineDispatcher
        toClose += view
        val engine = MediaPlayerEngine(context, ioView = view)
        coroutineScope {
            val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            try {
                // Either ending is acceptable (it throws, or the library's fallback thread runs the open and it succeeds);
                // waiting for ever is not.
                pumpLooperUntil("a load whose open the view refused to end", bound = 5.seconds) { loading.isCompleted }
            } finally {
                loading.cancel()
                refusing.set(false)
            }
        }
        // control: the engine still works once the view takes tasks again
        refusing.set(false)
        engine.release()
        loadOk(engine)
        assertTrue(created.size >= 1)
        engine.release()
        letQueuedFreesRun(engine)
        pool.shutdown()
    }

}

private const val URL: String = "https://example.test/hostile-view-a7.mp3"
