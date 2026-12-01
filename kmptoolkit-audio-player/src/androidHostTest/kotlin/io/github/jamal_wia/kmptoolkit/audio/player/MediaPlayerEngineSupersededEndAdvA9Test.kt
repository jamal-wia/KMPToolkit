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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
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
@Config(shadows = [AdvA9ShadowMediaPlayer::class])
class MediaPlayerEngineSupersededEndAdvA9Test {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private class Recorder : PlaybackEngineListener {
        val completions: CopyOnWriteArrayList<Long> = CopyOnWriteArrayList()
        override fun onCompleted() { completions += 1L }
        override fun onFailed(cause: Throwable) = Unit
        override fun onBufferingChanged(isBuffering: Boolean) = Unit
    }

    @Before
    fun setUp() {
        AdvA9ShadowMediaPlayer.reset()
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(DURATION_MS, 0))
    }

    @After
    fun tearDown() {
        AdvA9ShadowMediaPlayer.reset()
    }

    private class Loaded(val engine: MediaPlayerEngine, val recorder: Recorder, val player: MediaPlayer) {
        val shadow: AdvA9ShadowMediaPlayer get() = Shadow.extract(player)

        /** The platform posts its end on the main looper; it is delivered at the next idle of the looper. */
        fun postPlatformEnd() {
            val fire: MediaPlayer.OnCompletionListener = assertNotNull(shadow.completions.lastOrNull(), "control: the engine installed its completion listener")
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

    /** D-37: an end posted before a seek away from the end was called must not be reported once the seek was called. */
    @Test
    fun `an end posted before a seek away from the end is not reported after the seek was called`() = runBlocking {
        val l = loaded()
        l.postPlatformEnd()
        l.engine.seekTo(0L)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, l.recorder.completions.size, "the engine reported an end that a seek to 0 had already superseded")
        finish(l)
    }

    /** D-37, same with a target in the middle of the source (not only 0). */
    @Test
    fun `an end posted before a seek into the middle is not reported after the seek was called`() = runBlocking {
        val l = loaded()
        l.postPlatformEnd()
        l.engine.seekTo(DURATION_MS / 2L)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, l.recorder.completions.size, "the engine reported an end that a seek to the middle had already superseded")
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

    /** The same through the player: the user's seek to 0 made just as the end was posted must win. */
    @Test
    fun `through the player a seek to the start made after the platform posted the end does not end in Completed`() = runBlocking {
        val engine = MediaPlayerEngine(context)
        val player: AudioPlayer = createAudioPlayer(engine = engine)
        val preparing = CoroutineScope(Dispatchers.Default).async { player.prepare(AudioSource.Remote(URL)) }
        pumpLooperUntil("prepare", bound = 10.seconds) { preparing.isCompleted }
        player.play()
        pumpLooperUntil("playing", bound = 10.seconds) { engine.livePlayer?.isPlaying == true }
        val mediaPlayer: MediaPlayer = assertNotNull(engine.livePlayer)
        val fire: MediaPlayer.OnCompletionListener =
            assertNotNull(Shadow.extract<AdvA9ShadowMediaPlayer>(mediaPlayer).completions.lastOrNull())
        Handler(Looper.getMainLooper()).post { fire.onCompletion(mediaPlayer) }
        player.seekTo(0L)
        shadowOf(Looper.getMainLooper()).idle()
        val completed: Boolean = withTimeoutOrNull(2.seconds) { player.stateFlow.first { it is PlayerState.Completed }; true } ?: false
        val state: PlayerState = player.stateFlow.value
        player.release()
        letQueuedFreesRun(engine)
        assertTrue(!completed, "the player published $state for an end that the user's seek to 0 had superseded")
    }

    private companion object {
        const val URL: String = "https://example.test/superseded-end-a9.mp3"
        const val DURATION_MS: Int = 10_000
    }
}
