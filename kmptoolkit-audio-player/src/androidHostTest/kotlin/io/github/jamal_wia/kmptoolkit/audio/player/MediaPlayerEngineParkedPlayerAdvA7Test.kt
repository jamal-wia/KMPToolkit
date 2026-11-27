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
 * Competition unit A, round 7: the real Android engine under the real player, with the released handle's native free
 * parked inside the platform, so the handle is still alive and every listener the platform ever held for it can still
 * be fired. Contract sources: PlaybackEngine "Never call the listener after release() returns, including callbacks
 * queued on a platform thread", docs 05-platform-notes "A late callback of a replaced source" (the engine fences every
 * callback by handle). Whatever the stale handle reports, the player's state does not move.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], shadows = [AdvA6ShadowMediaPlayer::class])
class MediaPlayerEngineParkedPlayerAdvA7Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()
    private val gate: OpenGate = OpenGate()
    private val pool: ExecutorService = Executors.newFixedThreadPool(4)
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

    /** Fires every listener [stale] was ever handed, from four threads at once, and waits for the threads. */
    private fun fireEverything(stale: MediaPlayer) {
        val shadow: AdvA6ShadowMediaPlayer = stale.shadow()
        val done = CountDownLatch(4)
        repeat(4) {
            pool.execute {
                repeat(25) {
                    shadow.preparedAll.get().forEach { it.onPrepared(stale) }
                    shadow.completionAll.get().forEach { it.onCompletion(stale) }
                    shadow.infoAll.get().forEach {
                        it.onInfo(stale, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
                    }
                    shadow.errorAll.get().forEach { it.onError(stale, MediaPlayer.MEDIA_ERROR_UNKNOWN, -38) }
                }
                done.countDown()
            }
        }
        assertTrue(done.await(20, TimeUnit.SECONDS), "the firing threads did not finish")
    }

    /** Control for the two tests below: the same kind of callback, fired at a live handle, does move the player. */
    @Test
    fun `control a buffering event fired at the live handle reaches the player`() = runBlocking {
        withTimeout(120_000) {
            prepareReady(FIRST)
            val live: MediaPlayer = created.single()
            live.shadow().infoAll.get().last().onInfo(live, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
            pumpLooperUntil("the live handle's buffering event to reach the player") { player.isBufferingFlow.value }
        }
    }

    @Test
    fun `a replaced source whose free is parked cannot move the player that now plays the next source`() = runBlocking {
        withTimeout(120_000) {
            prepareReady(FIRST)
            val first: MediaPlayer = created.single()
            AdvA6ShadowMediaPlayer.releaseHook.set(Runnable { gate.park() })
            player.unload()
            assertTrue(gate.entered.await(10, TimeUnit.SECONDS), "control: the first handle's free is parked in the platform")
            prepareReady(SECOND)
            val ready: PlayerState = player.stateFlow.value
            assertTrue(ready is PlayerState.Ready, "control: the second source is Ready")
            fireEverything(first)
            assertEquals(ready, player.stateFlow.value, "a stale callback of the replaced handle moved the player")
            assertEquals(false, player.isBufferingFlow.value, "a stale buffering event of the replaced handle reached the player")
            assertEquals(0, created[1].shadow().releases.get(), "control: the second handle is live")
            gate.open()
            pumpLooperUntil("the parked free to finish") { first.shadow().releases.get() >= 1 }
            fireEverything(first)
            assertEquals(ready, player.stateFlow.value, "a stale callback after the free finished moved the player")
        }
    }

    @Test
    fun `a released player whose free is parked stays Idle whatever the stale handle reports`() = runBlocking {
        withTimeout(120_000) {
            prepareReady(FIRST)
            val first: MediaPlayer = created.single()
            AdvA6ShadowMediaPlayer.releaseHook.set(Runnable { gate.park() })
            val released = CountDownLatch(1)
            pool.execute { player.release(); released.countDown() }
            assertTrue(gate.entered.await(10, TimeUnit.SECONDS), "control: the free is parked in the platform")
            assertTrue(released.await(5, TimeUnit.SECONDS), "control: release returned while the free is parked")
            assertEquals(PlayerState.Idle, player.stateFlow.value, "control: the released player is Idle")
            fireEverything(first)
            assertEquals(PlayerState.Idle, player.stateFlow.value, "a stale callback moved a released player")
            assertEquals(false, player.isBufferingFlow.value, "a stale buffering event reached a released player")
            gate.open()
            pumpLooperUntil("the parked free to finish") { first.shadow().releases.get() >= 1 }
            assertEquals(1, first.shadow().releases.get(), "freed exactly once")
            fireEverything(first)
            assertEquals(PlayerState.Idle, player.stateFlow.value)
        }
    }

    private companion object {
        const val FIRST: String = "https://example.test/adv-a7-player-first.mp3"
        const val SECOND: String = "https://example.test/adv-a7-player-second.mp3"
    }
}
