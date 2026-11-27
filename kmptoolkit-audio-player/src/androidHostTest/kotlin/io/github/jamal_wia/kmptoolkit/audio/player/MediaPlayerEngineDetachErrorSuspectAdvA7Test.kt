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

/**
 * Competition unit A, round 7: the window between the engine taking a handle out of service and the native free being
 * counted and scheduled, and a platform that throws something worse than a `RuntimeException` while the engine detaches.
 * Contract sources: PlaybackEngine "release() takes the loaded source out of service ... The platform's own teardown
 * of the native object may finish afterwards on a thread the engine owns, exactly once"; PLAN 6.2 (exactly once); the
 * engine's own KDoc of `queuedFrees` / `letQueuedFreesRun` (a barrier that tells "no free has run" from "no free is left").
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA7ShadowMediaPlayer::class])
class MediaPlayerEngineDetachErrorSuspectAdvA7Test {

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
     * PlaybackEngine / PLAN 6.2: every created `MediaPlayer` is freed exactly once. A platform whose listener detach
     * throws an `Error` (not a RuntimeException) must not leave the handle, which `release()` already took out of
     * service and nobody else can reach, unfreed.
     */
    @Test
    fun `a handle whose listener detach throws an error is still freed once`() = runBlocking {
        val engine = MediaPlayerEngine(context)
        val player: MediaPlayer = load(engine)
        AdvA7ShadowMediaPlayer.detachFailure.set(AssertionError("the platform refuses to detach"))
        val thrown: Throwable? = runCatching { engine.release() }.exceptionOrNull()
        AdvA7ShadowMediaPlayer.reset()
        assertNull(engine.livePlayer, "control: the handle is out of service whatever release() threw (threw: $thrown)")
        pumpLooperUntil("the handle to be freed although the detach threw", bound = 5.seconds) { player.shadow().releases.get() >= 1 }
        letQueuedFreesRun(engine)
        assertEquals(1, player.shadow().releases.get())
        assertEquals(0, engine.queuedFrees)
    }


    private companion object {
        const val URL: String = "https://example.test/detach-window-a7.mp3"
        const val NEVER_URL: String = "https://example.test/detach-window-a7-never.mp3"
    }
}
