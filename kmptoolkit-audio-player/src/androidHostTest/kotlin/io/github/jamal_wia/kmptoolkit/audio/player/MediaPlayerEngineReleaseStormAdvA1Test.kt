package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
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
 * Competition unit A, round 1 (character catalogue): `release()` (not a coroutine cancellation) landing in every phase
 * of a load, and loads that were cancelled before they began or whose own opener re-enters the engine.
 * Contract: D-4 ("release during prepareAsync resumes the waiting load with CancellationException"), PLAN 6.2 ("a
 * cancellation or release() between setDataSource returning and the publish leaves no reachable MediaPlayer; the
 * orphaned MediaPlayer is released exactly once after the open returns"), PlaybackEngine ("load honors cancellation
 * and returns promptly after it", "Cancelled, it leaves nothing loaded").
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA1ShadowMediaPlayer::class])
class MediaPlayerEngineReleaseStormAdvA1Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: MutableStateFlow<List<MediaPlayer>> = MutableStateFlow(emptyList())
    private val gates: MutableStateFlow<List<OpenGate>> = MutableStateFlow(emptyList())
    private val opener: ScriptedOpener = ScriptedOpener(ContextSourceOpener(context))
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context, opener)

    @Before
    fun setUp() {
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer ->
            created.update { it + player }
        }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(NEVER_URL), ShadowMediaPlayer.MediaInfo(10_000, -1))
    }

    @After
    fun tearDown() {
        gates.value.forEach { it.open() }
        engine.release()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA1ShadowMediaPlayer = Shadow.extract(this)

    private fun gate(): OpenGate = OpenGate().also { g: OpenGate -> gates.update { it + g } }

    private suspend fun settleReleases(from: Int, what: String) {
        pumpLooperUntil("every created player to be released ($what)") {
            created.value.drop(from).all { it.shadow().releases.value >= 1 }
        }
    }

    /**
     * Seeded (seed [SEED]) storm: the load is never cancelled, `engine.release()` ends it in phase 0 (open parked before
     * `setDataSource`), 1 (parked after it), 2 (parked in `prepareAsync`), 4 (the platform reports an error while
     * preparing). Phases 0, 1, 2 and 4 must end the load with a throwable (a load must not report success for a
     * released source); every created player is released exactly once; nothing is reachable.
     */
    @Test
    fun `release in every phase of a load ends the load with a failure and frees every player once`() =
        runTest(timeout = 300.seconds) {
            coroutineScope {
                val random = Random(SEED)
                repeat(ITERATIONS) { iteration: Int ->
                    val phase: Int = listOf(0, 1, 2, 4)[random.nextInt(4)]
                    val message = "seed=$SEED iteration=$iteration phase=$phase"
                    val before: Int = created.value.size
                    val parked: OpenGate = gate()
                    val loading: Deferred<Throwable?>
                    when (phase) {
                        0, 1 -> {
                            if (phase == 0) opener.parkNextBefore(parked) else opener.parkNextAfter(parked)
                            loading = async { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
                            pumpLooperUntil("the open to park ($message)") { parked.entered.count == 0L }
                            engine.release()
                            parked.open()
                        }
                        2 -> {
                            loading = async { runCatching { engine.load(AudioSource.Remote(NEVER_URL)) }.exceptionOrNull() }
                            pumpLooperUntil("preparing ($message)") {
                                created.value.size > before && created.value.last().shadow().state == ShadowMediaPlayer.State.PREPARING
                            }
                            engine.release()
                        }
                        else -> {
                            loading = async { runCatching { engine.load(AudioSource.Remote(NEVER_URL)) }.exceptionOrNull() }
                            pumpLooperUntil("preparing ($message)") {
                                created.value.size > before && created.value.last().shadow().state == ShadowMediaPlayer.State.PREPARING
                            }
                            val player: MediaPlayer = created.value.last()
                            assertNotNull(player.shadow().error.value).onError(player, MediaPlayer.MEDIA_ERROR_UNKNOWN, 3)
                        }
                    }
                    pumpLooperUntil("the load to end ($message)") { loading.isCompleted }
                    assertNotNull(loading.await(), "$message: a load that was released or failed must not succeed")
                    engine.release()
                    settleReleases(before, message)
                    val mine: List<MediaPlayer> = created.value.drop(before)
                    assertEquals(1, mine.size, "$message: one player per load")
                    mine.forEach { assertEquals(1, it.shadow().releases.value, "$message: released exactly once") }
                    assertNull(engine.livePlayer, message)
                }
            }
        }

    /**
     * PlaybackEngine: "load honors cancellation". A load whose coroutine is cancelled before it starts to run throws
     * `CancellationException`, leaves nothing loaded, and any `MediaPlayer` it may have created is released exactly once.
     */
    @Test
    fun `a load cancelled before it ever ran leaves nothing loaded and frees whatever it created`() =
        runTest(timeout = 120.seconds) {
            coroutineScope {
                val before: Int = created.value.size
                val loading: Deferred<Unit> = async(start = CoroutineStart.LAZY) { engine.load(AudioSource.Remote(URL)) }
                loading.cancel()
                val outcome: Throwable? = runCatching { loading.await() }.exceptionOrNull()
                assertTrue(outcome is CancellationException, "outcome $outcome")
                engine.release()
                settleReleases(before, "pre-cancelled load")
                created.value.drop(before).forEach { assertEquals(1, it.shadow().releases.value, "released exactly once") }
                assertNull(engine.livePlayer)

                val next: MediaPlayer = run {
                    val l: Deferred<Throwable?> = async { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
                    pumpLooperUntil("the next load") { l.isCompleted }
                    assertNull(l.await())
                    created.value.last()
                }
                assertEquals(next, engine.livePlayer, "control: the engine loads normally afterwards")
            }
        }

    /**
     * PLAN 6.2 clauses: a `release()` made by the platform call's own thread, inside the open, behaves like a release
     * from anywhere: the load ends with a throwable, the handle is released exactly once, nothing is reachable.
     */
    @Test
    fun `an opener that releases the engine from inside the open ends the load and frees the handle once`() =
        runTest(timeout = 120.seconds) {
            coroutineScope {
                lateinit var reentrant: MediaPlayerEngine
                val real = ContextSourceOpener(context)
                reentrant = MediaPlayerEngine(context, opener = { player: MediaPlayer, source: AudioSource ->
                    reentrant.release()
                    real.open(player, source)
                })
                val before: Int = created.value.size
                val loading: Deferred<Throwable?> = async { runCatching { reentrant.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
                pumpLooperUntil("the load") { loading.isCompleted }
                assertNotNull(loading.await(), "a released load must not succeed")
                settleReleases(before, "reentrant opener")
                val mine: List<MediaPlayer> = created.value.drop(before)
                assertEquals(1, mine.size)
                assertEquals(1, mine.single().shadow().releases.value)
                assertNull(reentrant.livePlayer)
                reentrant.release()
            }
        }

    private companion object {
        const val URL: String = "https://example.test/adv-a1-storm.mp3"
        const val NEVER_URL: String = "https://example.test/adv-a1-storm-never.mp3"
        const val SEED: Int = 1127
        const val ITERATIONS: Int = 40
    }
}
