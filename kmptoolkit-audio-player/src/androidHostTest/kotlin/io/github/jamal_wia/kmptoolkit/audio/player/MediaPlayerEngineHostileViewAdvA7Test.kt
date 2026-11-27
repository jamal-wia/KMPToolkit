package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Competition unit A, round 7 (concurrency-storm + resource-starvation), the engine's IO view misbehaving. Contract
 * sources: PlaybackEngine "[load] reports failure by throwing" and "honors cancellation". The view is the engine's own
 * dispatcher of opens and native frees (an internal constructor parameter, the seam the round-6c fixer added).
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [ReleaseCountingShadowMediaPlayer::class])
class MediaPlayerEngineHostileViewAdvA7Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()

    @Before
    fun setUp() {
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        ShadowMediaPlayer.setCreateListener(null)
    }

    private suspend fun loadOk(engine: MediaPlayerEngine): MediaPlayer = coroutineScope {
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load", bound = 10.seconds) { loading.isCompleted }
        assertNull(loading.await())
        assertNotNull(engine.livePlayer)
    }

    /**
     * PlaybackEngine: "[load] reports failure by throwing" and "load after release must work": a view whose `dispatch`
     * itself throws when the open task arrives makes the load fail, creates no player, and the engine loads normally once
     * the view takes tasks again.
     */
    @Test
    fun `a load whose open task a throwing view refuses fails and the engine is reusable`() = runBlocking {
        val refusing = AtomicBoolean(true)
        val view = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (refusing.get()) throw RejectedExecutionException("refused by the test")
                Dispatchers.IO.dispatch(context, block)
            }
        }
        val engine = MediaPlayerEngine(context, ioView = view)
        coroutineScope {
            val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            try {
                pumpLooperUntil("a load whose open the view refused to end (it must throw)", bound = 5.seconds) { loading.isCompleted }
                assertNotNull(loading.await(), "a refused open cannot succeed")
            } finally {
                loading.cancel()
            }
        }
        assertEquals(0, created.size, "control: no MediaPlayer is created for an open that never ran")
        refusing.set(false)
        loadOk(engine)
        assertEquals(1, created.size)
    }
}

private const val URL: String = "https://example.test/hostile-view-a7.mp3"
