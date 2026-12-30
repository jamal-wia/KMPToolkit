package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue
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
 * Round 3, against the engine's documented concurrency clauses (PlaybackEngine): "Never call the listener after release
 * returns, including callbacks queued on a platform thread" and "Every method except load returns without waiting for
 * native work" (release does not queue behind a transport call parked in the platform).
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA3ShadowMediaPlayer::class])
class MediaPlayerEngineParkedCallsAdvA3Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)

    @Before
    fun setUp() {
        AdvA3ShadowMediaPlayer.reset()
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        AdvA3ShadowMediaPlayer.reset()
        engine.release()
    }

    private fun MediaPlayer.shadow(): AdvA3ShadowMediaPlayer = Shadow.extract(this)

    private class CountingListener : PlaybackEngineListener {
        val total: AtomicInteger = AtomicInteger()
        override fun onCompleted() { total.incrementAndGet() }
        override fun onFailed(cause: Throwable) { total.incrementAndGet() }
        override fun onBufferingChanged(isBuffering: Boolean) { total.incrementAndGet() }
    }

    private suspend fun loadOnce(): Throwable? = coroutineScope {
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load") { loading.isCompleted }
        loading.await()
    }

    @Test
    fun `a release parked between clearing the cell and freeing the handle never touches the load that follows`() = runBlocking {
        val listener = CountingListener()
        engine.setListener(listener)
        assertNull(loadOnce())
        val first: MediaPlayer = assertNotNull(engine.livePlayer)

        val parked = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        AdvA3ShadowMediaPlayer.detachHook.set(Runnable {
            parked.countDown()
            check(letGo.await(30, TimeUnit.SECONDS)) { "the parked release was never let go" }
        })
        val releaser: Thread = thread(name = "adv-a3-parked-release") { engine.release() }
        try {
            assertTrue(parked.await(10, TimeUnit.SECONDS), "release() never reached its detach")
            assertNull(engine.livePlayer, "control: the cell is already empty while the handle is not freed")
            assertEquals(0, first.shadow().releases.get(), "control: the first handle is not freed yet")

            assertNull(loadOnce(), "a load while the older release is parked in the platform")
            val second: MediaPlayer = assertNotNull(engine.livePlayer)
            assertNotSame(first, second)

            // The first handle's completion listener is still attached (the parked release has not detached it yet).
            first.shadow().completionAll.get().last().onCompletion(first)
            assertEquals(0, listener.total.get(), "a late completion of the replaced handle reached the listener")
            second.shadow().completionAll.get().last().onCompletion(second)
            assertEquals(1, listener.total.get(), "control: the live handle's completion is reported")
        } finally {
            letGo.countDown()
            releaser.join(20_000L)
        }
        check(releaser.state == Thread.State.TERMINATED) { "the releasing thread hung" }
        pumpLooperUntil("the engine's IO thread to free the handle") { first.shadow().releases.get() >= 1 }
        letQueuedFreesRun(engine)
        assertEquals(1, first.shadow().releases.get(), "the older handle is freed once")
        val second: MediaPlayer = assertNotNull(engine.livePlayer, "the parked release must not have taken the new source")
        assertEquals(0, second.shadow().releases.get(), "the new source's handle must not be freed by the older release")
        engine.release()
        pumpLooperUntil("the engine's IO thread to free the handle") { second.shadow().releases.get() >= 1 }
        letQueuedFreesRun(engine)
        assertEquals(1, second.shadow().releases.get())
    }

    @Test
    fun `release does not queue behind a transport call parked in the platform`() = runBlocking {
        assertNull(loadOnce())
        val player: MediaPlayer = assertNotNull(engine.livePlayer)
        val entered = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        AdvA3ShadowMediaPlayer.positionHook.set(Runnable {
            entered.countDown()
            check(letGo.await(30, TimeUnit.SECONDS)) { "the parked position read was never let go" }
        })
        val answer = AtomicLong(-1L)
        val reader: Thread = thread(name = "adv-a3-position") { answer.set(engine.positionMs()) }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the position read never reached the platform")
            val releaser: Thread = thread(name = "adv-a3-release-behind-read") {
                engine.setVolume(0.5f)
                engine.release()
            }
            releaser.join(10_000L)
            assertEquals(Thread.State.TERMINATED, releaser.state, "release() waited for a platform call it does not own")
            assertTrue(reader.isAlive, "control: the position read is still parked in the platform")
            pumpLooperUntil("the engine's IO thread to free the handle") { player.shadow().releases.get() >= 1 }
            letQueuedFreesRun(engine)
            assertEquals(1, player.shadow().releases.get())
            assertNull(engine.livePlayer)
        } finally {
            letGo.countDown()
            reader.join(20_000L)
        }
        assertEquals(Thread.State.TERMINATED, reader.state)
        assertEquals(0L, answer.get(), "the parked read ended on a released handle and must answer 0")
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a3-parked.mp3"
    }
}
