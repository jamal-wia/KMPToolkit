package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.IOException
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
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
 * Competition unit A, round 2 (character lifecycle-chaos). Attacks on the 7.0.0 Android engine that no earlier round
 * tried: callbacks fired by hand from several threads in a seeded order, first-phase listeners fired after the engine
 * replaced them, loads resumed inline on the thread of the platform callback, a `MediaPlayer` constructor that throws,
 * and a cancellation that lands while the resume of the load is still queued.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA2ShadowMediaPlayer::class])
class MediaPlayerEngineChaosAdvA2Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: MutableStateFlow<List<MediaPlayer>> = MutableStateFlow(emptyList())
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)

    private class Recorder : PlaybackEngineListener {
        val failed: MutableStateFlow<List<Throwable>> = MutableStateFlow(emptyList())
        val completed: MutableStateFlow<Int> = MutableStateFlow(0)
        val buffering: MutableStateFlow<Int> = MutableStateFlow(0)
        override fun onCompleted() = completed.update { it + 1 }
        override fun onFailed(cause: Throwable) = failed.update { it + cause }
        override fun onBufferingChanged(isBuffering: Boolean) = buffering.update { it + 1 }
        fun total(): Int = failed.value.size + completed.value + buffering.value
    }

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

    private fun MediaPlayer.shadow(): AdvA2ShadowMediaPlayer = Shadow.extract(this)

    private suspend fun load(): Throwable? = coroutineScope {
        val loading: Deferred<Throwable?> = async { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load") { loading.isCompleted }
        loading.await()
    }

    /** Starts a load on a real thread with the platform's prepare held back; returns once `prepareAsync` was called. */
    private suspend fun startManualLoad(scope: CoroutineScope): Pair<Deferred<Throwable?>, MediaPlayer> {
        AdvA2ShadowMediaPlayer.manualPrepare.value = true
        val before: Int = created.value.size
        val loading: Deferred<Throwable?> =
            scope.async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load to reach prepareAsync") {
            created.value.size > before && created.value.last().shadow().prepareCalls.value == 1
        }
        return loading to created.value.last()
    }

    /**
     * PlaybackEngine "[load] reports failure by throwing" and PlaybackEngineListener.onFailed "An engine must not call
     * it while load is still running - a load failure is thrown from load": whatever order a prepared callback, a
     * platform error and a release arrive in, from three threads, an error is thrown from `load` OR reported, never
     * both and (without a release) never lost; every created player is released once; nothing reaches the listener
     * after the final release returned. Seeded.
     */
    @Test
    fun `prepared error and release racing from three threads never both throw and report an error and free every player once`() =
        runTest(timeout = 240.seconds) {
            coroutineScope {
                val seed = 20261128L
                val random = Random(seed)
                val recorder = Recorder()
                engine.setListener(recorder)
                val staleListeners: MutableList<() -> Unit> = mutableListOf()
                repeat(ROUNDS) { round: Int ->
                    val tag = "seed=$seed round=$round"
                    val mask: Int = 1 + random.nextInt(7)
                    val (loading: Deferred<Throwable?>, player: MediaPlayer) = startManualLoad(this)
                    val shadow: AdvA2ShadowMediaPlayer = player.shadow()
                    val firstPrepared: MediaPlayer.OnPreparedListener = shadow.preparedAll.value.first()
                    val firstError: MediaPlayer.OnErrorListener = shadow.errorAll.value.first()
                    val go: MutableStateFlow<Boolean> = MutableStateFlow(false)
                    val failedBefore: Int = recorder.failed.value.size
                    val actions: List<Pair<String, () -> Unit>> = listOf<Pair<String, () -> Unit>>(
                        "P" to { firstPrepared.onPrepared(player) },
                        "E" to { firstError.onError(player, 1, 2) },
                        "R" to { engine.release() },
                    ).filterIndexed { index: Int, _ -> mask and (1 shl index) != 0 }
                    val workers: List<Thread> = actions.map { (name: String, action: () -> Unit) ->
                        val spin: Int = random.nextInt(3_000)
                        thread(name = "adv-a2-$round-$name") {
                            while (!go.value) Thread.onSpinWait()
                            repeat(spin) { Thread.onSpinWait() }
                            action()
                        }
                    }
                    go.value = true
                    workers.forEach { it.join(HANG_BOUND_MS) }
                    workers.forEach { assertEquals(Thread.State.TERMINATED, it.state, "$tag: ${it.name} hung") }
                    pumpLooperUntil("$tag: the load to end") { loading.isCompleted }
                    val outcome: Throwable? = loading.await()
                    val reported: Int = recorder.failed.value.size - failedBefore
                    val hasError: Boolean = mask and 2 != 0
                    val hasRelease: Boolean = mask and 4 != 0
                    val hasPrepared: Boolean = mask and 1 != 0
                    if (outcome is IOException) {
                        assertEquals(0, reported, "$tag mask=$mask: the error was thrown from load AND reported to the listener")
                    }
                    if (hasError && !hasRelease) {
                        assertTrue(
                            (outcome is IOException && reported == 0) || (outcome == null && hasPrepared && reported == 1),
                            "$tag mask=$mask: the error is neither thrown nor reported exactly once: outcome=$outcome reported=$reported",
                        )
                    }
                    if (!hasError && !hasRelease) {
                        assertNull(outcome, "$tag mask=$mask: a prepared load failed with $outcome")
                        assertTrue(engine.livePlayer === player, "$tag: the loaded handle is not live")
                    }
                    if (outcome != null) assertNull(engine.livePlayer, "$tag mask=$mask: a failed load left a handle ($outcome)")
                    staleListeners += { firstPrepared.onPrepared(player) }
                    staleListeners += { firstError.onError(player, 3, 4); Unit }
                    staleListeners += { shadow.completionAll.value.lastOrNull()?.onCompletion(player) ?: Unit }
                    engine.release()
                }
                engine.release()
                val settled: Int = recorder.total()
                staleListeners.forEach { it() }
                assertEquals(settled, recorder.total(), "seed=$seed: a stale callback reached the listener after the final release")
                assertEquals(ROUNDS, created.value.size, "control: one player per round")
                created.value.forEachIndexed { index: Int, player: MediaPlayer ->
                    pumpLooperUntil("the engine's IO thread to free the handle") { player.shadow().releases.value >= 1 }
                    letQueuedFreesRun(engine)
                    assertEquals(1, player.shadow().releases.value, "seed=$seed: player $index released exactly once")
                }
            }
        }

    /**
     * "Never call the listener after release returns" and the handle fence: first-phase listeners of the previous
     * source's player (the ones the engine replaced after its load) fired while the next load still waits neither
     * resume nor fail that load, and never reach the listener.
     */
    @Test
    fun `first phase callbacks of the replaced player fired while the next load waits do not resume or fail it`() =
        runTest(timeout = 120.seconds) {
            coroutineScope {
                val recorder = Recorder()
                engine.setListener(recorder)
                assertNull(load(), "the first load")
                val first: MediaPlayer = created.value.single()
                val stalePrepared: MediaPlayer.OnPreparedListener = first.shadow().preparedAll.value.first()
                val staleError: MediaPlayer.OnErrorListener = first.shadow().errorAll.value.first()

                val (loading: Deferred<Throwable?>, second: MediaPlayer) = startManualLoad(this)
                pumpLooperUntil("the engine's IO thread to free the handle") { first.shadow().releases.value >= 1 }
                letQueuedFreesRun(engine)
                assertEquals(1, first.shadow().releases.value, "control: the first player was released by the second load")
                stalePrepared.onPrepared(first)
                staleError.onError(first, 1, 2)
                repeat(5) { pumpLooperUntil("a looper turn") { true } }
                assertFalse(loading.isCompleted, "a callback of the replaced player ended the load of the next source")
                assertEquals(0, recorder.total(), "a callback of the replaced player reached the listener")

                // control: the live player's own prepared callback does end the load
                second.shadow().preparedAll.value.first().onPrepared(second)
                pumpLooperUntil("the second load") { loading.isCompleted }
                assertNull(loading.await())
                assertTrue(engine.livePlayer === second)
                // and the first player's callbacks stay dropped after the load returned
                stalePrepared.onPrepared(first)
                staleError.onError(first, 1, 2)
                assertEquals(0, recorder.total())
            }
        }

    /**
     * PlaybackEngine "[load] after [release] must work" and "release ... safe after a failed load": a `MediaPlayer`
     * whose construction throws fails that load with the throwable, leaves nothing loaded, and the next load works.
     */
    @Test
    fun `a media player that cannot be constructed fails the load and leaves the engine reusable`() =
        runTest(timeout = 120.seconds) {
            ShadowMediaPlayer.setCreateListener { _: MediaPlayer, _: ShadowMediaPlayer -> throw IllegalStateException("no codec") }
            val failure: Throwable? = load()
            assertIs<IllegalStateException>(failure)
            assertNull(engine.livePlayer)
            engine.release()
            ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.update { it + player } }
            assertNull(load(), "the engine did not recover from a failed construction")
            assertNotNull(engine.livePlayer)
            engine.release()
            pumpLooperUntil("the engine's IO thread to free the handle") { created.value.single().shadow().releases.value >= 1 }
            letQueuedFreesRun(engine)
            assertEquals(1, created.value.single().shadow().releases.value)
        }

    /**
     * The caller's dispatcher may resume the load on the very thread of the platform callback (Unconfined, an immediate
     * main dispatcher): the whole tail of `load` and the code after it then run inside the prepared callback, under
     * the callback lock. The load must still return a live, configured source, and the lock must be free afterwards.
     */
    @Test
    fun `a load resumed inline inside the prepared callback returns a live source and frees the callback lock`() =
        runTest(timeout = 120.seconds) {
            coroutineScope {
                engine.setVolume(0.25f)
                engine.setLooping(true)
                val loading: Deferred<Throwable?> =
                    async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                        runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull()
                    }
                pumpLooperUntil("the load") { loading.isCompleted }
                assertNull(loading.await())
                val player: MediaPlayer = created.value.single()
                assertTrue(engine.livePlayer === player)
                assertEquals(0.25f, player.shadow().volumes.value.last(), "the volume was not applied before load returned")
                val releaser: Thread = thread(name = "adv-a2-inline-release") { engine.release() }
                releaser.join(HANG_BOUND_MS)
                assertEquals(Thread.State.TERMINATED, releaser.state, "the callback lock was left held by the inline resume")
                pumpLooperUntil("the engine's IO thread to free the handle") { player.shadow().releases.value >= 1 }
                letQueuedFreesRun(engine)
                assertEquals(1, player.shadow().releases.value)
            }
        }

    /**
     * The same inline resume for a failure: the error callback resumes the load with the platform error, the load's
     * failure path runs inside that callback and releases the player from inside its own error callback. Released once,
     * nothing reported, the lock free, the engine reusable.
     */
    @Test
    fun `a load failed inline inside the error callback frees the player once and reports nothing`() =
        runTest(timeout = 120.seconds) {
            coroutineScope {
                val recorder = Recorder()
                engine.setListener(recorder)
                AdvA2ShadowMediaPlayer.manualPrepare.value = true
                val loading: Deferred<Throwable?> =
                    async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                        runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull()
                    }
                pumpLooperUntil("prepareAsync") { created.value.isNotEmpty() && created.value.last().shadow().prepareCalls.value == 1 }
                val player: MediaPlayer = created.value.single()
                player.shadow().errorAll.value.first().onError(player, 1, 2)
                assertTrue(loading.isCompleted, "the inline failure did not end the load")
                assertIs<IOException>(loading.await())
                pumpLooperUntil("the engine's IO thread to free the handle") { player.shadow().releases.value >= 1 }
                letQueuedFreesRun(engine)
                assertEquals(1, player.shadow().releases.value)
                assertEquals(0, recorder.total())
                assertNull(engine.livePlayer)
                val releaser: Thread = thread(name = "adv-a2-inline-error-release") { engine.release() }
                releaser.join(HANG_BOUND_MS)
                assertEquals(Thread.State.TERMINATED, releaser.state, "the callback lock was left held")
                AdvA2ShadowMediaPlayer.manualPrepare.value = false
                assertNull(load())
            }
        }

    /**
     * Cancellation is prompt: a cancel that lands after the prepared callback resumed the load but before the
     * caller's dispatcher ran the resume wins over the resume. The load ends cancelled, the handle is released once
     * and nothing stays published.
     */
    @Test
    fun `a cancel landing between the prepared resume and the queued continuation frees the handle once`() =
        runTest(timeout = 120.seconds) {
            AdvA2ShadowMediaPlayer.manualPrepare.value = true
            val loading: Job = launch(start = CoroutineStart.UNDISPATCHED) { engine.load(AudioSource.Remote(URL)) }
            pumpLooperUntil("prepareAsync") { created.value.isNotEmpty() && created.value.last().shadow().prepareCalls.value == 1 }
            val player: MediaPlayer = created.value.single()
            player.shadow().preparedAll.value.first().onPrepared(player)
            loading.cancel()
            pumpLooperUntil("the load to end") { loading.isCompleted }
            assertTrue(loading.isCancelled)
            assertEquals(1, player.shadow().releases.value)
            assertNull(engine.livePlayer)
        }

    /**
     * "setVolume and setLooping apply to the loaded source ... until changed" under a hammering writer: the load
     * terminates and the value the writer wrote last is the one the platform last received. Seeded.
     */
    @Test
    fun `volume hammered from another thread during the load ends with the last request on the platform`() =
        runTest(timeout = 240.seconds) {
            coroutineScope {
                val seed = 424242L
                repeat(10) { round: Int ->
                    val random = Random(seed + round)
                    val values: List<Float> = List(400) { random.nextInt(0, 101) / 100f }
                    val stop: MutableStateFlow<Boolean> = MutableStateFlow(false)
                    val writer: Thread = thread(name = "adv-a2-volume-$round") {
                        values.forEach { engine.setVolume(it) }
                        stop.value = true
                    }
                    assertNull(load(), "seed=$seed round=$round: the load")
                    writer.join(HANG_BOUND_MS)
                    assertTrue(stop.value, "seed=$seed round=$round: the writer hung")
                    val player: MediaPlayer = created.value.last()
                    assertEquals(
                        values.last(),
                        player.shadow().volumes.value.last(),
                        "seed=$seed round=$round: the last request is not the last applied",
                    )
                    engine.release()
                }
            }
        }

    private companion object {
        const val URL: String = "https://example.test/adv-a2-chaos.mp3"
        const val ROUNDS: Int = 60
        const val HANG_BOUND_MS: Long = 20_000L
    }
}
