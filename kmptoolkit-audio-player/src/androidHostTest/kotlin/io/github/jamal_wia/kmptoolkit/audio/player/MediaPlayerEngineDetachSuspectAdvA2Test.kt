package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * PlaybackEngine: release "must be idempotent and safe after a failed load ... swallow the platform's illegal state".
 * A platform that throws IllegalStateException while the engine detaches its listeners makes release() skip freeing
 * the handle (the cell is already cleared, so nothing can free it later).
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA2ShadowMediaPlayer::class])
class MediaPlayerEngineDetachSuspectAdvA2Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: MutableStateFlow<List<MediaPlayer>> = MutableStateFlow(emptyList())
    private val opener: ScriptedOpener = ScriptedOpener(ContextSourceOpener(context))
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context, opener)
    private val gates: MutableStateFlow<List<OpenGate>> = MutableStateFlow(emptyList())

    @Before
    fun setUp() {
        AdvA2ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.update { it + player } }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        gates.value.forEach { it.open() }
        AdvA2ShadowMediaPlayer.reset()
        engine.release()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA2ShadowMediaPlayer = Shadow.extract(this)

    @Test
    fun `a platform that refuses to detach a listener still has its handle released`() = runTest(timeout = 120.seconds) {
        coroutineScope {
            val loading: Deferred<Throwable?> = async { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            pumpLooperUntil("the load") { loading.isCompleted }
            assertNull(loading.await())
            val player: MediaPlayer = created.value.single()
            AdvA2ShadowMediaPlayer.infoDetachFailure.value = IllegalStateException("MediaPlayer is in an invalid state")
            runCatching { engine.release() }
            AdvA2ShadowMediaPlayer.infoDetachFailure.value = null
            pumpLooperUntil("the engine's IO thread to free the handle") { player.shadow().releases.value >= 1 }
            letQueuedFreesRun(engine)
            assertEquals(1, player.shadow().releases.value, "the handle leaked: release() threw before freeing it")
        }
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a2-suspect.mp3"
    }
}
