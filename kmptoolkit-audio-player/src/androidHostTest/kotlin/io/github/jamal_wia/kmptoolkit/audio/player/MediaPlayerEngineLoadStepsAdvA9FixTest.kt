package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Next to the A9-2 and A9-3 suspects: a cancellation made at the last settings step also leaves nothing loaded
 * (PlaybackEngine: "Cancelled, it leaves nothing loaded"), and a view that needs no dispatch still runs the engine's
 * tasks, since the engine asks `isDispatchNeeded` itself.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA9ShadowMediaPlayer::class])
class MediaPlayerEngineLoadStepsAdvA9FixTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        AdvA9ShadowMediaPlayer.reset()
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @Test
    fun `a load cancelled while looping is applied leaves nothing loaded`(): Unit = runBlocking {
        val engine = MediaPlayerEngine(context)
        val cancelled = AtomicInteger()
        coroutineScope {
            lateinit var cancel: () -> Unit
            AdvA9ShadowMediaPlayer.trace.set { name: String ->
                if (name == "looping" && cancelled.compareAndSet(0, 1)) cancel()
            }
            val loading = async(Dispatchers.Default, start = kotlinx.coroutines.CoroutineStart.LAZY) {
                engine.load(AudioSource.Remote(URL))
            }
            cancel = { loading.cancel() }
            loading.start()
            pumpLooperUntil("the cancelled load to end", bound = 10.seconds) { loading.isCompleted }
        }
        AdvA9ShadowMediaPlayer.reset()
        assertTrue(cancelled.get() == 1, "control: the cancellation was made")
        assertNull(engine.livePlayer)
        letQueuedFreesRun(engine)
    }

    @Test
    fun `a view that needs no dispatch runs the open and the free in place`(): Unit = runBlocking {
        val dispatched = AtomicInteger()
        val view = object : CoroutineDispatcher() {
            override fun isDispatchNeeded(context: CoroutineContext): Boolean = false
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                dispatched.incrementAndGet()
                Dispatchers.IO.dispatch(context, block)
            }
        }
        val engine = MediaPlayerEngine(context, ioView = view)
        coroutineScope {
            val loading = async(Dispatchers.Default) { engine.load(AudioSource.Remote(URL)) }
            pumpLooperUntil("the load", bound = 10.seconds) { loading.isCompleted }
        }
        assertNotNull(engine.livePlayer)
        engine.release()
        letQueuedFreesRun(engine)
        assertTrue(dispatched.get() == 0, "dispatched ${dispatched.get()} tasks of a view that needs none")
    }

    private companion object {
        const val URL: String = "https://example.test/load-steps-a9.mp3"
    }
}
