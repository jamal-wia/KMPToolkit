package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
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
 * PlaybackEngine: "[release] frees the loaded source ... must be idempotent and safe after a failed [load]" and "[load]
 * reports failure by throwing". Round 2 (A2-3) made `release()` free the handle although detaching a listener threw
 * `IllegalStateException`; the same platform refusal in another exception class still skips the free, and a
 * `player.release()` that throws another `RuntimeException` replaces the failure `load` was reporting.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA3ShadowMediaPlayer::class])
class MediaPlayerEngineHostileReleaseSuspectAdvA3Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)

    @Before
    fun setUp() {
        AdvA3ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        AdvA3ShadowMediaPlayer.reset()
        engine.release()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA3ShadowMediaPlayer = Shadow.extract(this)

    private suspend fun loadOnce(): Throwable? = coroutineScope {
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load") { loading.isCompleted }
        loading.await()
    }

    @Test
    fun `a platform that refuses to detach with any runtime exception still has its handle released`() = runBlocking {
        assertNull(loadOnce())
        AdvA3ShadowMediaPlayer.detachFailure.set(RuntimeException("the platform refuses to detach"))
        runCatching { engine.release() }
        assertNull(engine.livePlayer, "the cell is empty either way")
        pumpLooperUntil("the engine's IO thread to free the handle") { created.single().shadow().releases.get() >= 1 }
        letQueuedFreesRun(engine)
        assertEquals(1, created.single().shadow().releases.get(), "the handle leaked: release() threw before freeing it")
    }

    @Test
    fun `a handle whose release throws does not replace the failure the load reports`() = runBlocking {
        AdvA3ShadowMediaPlayer.prepareFailure.set(IllegalStateException("prepare refused"))
        AdvA3ShadowMediaPlayer.releaseFailure.set(RuntimeException("release refused"))
        val failure: Throwable? = loadOnce()
        pumpLooperUntil("the engine's IO thread to free the handle") { created.single().shadow().releases.get() >= 1 }
        letQueuedFreesRun(engine)
        assertEquals(1, created.single().shadow().releases.get(), "control: the handle was released once")
        assertTrue(
            failure is IllegalStateException && failure.message == "prepare refused",
            "the load must report its own failure, got $failure",
        )
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a3-hostile.mp3"
    }
}
