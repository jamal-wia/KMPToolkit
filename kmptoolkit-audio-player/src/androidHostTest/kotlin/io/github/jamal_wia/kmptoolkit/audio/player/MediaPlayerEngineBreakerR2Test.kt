package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Breaker round 2 of group grp-c (ticket 7.0.0, Android audio engine): attacks on the round-3/4 fixes of
 * [MediaPlayerEngine] - the `preparing` continuation that `release()` resumes (C-2, D-4) and the `callbackLock`
 * fence (C-1). Contract: PLAN 3.2.2 (`load()` reports failure by throwing; `release()` idempotent and safe at any point),
 * 5.4, 6.2.
 *
 * Every load here runs on its own single-thread dispatcher with a [CoroutineExceptionHandler], and the test drains
 * that dispatcher before asserting, so a second resumption of the load's frame (which kotlinx reports only as an
 * internal error on the dispatcher thread) is seen, and the caller's code after `load()` is counted.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [BreakerR1ShadowMediaPlayer::class])
class MediaPlayerEngineBreakerR2Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: MutableList<MediaPlayer> = Collections.synchronizedList(mutableListOf())
    private val gates: MutableList<OpenGate> = Collections.synchronizedList(mutableListOf())
    private val latches: MutableList<CountDownLatch> = Collections.synchronizedList(mutableListOf())
    private val pool: ExecutorService = Executors.newSingleThreadExecutor()
    private val dispatcher: CoroutineDispatcher = pool.asCoroutineDispatcher()
    private val internalErrors: MutableList<Throwable> = Collections.synchronizedList(mutableListOf())
    private val handler: CoroutineExceptionHandler = CoroutineExceptionHandler { _, failure: Throwable -> internalErrors += failure }

    @Before
    fun setUp() {
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created += player }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        ShadowMediaPlayer.setCreateListener(null)
        gates.forEach { it.open() }
        latches.forEach { it.countDown() }
        pool.shutdown()
    }

    private fun MediaPlayer.shadow(): BreakerR1ShadowMediaPlayer = Shadow.extract(this)

    private fun MediaPlayer.releaseCount(): Int = shadow().releases.get()

    /** Waits until every task queued on [pool] so far has run (FIFO single thread): a queued second resume included. */
    private suspend fun drainPool() {
        repeat(2) {
            val drained = CountDownLatch(1)
            pool.execute { drained.countDown() }
            pumpLooperUntil("the load's dispatcher to drain") { drained.count == 0L }
        }
    }

    /**
     * A source whose `prepareAsync` throws, as it does on a device for a `MediaPlayer` in the Error or End state: the
     * open succeeds, then the shadow is put in Error with EMULATE (a call in a wrong state throws
     * `IllegalStateException`, like the platform).
     */
    private val openerIntoErrorState: SourceOpener = SourceOpener { player: MediaPlayer, source: AudioSource ->
        ContextSourceOpener(context).open(player, source)
        val shadow: BreakerR1ShadowMediaPlayer = Shadow.extract(player)
        shadow.invalidStateBehavior = ShadowMediaPlayer.InvalidStateBehavior.EMULATE
        shadow.state = ShadowMediaPlayer.State.ERROR
    }

    /**
     * Defect class: double resume / corrupt coroutine state. `load()` stores its prepare continuation in `preparing`
     * inside the `suspendCancellableCoroutine` block, then calls `prepareAsync()`. When `prepareAsync()` throws, the
     * block throws, `suspendCancellableCoroutine` rethrows synchronously and leaves the continuation active and still
     * stored. The catch path's `release()` then finds it in `preparing` and resumes it with a `CancellationException`:
     * the load's frame, which has already thrown, is resumed a second time. The caller's code after `load()` runs twice
     * and kotlinx reports "already complete" as an internal error. Turns green when a throw from the block clears
     * `preparing` (or resumes the continuation itself) before it leaves the block.
     */
    @Test
    fun `a prepareAsync that throws fails the load once and never resumes it a second time`() =
        runTest(timeout = 120.seconds) {
            val engine = MediaPlayerEngine(context, openerIntoErrorState)
            val afterLoad = AtomicInteger()
            val loading: Deferred<Throwable?> = async(dispatcher + handler) {
                val failure: Throwable? = runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull()
                afterLoad.incrementAndGet()
                failure
            }
            pumpLooperUntil("the load to end") { loading.isCompleted }
            drainPool()

            assertIs<IllegalStateException>(loading.await(), "control: prepareAsync threw and the load failed with it")
            assertEquals(1, afterLoad.get(), "the caller's code after load() ran more than once")
            assertTrue(internalErrors.isEmpty(), "the load's coroutine was resumed twice: $internalErrors")
            pumpLooperUntil("the engine's IO thread to free the handle") { created.single().releaseCount() >= 1 }
            letQueuedFreesRun(engine)
            assertEquals(1, created.single().releaseCount())
            assertNull(engine.livePlayer)
        }

    /**
     * Defect class: double resume (the same root as above, reached by a race the plan names). `release()` lands after the
     * publish but before the load stores its prepare continuation (the load's dispatcher is held busy), so it finds
     * nothing to wake and frees the handle. The load then resumes with the freed handle, stores its continuation and
     * calls `prepareAsync()`, which throws on a released `MediaPlayer` (EMULATE, as on a device). The load must fail once.
     * Round 1's test of this window checked the outcome only, not the dispatcher thread, so it stayed green.
     */
    @Test
    fun `release between the publish and the prepare wait fails the load once without a second resume`() =
        runTest(timeout = 120.seconds) {
            val opener = ScriptedOpener(ContextSourceOpener(context))
            val engine = MediaPlayerEngine(context, opener)
            val gate = OpenGate().also { gates += it }
            opener.parkNextAfter(gate)
            val afterLoad = AtomicInteger()
            val loading: Deferred<Throwable?> = async(dispatcher + handler) {
                val failure: Throwable? = runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull()
                afterLoad.incrementAndGet()
                failure
            }
            pumpLooperUntil("the open to reach its gate") { gate.entered.count == 0L }
            created.single().shadow().invalidStateBehavior = ShadowMediaPlayer.InvalidStateBehavior.EMULATE
            val busy = CountDownLatch(1)
            val unblock = CountDownLatch(1).also { latches += it }
            pool.execute {
                busy.countDown()
                unblock.await(30, TimeUnit.SECONDS)
            }
            pumpLooperUntil("the load's dispatcher to be held") { busy.count == 0L }
            gate.open()
            pumpLooperUntil("the open task to publish") { engine.livePlayer != null }
            val published: MediaPlayer = assertNotNull(engine.livePlayer)

            engine.release()
            unblock.countDown()
            pumpLooperUntil("the load to end") { loading.isCompleted }
            drainPool()

            assertNotNull(loading.await(), "a load whose handle was released must not succeed")
            assertEquals(1, afterLoad.get(), "the caller's code after load() ran more than once")
            assertTrue(internalErrors.isEmpty(), "the load's coroutine was resumed twice: $internalErrors")
            pumpLooperUntil("the engine's IO thread to free the handle") { published.releaseCount() >= 1 }
            letQueuedFreesRun(engine)
            assertEquals(1, published.releaseCount())
            assertNull(engine.livePlayer)
        }

    /**
     * Defect class: exactly-one resume under the C-2 lock. A load is parked in `prepareAsync`; the platform's prepared
     * callback (on its own thread) and `release()` (on another) race, many rounds with a fixed seed choosing who starts
     * first. Whatever wins, the load ends exactly once (success or a failure), nothing is resumed twice, the handle is
     * freed exactly once and nothing stays loaded after the release.
     */
    @Test
    fun `prepared racing release resumes the load exactly once`() = runTest(timeout = 120.seconds) {
        val seed = 0x7C2L
        val random = kotlin.random.Random(seed)
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(NEVER_PREPARED_URL), ShadowMediaPlayer.MediaInfo(10_000, -1))
        repeat(ROUNDS) { round: Int ->
            internalErrors.clear()
            created.clear()
            val engine = MediaPlayerEngine(context)
            val afterLoad = AtomicInteger()
            val loading: Deferred<Throwable?> = async(dispatcher + handler) {
                val failure: Throwable? = runCatching { engine.load(AudioSource.Remote(NEVER_PREPARED_URL)) }.exceptionOrNull()
                afterLoad.incrementAndGet()
                failure
            }
            pumpLooperUntil("seed=$seed round=$round: the load to park in prepareAsync") {
                engine.livePlayer?.shadow()?.state == ShadowMediaPlayer.State.PREPARING &&
                    engine.livePlayer?.shadow()?.lastPrepared != null
            }
            val player: MediaPlayer = assertNotNull(engine.livePlayer)
            val prepared: MediaPlayer.OnPreparedListener = assertNotNull(player.shadow().lastPrepared)
            val start = CountDownLatch(1)
            val preparedFirst: Boolean = random.nextBoolean()
            val a: Thread = thread(name = "breaker-r2-prepared") {
                start.await(30, TimeUnit.SECONDS)
                prepared.onPrepared(player)
            }
            val b: Thread = thread(name = "breaker-r2-release") {
                start.await(30, TimeUnit.SECONDS)
                engine.release()
            }
            if (preparedFirst) a.priority = Thread.MAX_PRIORITY else b.priority = Thread.MAX_PRIORITY
            start.countDown()
            pumpLooperUntil("seed=$seed round=$round: both racers to finish") {
                a.state == Thread.State.TERMINATED && b.state == Thread.State.TERMINATED
            }
            pumpLooperUntil("seed=$seed round=$round: the load to end") { loading.isCompleted }
            drainPool()
            // If prepared won and the load finished after the release, the load published nothing new: release again.
            engine.release()

            assertEquals(1, afterLoad.get(), "seed=$seed round=$round: the caller's code after load() ran twice")
            assertTrue(internalErrors.isEmpty(), "seed=$seed round=$round: resumed twice: $internalErrors")
            pumpLooperUntil("the engine's IO thread to free the handle") { player.releaseCount() >= 1 }
            letQueuedFreesRun(engine)
            assertEquals(1, player.releaseCount(), "seed=$seed round=$round: the handle must be freed exactly once")
            assertNull(engine.livePlayer, "seed=$seed round=$round")
        }
    }

    private companion object {
        const val URL: String = "https://example.test/breaker-c2-a.mp3"
        const val NEVER_PREPARED_URL: String = "https://example.test/breaker-c2-never.mp3"
        const val ROUNDS: Int = 40
    }
}
