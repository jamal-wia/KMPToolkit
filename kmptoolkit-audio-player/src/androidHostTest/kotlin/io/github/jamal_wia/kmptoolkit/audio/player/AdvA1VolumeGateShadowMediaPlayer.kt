package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/** A shadow whose next `setVolume` parks on a gate before it takes effect, and that records the order of the effects. */
@Implements(MediaPlayer::class)
class AdvA1VolumeGateShadowMediaPlayer : ShadowMediaPlayer() {
    @Implementation
    override fun setVolume(left: Float, right: Float) {
        armed.getAndSet(null)?.park()
        applied.update { it + left }
        super.setVolume(left, right)
    }

    @Implementation
    override fun setLooping(looping: Boolean) {
        armedLooping.getAndSet(null)?.park()
        appliedLooping.update { it + looping }
        super.setLooping(looping)
    }

    companion object {
        internal val armedLooping: AtomicReference<OpenGate?> = AtomicReference(null)
        val appliedLooping: MutableStateFlow<List<Boolean>> = MutableStateFlow(emptyList())
        internal val armed: AtomicReference<OpenGate?> = AtomicReference(null)
        val applied: MutableStateFlow<List<Float>> = MutableStateFlow(emptyList())
    }
}

/**
 * PlaybackEngine: "setVolume and setLooping apply to the loaded source and to every later one until changed", so the
 * most recent request is the one in force. A `setVolume(0.9)` that lands while the load of the new source is applying
 * the volume it read earlier (0.2) is the newer request; the older value must not be the last one the platform gets.
 * Engine-level scenario (a call during a load); the player masks it by pushing the volume again before Ready.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA1VolumeGateShadowMediaPlayer::class])
class MediaPlayerEngineStaleVolumeSuspectAdvA1Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)

    @Before
    fun setUp() {
        AdvA1VolumeGateShadowMediaPlayer.armed.set(null)
        AdvA1VolumeGateShadowMediaPlayer.applied.value = emptyList()
        AdvA1VolumeGateShadowMediaPlayer.armedLooping.set(null)
        AdvA1VolumeGateShadowMediaPlayer.appliedLooping.value = emptyList()
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        AdvA1VolumeGateShadowMediaPlayer.armed.get()?.open()
        AdvA1VolumeGateShadowMediaPlayer.armedLooping.get()?.open()
        engine.release()
    }

    @Test
    fun `a looping request made while the load applies an older one is the last one applied`() = runTest(timeout = 120.seconds) {
        coroutineScope {
            engine.setLooping(true)
            val gate = OpenGate()
            AdvA1VolumeGateShadowMediaPlayer.armedLooping.set(gate)
            val loading: Deferred<Throwable?> = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            pumpLooperUntil("the load to park inside its looping application") { gate.entered.count == 0L }

            engine.setLooping(false)
            gate.open()
            pumpLooperUntil("the load") { loading.isCompleted }
            assertNull(loading.await())

            assertEquals(
                false,
                AdvA1VolumeGateShadowMediaPlayer.appliedLooping.value.last(),
                "applied in order: ${AdvA1VolumeGateShadowMediaPlayer.appliedLooping.value}",
            )
        }
    }

    @Test
    fun `a volume request made while the load applies an older one is the last one applied`() = runTest(timeout = 120.seconds) {
        coroutineScope {
            engine.setVolume(0.2f)
            val gate = OpenGate()
            AdvA1VolumeGateShadowMediaPlayer.armed.set(gate)
            val loading: Deferred<Throwable?> = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            pumpLooperUntil("the load to park inside its volume application") { gate.entered.count == 0L }

            engine.setVolume(0.9f)
            gate.open()
            pumpLooperUntil("the load") { loading.isCompleted }
            assertNull(loading.await())

            assertEquals(
                0.9f,
                AdvA1VolumeGateShadowMediaPlayer.applied.value.last(),
                "applied in order: ${AdvA1VolumeGateShadowMediaPlayer.applied.value}",
            )
        }
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a1-stale-volume.mp3"
    }
}
