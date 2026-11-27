package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * PlaybackEngineListener.onFailed: "An engine must not call it while `load` is still running - a load failure is
 * thrown from `load`." The platform reports an error while the load waits for prepare (the load fails with it), and
 * reports a second error before the load coroutine has run its failure path. The second error is the same failed
 * load; it must not reach the listener as a playback failure.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA1ShadowMediaPlayer::class])
class MediaPlayerEngineDuplicateErrorSuspectAdvA1Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: MutableStateFlow<List<MediaPlayer>> = MutableStateFlow(emptyList())
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)

    @Before
    fun setUp() {
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.update { it + player } }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(NEVER_URL), ShadowMediaPlayer.MediaInfo(10_000, -1))
    }

    @After
    fun tearDown() {
        engine.release()
        ShadowMediaPlayer.setCreateListener(null)
    }

    @Test
    fun `a second platform error while the load is failing is not reported as a playback failure`() =
        runTest(timeout = 120.seconds) {
            coroutineScope {
                val failures: MutableStateFlow<Int> = MutableStateFlow(0)
                engine.setListener(object : PlaybackEngineListener {
                    override fun onCompleted() = Unit
                    override fun onFailed(cause: Throwable) { failures.update { it + 1 } }
                    override fun onBufferingChanged(isBuffering: Boolean) = Unit
                })
                val loading: Deferred<Throwable?> = async { runCatching { engine.load(AudioSource.Remote(NEVER_URL)) }.exceptionOrNull() }
                pumpLooperUntil("the load to park in prepareAsync") {
                    created.value.isNotEmpty() && (Shadow.extract<AdvA1ShadowMediaPlayer>(created.value.last())).state == ShadowMediaPlayer.State.PREPARING
                }
                val player: MediaPlayer = created.value.last()
                val error: MediaPlayer.OnErrorListener = assertNotNull(Shadow.extract<AdvA1ShadowMediaPlayer>(player).error.value)

                error.onError(player, MediaPlayer.MEDIA_ERROR_UNKNOWN, 1)
                error.onError(player, MediaPlayer.MEDIA_ERROR_UNKNOWN, 2)

                pumpLooperUntil("the load to end") { loading.isCompleted }
                assertTrue(loading.await() is IOException, "control: the load failed with the first error")
                assertEquals(0, failures.value, "the listener was told about a failure of a load that was still running")
            }
        }

    private companion object {
        const val NEVER_URL: String = "https://example.test/adv-a1-dup-error.mp3"
    }
}
