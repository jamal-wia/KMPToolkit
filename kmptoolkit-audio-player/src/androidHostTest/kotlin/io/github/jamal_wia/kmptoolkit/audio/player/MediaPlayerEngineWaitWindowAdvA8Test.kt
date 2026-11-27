package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Competition unit A, round 8: a `release()` that lands after the load registered its wait for the preparation but before
 * the load has called `prepareAsync`. Contract sources: PlaybackEngine "release() takes the loaded source out of service
 * before it returns ... from then on nothing is reported for it and nothing reaches it"; docs 05-platform-notes "release()
 * also ends a load that is waiting for the platform to prepare" and "never calls `prepareAsync` on the freed handle";
 * decision D-4 (a release during the wait resumes the waiting load with a `CancellationException`).
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA8ShadowMediaPlayer::class])
class MediaPlayerEngineWaitWindowAdvA8Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()

    @Before
    fun setUp() {
        AdvA8ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        AdvA8ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA8ShadowMediaPlayer = Shadow.extract(this)

    /**
     * Runs a load whose first platform call after the registered wait releases the engine from the load's own thread
     * and waits (bounded) until the native free has run; returns what the load ended with.
     */
    private suspend fun loadReleasedInTheWindow(engine: MediaPlayerEngine): Throwable? = coroutineScope {
        val freed = CountDownLatch(1)
        AdvA8ShadowMediaPlayer.releaseHook.set(Runnable { freed.countDown() })
        AdvA8ShadowMediaPlayer.afterRegisteredWait.set(
            Runnable {
                engine.release()
                check(freed.await(10, TimeUnit.SECONDS)) { "the native free never ran" }
            },
        )
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load to end", bound = 15.seconds) { loading.isCompleted }
        loading.await()
    }

    /**
     * D-4 / docs: a release that lands while the load waits for the preparation ends the load with a
     * `CancellationException`. Here the release lands right after the wait was registered; the load must not turn it
     * into a platform `IllegalStateException`.
     */
    @Test
    fun `a release after the wait was registered ends the load with a cancellation`() = runBlocking {
        val engine = MediaPlayerEngine(context)
        val ended: Throwable? = loadReleasedInTheWindow(engine)
        letQueuedFreesRun(engine)
        val player: MediaPlayer = assertNotNull(created.singleOrNull(), "control: exactly one handle was created")
        assertEquals(1, player.shadow().releases.get(), "control: the release freed the handle once")
        assertNull(engine.livePlayer, "control: nothing is loaded")
        assertTrue(ended is CancellationException, "the load ended with $ended instead of a CancellationException")
    }

    /** PlaybackEngine: after `release()` returned nothing reaches the handle; the docs: never `prepareAsync` on a freed handle. */
    @Test
    fun `no preparation is started on a handle that release already took out of service`() = runBlocking {
        val engine = MediaPlayerEngine(context)
        loadReleasedInTheWindow(engine)
        letQueuedFreesRun(engine)
        val player: MediaPlayer = assertNotNull(created.singleOrNull(), "control: exactly one handle was created")
        assertEquals(1, player.shadow().releases.get(), "control: the release freed the handle once")
        assertEquals(0, player.shadow().prepareAfterRelease.get(), "prepareAsync reached a released handle")
    }

    private companion object {
        const val URL: String = "https://example.test/wait-window-a8.mp3"
    }
}
