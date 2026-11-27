package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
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
 * Competition unit A, round 7: what the engine's IO view is asked to run when a load ends in each phase. Contract
 * sources: PlaybackEngine "release() takes the loaded source out of service ... teardown ... exactly once"; PLAN 6.2
 * (the orphaned MediaPlayer is released exactly once after the open returns; a load cancelled in the open phase never
 * starts the platform call, round 4's fix).
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA7ShadowMediaPlayer::class])
class MediaPlayerEngineDetachWindowAdvA7Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()

    @Before
    fun setUp() {
        AdvA7ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(NEVER_URL), ShadowMediaPlayer.MediaInfo(10_000, -1))
    }

    @After
    fun tearDown() {
        AdvA7ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA7ShadowMediaPlayer = Shadow.extract(this)

    private suspend fun load(engine: MediaPlayerEngine): MediaPlayer = coroutineScope {
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load", bound = 10.seconds) { loading.isCompleted }
        assertNull(loading.await())
        assertNotNull(engine.livePlayer)
    }

    /** Holds every task for the test to run. */
    private class HeldView : CoroutineDispatcher() {
        val tasks: ConcurrentLinkedQueue<Runnable> = ConcurrentLinkedQueue()
        override fun dispatch(context: CoroutineContext, block: Runnable) { tasks += block }
        fun runHeld() { while (true) (tasks.poll() ?: return).run() }
    }

    /**
     * A4-1 reopened over the new view (round 4 fix: the open task checks, where it starts, that its load still wants
     * it): a release while the open task is still queued ends the load (it must not wait for the task that never
     * creates anything) and no `MediaPlayer` is created.
     */
    @Test
    fun `a release while the open task is still queued ends the load and creates no player`() = runBlocking {
        val view = HeldView()
        val engine = MediaPlayerEngine(context, ioView = view)
        coroutineScope {
            val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            pumpLooperUntil("the open task to reach the view", bound = 10.seconds) { view.tasks.isNotEmpty() }
            engine.release()
            view.runHeld()
            pumpLooperUntil("the load to end", bound = 10.seconds) { loading.isCompleted }
            assertTrue(loading.await() is CancellationException, "outcome ${loading.await()}")
        }
        assertEquals(0, created.size, "no player may be created for a released load")
        assertEquals(0, engine.queuedFrees)
    }

    /** A superseded load: the first queued open must not create a player once the second load installed its token. */
    @Test
    fun `of two queued opens only the live load's creates a player`() = runBlocking {
        val view = HeldView()
        val engine = MediaPlayerEngine(context, ioView = view)
        coroutineScope {
            val first = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            pumpLooperUntil("the first open task", bound = 10.seconds) { view.tasks.size == 1 }
            first.cancel()
            pumpLooperUntil("the first load to end", bound = 10.seconds) { first.isCompleted }
            val second = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            pumpLooperUntil("the second open task", bound = 10.seconds) { view.tasks.size == 2 }
            view.runHeld()
            pumpLooperUntil("the second load", bound = 10.seconds) { second.isCompleted }
            assertNull(second.await())
        }
        assertEquals(1, created.size, "only the live load may create a player")
        assertNotNull(engine.livePlayer)
        engine.release()
        view.runHeld()
        assertEquals(1, created.single().shadow().releases.get())
    }

    /**
     * Every way a load can end after its handle was published schedules exactly one free (the handle is counted once
     * and its free task is queued once), and a load that fails in the open schedules none (its orphan frees itself).
     * Control: the phases differ in what is scheduled.
     */
    @Test
    fun `each way a load ends after publishing schedules one free and a failed open schedules none`() = runBlocking {
        val seen = StringBuilder()
        for (phase in listOf("cancelled in prepare", "released in prepare", "error in prepare", "failed open")) {
            val view = HeldView()
            val gate = AtomicBoolean(false)
            val toggling = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    if (gate.get()) view.tasks += block else Dispatchers.IO.dispatch(context, block)
                }
            }
            val opener = ScriptedOpener(ContextSourceOpener(context))
            if (phase == "failed open") opener.failNext(java.io.IOException("open failed"))
            val engine = MediaPlayerEngine(context, opener, toggling)
            val before: Int = created.size
            coroutineScope {
                val url: String = if (phase == "failed open") URL else NEVER_URL
                val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(url)) }.exceptionOrNull() }
                if (phase == "failed open") {
                    pumpLooperUntil("$phase: the load to end", bound = 10.seconds) { loading.isCompleted }
                    gate.set(true)
                } else {
                    pumpLooperUntil("$phase: preparing", bound = 10.seconds) {
                        created.size > before && created.last().shadow().state == ShadowMediaPlayer.State.PREPARING
                    }
                    gate.set(true)
                    when (phase) {
                        "cancelled in prepare" -> loading.cancel()
                        "released in prepare" -> engine.release()
                        else -> {
                            val p: MediaPlayer = created.last()
                            assertNotNull(p.shadow().errorListener.get()).onError(p, MediaPlayer.MEDIA_ERROR_UNKNOWN, 3)
                        }
                    }
                    pumpLooperUntil("$phase: the load to end", bound = 10.seconds) { loading.isCompleted }
                }
                if (phase == "cancelled in prepare") assertTrue(loading.isCancelled, "$phase") else assertNotNull(loading.await(), "$phase: the load must not succeed")
            }
            val expected: Int = if (phase == "failed open") 0 else 1
            assertEquals(expected, view.tasks.size, "$phase: free tasks scheduled")
            assertEquals(expected, engine.queuedFrees, "$phase: frees counted")
            view.runHeld()
            letQueuedFreesRun(engine)
            assertEquals(0, engine.queuedFrees, "$phase")
            pumpLooperUntil("$phase: every created player freed", bound = 10.seconds) {
                created.drop(before).all { it.shadow().releases.get() >= 1 }
            }
            created.drop(before).forEach { assertEquals(1, it.shadow().releases.get(), "$phase: released exactly once") }
            assertEquals(1, created.size - before, "$phase: one player per load")
            seen.append(phase).append('=').append(expected).append(' ')
        }
        assertEquals("cancelled in prepare=1 released in prepare=1 error in prepare=1 failed open=0 ", seen.toString())
    }

    private companion object {
        const val URL: String = "https://example.test/detach-window-a7.mp3"
        const val NEVER_URL: String = "https://example.test/detach-window-a7-never.mp3"
    }
}
