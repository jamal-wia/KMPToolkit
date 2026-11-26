package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * PLAN 5.4 D2 and 6.3: the platform's info events 701 and 702 become `onBufferingChanged(true/false)`, only for the
 * engine's live player, and never after `release()`.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [BreakerR1ShadowMediaPlayer::class])
class MediaPlayerEngineBufferingTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: MutableList<MediaPlayer> = Collections.synchronizedList(mutableListOf())

    @Before
    fun trackPlayers() {
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created += player }
    }

    @After
    fun stopTracking() {
        ShadowMediaPlayer.setCreateListener(null)
    }

    private class Events : PlaybackEngineListener {
        val buffering: MutableList<Boolean> = Collections.synchronizedList(mutableListOf())
        val other: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override fun onCompleted() { other += "completed" }
        override fun onFailed(cause: Throwable) { other += "failed" }
        override fun onBufferingChanged(isBuffering: Boolean) { buffering += isBuffering }
    }

    private suspend fun MediaPlayerEngine.loadAndPump(url: String) = coroutineScope {
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(url), ShadowMediaPlayer.MediaInfo(10_000, 0))
        val loading: Job = launch { load(AudioSource.Remote(url)) }
        // timing-hygiene-ignore: TH2 bound hang deadline of a wait for the platform looper, never asserted as a time
        val deadline = TimeSource.Monotonic.markNow() + 10.seconds
        while (!loading.isCompleted) {
            shadowOf(Looper.getMainLooper()).idle()
            if (deadline.hasPassedNow()) fail("the load of $url never finished")
            withContext(Dispatchers.Default) { delay(1L) }
        }
        loading.join()
    }

    @Test
    fun `info 701 and 702 report buffering started and ended`() = runTest(timeout = 120.seconds) {
        val engine = MediaPlayerEngine(context)
        val events = Events()
        engine.setListener(events)
        engine.loadAndPump("https://example.test/buf-1.mp3")
        val player: ShadowMediaPlayer = shadowOf(created.single())

        player.invokeInfoListener(MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
        player.invokeInfoListener(MediaPlayer.MEDIA_INFO_BUFFERING_END, 0)
        player.invokeInfoListener(MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)

        assertEquals(listOf(true, false, true), events.buffering.toList())
        assertTrue(events.other.isEmpty(), "unexpected reports: ${events.other}")
        engine.release()
    }

    @Test
    fun `other info codes are not reported`() = runTest(timeout = 120.seconds) {
        val engine = MediaPlayerEngine(context)
        val events = Events()
        engine.setListener(events)
        engine.loadAndPump("https://example.test/buf-2.mp3")
        val player: ShadowMediaPlayer = shadowOf(created.single())

        for (what: Int in intArrayOf(MediaPlayer.MEDIA_INFO_UNKNOWN, 3, 700, 703, 800, 801, 802, 901, 902, -1, Int.MAX_VALUE)) {
            player.invokeInfoListener(what, 0)
        }

        assertTrue(events.buffering.isEmpty(), "reported ${events.buffering}")
        engine.release()
    }

    @Test
    fun `an info event after release is dropped`() = runTest(timeout = 120.seconds) {
        val engine = MediaPlayerEngine(context)
        val events = Events()
        engine.setListener(events)
        engine.loadAndPump("https://example.test/buf-3.mp3")
        val player: ShadowMediaPlayer = shadowOf(created.single())
        player.invokeInfoListener(MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
        // The callback the platform had already dequeued when release() cleared the listener: delivering it
        // after the release is what the isCurrent fence exists for (the shadow's own, cleared, listener would not).
        val dequeued: MediaPlayer.OnInfoListener = assertNotNull(Shadow.extract<BreakerR1ShadowMediaPlayer>(created.single()).lastInfo)

        engine.release()
        player.invokeInfoListener(MediaPlayer.MEDIA_INFO_BUFFERING_END, 0)
        dequeued.onInfo(created.single(), MediaPlayer.MEDIA_INFO_BUFFERING_END, 0)
        dequeued.onInfo(created.single(), MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)

        assertEquals(listOf(true), events.buffering.toList())
    }

    @Test
    fun `an info event of a replaced player is dropped`() = runTest(timeout = 120.seconds) {
        val engine = MediaPlayerEngine(context)
        val events = Events()
        engine.setListener(events)
        engine.loadAndPump("https://example.test/buf-4a.mp3")
        val firstPlayer: MediaPlayer = created.single()
        val dequeued: MediaPlayer.OnInfoListener = assertNotNull(Shadow.extract<BreakerR1ShadowMediaPlayer>(firstPlayer).lastInfo)
        engine.loadAndPump("https://example.test/buf-4b.mp3")
        val second: ShadowMediaPlayer = shadowOf(created.last())

        dequeued.onInfo(firstPlayer, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
        assertTrue(events.buffering.isEmpty(), "the replaced player reported ${events.buffering}")
        second.invokeInfoListener(MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)

        assertEquals(listOf(true), events.buffering.toList())
        engine.release()
    }

    @Test
    fun `a cleared listener receives no buffering report and an event without a listener does not throw`() = runTest(timeout = 120.seconds) {
        val engine = MediaPlayerEngine(context)
        val events = Events()
        engine.setListener(events)
        engine.loadAndPump("https://example.test/buf-5.mp3")
        val player: ShadowMediaPlayer = shadowOf(created.single())

        engine.setListener(null)
        player.invokeInfoListener(MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)

        assertTrue(events.buffering.isEmpty())
        engine.release()
    }

    @Test
    fun `buffering reported while the source is still preparing reaches the listener`() = runTest(timeout = 120.seconds) {
        val url = "https://example.test/buf-6.mp3"
        // A preparation delay of -1: prepareAsync never reports prepared by itself, the load stays parked in it.
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(url), ShadowMediaPlayer.MediaInfo(10_000, -1))
        val engine = MediaPlayerEngine(context)
        val events = Events()
        engine.setListener(events)
        val loading: Job = launch { engine.load(AudioSource.Remote(url)) }
        // timing-hygiene-ignore: TH2 bound hang deadline of a wait for the platform looper, never asserted as a time
        val deadline = TimeSource.Monotonic.markNow() + 10.seconds
        while (created.isEmpty() || Shadow.extract<BreakerR1ShadowMediaPlayer>(created.single()).lastInfo == null) {
            shadowOf(Looper.getMainLooper()).idle()
            if (deadline.hasPassedNow()) fail("the load never reached prepareAsync")
            withContext(Dispatchers.Default) { delay(1L) }
        }

        shadowOf(created.single()).invokeInfoListener(MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)

        assertEquals(listOf(true), events.buffering.toList())
        assertTrue(loading.isActive)
        engine.release()
        loading.cancel()
    }
}
