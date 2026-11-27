package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Competition unit A, round 10: an end that a seek superseded. Contract sources: PlaybackEngine "an engine that hands
 * its calls or its events to another thread must not report an end that a seekTo away from the end, already called, has
 * superseded"; AudioPlayer.setPlaybackSpeed "Takes effect immediately while playing and is applied on the next play
 * otherwise".
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA10ShadowMediaPlayer::class])
class MediaPlayerEngineRefusedSeekSuspectAdvA10Test {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private class Recorder : PlaybackEngineListener {
        val completions: AtomicInteger = AtomicInteger()
        override fun onCompleted() { completions.incrementAndGet() }
        override fun onFailed(cause: Throwable) = Unit
        override fun onBufferingChanged(isBuffering: Boolean) = Unit
    }

    @Before
    fun setUp() {
        AdvA10ShadowMediaPlayer.reset()
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(DURATION_MS, 0))
    }

    @After
    fun tearDown() {
        AdvA10ShadowMediaPlayer.reset()
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    private suspend fun prepared(player: AudioPlayer) {
        val preparing = CoroutineScope(Dispatchers.Default).async { player.prepare(AudioSource.Remote(URL)) }
        pumpLooperUntil("prepare", bound = 10.seconds) { preparing.isCompleted }
        preparing.await()
    }

    private suspend fun loaded(engine: MediaPlayerEngine): MediaPlayer {
        val loading = CoroutineScope(Dispatchers.Default).async { engine.load(AudioSource.Remote(URL)) }
        pumpLooperUntil("load", bound = 10.seconds) { loading.isCompleted }
        loading.await()
        return assertNotNull(engine.livePlayer)
    }

    @Test
    fun `a refused second seek does not bring back the end an accepted seek superseded`(): Unit = runBlocking {
        val engine = MediaPlayerEngine(context)
        val recorder = Recorder()
        engine.setListener(recorder)
        val platform: MediaPlayer = loaded(engine)
        engine.start()
        advA10NativeEnd(platform)
        engine.seekTo(0L)
        val refused = AtomicInteger()
        AdvA10ShadowMediaPlayer.trace.set { name: String ->
            if (name == "seekTo") {
                refused.incrementAndGet()
                throw IllegalStateException("refused")
            }
        }
        engine.seekTo(5_000L)
        AdvA10ShadowMediaPlayer.trace.set(null)
        idle()
        val heard: Int = recorder.completions.get()
        engine.release()
        letQueuedFreesRun(engine)
        assertEquals(1, refused.get(), "control: the second seek was refused")
        assertEquals(0, heard, "the end queued before the accepted seek to 0 was reported")
    }

    private companion object {
        const val URL: String = "https://example.test/superseded-end-a10.mp3"
        const val DURATION_MS: Int = 10_000
    }
}
