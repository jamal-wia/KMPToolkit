package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * What the Android engine does around an end it drops because a seek superseded it (PlaybackEngine: "an engine that
 * hands its calls or its events to another thread must not report an end that a seekTo away from the end, already called,
 * has superseded"; "unless the seek lands on the end"). The platform's end is the shadow's own completion, which also
 * stops its playback, posted on the main looper before the seek.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA9ShadowMediaPlayer::class])
class MediaPlayerEngineSupersededEndAdvA9FixTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private class Recorder : PlaybackEngineListener {
        val completions: AtomicInteger = AtomicInteger()
        override fun onCompleted() { completions.incrementAndGet() }
        override fun onFailed(cause: Throwable) = Unit
        override fun onBufferingChanged(isBuffering: Boolean) = Unit
    }

    private class Loaded(val engine: MediaPlayerEngine, val recorder: Recorder, val player: MediaPlayer) {
        fun postPlatformEnd() {
            val shadow: AdvA9ShadowMediaPlayer = Shadow.extract(player)
            Handler(Looper.getMainLooper()).post { shadow.invokeCompletionListener() }
        }
    }

    @Before
    fun setUp() {
        AdvA9ShadowMediaPlayer.reset()
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(DURATION_MS, 0))
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(UNKNOWN_URL), ShadowMediaPlayer.MediaInfo(0, 0))
    }

    private fun withLoaded(url: String = URL, block: (Loaded) -> Unit): Unit = runBlocking {
        val engine = MediaPlayerEngine(context)
        val recorder = Recorder()
        engine.setListener(recorder)
        coroutineScope {
            val loading = async(Dispatchers.Default) { engine.load(AudioSource.Remote(url)) }
            pumpLooperUntil("the load", bound = 10.seconds) { loading.isCompleted }
        }
        try {
            block(Loaded(engine, recorder, assertNotNull(engine.livePlayer)))
        } finally {
            engine.release()
            letQueuedFreesRun(engine)
        }
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `a playing source whose superseded end was dropped is playing again from the seek target`() = withLoaded { l ->
        l.engine.start()
        l.postPlatformEnd()
        l.engine.seekTo(2_000L)
        idle()
        assertEquals(0, l.recorder.completions.get())
        assertTrue(l.player.isPlaying, "the platform stopped at the end and was not started again")
    }

    @Test
    fun `a paused source stays paused when a superseded end is dropped`() = withLoaded { l ->
        l.engine.start()
        l.postPlatformEnd()
        l.engine.pause()
        l.engine.seekTo(2_000L)
        idle()
        assertEquals(0, l.recorder.completions.get())
        assertFalse(l.player.isPlaying, "a paused source was started")
    }

    @Test
    fun `the end after a dropped one is reported`() = withLoaded { l ->
        l.engine.start()
        l.postPlatformEnd()
        l.engine.seekTo(2_000L)
        idle()
        l.postPlatformEnd()
        idle()
        assertEquals(1, l.recorder.completions.get())
    }

    @Test
    fun `the confirmation of an earlier seek does not confirm a later one`() = withLoaded { l ->
        l.engine.start()
        l.engine.seekTo(1_000L)
        // Queued behind the first seek's confirmation and ahead of the second seek.
        l.postPlatformEnd()
        l.engine.seekTo(2_000L)
        idle()
        assertEquals(0, l.recorder.completions.get(), "the second seek superseded the end")
    }

    @Test
    fun `the latest seek decides - one to the end after one away from it lets the end through`() = withLoaded { l ->
        l.engine.start()
        l.postPlatformEnd()
        l.engine.seekTo(1_000L)
        l.engine.seekTo(Long.MAX_VALUE / 1_000_000L)
        idle()
        assertEquals(1, l.recorder.completions.get())
    }

    @Test
    fun `an end of a source of unknown length is reported even behind a seek`() = withLoaded(UNKNOWN_URL) { l ->
        // Not started: the shadow would end a source of length 0 by itself and the count would not be the posted one.
        l.postPlatformEnd()
        l.engine.seekTo(1_000L)
        idle()
        assertEquals(1, l.recorder.completions.get())
    }

    @Test
    fun `a seek of a replaced source supersedes nothing of the next one`(): Unit = runBlocking {
        val engine = MediaPlayerEngine(context)
        val recorder = Recorder()
        engine.setListener(recorder)
        suspend fun load(): MediaPlayer = coroutineScope {
            val loading = async(Dispatchers.Default) { engine.load(AudioSource.Remote(URL)) }
            pumpLooperUntil("the load", bound = 10.seconds) { loading.isCompleted }
            assertNotNull(engine.livePlayer)
        }
        load()
        engine.seekTo(1_000L)
        // Replaced before the seek was confirmed: the old handle's confirmation never arrives.
        engine.release()
        assertNull(engine.livePlayer)
        val next = Loaded(engine, recorder, load())
        engine.start()
        next.postPlatformEnd()
        idle()
        assertEquals(1, recorder.completions.get())
        engine.release()
        letQueuedFreesRun(engine)
    }

    private companion object {
        const val URL: String = "https://example.test/superseded-end-fix-a9.mp3"
        const val UNKNOWN_URL: String = "https://example.test/superseded-end-unknown-a9.mp3"
        const val DURATION_MS: Int = 10_000
    }
}
