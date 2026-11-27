package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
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
 * Adjacent tests of the round 6 fixes (A6-1, A6-2), same sentences as the suspects:
 * PlaybackEngine "[load] honors cancellation and returns promptly after it, whatever the native side does. Work it
 * abandons frees its own resources when it finishes", and "[setVolume] and [setLooping] apply to the loaded source and to
 * every later one until changed".
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA6ShadowMediaPlayer::class])
class MediaPlayerEngineOffPathFixAdvA6Test {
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

    private suspend fun loadOnce(): Throwable? = coroutineScope {
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load") { loading.isCompleted }
        loading.await()
    }

    @Test
    fun `the engine loads again while the native release of a cancelled load is still blocked`() = runBlocking {
        AdvA6ShadowMediaPlayer.manualPrepare.set(true)
        val waiting = CountDownLatch(1)
        AdvA6ShadowMediaPlayer.prepareHook.set(Runnable { waiting.countDown() })
        AdvA6ShadowMediaPlayer.releaseHook.set(Runnable { gate.park() })
        coroutineScope {
            val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            pumpLooperUntil("the load to wait for prepare") { waiting.count == 0L }
            loading.cancel()
            pumpLooperUntil("the cancelled load to return although native release blocks", bound = 5.seconds) {
                loading.isCompleted
            }
        }
        assertNull(engine.livePlayer, "a cancelled load leaves nothing loaded")
        pumpLooperUntil("the native release to be reached") { gate.entered.count == 0L }
        AdvA6ShadowMediaPlayer.manualPrepare.set(false)
        assertNull(loadOnce(), "control: the next load works while the first handle's release is still parked")
        val second: MediaPlayer = created.last()
        assertTrue(engine.livePlayer === second, "the second handle is the live one")
        assertEquals(0, second.shadow().releases.get(), "the live handle is not released")
        gate.open()
        pumpLooperUntil("the parked release to finish") { created.first().shadow().releases.get() == 1 }
        assertEquals(2, created.size, "control: exactly two handles were created")
        assertEquals(1, created.first().shadow().releases.get(), "the cancelled load's handle is freed exactly once")
        assertEquals(0, second.shadow().releases.get(), "the later handle was not touched by the late release")
    }

    @Test
    fun `a refused looping does not keep the volume from the loaded source`() = runBlocking {
        engine.setVolume(0.25f)
        AdvA6ShadowMediaPlayer.loopingFailure.set(IllegalStateException("looping refused"))
        assertNull(loadOnce(), "control: the load returned normally (the refusal is swallowed)")
        val handle: MediaPlayer = created.single()
        assertTrue(engine.livePlayer === handle, "control: the handle is the live one")
        assertEquals(0.25f, handle.shadow().lastVolume.get(), "setVolume(0.25) was requested before the load")
    }

    @Test
    fun `refusing both settings still returns a loaded source that takes later settings`() = runBlocking {
        engine.setVolume(0.25f)
        engine.setLooping(true)
        AdvA6ShadowMediaPlayer.volumeFailure.set(IllegalStateException("volume refused"))
        AdvA6ShadowMediaPlayer.loopingFailure.set(IllegalStateException("looping refused"))
        assertNull(loadOnce(), "the refusals are swallowed, the load returns normally")
        val handle: MediaPlayer = created.single()
        assertTrue(engine.livePlayer === handle, "the handle is the live one")
        AdvA6ShadowMediaPlayer.volumeFailure.set(null)
        AdvA6ShadowMediaPlayer.loopingFailure.set(null)
        engine.setLooping(true)
        engine.setVolume(0.5f)
        assertTrue(handle.isLooping, "a later setLooping reaches the live handle")
        assertEquals(0.5f, handle.shadow().lastVolume.get(), "a later setVolume reaches the live handle")
        assertEquals(0, handle.shadow().releases.get(), "control: not released")
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a6-offpath.mp3"
    }
}
