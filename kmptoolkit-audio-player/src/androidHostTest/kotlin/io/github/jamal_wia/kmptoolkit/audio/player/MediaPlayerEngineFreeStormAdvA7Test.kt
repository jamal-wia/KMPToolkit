package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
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
 * Competition unit A, round 7 (concurrency-storm): the engine's off-path free under a seeded storm, with the free
 * running on the real IO pool, held for a while in the view, or inline on the releasing thread. Contract sources:
 * PlaybackEngine "release() ... frees the loaded source ... exactly once", "Never call the listener after release()
 * returns", "[load] after [release] must work"; the engine's `queuedFrees` count (never negative, zero when nothing is
 * left). Every round releases the same handle from six threads while two more fire the platform's listeners.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA6ShadowMediaPlayer::class])
class MediaPlayerEngineFreeStormAdvA7Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()

    @Before
    fun setUp() {
        AdvA6ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(NEVER_URL), ShadowMediaPlayer.MediaInfo(10_000, -1))
    }

    @After
    fun tearDown() {
        AdvA6ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA6ShadowMediaPlayer = Shadow.extract(this)

    /** Holds some tasks (decided by a seeded hash of the task's number) while [holding], runs the rest on the IO pool or inline. */
    private class StormView(private val seed: Long, private val inline: Boolean) : CoroutineDispatcher() {
        val holding: AtomicBoolean = AtomicBoolean(false)
        val held: ConcurrentLinkedQueue<Runnable> = ConcurrentLinkedQueue()
        val heldEver: AtomicInteger = AtomicInteger()
        private val number: AtomicLong = AtomicLong()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val n: Long = number.incrementAndGet()
            if (holding.get() && Random(seed xor n).nextInt(3) == 0) {
                heldEver.incrementAndGet()
                held += block
            } else if (inline) block.run() else Dispatchers.IO.dispatch(context, block)
        }

        fun drain() { while (true) (held.poll() ?: return).run() }
    }

    private class Recorder(val seq: AtomicLong) : PlaybackEngineListener {
        val events: ConcurrentLinkedQueue<Long> = ConcurrentLinkedQueue()
        override fun onCompleted() { events += seq.incrementAndGet() }
        override fun onFailed(error: Throwable) { events += seq.incrementAndGet() }
        override fun onBufferingChanged(buffering: Boolean) { events += seq.incrementAndGet() }
    }

    @Test
    fun `a seeded storm of releases listeners and reloads frees every handle once and reports nothing after a release returned`() = runBlocking {
        val pool = Executors.newFixedThreadPool(RELEASERS + 3)
        val totalEvents = AtomicInteger()
        val totalHeld = AtomicInteger()
        try {
            repeat(ROUNDS) { round: Int ->
                val seed: Long = 7_100L + round
                val random = Random(seed)
                val view = StormView(seed, inline = round % 3 == 2)
                val engine = MediaPlayerEngine(context, ioView = view)
                val seq = AtomicLong()
                val recorder = Recorder(seq)
                engine.setListener(recorder)
                val before: Int = created.size
                for (cycle in 0 until CYCLES) {
                    val player: MediaPlayer = coroutineScope {
                        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
                        pumpLooperUntil("seed $seed: the load", bound = 10.seconds) { loading.isCompleted }
                        assertNull(loading.await(), "seed $seed")
                        assertNotNull(engine.livePlayer)
                    }
                    val shadow: AdvA6ShadowMediaPlayer = player.shadow()
                    view.holding.set(round % 3 == 1)
                    val barrier = CyclicBarrier(RELEASERS + 3)
                    val stop = AtomicBoolean(false)
                    val firstReturn = AtomicLong(Long.MAX_VALUE)
                    val done = CountDownLatch(RELEASERS)
                    val minCount = AtomicInteger(0)
                    repeat(RELEASERS) { t: Int ->
                        val calls: Int = 1 + random.nextInt(3)
                        pool.execute {
                            barrier.await(10, TimeUnit.SECONDS)
                            repeat(calls) {
                                engine.release()
                                val returned: Long = seq.incrementAndGet()
                                firstReturn.getAndUpdate { m: Long -> minOf(m, returned) }
                            }
                            done.countDown()
                        }
                    }
                    repeat(2) { f: Int ->
                        pool.execute {
                            barrier.await(10, TimeUnit.SECONDS)
                            while (!stop.get()) {
                                shadow.infoAll.get().forEach {
                                    it.onInfo(player, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
                                    it.onInfo(player, MediaPlayer.MEDIA_INFO_BUFFERING_END, 0)
                                }
                                shadow.completionAll.get().forEach { it.onCompletion(player) }
                                val v: Int = engine.queuedFrees
                                minCount.getAndUpdate { m: Int -> minOf(m, v) }
                                Thread.yield()
                            }
                        }
                    }
                    barrier.await(10, TimeUnit.SECONDS)
                    assertTrue(done.await(20, TimeUnit.SECONDS), "seed $seed cycle $cycle: releasers did not finish")
                    stop.set(true)
                    // The releasers are done: whatever the listener firers recorded after the first return is a violation.
                    // (a firer may still be inside one call that started before the first return; that call's event number
                    // was taken inside the lock, so it is smaller than the return's number and not counted here)
                    val late: List<Long> = recorder.events.filter { it > firstReturn.get() }
                    assertEquals(emptyList(), late, "seed $seed cycle $cycle: listener events after a release() returned")
                    view.holding.set(false)
                    totalHeld.addAndGet(view.heldEver.getAndSet(0))
                    view.drain()
                    letQueuedFreesRun(engine)
                    assertEquals(1, shadow.releases.get(), "seed $seed cycle $cycle: freed once")
                    assertTrue(minCount.get() >= 0, "seed $seed cycle $cycle: the free count went to ${minCount.get()}")
                    totalEvents.addAndGet(recorder.events.size)
                    recorder.events.clear()
                }
                assertEquals(CYCLES, created.size - before, "seed $seed: one handle per cycle")
                created.drop(before).forEach { assertEquals(1, it.shadow().releases.get(), "seed $seed: every handle freed exactly once") }
                assertEquals(0, engine.queuedFrees, "seed $seed")
            }
        } finally {
            pool.shutdownNow()
        }
        assertTrue(totalEvents.get() > 0, "control: the fired listeners reached the player's listener while the handle was live")
        assertTrue(totalHeld.get() > 0, "control: some frees were held in the view")
    }

    /**
     * D-4 ("release during prepareAsync resumes the waiting load with CancellationException") and PLAN 6.2 (a release
     * in any phase of a load leaves nothing reachable, every created handle freed once), under real contention and with
     * the free off the caller's path: the platform never finishes preparing, so only a `release()` from one of four
     * hammering threads can end a load. Every load must end within its bound (no lost wake-up), every handle created
     * is freed exactly once, the count ends at zero, and the engine loads normally afterwards.
     */
    @Test
    fun `loads that only a release from another thread can end all end and every handle is freed once`() = runBlocking {
        val seed = 7_777L
        val engine = MediaPlayerEngine(context)
        val pool = Executors.newFixedThreadPool(HAMMERS)
        val stop = AtomicBoolean(false)
        val releasesIssued = AtomicInteger()
        try {
            repeat(HAMMERS) { h: Int ->
                pool.execute {
                    val random = Random(seed + h)
                    while (!stop.get()) {
                        // Mostly once a handle is published (so the release lands in the load's wait or its resume); now
                        // and then blind, so it also lands in the open.
                        if (engine.livePlayer != null || random.nextInt(500_000) == 0) {
                            engine.release()
                            releasesIssued.incrementAndGet()
                        }
                        Thread.onSpinWait()
                    }
                }
            }
            repeat(LOADS) { i: Int ->
                val outcome: Throwable? = coroutineScope {
                    val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(NEVER_URL)) }.exceptionOrNull() }
                    pumpLooperUntil("seed $seed load $i: the load to be ended by a release", bound = 10.seconds) { loading.isCompleted }
                    loading.await()
                }
                assertNotNull(outcome, "seed $seed load $i: a load of a source that never prepares cannot succeed")
            }
        } finally {
            stop.set(true)
            pool.shutdown()
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS), "the hammer threads stopped")
        }
        engine.release()
        letQueuedFreesRun(engine)
        pumpLooperUntil("seed $seed: every created handle to be freed", bound = 10.seconds) {
            created.all { it.shadow().releases.get() >= 1 }
        }
        letQueuedFreesRun(engine)
        assertTrue(created.size >= LOADS / 2, "control: handles were created (${created.size} of $LOADS loads)")
        assertTrue(releasesIssued.get() >= LOADS, "control: the hammers released often")
        created.forEachIndexed { i: Int, p: MediaPlayer -> assertEquals(1, p.shadow().releases.get(), "seed $seed handle $i freed exactly once") }
        assertEquals(0, engine.queuedFrees)
        assertNull(engine.livePlayer)
        // Not wedged: a source that prepares at once loads.
        coroutineScope {
            val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            pumpLooperUntil("the engine to load after the storm", bound = 10.seconds) { loading.isCompleted }
            assertNull(loading.await())
        }
        engine.release()
        letQueuedFreesRun(engine)
    }

    private companion object {
        const val URL: String = "https://example.test/free-storm-a7.mp3"
        const val NEVER_URL: String = "https://example.test/free-storm-a7-never.mp3"
        const val HAMMERS: Int = 4
        const val LOADS: Int = 150
        const val RELEASERS: Int = 6
        const val ROUNDS: Int = 30
        const val CYCLES: Int = 4
    }
}
