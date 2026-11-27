package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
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
 * Competition unit A, round 2 (hand mutant M12 survived the existing suite): a loaded engine holds its source, not the
 * wait of the load that loaded it. The engine's `preparing` cell holds the suspended load so that `release()` can end it;
 * once the wait is over, by prepared, error, release or cancellation, the cell must be empty again, otherwise the finished
 * load (and through it its caller's coroutine context) stays reachable from a loaded, playing engine (docs
 * 05-platform-notes: nothing of a load outlives it; PlayerSoakR11Test: the player retains "no source or error").
 * White-box on purpose: the retention cannot be observed through the public surface under Robolectric.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA2ShadowMediaPlayer::class])
class MediaPlayerEnginePreparingCellAdvA2Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: MutableStateFlow<List<MediaPlayer>> = MutableStateFlow(emptyList())
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)

    @Before
    fun setUp() {
        AdvA2ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.update { it + player } }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        AdvA2ShadowMediaPlayer.reset()
        engine.release()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun preparingCell(): Any? {
        val field = MediaPlayerEngine::class.java.getDeclaredField("preparing")
        field.isAccessible = true
        return (field.get(engine) as MutableStateFlow<*>).value
    }

    private fun MediaPlayer.shadow(): AdvA2ShadowMediaPlayer = Shadow.extract(this)

    @Test
    fun `the preparing cell is full only while a load waits and empty after prepared error and cancel`() =
        runTest(timeout = 120.seconds) {
            coroutineScope {
                // prepared: waits (control: the probe sees the cell full), then empty and still loaded
                AdvA2ShadowMediaPlayer.manualPrepare.value = true
                val loading: Deferred<Throwable?> =
                    async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
                pumpLooperUntil("prepareAsync") { created.value.isNotEmpty() && created.value.last().shadow().prepareCalls.value == 1 }
                assertNotNull(preparingCell(), "control: the cell holds the waiting load")
                val first: MediaPlayer = created.value.last()
                first.shadow().preparedAll.value.first().onPrepared(first)
                pumpLooperUntil("the load") { loading.isCompleted }
                assertNull(loading.await())
                assertNotNull(engine.livePlayer, "the engine is loaded")
                assertNull(preparingCell(), "a loaded engine still holds the finished wait of its load")

                // cancel: the cell is empty once the cancelled load unwound
                val cancelled: Job = launch(start = CoroutineStart.UNDISPATCHED) { engine.load(AudioSource.Remote(URL)) }
                pumpLooperUntil("the second prepareAsync") { created.value.size == 2 && created.value.last().shadow().prepareCalls.value == 1 }
                assertNotNull(preparingCell(), "control: the cell holds the second waiting load")
                cancelled.cancelAndJoin()
                assertNull(preparingCell(), "a cancelled load left its wait in the cell")
                engine.release()

                // error: same
                val failing: Deferred<Throwable?> =
                    async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
                pumpLooperUntil("the third prepareAsync") { created.value.size == 3 && created.value.last().shadow().prepareCalls.value == 1 }
                val third: MediaPlayer = created.value.last()
                third.shadow().errorAll.value.first().onError(third, 1, 2)
                pumpLooperUntil("the failed load") { failing.isCompleted }
                assertNotNull(failing.await())
                assertNull(preparingCell(), "a failed load left its wait in the cell")
            }
        }

    private companion object {
        const val URL: String = "https://example.test/adv-a2-preparing.mp3"
    }
}
