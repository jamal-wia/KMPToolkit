package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/** A state cell that tells [onCleared] after a successful compare-and-set to `null`; every other member is the inner cell's. */
private class ClearSpyCell<T : Any>(private val inner: MutableStateFlow<T?>, private val onCleared: () -> Unit) : MutableStateFlow<T?> by inner {
    override fun compareAndSet(expect: T?, update: T?): Boolean {
        val ok: Boolean = inner.compareAndSet(expect, update)
        if (ok && expect != null && update == null) onCleared()
        return ok
    }
}

/**
 * Competition unit A, round 7: the window between the engine taking a handle out of service and the native free being
 * counted and scheduled, and a platform that throws something worse than a `RuntimeException` while the engine detaches.
 * Contract sources: PlaybackEngine "release() takes the loaded source out of service ... The platform's own teardown
 * of the native object may finish afterwards on a thread the engine owns, exactly once"; PLAN 6.2 (exactly once); the
 * engine's own KDoc of `queuedFrees` / `letQueuedFreesRun` (a barrier that tells "no free has run" from "no free is left").
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA7ShadowMediaPlayer::class])
class MediaPlayerEngineCountWindowSuspectAdvA7Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()
    private val go: CountDownLatch = CountDownLatch(1)

    @Before
    fun setUp() {
        AdvA7ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(NEVER_URL), ShadowMediaPlayer.MediaInfo(10_000, -1))
    }

    @After
    fun tearDown() {
        go.countDown()
        AdvA7ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA7ShadowMediaPlayer = Shadow.extract(this)

    private suspend fun load(engine: MediaPlayerEngine): MediaPlayer = coroutineScope {
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load", bound = 10.seconds) { loading.isCompleted }
        assertNull(loading.await())
        assertNotNull(engine.livePlayer)
    }

    /** Holds every task for the test to run. */
    private class HeldView : CoroutineDispatcher() {
        val tasks: ConcurrentLinkedQueue<Runnable> = ConcurrentLinkedQueue()
        override fun dispatch(context: CoroutineContext, block: Runnable) { tasks += block }
        fun runHeld() { while (true) (tasks.poll() ?: return).run() }
    }

    /**
     * Once a `release()` on another thread has taken the handle out of service (it can no longer be reached) its free
     * must already be counted: the engine's barrier, which tells "no free has run" from "no free is left", must not read
     * zero in that window, or a "not freed yet" or "freed once" check run right after it races the scheduling. The
     * releasing thread is parked right after the cell was cleared.
     */
    @Test
    fun `a handle that was taken out of service by a release in flight already counts as a free to wait for`() = runBlocking {
        val engine = MediaPlayerEngine(context)
        val player: MediaPlayer = load(engine)
        val field = MediaPlayerEngine::class.java.getDeclaredField("slot")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val inner = field.get(engine) as MutableStateFlow<Any?>
        val releaser = AtomicReference<Thread?>(null)
        val parked = CountDownLatch(1)
        val once = AtomicBoolean(false)
        field.set(engine, ClearSpyCell(inner) {
            if (Thread.currentThread() === releaser.get() && once.compareAndSet(false, true)) {
                parked.countDown()
                check(go.await(30, TimeUnit.SECONDS)) { "the test never let the releasing thread go" }
            }
        })
        val finished = CountDownLatch(1)
        val t: Thread = thread(start = true) { releaser.set(Thread.currentThread()); engine.release(); finished.countDown() }
        try {
            assertTrue(parked.await(10, TimeUnit.SECONDS), "control: the release cleared the cell and is parked")
            assertNull(engine.livePlayer, "control: the handle is out of service")
            assertEquals(0, player.shadow().releases.get(), "control: nothing is freed yet")
            assertTrue(
                engine.queuedFrees >= 1,
                "the handle is out of service and its free is not counted: a barrier on queuedFrees passes before the free exists",
            )
        } finally {
            go.countDown()
        }
        assertTrue(finished.await(10, TimeUnit.SECONDS))
        letQueuedFreesRun(engine)
        assertEquals(1, player.shadow().releases.get())
        t.join(5_000)
    }


    private companion object {
        const val URL: String = "https://example.test/detach-window-a7.mp3"
        const val NEVER_URL: String = "https://example.test/detach-window-a7-never.mp3"
    }
}
