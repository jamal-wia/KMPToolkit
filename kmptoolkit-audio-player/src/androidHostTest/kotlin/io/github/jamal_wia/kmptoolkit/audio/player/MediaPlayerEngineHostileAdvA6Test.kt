package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Round 6 (lifecycle chaos with a hostile platform): first-phase setter refusals, a callback flood against `release()`,
 * equal listeners swapped under fire, and listeners of a finished wait fired late.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA6ShadowMediaPlayer::class])
class MediaPlayerEngineHostileAdvA6Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)
    private val threads: CopyOnWriteArrayList<Thread> = CopyOnWriteArrayList()
    private val stop: AtomicBoolean = AtomicBoolean(false)

    @Before
    fun setUp() {
        AdvA6ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        stop.set(true)
        threads.forEach { it.join(10_000L) }
        AdvA6ShadowMediaPlayer.reset()
        engine.release()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA6ShadowMediaPlayer = Shadow.extract(this)

    private suspend fun loadOnce(): Throwable? = coroutineScope {
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load") { loading.isCompleted }
        loading.await()
    }

    /** Spins until [condition] holds; fails after 10 s (a hang bound, never asserted as a time). */
    private fun spinUntil(what: String, condition: () -> Boolean) {
        // timing-hygiene-ignore: TH2 bound hang deadline of a spin on real threads, never asserted as a time
        val deadline = TimeSource.Monotonic.markNow() + 10.seconds
        while (!condition()) {
            check(!deadline.hasPassedNow()) { what }
            Thread.onSpinWait()
        }
    }

    private class Counting : PlaybackEngineListener {
        val events: AtomicInteger = AtomicInteger()
        override fun onCompleted() { events.incrementAndGet() }
        override fun onFailed(cause: Throwable) { events.incrementAndGet() }
        override fun onBufferingChanged(isBuffering: Boolean) { events.incrementAndGet() }
    }

    /** Equal to every other instance of itself, so a cell that compared listeners by `equals` would drop the swap. */
    private class EqualCounting : PlaybackEngineListener {
        val events: AtomicInteger = AtomicInteger()
        override fun onCompleted() { events.incrementAndGet() }
        override fun onFailed(cause: Throwable) { events.incrementAndGet() }
        override fun onBufferingChanged(isBuffering: Boolean) { events.incrementAndGet() }
        override fun equals(other: Any?): Boolean = other is EqualCounting
        override fun hashCode(): Int = throw IllegalStateException("hashCode must never be called by the engine")
        override fun toString(): String = throw IllegalStateException("toString must never be called by the engine")
    }

    /**
     * PlaybackEngine: "[load] reports failure by throwing, and must leave nothing playable behind when it does." The
     * setters of the WAIT phase (first prepared listener, first error listener, info listener) refuse in turn: each
     * case fails the load with that very exception, frees its handle once and leaves the engine reusable. Control:
     * a load without refusal publishes.
     */
    @Test
    fun `a platform that refuses a setter of the wait phase fails the load and frees the handle once`() = runBlocking {
        val cases: List<Pair<String, java.util.concurrent.atomic.AtomicReference<RuntimeException?>>> = listOf(
            "first prepared listener" to AdvA6ShadowMediaPlayer.firstPreparedFailure,
            "first error listener" to AdvA6ShadowMediaPlayer.firstErrorFailure,
            "info listener" to AdvA6ShadowMediaPlayer.firstInfoFailure,
        )
        for ((name: String, switch) in cases) {
            AdvA6ShadowMediaPlayer.reset()
            created.clear()
            val refusal = IllegalArgumentException("$name refused")
            switch.set(refusal)
            val failure: Throwable? = loadOnce()
            assertEquals(refusal, failure, "$name: the load must fail with the platform's refusal")
            assertEquals(1, created.size, "$name: control: exactly one handle was created")
            pumpLooperUntil("the engine's IO thread to free the handle") { created.single().shadow().releases.get() >= 1 }
            letQueuedFreesRun(engine)
            assertEquals(1, created.single().shadow().releases.get(), "$name: the handle is freed exactly once")
            assertNull(engine.livePlayer, "$name: nothing stays published")
            AdvA6ShadowMediaPlayer.reset()
            assertNull(loadOnce(), "$name: the engine is reusable")
            assertNotNull(engine.livePlayer, "$name: control: a load without refusal publishes")
            engine.release()
        }
    }

    /**
     * PlaybackEngine: "Never call the listener after [release] returns" and "[release] ... idempotent": four threads
     * fire the live handle's recorded info listener without pause; `release()` from the test thread must get the
     * callback lock in bounded time (a lock that starves its waiter would never return), and after it returned the
     * flood reaches the listener no more. Control: events did arrive before.
     */
    @Test
    fun `release gets through a continuous flood of callbacks and nothing is reported after it`() = runBlocking {
        assertNull(loadOnce())
        val handle: MediaPlayer = assertNotNull(engine.livePlayer)
        val listener = Counting()
        engine.setListener(listener)
        val info: MediaPlayer.OnInfoListener = handle.shadow().infoAll.get().last()
        repeat(4) {
            threads += thread(start = true) {
                while (!stop.get()) info.onInfo(handle, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
            }
        }
        spinUntil("control: the flood never reached the listener") { listener.events.get() >= 200 }
        val released = CountDownLatch(1)
        val releaser: Thread = thread(start = true) { engine.release(); released.countDown() }
        threads += releaser
        assertTrue(released.await(10, TimeUnit.SECONDS), "release() was starved by the callback flood")
        val atRelease: Int = listener.events.get()
        // A flood sweep that began before release() returned is over; give the deliverers many more sweeps.
        var spins = 0
        while (spins < 200_000) { spins++; Thread.onSpinWait() }
        assertEquals(atRelease, listener.events.get(), "the listener was called after release() returned ")
        pumpLooperUntil("the engine's IO thread to free the handle") { handle.shadow().releases.get() >= 1 }
        letQueuedFreesRun(engine)
        assertEquals(1, handle.shadow().releases.get(), "the handle is freed once")
        assertNull(engine.livePlayer)
    }

    /**
     * PlaybackEngine.setListener: "replacing any previous one" and the 05-platform-notes sentence "`setListener` replaces
     * the previous listener even when the new one is `equals` to it, and never calls the listener's `equals` or
     * `hashCode`". Two equal listeners are swapped 40 times (seed 6006) while three threads fire the live handle's info
     * listener: after `setListener(new)` returned, the old one gets at most the one call already inside the lock; the new
     * one gets the rest. `hashCode` and `toString` of the listeners throw.
     */
    @Test
    fun `equal listeners swapped under a callback storm hand over at once`() = runBlocking {
        assertNull(loadOnce())
        val handle: MediaPlayer = assertNotNull(engine.livePlayer)
        val info: MediaPlayer.OnInfoListener = handle.shadow().infoAll.get().last()
        val fired = AtomicInteger()
        val seed = 6006
        val random = Random(seed)
        repeat(3) {
            threads += thread(start = true) {
                while (!stop.get()) {
                    info.onInfo(handle, MediaPlayer.MEDIA_INFO_BUFFERING_END, 0)
                    fired.incrementAndGet()
                }
            }
        }
        var current: EqualCounting = EqualCounting()
        engine.setListener(current)
        repeat(40) { round: Int ->
            val next = EqualCounting()
            var spin: Int = random.nextInt(2_000)
            while (spin-- > 0) Thread.onSpinWait()
            engine.setListener(next)
            val oldAfterSwap: Int = current.events.get()
            val firedAtSwap: Int = fired.get()
            spinUntil("seed $seed round $round: the deliverers made no progress") { fired.get() >= firedAtSwap + 30 }
            assertTrue(
                current.events.get() - oldAfterSwap <= 1,
                "seed $seed round $round: the replaced listener received ${current.events.get() - oldAfterSwap} calls after setListener returned",
            )
            assertTrue(next.events.get() > 0, "seed $seed round $round: control: the new listener receives events")
            current = next
        }
    }

    /**
     * 05-platform-notes: a load's listeners of the wait phase stay in the platform's hands only until the handle is
     * freed; one fired late (a prepared of the finished wait, from three threads, before and after `release()`) changes
     * nothing: the handle stays live until released, nothing is reported, and after `release()` nothing is reachable.
     * Control: the steady completion listener of the same handle does report.
     */
    @Test
    fun `a prepared callback of a finished wait fired late is inert`() = runBlocking {
        assertNull(loadOnce())
        val handle: MediaPlayer = assertNotNull(engine.livePlayer)
        val listener = Counting()
        engine.setListener(listener)
        val prepared: List<MediaPlayer.OnPreparedListener> = handle.shadow().preparedAll.get()
        assertTrue(prepared.isNotEmpty(), "control: the wait phase installed a prepared listener")
        val go = CountDownLatch(1)
        val pool: List<Thread> = List(3) {
            thread(start = true) {
                go.await()
                repeat(500) { prepared.forEach { p: MediaPlayer.OnPreparedListener -> p.onPrepared(handle) } }
            }
        }
        threads += pool
        go.countDown()
        pool.forEach { it.join(20_000L) }
        assertEquals(0, listener.events.get(), "a stale prepared callback reached the listener")
        assertTrue(engine.livePlayer === handle, "a stale prepared callback replaced the handle")
        assertEquals(0, handle.shadow().releases.get())
        handle.shadow().completionAll.get().last().onCompletion(handle)
        assertEquals(1, listener.events.get(), "control: the steady completion listener reports")
        engine.release()
        pool.forEach { it.join(1L) }
        prepared.forEach { it.onPrepared(handle) }
        handle.shadow().completionAll.get().last().onCompletion(handle)
        assertEquals(1, listener.events.get(), "nothing is reported after release()")
        pumpLooperUntil("the engine's IO thread to free the handle") { handle.shadow().releases.get() >= 1 }
        letQueuedFreesRun(engine)
        assertEquals(1, handle.shadow().releases.get())
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a6-hostile.mp3"
    }
}
