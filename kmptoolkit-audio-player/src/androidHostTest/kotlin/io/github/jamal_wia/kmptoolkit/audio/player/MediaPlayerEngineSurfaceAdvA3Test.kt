package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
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
 * Round 3, written to kill two survivors of the round's hand mutants:
 * - PlaybackEngine: [durationMs] and [positionMs] "return `0` when unknown, never a negative or `NaN`-derived value";
 *   the real `MediaPlayer` answers `-1` for an unknown length.
 * - PLAN 5.4 (buffering 701/702) and the engine's own comment: the info listener is installed before `prepareAsync`, so
 *   buffering that starts during the preparation reaches the player.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA3ShadowMediaPlayer::class])
class MediaPlayerEngineSurfaceAdvA3Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)
    private val events: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()

    @Before
    fun setUp() {
        AdvA3ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
        engine.setListener(object : PlaybackEngineListener {
            override fun onCompleted() { events.add("completed") }
            override fun onFailed(cause: Throwable) { events.add("failed") }
            override fun onBufferingChanged(isBuffering: Boolean) { events.add("buffering=$isBuffering") }
        })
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
    fun `duration and position are zero whenever the platform answers a negative number`() = runBlocking {
        assertNull(loadOnce())
        assertEquals(10_000L, engine.durationMs(), "control: the platform's own answer passes through")
        for (answer: Int in intArrayOf(-1, Int.MIN_VALUE)) {
            AdvA3ShadowMediaPlayer.durationAnswer.set(answer)
            AdvA3ShadowMediaPlayer.positionAnswer.set(answer)
            assertEquals(0L, engine.durationMs(), "duration for a platform answer of $answer")
            assertEquals(0L, engine.positionMs(), "position for a platform answer of $answer")
        }
    }

    @Test
    fun `buffering that starts while the platform is preparing reaches the listener`() = runBlocking {
        AdvA3ShadowMediaPlayer.prepareHook.set(Runnable {
            val player: MediaPlayer = created.last()
            val info: MediaPlayer.OnInfoListener? = player.shadow().infoAll.get().lastOrNull()
            // The platform raises 701 right after prepareAsync took the call: only a listener installed before it hears it.
            info?.onInfo(player, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
            info?.onInfo(player, 999, 0)
        })
        assertNull(loadOnce())
        assertEquals(listOf("buffering=true"), events.toList(), "the 701 of the preparation, and nothing for an unknown code")
        val info: MediaPlayer.OnInfoListener = created.single().shadow().infoAll.get().last()
        info.onInfo(created.single(), MediaPlayer.MEDIA_INFO_BUFFERING_END, 0)
        assertEquals(listOf("buffering=true", "buffering=false"), events.toList(), "control: 702 is reported too")
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a3-surface.mp3"
    }
}
