package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Round 5, contract lawyer, decision D-4 and 05-platform-notes "A `release()` that lands before the load has registered
 * its wait ... is found by the load itself: it registers its wait and checks the cell in one step under the callback
 * lock": a real two-thread race of `release()` against the load's registration, seeded, thousands of rounds. The prepare
 * never completes by itself, so a lost wakeup shows as a load that does not end. Whatever the interleaving the load
 * ends, and every handle is freed exactly once.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA3ShadowMediaPlayer::class])
class MediaPlayerEngineWakeupStressAdvA5Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)

    @Before
    fun setUp() {
        AdvA3ShadowMediaPlayer.reset()
        AdvA3ShadowMediaPlayer.manualPrepare.set(true)
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        AdvA3ShadowMediaPlayer.reset()
        engine.release()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA3ShadowMediaPlayer = Shadow.extract(this)

    @Test
    fun `a release racing the load registration never leaves the load waiting`() = runBlocking {
        val seed = 5_005L
        val random = Random(seed)
        var ended = 0
        repeat(ROUNDS) { round: Int ->
            val spins: Int = random.nextInt(0, MAX_SPINS)
            val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            // wait for the open to publish its handle (the load is then at or before its registration)
            withContext(Dispatchers.Default) {
                // timing-hygiene-ignore: TH2 bound hang deadline of a spin wait for a publish by a real thread, never asserted as a time
                val deadline: Long = System.nanoTime() + 10_000_000_000L
                while (engine.livePlayer == null && !loading.isCompleted) {
                    // timing-hygiene-ignore: TH2 bound hang deadline of a spin wait for a publish by a real thread, never asserted as a time
                    check(System.nanoTime() < deadline) { "round $round (seed $seed): the open never published" }
                    Thread.onSpinWait()
                }
                repeat(spins) { Thread.onSpinWait() }
            }
            engine.release()
            val outcome: Throwable? = withTimeoutOrNull(10.seconds) { loading.await() }
            assertNotNull(outcome, "round $round (seed $seed, spins $spins): the load did not end after release(): a lost wakeup")
            ended++
        }
        assertEquals(ROUNDS, ended)
        assertEquals(ROUNDS, created.size, "control: one handle per round")
        created.forEachIndexed { index: Int, player: MediaPlayer ->
            pumpLooperUntil("the engine's IO thread to free the handle") { player.shadow().releases.get() >= 1 }
            letQueuedFreesRun(engine)
            assertEquals(1, player.shadow().releases.get(), "handle #$index (seed $seed) freed exactly once")
        }
        assertTrue(ROUNDS > 0)
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a5-wakeup.mp3"
        const val ROUNDS: Int = 3_000
        const val MAX_SPINS: Int = 4_000
    }
}
