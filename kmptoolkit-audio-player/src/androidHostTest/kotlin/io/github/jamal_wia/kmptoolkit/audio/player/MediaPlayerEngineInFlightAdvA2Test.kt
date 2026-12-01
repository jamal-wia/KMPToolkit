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
 * PlaybackEngineListener: "an engine may call them while holding a lock of its own, and its release() waits for a call
 * already running" and PlaybackEngine "Every method except load returns without waiting for native work": while a
 * listener call is still running on a platform thread, only release() (and load, which begins with release()) may wait
 * for it; every other method of the engine returns.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA2ShadowMediaPlayer::class])
class MediaPlayerEngineInFlightAdvA2Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: MutableStateFlow<List<MediaPlayer>> = MutableStateFlow(emptyList())
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)
    private val gate: OpenGate = OpenGate()

    @Before
    fun setUp() {
        AdvA2ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.update { it + player } }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        gate.open()
        AdvA2ShadowMediaPlayer.reset()
        engine.release()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA2ShadowMediaPlayer = Shadow.extract(this)

    @Test
    fun `no method but release waits for a listener call that is still running on another thread`() = runTest(timeout = 120.seconds) {
        coroutineScope {
            engine.setListener(object : PlaybackEngineListener {
                override fun onCompleted() = Unit
                override fun onFailed(cause: Throwable) = Unit
                override fun onBufferingChanged(isBuffering: Boolean) = gate.park()
            })
            val loading: Deferred<Throwable?> = async { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            pumpLooperUntil("the load") { loading.isCompleted }
            assertNull(loading.await())
            val player: MediaPlayer = created.value.single()

            val callback: Thread = thread(name = "adv-a2-inflight-callback") { player.shadow().infoAll.value.last().onInfo(player, 701, 0) }
            assertTrue(gate.entered.await(10, java.util.concurrent.TimeUnit.SECONDS), "the listener call never started")

            val finished: MutableStateFlow<Boolean> = MutableStateFlow(false)
            val other: Thread = thread(name = "adv-a2-inflight-calls") {
                engine.setListener(null)
                engine.setVolume(0.5f)
                engine.setLooping(true)
                engine.setSpeed(1.5f)
                engine.start()
                engine.pause()
                engine.seekTo(5L)
                engine.durationMs()
                engine.positionMs()
                finished.value = true
            }
            other.join(10_000L)
            val blocked: Boolean = !finished.value
            // control: release() does wait for the running call
            val releaser: Thread = thread(name = "adv-a2-inflight-release") { engine.release() }
            var spins = 0
            while (releaser.state == Thread.State.RUNNABLE && spins++ < MAX_SPINS) Thread.onSpinWait()
            val releaseWaited: Boolean = releaser.state != Thread.State.TERMINATED
            gate.open()
            callback.join(10_000L)
            other.join(10_000L)
            releaser.join(10_000L)
            assertTrue(releaseWaited, "control: release() did not wait for the running listener call")
            assertTrue(!blocked, "a setter, transport call or getter waited for a listener call that was still running")
            pumpLooperUntil("the engine's IO thread to free the handle") { player.shadow().releases.value >= 1 }
            letQueuedFreesRun(engine)
            assertEquals(1, player.shadow().releases.value)
        }
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a2-inflight.mp3"
        const val MAX_SPINS: Int = 500_000_000
    }
}
