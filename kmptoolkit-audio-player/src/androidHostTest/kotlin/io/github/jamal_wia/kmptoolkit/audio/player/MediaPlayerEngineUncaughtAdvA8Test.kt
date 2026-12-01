package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Competition unit A, round 8: the CHANGELOG sentence "a load whose open task the dispatcher refuses ends with a failure
 * instead of waiting for ever (and no longer reports an uncaught exception)". An uncaught coroutine exception is the
 * thread's uncaught handler on a device, i.e. a crash. Every uncaught exception is captured by a callback of the
 * coroutines-test collector for the duration of the test (so it cannot fail a later `runTest`), and the engine's open scope
 * is awaited by joining its children, so a late report is not missed.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA7ShadowMediaPlayer::class])
class MediaPlayerEngineUncaughtAdvA8Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()
    private val uncaught: CopyOnWriteArrayList<Throwable> = CopyOnWriteArrayList()
    private val owner: Any = Any()

    @Before
    fun setUp() {
        AdvA7ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
        val collector: Any = Class.forName("kotlinx.coroutines.test.internal.ExceptionCollector").getField("INSTANCE").get(null)!!
        val callback: (Throwable) -> Unit = { failure: Throwable -> uncaught += failure }
        collector.javaClass.getMethod("addOnExceptionCallback", Any::class.java, Function1::class.java).invoke(collector, owner, callback)
    }

    @After
    fun tearDown() {
        AdvA7ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener(null)
        val collector: Any = Class.forName("kotlinx.coroutines.test.internal.ExceptionCollector").getField("INSTANCE").get(null)!!
        collector.javaClass.getMethod("removeOnExceptionCallback", Any::class.java).invoke(collector, owner)
    }

    /** Waits until every coroutine the engine's open scope started has finished. */
    private suspend fun engineQuiet(engine: MediaPlayerEngine) {
        val field = MediaPlayerEngine::class.java.getDeclaredField("openScope").apply { isAccessible = true }
        val scope = field.get(engine) as CoroutineScope
        val children: List<Job> = scope.coroutineContext[Job]!!.children.toList()
        val finished: Boolean = withTimeoutOrNull(10.seconds) { children.forEach { it.join() }; true } ?: false
        assertTrue(finished, "children of the open scope never finished: $children, uncaught so far: $uncaught")
    }

    private suspend fun runLoad(engine: MediaPlayerEngine): Throwable? = coroutineScope {
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load to end", bound = 10.seconds) { loading.isCompleted }
        loading.await()
    }

    /** CHANGELOG: the same for an executor that rejects (a shut-down pool). */
    @Test
    fun `an executor view that rejects fails the load and reports nothing uncaught`() = runBlocking {
        val executor = Executors.newSingleThreadExecutor().also { it.shutdown() }
        val engine = MediaPlayerEngine(context, ioView = executor.asCoroutineDispatcher())
        val ended: Throwable? = runLoad(engine)
        engineQuiet(engine)
        assertNotNull(ended, "the load must fail")
        assertTrue(uncaught.isEmpty(), "uncaught coroutine exceptions: $uncaught")
    }

    private companion object {
        const val URL: String = "https://example.test/uncaught-a8.mp3"
    }
}
