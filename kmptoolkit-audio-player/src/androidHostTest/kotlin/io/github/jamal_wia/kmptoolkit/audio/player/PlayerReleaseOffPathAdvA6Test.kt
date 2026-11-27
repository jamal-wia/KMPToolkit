package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Ruling A6-1b at player level, over the real [MediaPlayerEngine]. PlaybackEngine: "Every method except [load] returns
 * without waiting for native work ... a release", so `AudioPlayer.unload()` and `release()` (which reach the engine
 * under the player's lock, usually on the main thread) return although the platform's `MediaPlayer.release()` of the
 * loaded source blocks; the player stays usable meanwhile and the handle is freed exactly once when the platform
 * returns, without touching a later handle.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], shadows = [AdvA6ShadowMediaPlayer::class])
class PlayerReleaseOffPathAdvA6Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()
    private val gate: OpenGate = OpenGate()
    private val pool: ExecutorService = Executors.newSingleThreadExecutor()
    private lateinit var player: AudioPlayer

    @Before
    fun setUp() {
        AdvA6ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { handle: MediaPlayer, _: ShadowMediaPlayer -> created.add(handle) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(FIRST), ShadowMediaPlayer.MediaInfo(10_000, 0))
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(SECOND), ShadowMediaPlayer.MediaInfo(7_000, 0))
        player = createAudioPlayer(context, AudioPlayerConfig(loadTimeout = Duration.INFINITE), Dispatchers.Default)
    }

    @After
    fun tearDown() {
        gate.open()
        pool.shutdownNow()
        player.release()
        AdvA6ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA6ShadowMediaPlayer = Shadow.extract(this)

    private suspend fun CoroutineScope.prepareReady(url: String) {
        val loading = launch(Dispatchers.Default) { player.prepare(AudioSource.Remote(url)) }
        pumpLooperUntil("the player to be Ready for $url") { player.stateFlow.value is PlayerState.Ready }
        pumpLooperUntil("the prepare of $url to return") { loading.isCompleted }
    }

    /** Runs [call] on its own thread and returns whether it came back within the bound, with the gate opened after. */
    private fun returnsWithinBound(call: () -> Unit): Boolean {
        val returned = CountDownLatch(1)
        pool.execute { call(); returned.countDown() }
        assertTrue(gate.entered.await(10, TimeUnit.SECONDS), "control: the native release was reached")
        return returned.await(5, TimeUnit.SECONDS)
    }

    @Test
    fun `unload returns while the native release blocks and the next prepare reaches Ready`() = runBlocking {
        withTimeout(120_000) {
            prepareReady(FIRST)
            AdvA6ShadowMediaPlayer.releaseHook.set(Runnable { gate.park() })
            val returned: Boolean = returnsWithinBound { player.unload() }
            assertTrue(returned, "AudioPlayer.unload waited for the platform's blocking MediaPlayer.release")
            assertEquals(PlayerState.Idle, player.stateFlow.value, "unload leaves the player Idle")

            prepareReady(SECOND)
            assertEquals(2, created.size, "control: exactly two handles were created")
            assertEquals(0L, gate.entered.count, "control: the first free is still parked in the platform")
            assertEquals(0, created[1].shadow().releases.get(), "the second handle is live and not released")

            gate.open()
            pumpLooperUntil("the parked free to finish") { created[0].shadow().releases.get() >= 1 }
            player.release()
            pumpLooperUntil("the second handle to be freed by the player's release") { created[1].shadow().releases.get() >= 1 }
            assertEquals(1, created[0].shadow().releases.get(), "the first handle is freed exactly once")
            assertEquals(1, created[1].shadow().releases.get(), "the second handle is freed exactly once, only by release")
        }
    }

    @Test
    fun `release returns while the native release blocks and frees the handle exactly once`() = runBlocking {
        withTimeout(120_000) {
            prepareReady(FIRST)
            AdvA6ShadowMediaPlayer.releaseHook.set(Runnable { gate.park() })
            val returned: Boolean = returnsWithinBound { player.release() }
            assertTrue(returned, "AudioPlayer.release waited for the platform's blocking MediaPlayer.release")
            assertEquals(PlayerState.Idle, player.stateFlow.value, "release leaves the player Idle")
            assertEquals(1, created.size, "control: one handle was created")

            gate.open()
            pumpLooperUntil("the parked free to finish") { created[0].shadow().releases.get() >= 1 }
            player.release()
            assertEquals(1, created[0].shadow().releases.get(), "the handle is freed exactly once, a second release adds none")
        }
    }

    private companion object {
        const val FIRST: String = "https://example.test/adv-a6-player-first.mp3"
        const val SECOND: String = "https://example.test/adv-a6-player-second.mp3"
    }
}
