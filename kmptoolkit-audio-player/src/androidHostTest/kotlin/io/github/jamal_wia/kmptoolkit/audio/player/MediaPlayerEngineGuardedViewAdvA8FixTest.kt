package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Competition unit A, round 8, fixer's adjacent tests of the view guard: the engine's tasks end whatever the view does
 * (the engine's own comment on `openScope`: "Its tasks always finish by themselves"). A view that takes the task and still
 * throws must not run it twice, and a view that refuses must not leave a coroutine behind.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA7ShadowMediaPlayer::class])
class MediaPlayerEngineGuardedViewAdvA8FixTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()

    @Before
    fun setUp() {
        AdvA7ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        AdvA7ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener(null)
    }

    /** Hands the task to the IO pool, then throws as if it had refused it (when [throwing]). */
    private class TakesThenThrowsView : CoroutineDispatcher() {
        var throwing: Boolean = false
        val taken: CopyOnWriteArrayList<Int> = CopyOnWriteArrayList()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            taken += 1
            Dispatchers.IO.dispatch(context, block)
            if (throwing) throw IllegalStateException("the view throws after taking the task")
        }
    }

    private suspend fun engineQuiet(engine: MediaPlayerEngine) {
        val field = MediaPlayerEngine::class.java.getDeclaredField("openScope").apply { isAccessible = true }
        val scope = field.get(engine) as CoroutineScope
        val children: List<Job> = scope.coroutineContext[Job]!!.children.toList()
        val finished: Boolean = withTimeoutOrNull(10.seconds) { children.forEach { it.join() }; true } ?: false
        assertTrue(finished, "children of the open scope never finished: $children")
    }

    private suspend fun runLoad(engine: MediaPlayerEngine): Throwable? = coroutineScope {
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load to end", bound = 10.seconds) { loading.isCompleted }
        loading.await()
    }

    /** A view that took the open and then threw: the task ran once, so one handle exists, and it is freed once. */
    @Test
    fun `a view that takes the open and then throws runs it once and leaves nothing behind`() = runBlocking {
        val view = TakesThenThrowsView().also { it.throwing = true }
        val engine = MediaPlayerEngine(context, ioView = view)
        // The load returns (pumpLooperUntil is bounded): it succeeds when the task got to run before the guard cancelled it,
        // and fails otherwise; either way it never hangs.
        runLoad(engine)
        engineQuiet(engine)
        engine.release()
        letQueuedFreesRun(engine)
        engineQuiet(engine)
        assertTrue(view.taken.isNotEmpty(), "control: the view was asked")
        assertTrue(created.size <= 1, "the open ran at most once: ${created.size} handles")
        created.forEach { player: MediaPlayer ->
            assertEquals(1, Shadow.extract<AdvA7ShadowMediaPlayer>(player).releases.get(), "a created handle is freed once")
        }
        assertEquals(0, engine.queuedFrees)
        assertNull(engine.livePlayer)
    }

    /** A view that took the free and then threw: freed once, and nothing counted is left. */
    @Test
    fun `a view that takes the free and then throws frees once and leaves nothing behind`() = runBlocking {
        val view = TakesThenThrowsView()
        val engine = MediaPlayerEngine(context, ioView = view)
        assertNull(runLoad(engine))
        val player: MediaPlayer = assertNotNull(engine.livePlayer)
        view.throwing = true
        engine.release()
        letQueuedFreesRun(engine)
        engineQuiet(engine)
        assertEquals(1, Shadow.extract<AdvA7ShadowMediaPlayer>(player).releases.get())
        assertEquals(0, engine.queuedFrees)
    }

    private companion object {
        const val URL: String = "https://example.test/guarded-view-a8.mp3"
    }
}
