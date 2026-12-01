package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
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
 * Competition unit A, round 8: the native `release()` of an orphaned or failed open dies with an `Error` (not a
 * `RuntimeException`). Contract sources: PlaybackEngine "[load] reports failure by throwing" and "honors cancellation and
 * returns promptly after it, whatever the native side does"; the engine's own comment "Its tasks always finish by
 * themselves", and the A7-4 precedent (an `Error` out of the platform must not leave the engine's bookkeeping undone).
 * The uncaught coroutine exception the `Error` ends in is consumed by a callback of the coroutines-test collector for the
 * duration of the test, so that it cannot fail a later `runTest` of the same JVM.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA8ShadowMediaPlayer::class])
class MediaPlayerEngineOpenTaskErrorAdvA8Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()
    private val uncaught: CopyOnWriteArrayList<Throwable> = CopyOnWriteArrayList()
    private val owner: Any = Any()
    private val gates: CopyOnWriteArrayList<OpenGate> = CopyOnWriteArrayList()

    @Before
    fun setUp() {
        AdvA8ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
        val collector: Any = Class.forName("kotlinx.coroutines.test.internal.ExceptionCollector").getField("INSTANCE").get(null)!!
        val add = collector.javaClass.getMethod("addOnExceptionCallback", Any::class.java, Function1::class.java)
        val callback: (Throwable) -> Unit = { failure: Throwable -> uncaught += failure }
        add.invoke(collector, owner, callback)
    }

    @After
    fun tearDown() {
        gates.forEach { it.open() }
        AdvA8ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener(null)
        val collector: Any = Class.forName("kotlinx.coroutines.test.internal.ExceptionCollector").getField("INSTANCE").get(null)!!
        collector.javaClass.getMethod("removeOnExceptionCallback", Any::class.java).invoke(collector, owner)
    }

    private fun MediaPlayer.shadow(): AdvA8ShadowMediaPlayer = Shadow.extract(this)

    /**
     * PlaybackEngine: a failed open makes `load` throw. The platform's native free of the half-opened handle dies with an
     * `Error`; the load must still end (with the open's failure or the `Error`), not wait for ever.
     */
    @Test
    fun `a load whose failed open cannot free its handle still ends`() = runBlocking {
        val opener = ScriptedOpener(ContextSourceOpener(context))
        val engine = MediaPlayerEngine(context, opener)
        opener.failNext(IOException("the source would not open"))
        AdvA8ShadowMediaPlayer.releaseFailure.set(AssertionError("the native free died"))
        val ended: Throwable? = coroutineScope {
            val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            try {
                pumpLooperUntil("a load whose open failed to end", bound = 5.seconds) { loading.isCompleted }
                loading.await()
            } finally {
                loading.cancel()
            }
        }
        val player: MediaPlayer = assertNotNull(created.singleOrNull(), "control: the open created one handle")
        assertEquals(1, player.shadow().releases.get(), "control: the engine tried to free the handle once")
        assertNotNull(ended, "the load must end with a failure")
        assertNull(engine.livePlayer, "control: nothing is loaded")
    }

    /**
     * PLAN 5.4 / engine comment: an open that lost its cell (a `release()` from another thread) frees its handle and tells
     * the waiting load. Its native free dying with an `Error` must not leave the load waiting.
     */
    @Test
    fun `a load whose orphaned open cannot free its handle is still told`() = runBlocking {
        val opener = ScriptedOpener(ContextSourceOpener(context))
        val engine = MediaPlayerEngine(context, opener)
        val gate = OpenGate().also { gates += it }
        opener.parkNextAfter(gate)
        val ended: Throwable? = coroutineScope {
            val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            try {
                assertTrue(gate.entered.await(10, TimeUnit.SECONDS), "control: the open is parked after setDataSource")
                engine.release()
                AdvA8ShadowMediaPlayer.releaseFailure.set(AssertionError("the native free died"))
                gate.open()
                pumpLooperUntil("a load whose orphaned open could not free to end", bound = 5.seconds) { loading.isCompleted }
                loading.await()
            } finally {
                loading.cancel()
            }
        }
        val player: MediaPlayer = assertNotNull(created.singleOrNull(), "control: the open created one handle")
        assertEquals(1, player.shadow().releases.get(), "control: the orphan tried to free its handle once")
        assertTrue(ended is CancellationException || ended != null, "the load must end with a failure")
        assertNull(engine.livePlayer, "control: nothing is loaded")
    }

    /** Control for the two tests above: with a native free that works, the same failed open ends the load with its failure. */
    @Test
    fun `control a failed open with a working native free ends the load with the failure`() = runBlocking {
        val opener = ScriptedOpener(ContextSourceOpener(context))
        val engine = MediaPlayerEngine(context, opener)
        opener.failNext(IOException("the source would not open"))
        val ended: Throwable? = coroutineScope {
            val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            pumpLooperUntil("the load to end", bound = 10.seconds) { loading.isCompleted }
            loading.await()
        }
        assertTrue(ended is IOException, "ended with $ended")
        assertEquals(1, assertNotNull(created.singleOrNull()).shadow().releases.get())
        assertTrue(uncaught.isEmpty(), "nothing escaped: $uncaught")
    }

    private companion object {
        const val URL: String = "https://example.test/open-task-error-a8.mp3"
    }
}
