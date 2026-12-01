package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
 * Competition unit A, round 9: a cancellation that lands after the platform reported prepared, while the load runs the
 * steps that follow the wait. Contract source: PlaybackEngine "[load] honors cancellation and returns promptly after it,
 * whatever the native side does ... Cancelled, it leaves nothing loaded."
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA9ShadowMediaPlayer::class])
class MediaPlayerEngineLateCancelAdvA9Test {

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

    /** Cancels the loading coroutine from inside the first platform call named [step], then reports what stayed loaded. */
    private fun cancelAt(step: String) = runBlocking {
        val engine = MediaPlayerEngine(context)
        val job: AtomicReference<Job?> = AtomicReference(null)
        val ready = CountDownLatch(1)
        val fired = AtomicBoolean(false)
        AdvA9ShadowMediaPlayer.trace.set { name: String ->
            if (name == step && fired.compareAndSet(false, true)) {
                check(ready.await(10, TimeUnit.SECONDS))
                job.get()!!.cancel()
            }
        }
        coroutineScope {
            val loading = async(Dispatchers.Default, start = CoroutineStart.LAZY) { engine.load(AudioSource.Remote(URL)) }
            job.set(loading)
            ready.countDown()
            loading.start()
            pumpLooperUntil("the cancelled load to end", bound = 15.seconds) { loading.isCompleted }
        }
        AdvA9ShadowMediaPlayer.reset()
        assertTrue(fired.get(), "control: the cancellation was made at $step")
        assertNull(engine.livePlayer, "a load cancelled at $step left its source loaded")
        letQueuedFreesRun(engine)
        assertEquals(1, Shadow.extract<AdvA9ShadowMediaPlayer>(created.single()).releases.get(), "freed exactly once")
    }

    @Test
    fun `control a load cancelled at the preparation call leaves nothing loaded`() = cancelAt("prepareAsync")

    @Test
    fun `a load cancelled while the volume is applied leaves nothing loaded`() = cancelAt("volume")

    @Test
    fun `a load cancelled while the completion listener is installed leaves nothing loaded`() = cancelAt("completion+")

    private companion object {
        const val URL: String = "https://example.test/late-cancel-a9.mp3"
    }
}
