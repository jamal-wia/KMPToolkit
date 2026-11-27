package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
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
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Competition unit A, round 8: the coroutine of a task the view refused. Contract sources: the engine's own comment on
 * `openScope` ("Its tasks always finish by themselves"), PLAN 6.2 (released exactly once, nothing reachable afterwards) and the
 * CHANGELOG sentence on a dispatcher that refuses or fails the task. A view whose `dispatch` throws leaves the launched
 * coroutine `Active` for ever as a child of the engine's SupervisorJob (one leaked job per refused task). Every uncaught
 * exception is consumed by a callback of the coroutines-test collector for the duration of the test.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA7ShadowMediaPlayer::class])
class MediaPlayerEngineHostileViewAdvA9Test {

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

    /** How the view fails once [refusing]: from `isDispatchNeeded`, from `dispatch`, or with an Error (not an Exception) from `dispatch`. */
    private class HostileView(private val how: String) : CoroutineDispatcher() {
        val refusing: AtomicBoolean = AtomicBoolean(false)
        override fun isDispatchNeeded(context: CoroutineContext): Boolean {
            if (refusing.get() && how == "needed") throw IllegalStateException("the view fails isDispatchNeeded")
            return true
        }
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (refusing.get() && how == "dispatch") throw IllegalStateException("the view refuses this task")
            if (refusing.get() && how == "error") throw LinkageError("the view dies with an Error")
            Dispatchers.IO.dispatch(context, block)
        }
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

    private fun refusedOpen(how: String) = runBlocking {
        val view = HostileView(how).also { it.refusing.set(true) }
        val engine = MediaPlayerEngine(context, ioView = view)
        val ended: Throwable? = runLoad(engine)
        engineQuiet(engine)
        assertNotNull(ended, "the load must fail")
        assertTrue(created.isEmpty(), "control: no platform handle was created")
        assertTrue(uncaught.isEmpty(), "uncaught coroutine exceptions: $uncaught")
    }

    private fun refusedFree(how: String) = runBlocking {
        val view = HostileView(how)
        val engine = MediaPlayerEngine(context, ioView = view)
        assertNull(runLoad(engine))
        val player: MediaPlayer = assertNotNull(engine.livePlayer)
        view.refusing.set(true)
        runCatching { engine.release() }
        engineQuiet(engine)
        assertEquals(1, Shadow.extract<AdvA7ShadowMediaPlayer>(player).releases.get(), "freed exactly once")
        assertEquals(0, engine.queuedFrees)
        assertTrue(uncaught.isEmpty() || how == "error", "uncaught coroutine exceptions: $uncaught")
    }

    /** CHANGELOG: a dispatcher that refuses or fails a task of the engine cannot leave work behind (isDispatchNeeded variant of A8-4). */
    @Test
    fun `a view whose isDispatchNeeded throws fails the load and leaves no coroutine active`() = refusedOpen("needed")

    @Test
    fun `a view whose isDispatchNeeded throws still frees once and leaves no coroutine active`() = refusedFree("needed")

    @Test
    fun `a view that dies with an Error from dispatch fails the load and leaves no coroutine active`() = refusedOpen("error")

    @Test
    fun `a view that dies with an Error from dispatch still frees once and leaves no coroutine active`() = refusedFree("error")

    @Test
    fun `control a view that throws from dispatch fails the load and leaves no coroutine active`() = refusedOpen("dispatch")

    @Test
    fun `control a view that throws from dispatch still frees once and leaves no coroutine active`() = refusedFree("dispatch")

    private companion object {
        const val URL: String = "https://example.test/uncaught-a8.mp3"
    }
}
