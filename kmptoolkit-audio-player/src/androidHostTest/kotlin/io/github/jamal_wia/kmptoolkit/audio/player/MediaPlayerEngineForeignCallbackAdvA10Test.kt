package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Competition unit A, round 10 (hostile platform): re-entry from the completion callback. Contract source:
 * PlaybackEngine "Any method may be called from any thread".
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA9ShadowMediaPlayer::class])
class MediaPlayerEngineForeignCallbackAdvA10Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()

    @Before
    fun setUp() {
        AdvA9ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        AdvA9ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun shadowFor(player: MediaPlayer): AdvA9ShadowMediaPlayer = Shadow.extract(player)

    @Test
    fun `a seek and a start made from inside the completion report leave the next end reported`(): Unit = runBlocking {
        val engine = MediaPlayerEngine(context)
        val ends = AtomicInteger()
        engine.setListener(object : PlaybackEngineListener {
            override fun onCompleted() {
                ends.incrementAndGet()
                engine.seekTo(0L)
                engine.start()
            }
            override fun onFailed(cause: Throwable) = Unit
            override fun onBufferingChanged(isBuffering: Boolean) = Unit
        })
        val loading = CoroutineScope(Dispatchers.Default).async { engine.load(AudioSource.Remote(URL)) }
        pumpLooperUntil("load", bound = 10.seconds) { loading.isCompleted }
        loading.await()
        val player: MediaPlayer = assertNotNull(engine.livePlayer)
        val fire: MediaPlayer.OnCompletionListener = shadowFor(player).completions.last()
        engine.start()
        repeat(3) {
            fire.onCompletion(player)
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals(3, ends.get())
        engine.release()
        letQueuedFreesRun(engine)
        assertEquals(1, shadowFor(player).releases.get())
    }

    private companion object {
        const val URL: String = "https://example.test/foreign-callbacks-a10.mp3"
    }
}
