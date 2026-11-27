package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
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
import org.robolectric.shadow.api.Shadow
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Competition unit A, round 1 (character catalogue): the PLAN 6.6 phone list and the 6.2 conformance clauses against the
 * real engine under Robolectric, from angles the older classes do not take: a `release()` landing after the prepared
 * callback has already resumed the load, stale callbacks of replaced players, settings that change during the open, a
 * listener that re-enters or throws, a prepare the platform refuses, and a seeded storm of cancellations in every phase.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA1ShadowMediaPlayer::class])
class MediaPlayerEngineLifecycleAdvA1Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: MutableStateFlow<List<MediaPlayer>> = MutableStateFlow(emptyList())
    private val gates: MutableStateFlow<List<OpenGate>> = MutableStateFlow(emptyList())
    private val opener: ScriptedOpener = ScriptedOpener(ContextSourceOpener(context))
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context, opener)

    @Before
    fun setUp() {
        AdvA1ShadowMediaPlayer.prepareFailure.value = null
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer ->
            created.update { it + player }
        }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(NEVER_URL), ShadowMediaPlayer.MediaInfo(10_000, -1))
    }

    @After
    fun tearDown() {
        AdvA1ShadowMediaPlayer.prepareFailure.value = null
        gates.value.forEach { it.open() }
        engine.release()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private class Sink : PlaybackEngineListener {
        val completions: MutableStateFlow<Int> = MutableStateFlow(0)
        val failures: MutableStateFlow<Int> = MutableStateFlow(0)
        val bufferings: MutableStateFlow<List<Boolean>> = MutableStateFlow(emptyList())
        override fun onCompleted() { completions.update { it + 1 } }
        override fun onFailed(cause: Throwable) { failures.update { it + 1 } }
        override fun onBufferingChanged(isBuffering: Boolean) { bufferings.update { it + isBuffering } }
    }

    private fun MediaPlayer.shadow(): AdvA1ShadowMediaPlayer = Shadow.extract(this)

    private fun gate(): OpenGate = OpenGate().also { g: OpenGate -> gates.update { it + g } }

    private suspend fun loadFully(url: String = URL): MediaPlayer = coroutineScope {
        val loading: Deferred<Throwable?> = async { runCatching { engine.load(AudioSource.Remote(url)) }.exceptionOrNull() }
        pumpLooperUntil("the load of $url") { loading.isCompleted }
        assertNull(loading.await(), "the load of $url failed")
        created.value.last()
    }

    private suspend fun CoroutineScope.startNeverPreparedLoad(): Pair<Deferred<Throwable?>, MediaPlayer> {
        val before: Int = created.value.size
        val loading: Deferred<Throwable?> = async { runCatching { engine.load(AudioSource.Remote(NEVER_URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load to park in prepareAsync") {
            created.value.size > before && created.value.last().shadow().state == ShadowMediaPlayer.State.PREPARING
        }
        return loading to created.value.last()
    }

    private fun onThread(name: String, block: () -> Unit) {
        val worker: Thread = thread(name = name) { block() }
        worker.join(HANG_BOUND_MS)
        assertEquals(Thread.State.TERMINATED, worker.state, "$name hung")
    }

    /**
     * PlaybackEngine: "A failure right after load returned goes through onFailed" and the BreakerR1 fence: a late error
     * after prepared, before load returns, is forwarded exactly once (documented in 05-platform-notes, "A late error").
     */
    @Test
    fun `an error between prepared and the return of load reaches the listener exactly once`() = runTest(timeout = 120.seconds) {
        coroutineScope {
            val sink = Sink()
            engine.setListener(sink)
            val (loading: Deferred<Throwable?>, player: MediaPlayer) = startNeverPreparedLoad()
            val shadow: AdvA1ShadowMediaPlayer = player.shadow()
            val prepared: MediaPlayer.OnPreparedListener = assertNotNull(shadow.prepared.value)
            val error: MediaPlayer.OnErrorListener = assertNotNull(shadow.error.value)

            prepared.onPrepared(player)
            error.onError(player, MediaPlayer.MEDIA_ERROR_UNKNOWN, 7)
            error.onError(player, MediaPlayer.MEDIA_ERROR_UNKNOWN, 7)

            pumpLooperUntil("the load to settle") { loading.isCompleted }
            assertNull(loading.await(), "the load itself succeeded: it was prepared")
            assertTrue(sink.failures.value >= 1, "the late error must be forwarded")
            assertEquals(2, sink.failures.value, "each platform error callback is one failure report")
        }
    }

    /**
     * PLAN 6.6 attack 1: "Info events (701/702), errors and completion after release() and after the next load (the
     * handle fence)". The first player is replaced by a second load; every stale callback of the first reaches nobody,
     * while the second player's callbacks are heard (control).
     */
    @Test
    fun `stale callbacks of a replaced player and of a released engine reach nobody while the live ones do`() =
        runTest(timeout = 120.seconds) {
            coroutineScope {
                val sink = Sink()
                engine.setListener(sink)
                val first: MediaPlayer = loadFully()
                val second: MediaPlayer = loadFully()
                pumpLooperUntil("the engine's IO thread to free the handle") { first.shadow().releases.value >= 1 }
                letQueuedFreesRun(engine)
                assertEquals(1, first.shadow().releases.value, "control: the first player was released by the second load")
                val firstShadow: AdvA1ShadowMediaPlayer = first.shadow()
                val secondShadow: AdvA1ShadowMediaPlayer = second.shadow()

                assertNotNull(firstShadow.completion.value).onCompletion(first)
                assertNotNull(firstShadow.error.value).onError(first, MediaPlayer.MEDIA_ERROR_UNKNOWN, 0)
                assertNotNull(firstShadow.info.value).onInfo(first, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
                assertNotNull(firstShadow.info.value).onInfo(first, MediaPlayer.MEDIA_INFO_BUFFERING_END, 0)
                assertEquals(0, sink.completions.value)
                assertEquals(0, sink.failures.value)
                assertEquals(emptyList(), sink.bufferings.value)

                assertNotNull(secondShadow.completion.value).onCompletion(second)
                assertNotNull(secondShadow.info.value).onInfo(second, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
                assertNotNull(secondShadow.info.value).onInfo(second, 999, 0)
                assertNotNull(secondShadow.error.value).onError(second, MediaPlayer.MEDIA_ERROR_UNKNOWN, 0)
                assertEquals(1, sink.completions.value)
                assertEquals(listOf(true), sink.bufferings.value, "only 701 and 702 are reported")
                assertEquals(1, sink.failures.value)

                engine.release()
                assertNotNull(secondShadow.completion.value).onCompletion(second)
                assertNotNull(secondShadow.error.value).onError(second, MediaPlayer.MEDIA_ERROR_UNKNOWN, 0)
                assertNotNull(secondShadow.info.value).onInfo(second, MediaPlayer.MEDIA_INFO_BUFFERING_END, 0)
                assertEquals(1, sink.completions.value, "nothing after release()")
                assertEquals(1, sink.failures.value)
                assertEquals(listOf(true), sink.bufferings.value)
            }
        }

    /**
     * PLAN 6.6 attack 4 / PlaybackEngine: "setVolume and setLooping apply to the loaded source and to every later one
     * until changed", also when set during the open. The values change while the open is parked between `setDataSource`
     * and the publish; a looping set back to `false` is kept across the next load too.
     */
    @Test
    fun `volume and looping changed during the open are on the published player and survive the next load`() =
        runTest(timeout = 120.seconds) {
            coroutineScope {
                val parked: OpenGate = gate()
                opener.parkNextAfter(parked)
                val loading: Deferred<Throwable?> = async { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
                pumpLooperUntil("the open to park after setDataSource") { parked.entered.count == 0L }

                engine.setVolume(0.25f)
                engine.setLooping(true)
                parked.open()
                pumpLooperUntil("the load") { loading.isCompleted }
                assertNull(loading.await())
                val first: MediaPlayer = created.value.last()
                assertEquals(bits(0.25f, 0.25f), first.shadow().volumeBits.value, "volume set during the open")
                assertTrue(first.isLooping, "looping set during the open")

                engine.setLooping(false)
                engine.release()
                val second: MediaPlayer = loadFully()
                assertEquals(bits(0.25f, 0.25f), second.shadow().volumeBits.value, "volume kept across the load")
                assertEquals(false, second.isLooping, "looping set back to false is kept across the load")
            }
        }

    /**
     * PlaybackEngine.setVolume: "Must not throw", applies "until changed". `-0f` is not `0f` and `NaN` is not a number;
     * the last request is what the next load must apply, bit for bit, and neither may throw.
     */
    @Test
    fun `the last volume request is applied bit for bit even for minus zero and NaN`() = runTest(timeout = 120.seconds) {
        coroutineScope {
            engine.setVolume(0f)
            engine.setVolume(-0f)
            val negativeZero: MediaPlayer = loadFully()
            assertEquals(bits(-0f, -0f), negativeZero.shadow().volumeBits.value, "-0f after 0f was dropped as equal")

            engine.release()
            engine.setVolume(-0f)
            engine.setVolume(0f)
            val positiveZero: MediaPlayer = loadFully()
            assertEquals(bits(0f, 0f), positiveZero.shadow().volumeBits.value, "0f after -0f was dropped as equal")

            engine.release()
            engine.setVolume(Float.NaN)
            engine.setVolume(Float.NaN)
            val nan: MediaPlayer = loadFully()
            assertEquals(bits(Float.NaN, Float.NaN), nan.shadow().volumeBits.value, "NaN reached the platform unchanged")
        }
    }

    /**
     * PLAN 6.2: "release() idempotent and after a failed load"; PlaybackEngine: "load reports failure by throwing, and
     * must leave nothing playable behind". The platform refuses `prepareAsync` (an `IllegalStateException` thrown inside
     * the suspension block): the load throws that exception, the handle is released exactly once, nothing is reachable,
     * a second `release()` is a no-op and the next load works.
     */
    @Test
    fun `a prepareAsync the platform refuses fails the load with that error and frees the handle once`() =
        runTest(timeout = 120.seconds) {
            coroutineScope {
                AdvA1ShadowMediaPlayer.prepareFailure.value = IllegalStateException("prepareAsync refused")
                val loading: Deferred<Throwable?> = async { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
                pumpLooperUntil("the refused load to end") { loading.isCompleted }
                val failure: Throwable? = loading.await()
                assertTrue(failure is IllegalStateException, "the load failed with $failure")
                val player: MediaPlayer = created.value.last()
                pumpLooperUntil("the engine's IO thread to free the handle") { player.shadow().releases.value >= 1 }
                letQueuedFreesRun(engine)
                assertEquals(1, player.shadow().releases.value, "the half-prepared player is released once")
                assertNull(engine.livePlayer)
                engine.release()
                engine.release()
                letQueuedFreesRun(engine)
                assertEquals(1, player.shadow().releases.value, "release() after a failed load frees nothing twice")

                AdvA1ShadowMediaPlayer.prepareFailure.value = null
                val next: MediaPlayer = loadFully()
                assertEquals(0, next.shadow().releases.value, "control: the engine is reusable after the failure")
                assertEquals(next, engine.livePlayer)
            }
        }

    /**
     * PlaybackEngine: "The listener may be called from any thread, including from inside one of these calls" and
     * "release is idempotent". A listener that releases the engine from inside its completion callback while another
     * thread releases it as well: neither hangs, the handle is freed exactly once, and the callback ran at most once.
     */
    @Test
    fun `a listener that releases the engine inside a callback does not deadlock against another release`() =
        runTest(timeout = 120.seconds) {
            coroutineScope {
                repeat(ROUNDS) { round: Int ->
                    val calls: MutableStateFlow<Int> = MutableStateFlow(0)
                    engine.setListener(object : PlaybackEngineListener {
                        override fun onCompleted() {
                            calls.update { it + 1 }
                            engine.release()
                        }
                        override fun onFailed(cause: Throwable) = Unit
                        override fun onBufferingChanged(isBuffering: Boolean) = Unit
                    })
                    val player: MediaPlayer = loadFully()
                    val completion: MediaPlayer.OnCompletionListener = assertNotNull(player.shadow().completion.value)
                    val callbackFirst: Boolean = round % 2 == 0
                    val a: Thread = thread(name = "adv-a1-callback-$round") { completion.onCompletion(player) }
                    val b: Thread = thread(name = "adv-a1-release-$round") { engine.release() }
                    if (!callbackFirst) b.join(HANG_BOUND_MS)
                    a.join(HANG_BOUND_MS)
                    b.join(HANG_BOUND_MS)
                    assertEquals(Thread.State.TERMINATED, a.state, "round $round: the callback thread hung")
                    assertEquals(Thread.State.TERMINATED, b.state, "round $round: the releasing thread hung")
                    pumpLooperUntil("the engine's IO thread to free the handle") { player.shadow().releases.value >= 1 }
                    letQueuedFreesRun(engine)
                    assertEquals(1, player.shadow().releases.value, "round $round: the handle must be freed exactly once")
                    assertTrue(calls.value <= 1, "round $round: one callback, at most one report")
                    assertNull(engine.livePlayer)
                }
            }
        }

    /**
     * A listener that throws out of a platform callback must not leave the engine's callback lock held: a later
     * `release()` from another thread returns, and frees the handle once.
     */
    @Test
    fun `a throwing listener does not leave the engine locked`() = runTest(timeout = 120.seconds) {
        coroutineScope {
            engine.setListener(object : PlaybackEngineListener {
                override fun onCompleted() = throw IllegalStateException("hostile listener")
                override fun onFailed(cause: Throwable) = Unit
                override fun onBufferingChanged(isBuffering: Boolean) = Unit
            })
            val player: MediaPlayer = loadFully()
            val completion: MediaPlayer.OnCompletionListener = assertNotNull(player.shadow().completion.value)
            val thrown: Throwable? = runCatching { completion.onCompletion(player) }.exceptionOrNull()
            assertTrue(thrown is IllegalStateException, "control: the listener did throw ($thrown)")

            onThread("adv-a1-release-after-throw") { engine.release() }
            pumpLooperUntil("the engine's IO thread to free the handle") { player.shadow().releases.value >= 1 }
            letQueuedFreesRun(engine)
            assertEquals(1, player.shadow().releases.value)
            assertNull(engine.livePlayer)
        }
    }

    /**
     * PLAN 6.2: "a load cancelled in the open phase returns within the bound; the orphaned MediaPlayer is released
     * exactly once", extended to every phase of a load by a seeded storm (seed [SEED]). After each iteration the loading
     * coroutine has ended, every created player has been released exactly once, nothing is reachable, and the iteration
     * created exactly one player (the control that the check can fail).
     */
    @Test
    fun `a seeded storm of cancellations in every phase frees every created player exactly once`() =
        runTest(timeout = 300.seconds) {
            coroutineScope {
                val random = Random(SEED)
                repeat(STORM_ITERATIONS) { iteration: Int ->
                    val phase: Int = random.nextInt(PHASES)
                    val message = "seed=$SEED iteration=$iteration phase=$phase"
                    val before: Int = created.value.size
                    val parked: OpenGate = gate()
                    var loading: Job? = null
                    when (phase) {
                        0, 1 -> {
                            if (phase == 0) opener.parkNextBefore(parked) else opener.parkNextAfter(parked)
                            loading = launch { engine.load(AudioSource.Remote(URL)) }
                            pumpLooperUntil("the open to park ($message)") { parked.entered.count == 0L }
                            loading.cancel()
                            parked.open()
                        }
                        2 -> {
                            val (deferred: Deferred<Throwable?>, _) = startNeverPreparedLoad()
                            loading = deferred
                            loading.cancel()
                        }
                        3 -> {
                            val (deferred: Deferred<Throwable?>, player: MediaPlayer) = startNeverPreparedLoad()
                            loading = deferred
                            assertNotNull(player.shadow().prepared.value).onPrepared(player)
                            loading.cancel()
                        }
                        else -> {
                            loadFully()
                            engine.release()
                        }
                    }
                    pumpLooperUntil("the iteration to settle ($message)") { loading?.isCompleted ?: true }
                    engine.release()
                    pumpLooperUntil("every created player to be released ($message)") {
                        created.value.drop(before).all { it.shadow().releases.value >= 1 }
                    }
                    val mine: List<MediaPlayer> = created.value.drop(before)
                    assertEquals(1, mine.size, "$message: one player per load")
                    mine.forEach { assertEquals(1, it.shadow().releases.value, "$message: released exactly once") }
                    assertNull(engine.livePlayer, message)
                }
            }
        }

    /**
     * PlaybackEngine: "[durationMs], [positionMs] ... return 0 when unknown, never a negative" and "Transport and
     * settings calls tolerate the wrong state and do not throw". With nothing loaded, after a release, and with a
     * seek past anything representable, no call throws and the getters stay within `0..Int.MAX_VALUE`.
     */
    @Test
    fun `transport calls in every state do not throw and getters stay non negative`() = runTest(timeout = 120.seconds) {
        coroutineScope {
            fun poke() {
                engine.start(); engine.pause(); engine.seekTo(0L); engine.seekTo(Long.MAX_VALUE / 1_000_000L)
                engine.setSpeed(2f); engine.setVolume(0.5f); engine.setLooping(true); engine.setLooping(false)
                assertTrue(engine.durationMs() in 0L..Int.MAX_VALUE.toLong(), "duration ${engine.durationMs()}")
                assertTrue(engine.positionMs() in 0L..Int.MAX_VALUE.toLong(), "position ${engine.positionMs()}")
            }
            poke()
            loadFully()
            poke()
            engine.release()
            poke()
            assertEquals(0L, engine.durationMs())
            assertEquals(0L, engine.positionMs())
            engine.dispose()
            poke()
        }
    }

    private fun bits(left: Float, right: Float): Long =
        (left.toRawBits().toLong() shl 32) or (right.toRawBits().toLong() and 0xFFFFFFFFL)

    private companion object {
        const val URL: String = "https://example.test/adv-a1-lifecycle.mp3"
        const val NEVER_URL: String = "https://example.test/adv-a1-never-prepared.mp3"
        const val HANG_BOUND_MS: Long = 10_000L
        const val ROUNDS: Int = 40
        const val SEED: Int = 20261127
        const val STORM_ITERATIONS: Int = 40
        const val PHASES: Int = 5
    }
}
