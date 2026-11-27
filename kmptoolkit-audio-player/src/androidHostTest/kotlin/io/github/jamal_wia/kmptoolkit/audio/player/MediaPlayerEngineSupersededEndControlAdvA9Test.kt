package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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
 * Competition unit A, round 9 (contract-lawyer): the end that a seek has superseded. Contract source: PlaybackEngine KDoc,
 * "A completion describes the playhead when it was reported ... an engine that hands its calls or its events to another
 * thread must not report an end that a [seekTo] away from the end, already called, has superseded (even if that seek has
 * not been applied yet)" (decision D-37). The platform delivers its completion on the main looper: an end it posted before
 * the seek was called is delivered after `seekTo` returned.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA7ShadowMediaPlayer::class])
class MediaPlayerEngineSupersededEndControlAdvA9Test {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private class Recorder : PlaybackEngineListener {
        val completions: CopyOnWriteArrayList<Long> = CopyOnWriteArrayList()
        override fun onCompleted() { completions += 1L }
        override fun onFailed(cause: Throwable) = Unit
        override fun onBufferingChanged(isBuffering: Boolean) = Unit
    }

    @Before
    fun setUp() {
        AdvA7ShadowMediaPlayer.reset()
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(DURATION_MS, 0))
    }

    @After
    fun tearDown() {
        AdvA7ShadowMediaPlayer.reset()
    }

    private class Loaded(val engine: MediaPlayerEngine, val recorder: Recorder, val player: MediaPlayer) {
        val shadow: AdvA7ShadowMediaPlayer get() = Shadow.extract(player)

        /** The platform posts its end on the main looper; it is delivered at the next idle of the looper. */
        fun postPlatformEnd() {
            val fire: MediaPlayer.OnCompletionListener = assertNotNull(shadow.completionListener.get(), "control: the engine installed its completion listener")
            Handler(Looper.getMainLooper()).post { fire.onCompletion(player) }
        }
    }

    private suspend fun loaded(): Loaded = coroutineScope {
        val engine = MediaPlayerEngine(context)
        val recorder = Recorder()
        engine.setListener(recorder)
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load", bound = 10.seconds) { loading.isCompleted }
        assertNull(loading.await())
        engine.start()
        Loaded(engine, recorder, assertNotNull(engine.livePlayer))
    }

    private suspend fun finish(l: Loaded) {
        l.engine.release()
        letQueuedFreesRun(l.engine)
    }

    /** Control: with no seek at all, the posted end is reported once. */
    @Test
    fun `control an end posted by the platform with no seek is reported`() = runBlocking {
        val l = loaded()
        l.postPlatformEnd()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, l.recorder.completions.size, "control: the end was reported")
        finish(l)
    }

    /** "unless the seek lands on the end": a seek to the end does not supersede the end. */
    @Test
    fun `control an end posted before a seek that lands on the end is still reported`() = runBlocking {
        val l = loaded()
        l.postPlatformEnd()
        l.engine.seekTo(DURATION_MS.toLong())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(l.recorder.completions.isNotEmpty(), "a seek to the end must not hide the end")
        finish(l)
    }

    /** Control for a fix that drops too much: an end that comes after the seek was applied is a real end and is reported. */
    @Test
    fun `control an end after the seek was applied is reported`() = runBlocking {
        val l = loaded()
        l.engine.seekTo(0L)
        shadowOf(Looper.getMainLooper()).idle()
        l.postPlatformEnd()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, l.recorder.completions.size, "an end after the seek is real and must be reported")
        finish(l)
    }

    private companion object {
        const val URL: String = "https://example.test/superseded-end-a9.mp3"
        const val DURATION_MS: Int = 10_000
    }
}
