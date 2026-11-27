package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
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
 * Round 5, contract lawyer. PlaybackEngine: "The listener may be called from any thread, including from inside one of
 * these calls" and "[setListener] Installs the callback sink ..., replacing any previous one" (a listener that replaces
 * or detaches itself from inside its own callback), and the unstated but implied isolation of two engines of one
 * process (no shared mutable state between engines: events, volume, release).
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA3ShadowMediaPlayer::class])
class MediaPlayerEngineIsolationAdvA5Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val first: MediaPlayerEngine = MediaPlayerEngine(context)
    private val second: MediaPlayerEngine = MediaPlayerEngine(context)

    @Before
    fun setUp() {
        AdvA3ShadowMediaPlayer.reset()
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        AdvA3ShadowMediaPlayer.reset()
        first.release()
        second.release()
    }

    private fun MediaPlayer.shadow(): AdvA3ShadowMediaPlayer = Shadow.extract(this)

    private suspend fun MediaPlayerEngine.loadOnce(): Throwable? = coroutineScope {
        val engine: MediaPlayerEngine = this@loadOnce
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load") { loading.isCompleted }
        loading.await()
    }

    @Test
    fun `a listener that replaces itself inside its callback hands later events to the new listener only`() = runBlocking {
        val log: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        val replacement = object : PlaybackEngineListener {
            override fun onCompleted() { log.add("new:completed") }
            override fun onFailed(cause: Throwable) { log.add("new:failed") }
            override fun onBufferingChanged(isBuffering: Boolean) { log.add("new:buffering=$isBuffering") }
        }
        val original = object : PlaybackEngineListener {
            override fun onCompleted() { log.add("old:completed"); first.setListener(replacement) }
            override fun onFailed(cause: Throwable) { log.add("old:failed") }
            override fun onBufferingChanged(isBuffering: Boolean) { log.add("old:buffering=$isBuffering") }
        }
        first.setListener(original)
        assertNull(first.loadOnce())
        val live: MediaPlayer = assertNotNull(first.livePlayer)
        val shadow: AdvA3ShadowMediaPlayer = live.shadow()
        shadow.completionAll.get().last().onCompletion(live)
        shadow.infoAll.get().last().onInfo(live, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
        shadow.completionAll.get().last().onCompletion(live)
        assertEquals(listOf("old:completed", "new:buffering=true", "new:completed"), log.toList())

        // detaching from inside the callback: nothing arrives afterwards
        log.clear()
        val detaching = object : PlaybackEngineListener {
            override fun onCompleted() { log.add("completed"); first.setListener(null) }
            override fun onFailed(cause: Throwable) { log.add("failed") }
            override fun onBufferingChanged(isBuffering: Boolean) { log.add("buffering=$isBuffering") }
        }
        first.setListener(detaching)
        shadow.completionAll.get().last().onCompletion(live)
        shadow.infoAll.get().last().onInfo(live, MediaPlayer.MEDIA_INFO_BUFFERING_END, 0)
        shadow.errorAll.get().last().onError(live, 1, 0)
        assertEquals(listOf("completed"), log.toList())
    }

    @Test
    fun `two engines share no events volume or release`() = runBlocking {
        val firstLog: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        val secondLog: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        fun recorder(log: CopyOnWriteArrayList<String>) = object : PlaybackEngineListener {
            override fun onCompleted() { log.add("completed") }
            override fun onFailed(cause: Throwable) { log.add("failed") }
            override fun onBufferingChanged(isBuffering: Boolean) { log.add("buffering=$isBuffering") }
        }
        first.setListener(recorder(firstLog))
        second.setListener(recorder(secondLog))
        first.setVolume(0.2f)
        second.setVolume(0.8f)
        first.setLooping(true)
        assertNull(first.loadOnce())
        assertNull(second.loadOnce())
        val a: MediaPlayer = assertNotNull(first.livePlayer)
        val b: MediaPlayer = assertNotNull(second.livePlayer)
        assertEquals(0.2f, a.shadow().lastVolume.get(), "control: the first engine's own volume")
        assertEquals(0.8f, b.shadow().lastVolume.get(), "control: the second engine's own volume")
        assertEquals(true, a.isLooping)
        assertEquals(false, b.isLooping, "looping of one engine leaked into the other")

        a.shadow().completionAll.get().last().onCompletion(a)
        assertEquals(listOf("completed"), firstLog.toList())
        assertEquals(emptyList(), secondLog.toList(), "an event of the first engine's handle reached the second listener")

        first.release()
        pumpLooperUntil("the engine's IO thread to free the handle") { a.shadow().releases.get() >= 1 }
        letQueuedFreesRun(first)
        assertEquals(1, a.shadow().releases.get())
        letQueuedFreesRun(second)
        assertEquals(0, b.shadow().releases.get(), "releasing one engine freed the other's handle")
        assertEquals(b, second.livePlayer)
        b.shadow().infoAll.get().last().onInfo(b, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
        assertEquals(listOf("buffering=true"), secondLog.toList(), "control: the second engine still reports")
        assertEquals(listOf("completed"), firstLog.toList())
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a5-isolation.mp3"
    }
}
