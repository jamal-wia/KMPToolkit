package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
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
 * PlaybackEngine: "[load] honors cancellation and returns promptly after it, whatever the native side does. Work it
 * abandons frees its own resources when it finishes", and "Every method except [load] returns without waiting for
 * native work". A native `MediaPlayer.release()` that blocks (it does while a network prepare is in flight) neither
 * keeps a cancelled `load` nor `release()` itself from returning.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA6ShadowMediaPlayer::class])
class MediaPlayerEngineSlowReleaseSuspectAdvA6Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)
    private val gate: OpenGate = OpenGate()

    @Before
    fun setUp() {
        AdvA6ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        gate.open()
        AdvA6ShadowMediaPlayer.reset()
        engine.release()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA6ShadowMediaPlayer = Shadow.extract(this)

    @Test
    fun `a load cancelled while waiting for prepare returns although the native release blocks`() = runBlocking {
        AdvA6ShadowMediaPlayer.manualPrepare.set(true)
        val waiting = CountDownLatch(1)
        AdvA6ShadowMediaPlayer.prepareHook.set(Runnable { waiting.countDown() })
        AdvA6ShadowMediaPlayer.releaseHook.set(Runnable { gate.park() })
        coroutineScope {
            val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            pumpLooperUntil("the load to wait for prepare") { waiting.count == 0L }
            loading.cancel()
            try {
                pumpLooperUntil("the cancelled load to return although native release blocks", bound = 5.seconds) {
                    loading.isCompleted
                }
            } finally {
                gate.open()
            }
            pumpLooperUntil("the load to end after the gate opened") { loading.isCompleted }
        }
        assertEquals(0L, gate.entered.count, "control: the native release was reached")
        assertEquals(1, created.single().shadow().releases.get(), "control: the handle is freed once in the end")
    }

    @Test
    fun `release returns without waiting for a native release that blocks`() = runBlocking {
        coroutineScope {
            val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            pumpLooperUntil("the load") { loading.isCompleted }
            assertEquals(null, loading.await())
        }
        AdvA6ShadowMediaPlayer.releaseHook.set(Runnable { gate.park() })
        val pool = Executors.newSingleThreadExecutor()
        val returned = CountDownLatch(1)
        try {
            pool.execute { engine.release(); returned.countDown() }
            assertTrue(gate.entered.await(10, TimeUnit.SECONDS), "control: the native release was reached")
            val ok: Boolean = returned.await(5, TimeUnit.SECONDS)
            gate.open()
            assertTrue(returned.await(10, TimeUnit.SECONDS), "release never returned even after the gate opened")
            assertTrue(ok, "PlaybackEngine: every method except load returns without waiting for native work; release() waited")
        } finally {
            gate.open()
            pool.shutdownNow()
        }
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a6-slow-release.mp3"
    }
}
