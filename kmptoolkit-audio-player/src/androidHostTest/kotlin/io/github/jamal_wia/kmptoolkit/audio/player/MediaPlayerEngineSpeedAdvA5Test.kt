package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import android.media.PlaybackParams
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * A `MediaPlayer` shadow that behaves like the platform's rate check: `setPlaybackParams` throws
 * `IllegalArgumentException` for a rate that is not a finite positive number, and records the last accepted one.
 */
@Implements(MediaPlayer::class)
class AdvA5RateShadowMediaPlayer : ShadowMediaPlayer() {
    val accepted: AtomicReference<Float?> = AtomicReference(null)

    @Implementation
    fun getPlaybackParams(): PlaybackParams = PlaybackParams()

    @Implementation
    fun setPlaybackParams(params: PlaybackParams) {
        val speed: Float = params.speed
        if (speed.isNaN() || speed.isInfinite() || speed <= 0f) throw IllegalArgumentException("unsupported rate $speed")
        accepted.set(speed)
    }
}

/**
 * Round 5, contract lawyer: PlaybackEngine.setSpeed "Must not throw: a rate the platform refuses is ignored and playback
 * keeps its previous rate", and the 05 platform note "A rate inside the configured range that the device's
 * PlaybackParams refuses is ignored (playback keeps its previous rate)" and "The rate is pushed only while playing".
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA5RateShadowMediaPlayer::class])
class MediaPlayerEngineSpeedAdvA5Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)

    @Before
    fun setUp() {
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        engine.release()
    }

    private fun MediaPlayer.rate(): AdvA5RateShadowMediaPlayer = Shadow.extract(this)

    @Test
    fun `a refused rate keeps the previous rate and never stops playback`() = runBlocking {
        coroutineScope {
            val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            pumpLooperUntil("the load") { loading.isCompleted }
            assertNull(loading.await())
        }
        val player: MediaPlayer = assertNotNull(engine.livePlayer)
        engine.setSpeed(2f) // paused: dropped, the platform sees nothing
        assertNull(player.rate().accepted.get(), "a rate on a paused player is not pushed")
        engine.start()
        assertTrue(player.isPlaying, "control: playing")
        engine.setSpeed(1.5f)
        assertEquals(1.5f, player.rate().accepted.get(), "control: a valid rate reaches the platform")
        for (speed: Float in listOf(
            Float.NaN, 0f, -0f, -1f, Float.NEGATIVE_INFINITY, Float.POSITIVE_INFINITY,
        )) {
            engine.setSpeed(speed)
            assertEquals(1.5f, player.rate().accepted.get(), "a refused rate $speed replaced the previous one")
            assertTrue(player.isPlaying, "rate $speed must not stop playback")
        }
        // tiny and huge finite rates are the platform's to judge: no throw whichever way it answers
        engine.setSpeed(Float.MIN_VALUE)
        engine.setSpeed(Float.MAX_VALUE)
        engine.pause()
        assertTrue(!player.isPlaying)
        engine.setSpeed(Float.NaN)
        assertTrue(!player.isPlaying, "a rate on a paused player must not start it")
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a5-speed.mp3"
    }
}
