package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/** A `MediaPlayer` shadow that remembers the last volume it was given, per `MediaPlayer` instance. */
@Implements(MediaPlayer::class)
class VolumeRecordingShadowMediaPlayer : ShadowMediaPlayer() {

    @Implementation
    override fun setVolume(left: Float, right: Float) {
        super.setVolume(left, right)
        lastVolume.set(left to right)
    }

    companion object {
        val lastVolume: AtomicReference<Pair<Float, Float>?> = AtomicReference(null)
    }
}

/**
 * The minimal 7.0 members of the Android engine (PLAN 5.2): `setVolume` and `setLooping` are stored, applied to the
 * live player and applied again after every load. (Group C owns the rest of the Android engine tests.)
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [VolumeRecordingShadowMediaPlayer::class])
class MediaPlayerEngineVolumeLoopingB3Test {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun MediaPlayerEngine.heldPlayer(): MediaPlayer? =
        MediaPlayerEngine::class.java.getDeclaredField("mediaPlayer")
            .also { it.isAccessible = true }
            .get(this)
            .let { holder -> (holder as kotlinx.coroutines.flow.MutableStateFlow<*>).value as MediaPlayer? }

    private suspend fun MediaPlayerEngine.loadAndPump(url: String) = kotlinx.coroutines.coroutineScope {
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
    fun `volume and looping set before a load are applied to the loaded player`() = runTest(timeout = 120.seconds) {
        VolumeRecordingShadowMediaPlayer.lastVolume.set(null)
        val engine = MediaPlayerEngine(context)
        engine.setVolume(0.3f)
        engine.setLooping(true)

        engine.loadAndPump("https://example.test/vl-1.mp3")

        assertEquals(0.3f to 0.3f, VolumeRecordingShadowMediaPlayer.lastVolume.get())
        assertTrue(requireNotNull(engine.heldPlayer()).isLooping)
        engine.release()
    }

    @Test
    fun `volume and looping set while loaded reach the live player at once`() = runTest(timeout = 120.seconds) {
        val engine = MediaPlayerEngine(context)
        engine.loadAndPump("https://example.test/vl-2.mp3")

        engine.setVolume(0.6f)
        engine.setLooping(true)
        assertEquals(0.6f to 0.6f, VolumeRecordingShadowMediaPlayer.lastVolume.get())
        assertTrue(requireNotNull(engine.heldPlayer()).isLooping)

        engine.setLooping(false)
        assertEquals(false, requireNotNull(engine.heldPlayer()).isLooping)
        engine.release()
    }

    @Test
    fun `the settings are kept across loads`() = runTest(timeout = 120.seconds) {
        val engine = MediaPlayerEngine(context)
        engine.setVolume(0.45f)
        engine.setLooping(true)
        engine.loadAndPump("https://example.test/vl-3a.mp3")
        engine.release()
        VolumeRecordingShadowMediaPlayer.lastVolume.set(null)

        engine.loadAndPump("https://example.test/vl-3b.mp3")

        assertEquals(0.45f to 0.45f, VolumeRecordingShadowMediaPlayer.lastVolume.get(), "the second load forgot the volume")
        assertTrue(requireNotNull(engine.heldPlayer()).isLooping, "the second load forgot looping")
        engine.release()
    }

    @Test
    fun `volume and looping with nothing loaded do not throw`() = runTest(timeout = 120.seconds) {
        val engine = MediaPlayerEngine(context)
        engine.setVolume(0.1f)
        engine.setLooping(true)
        engine.release()
        engine.setVolume(0f)
        engine.setLooping(false)
    }
}
