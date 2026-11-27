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
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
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
class MediaPlayerEngineRestartSpeedSuspectAdvA10Test {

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

    private fun speedAfter(nativeEndFirst: Boolean, speedAfterSeek: Boolean): Unit = runBlocking {
        val engine = MediaPlayerEngine(context)
        val player: AudioPlayer = createAudioPlayer(engine = engine)
        prepared(player)
        player.play()
        val platform: MediaPlayer = assertNotNull(engine.livePlayer)
        assertTrue(advA10Shadow(platform).playingNow, "control: playing")
        if (nativeEndFirst) advA10NativeEnd(platform)
        if (!speedAfterSeek) player.setPlaybackSpeed(2f)
        player.seekTo(0L)
        if (speedAfterSeek) player.setPlaybackSpeed(2f)
        idle()
        try {
            assertIs<PlayerState.Playing>(player.stateFlow.value, "control: the player is playing")
            assertTrue(advA10Shadow(platform).playingNow, "control: the platform is playing")
            assertEquals(2f, player.playbackSpeedFlow.value, "control: the player says 2x")
            assertEquals(2f, advA10Shadow(platform).rate, "the player is Playing at 2x, the platform was left at this rate")
        } finally {
            player.release()
            letQueuedFreesRun(engine)
        }
    }

    @Test
    fun `control a speed set while playing and followed by a seek reaches the platform`() =
        speedAfter(nativeEndFirst = false, speedAfterSeek = false)

    @Test
    fun `a speed set while a superseded end is still queued is in effect once playback goes on`() =
        speedAfter(nativeEndFirst = true, speedAfterSeek = false)

    @Test
    fun `a speed set after the seek and before the superseded end is delivered is in effect`() =
        speedAfter(nativeEndFirst = true, speedAfterSeek = true)

    private companion object {
        const val URL: String = "https://example.test/superseded-end-a10.mp3"
        const val DURATION_MS: Int = 10_000
    }
}
