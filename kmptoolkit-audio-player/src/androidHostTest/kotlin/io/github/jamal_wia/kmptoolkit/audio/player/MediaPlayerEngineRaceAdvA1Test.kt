package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.IOException
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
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
 * Competition unit A, round 1 (character catalogue): PLAN 6.2 "release idempotent and after a failed load" under a
 * real two-thread race, and the asset branch of the opener (`AudioSource.Asset` that does not exist).
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA1ShadowMediaPlayer::class])
class MediaPlayerEngineRaceAdvA1Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: MutableStateFlow<List<MediaPlayer>> = MutableStateFlow(emptyList())
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)

    @Before
    fun setUp() {
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.update { it + player } }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        engine.release()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA1ShadowMediaPlayer = Shadow.extract(this)

    private suspend fun load(source: AudioSource): Throwable? = coroutineScope {
        val loading: Deferred<Throwable?> = async { runCatching { engine.load(source) }.exceptionOrNull() }
        pumpLooperUntil("the load of $source") { loading.isCompleted }
        loading.await()
    }

    /** "release() ... must be idempotent": two threads releasing one loaded engine free its handle exactly once. */
    @Test
    fun `two threads releasing one loaded engine free the handle exactly once`() = runTest(timeout = 120.seconds) {
        coroutineScope {
            repeat(ROUNDS) { round: Int ->
                assertNull(load(AudioSource.Remote(URL)), "round $round: the load")
                val player: MediaPlayer = created.value.last()
                val workers: List<Thread> = List(2) { index: Int -> thread(name = "adv-a1-release-$round-$index") { engine.release() } }
                workers.forEach { it.join(HANG_BOUND_MS) }
                workers.forEach { assertEquals(Thread.State.TERMINATED, it.state, "round $round: ${it.name} hung") }
                pumpLooperUntil("the engine's IO thread to free the handle") { player.shadow().releases.value >= 1 }
                letQueuedFreesRun(engine)
                assertEquals(1, player.shadow().releases.value, "round $round: released exactly once")
                assertNull(engine.livePlayer, "round $round")
            }
            assertEquals(ROUNDS, created.value.size, "control: one player per round")
        }
    }

    /** "load reports failure by throwing ... leave nothing playable": a missing asset fails with an IOException. */
    @Test
    fun `a missing asset fails the load with an IO error and leaves the engine reusable`() = runTest(timeout = 120.seconds) {
        coroutineScope {
            val before: Int = created.value.size
            val failure: Throwable? = load(AudioSource.Asset("sounds/does-not-exist.mp3"))
            assertTrue(failure is IOException, "failure was $failure")
            pumpLooperUntil("the created player to be released") {
                created.value.drop(before).all { it.shadow().releases.value >= 1 }
            }
            created.value.drop(before).forEach { assertEquals(1, it.shadow().releases.value) }
            assertNull(engine.livePlayer)

            assertNull(load(AudioSource.Remote(URL)), "control: a normal load works afterwards")
            assertNotNull(engine.livePlayer)
        }
    }

    /**
     * D-4 / PLAN 6.2: "a cancellation or release() between setDataSource returning and the publish leaves no reachable
     * MediaPlayer", and the load waiting for it ends. Here the release lands one step later: after the publish, before
     * the load coroutine (queued on the test thread, which does not yield) has begun its prepare. The load must end with
     * a failure within the bound, the handle freed exactly once, nothing reachable.
     */
    @Test
    fun `a release landing between the publish and the prepare ends the load and frees the handle once`() =
        runTest(timeout = 120.seconds) {
            coroutineScope {
                repeat(ROUNDS) { round: Int ->
                    val before: Int = created.value.size
                    val loading: Deferred<Throwable?> = async(start = CoroutineStart.UNDISPATCHED) {
                        runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull()
                    }
                    // The load coroutine has suspended in the open and cannot continue until this block yields: it only observes the IO thread's publish.
                    // timing-hygiene-ignore: TH2 bound hang deadline of a spin for a publish by a real IO thread, never asserted as a time
                    val deadline = kotlin.time.TimeSource.Monotonic.markNow() + 20.seconds
                    while (engine.livePlayer == null) {
                        check(!deadline.hasPassedNow()) { "round $round: the open never published" }
                        Thread.onSpinWait()
                    }
                    engine.release()
                    pumpLooperUntil("the load to end (round $round)", bound = 15.seconds) { loading.isCompleted }
                    assertNotNull(loading.await(), "round $round: a load whose handle was released must not succeed")
                    pumpLooperUntil("the handle to be freed (round $round)") { created.value.drop(before).all { it.shadow().releases.value >= 1 } }
                    created.value.drop(before).forEach { assertEquals(1, it.shadow().releases.value, "round $round: released once") }
                    assertEquals(1, created.value.size - before, "round $round: one player per load")
                    assertNull(engine.livePlayer, "round $round")
                }
            }
        }

    private companion object {
        const val URL: String = "https://example.test/adv-a1-race.mp3"
        const val ROUNDS: Int = 50
        const val HANG_BOUND_MS: Long = 10_000L
    }
}
