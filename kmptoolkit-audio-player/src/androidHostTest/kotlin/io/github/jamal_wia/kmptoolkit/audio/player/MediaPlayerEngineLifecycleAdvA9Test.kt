package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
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
 * Competition unit A, round 9 (lifecycle): engines one after another, and a caller that resumes its loads in
 * place (`Dispatchers.Unconfined`), so the steps after the wait run on the thread that resumed them. Contract sources:
 * PlaybackEngine "[load] after [release] must work", "release ... must be idempotent and safe after a failed [load]",
 * "[dispose] frees what the engine keeps across sources, exactly once, last", "The platform's own teardown ... finish
 * afterwards on a thread the engine owns, exactly once".
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA9ShadowMediaPlayer::class])
class MediaPlayerEngineLifecycleAdvA9Test {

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

    private fun releasesOf(player: MediaPlayer): Int = Shadow.extract<AdvA9ShadowMediaPlayer>(player).releases.get()

    private suspend fun engineQuiet(engine: MediaPlayerEngine) {
        val field = MediaPlayerEngine::class.java.getDeclaredField("openScope").apply { isAccessible = true }
        val scope = field.get(engine) as CoroutineScope
        val children: List<Job> = scope.coroutineContext[Job]!!.children.toList()
        val finished: Boolean = withTimeoutOrNull(10.seconds) { children.forEach { it.join() }; true } ?: false
        assertTrue(finished, "children of the open scope never finished: $children")
    }

    @Test
    fun `engines loaded released or cancelled and then disposed free every handle exactly once`() = runBlocking {
        var loadedEnds = 0
        var cancelledEnds = 0
        // 0: no disturbance, 1: released right after the start, 2: cancelled before it ran, 3: released after the load.
        for (disturbance in 0 until 4) {
            val engine = MediaPlayerEngine(context)
            val start: CoroutineStart = if (disturbance == 2) CoroutineStart.LAZY else CoroutineStart.DEFAULT
            val loading = CoroutineScope(Dispatchers.Default).async(start = start) { engine.load(AudioSource.Remote(URL)) }
            if (disturbance == 1) engine.release()
            if (disturbance == 2) loading.cancel()
            pumpLooperUntil("load with disturbance $disturbance", bound = 10.seconds) { loading.isCompleted }
            if (disturbance == 3) engine.release()
            if (runCatching { loading.await() }.isSuccess) loadedEnds++ else cancelledEnds++
            engine.release()
            engine.release()
            engine.dispose()
            letQueuedFreesRun(engine)
            engineQuiet(engine)
            assertNull(engine.livePlayer, "disturbance $disturbance")
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(loadedEnds > 0 && cancelledEnds > 0, "control: both outcomes occurred ($loadedEnds / $cancelledEnds)")
        assertTrue(created.size > 0, "control: handles were created")
        assertEquals(emptyList(), created.filter { releasesOf(it) != 1 }.map { releasesOf(it) }, "release counts")
    }

    @Test
    fun `a caller resuming in place goes through load release reload and cancel without leaving anything`() = runBlocking {
        val engine = MediaPlayerEngine(context)
        repeat(2) { round: Int ->
            val loading = CoroutineScope(Dispatchers.Unconfined).async { engine.load(AudioSource.Remote(URL)) }
            pumpLooperUntil("load $round", bound = 10.seconds) { loading.isCompleted }
            loading.await()
            val live: MediaPlayer = assertNotNull(engine.livePlayer, "round $round")
            val second = CoroutineScope(Dispatchers.Unconfined).async { engine.load(AudioSource.Remote(URL)) }
            if (round % 2 == 0) engine.release() else second.cancel()
            pumpLooperUntil("the disturbed load $round", bound = 10.seconds) { second.isCompleted }
            assertIs<CancellationException>(runCatching { second.await() }.exceptionOrNull(), "round $round")
            letQueuedFreesRun(engine)
            engineQuiet(engine)
            assertNull(engine.livePlayer, "round $round")
            assertEquals(1, releasesOf(live), "the replaced handle of round $round")
        }
        assertEquals(emptyList(), created.filter { releasesOf(it) != 1 }.map { releasesOf(it) })
    }

    private companion object {
        const val URL: String = "https://example.test/lifecycle-a9.mp3"
    }
}
