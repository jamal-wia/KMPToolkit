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
 * PlaybackEngine: "[setVolume] and [setLooping] apply to the loaded source and to every later one until changed."
 * One refused setter (the platform's `IllegalStateException` from `setVolume`) is swallowed by `applyOutputSettings`
 * for the whole block, so the looping that follows is never applied to a source whose load returned normally.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA6ShadowMediaPlayer::class])
class MediaPlayerEngineSettingsSuspectAdvA6Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)

    @Before
    fun setUp() {
        AdvA6ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        AdvA6ShadowMediaPlayer.reset()
        engine.release()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private suspend fun loadOnce(): Throwable? = coroutineScope {
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load") { loading.isCompleted }
        loading.await()
    }

    @Test
    fun `a refused volume does not keep looping from the loaded source`() = runBlocking {
        engine.setLooping(true)
        AdvA6ShadowMediaPlayer.volumeFailure.set(IllegalStateException("volume refused"))
        assertNull(loadOnce(), "control: the load returned normally (the refusal is swallowed)")
        val handle: MediaPlayer = created.single()
        assertTrue(engine.livePlayer === handle, "control: the handle is the live one")
        val shadow: AdvA6ShadowMediaPlayer = Shadow.extract(handle)
        assertEquals(0, shadow.releases.get(), "control: not released")
        assertTrue(handle.isLooping, "setLooping(true) was requested before the load but the loaded source does not loop")
    }
}

private const val URL: String = "https://example.test/adv-a6-settings.mp3"
