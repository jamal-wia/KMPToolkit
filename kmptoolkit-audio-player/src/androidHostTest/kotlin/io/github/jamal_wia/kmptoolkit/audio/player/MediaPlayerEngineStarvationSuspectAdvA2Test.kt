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
 * 05-platform-notes.md (Android) and PLAN 5.4: an abandoned blocked setDataSource costs one IO-pool thread, the load
 * itself returns at once. Once the shared IO pool (64 threads) is full of abandoned opens, the next load of a good
 * source never starts its open.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA2ShadowMediaPlayer::class])
class MediaPlayerEngineStarvationSuspectAdvA2Test {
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
    fun `abandoned opens that never return do not starve the next load of a good source`() = runTest(timeout = 240.seconds) {
        coroutineScope {
            // control: with nothing abandoned the same load works
            val control: Deferred<Throwable?> = async { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            pumpLooperUntil("the control load") { control.isCompleted }
            assertNull(control.await(), "control: a load with no abandoned open")
            engine.release()

            val ioLimit: Int = maxOf(64, Runtime.getRuntime().availableProcessors())
            val abandoned: Int = ioLimit + 2
            repeat(abandoned) {
                val gate = OpenGate()
                gates.update { it + gate }
                opener.parkNextBefore(gate)
                val loading: Job = launch(start = CoroutineStart.UNDISPATCHED) { engine.load(AudioSource.Remote(URL)) }
                // the open must have entered the platform before its load leaves: an open still queued is skipped (A4-1)
                pumpLooperUntil("the open entered the platform") { gate.entered.count == 0L }
                loading.cancelAndJoin()
            }
            // control: the pool really is full of parked opens
            pumpLooperUntil("the IO pool to be filled by parked opens") { gates.value.count { it.entered.count == 0L } >= ioLimit }
            val good: Deferred<Throwable?> = async { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            pumpLooperUntil("a load of a good source while $abandoned abandoned opens are blocked", bound = 8.seconds) { good.isCompleted }
            assertNull(good.await())
        }
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a2-suspect.mp3"
    }
}
