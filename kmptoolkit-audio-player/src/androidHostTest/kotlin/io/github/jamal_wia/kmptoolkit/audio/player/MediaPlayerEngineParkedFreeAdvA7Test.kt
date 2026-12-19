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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
 * Competition unit A, round 7 (concurrency-storm + resource-starvation), the engine's off-path native free (D-32).
 * Contract sources: PlaybackEngine "release() takes the loaded source out of service before it returns ... The
 * platform's own teardown of the native object may finish afterwards on a thread the engine owns, exactly once",
 * "Never call the listener after release() returns", "load after release must work"; PLAN 6.2 (exactly once).
 * A native free is parked inside the platform call (the AdvA6 shadow's release hook) or held in the view.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA6ShadowMediaPlayer::class])
class MediaPlayerEngineParkedFreeAdvA7Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()
    private val gates: CopyOnWriteArrayList<OpenGate> = CopyOnWriteArrayList()

    @Before
    fun setUp() {
        AdvA6ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        gates.forEach { it.open() }
        AdvA6ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA6ShadowMediaPlayer = Shadow.extract(this)

    private fun gate(): OpenGate = OpenGate().also { gates.add(it) }

    private suspend fun load(engine: MediaPlayerEngine): MediaPlayer = coroutineScope {
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load", bound = 10.seconds) { loading.isCompleted }
        assertNull(loading.await())
        assertNotNull(engine.livePlayer)
    }

    /** Holds every task until the test runs it. */
    private class HeldView : CoroutineDispatcher() {
        val tasks: ConcurrentLinkedQueue<Runnable> = ConcurrentLinkedQueue()
        override fun dispatch(context: CoroutineContext, block: Runnable) { tasks += block }
        fun runHeld() { while (true) (tasks.poll() ?: return).run() }
    }

    /** Records [engine]'s free count at every dispatch, then runs the task on the shared IO pool. */
    private class RecordingView : CoroutineDispatcher() {
        val engine: AtomicReference<MediaPlayerEngine?> = AtomicReference(null)
        val seen: CopyOnWriteArrayList<Int> = CopyOnWriteArrayList()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            engine.get()?.let { seen.add(it.queuedFrees) }
            Dispatchers.IO.dispatch(context, block)
        }
    }

    /**
     * The engine's count of scheduled frees ("counted when scheduled, uncounted when the free has returned") stays up
     * while the native release is still inside the platform call: a barrier on it must not pass while a free runs.
     */
    @Test
    fun `the free count stays up for as long as the native release is inside the platform call`() = runBlocking {
        val engine = MediaPlayerEngine(context)
        val player: MediaPlayer = load(engine)
        val parked: OpenGate = gate()
        AdvA6ShadowMediaPlayer.releaseHook.set(Runnable { parked.park() })
        engine.release()
        assertTrue(parked.entered.await(10, TimeUnit.SECONDS), "control: the native release was reached")
        assertEquals(1, engine.queuedFrees, "the free is still running, so it is still counted")
        assertEquals(1, player.shadow().releases.get())
        parked.open()
        letQueuedFreesRun(engine)
        assertEquals(0, engine.queuedFrees)
        assertEquals(1, player.shadow().releases.get(), "freed once")
    }

    /** As above, seen from the view: the free is counted before the view is asked to run it, so no barrier can miss it. */
    @Test
    fun `a free is counted before its task is handed to the view`() = runBlocking {
        val view = RecordingView()
        val engine = MediaPlayerEngine(context, ioView = view)
        view.engine.set(engine)
        val player: MediaPlayer = load(engine)
        view.seen.clear()
        engine.release()
        letQueuedFreesRun(engine)
        assertEquals(listOf(1), view.seen.toList(), "the count seen by the view when the free task arrived")
        assertEquals(1, player.shadow().releases.get())
    }

    /**
     * PlaybackEngine: "load after release must work" and "exactly once": a free still parked inside the platform while
     * the next load opens, publishes and is released: each handle is freed exactly once, the first one's parked free
     * does not touch the second, and the count returns to zero.
     */
    @Test
    fun `a free parked while the next load opens and is released leaves each handle freed once`() = runBlocking {
        val engine = MediaPlayerEngine(context)
        val first: MediaPlayer = load(engine)
        val parked: OpenGate = gate()
        AdvA6ShadowMediaPlayer.releaseHook.set(Runnable { parked.park() })
        engine.release()
        assertTrue(parked.entered.await(10, TimeUnit.SECONDS), "control: the first free is parked in the platform")

        val second: MediaPlayer = load(engine)
        assertTrue(first !== second)
        assertEquals(1, engine.queuedFrees, "control: the first free is still outstanding")
        engine.release()
        // The shadow counts a release on entry and the engine uncounts a free only after the platform call returned, so
        // both are awaited: the second free is finished when its count is gone, not when its release began.
        pumpLooperUntil("the second handle's own free", bound = 10.seconds) {
            second.shadow().releases.get() >= 1 && engine.queuedFrees == 1
        }
        assertEquals(1, engine.queuedFrees, "only the parked first free is left")
        assertEquals(1, first.shadow().releases.get(), "the first handle is inside its one free")

        parked.open()
        letQueuedFreesRun(engine)
        assertEquals(1, first.shadow().releases.get())
        assertEquals(1, second.shadow().releases.get())
        assertEquals(0, engine.queuedFrees)
        assertEquals(2, created.size, "no third handle appeared")
    }

    /**
     * PlaybackEngine: "Never call the listener after release returns, including callbacks queued on a platform
     * thread". Every listener the platform was ever handed for the handle (wait phase and steady phase) is fired after
     * `release()` returned, while the native free is still parked (the handle is not yet torn down), and again after
     * it finished: nothing reaches the player's listener.
     */
    @Test
    fun `listeners the platform still holds report nothing after release while the free is parked`() = runBlocking {
        val engine = MediaPlayerEngine(context)
        val events: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        engine.setListener(object : PlaybackEngineListener {
            override fun onCompleted() { events += "completed" }
            override fun onFailed(error: Throwable) { events += "failed" }
            override fun onBufferingChanged(buffering: Boolean) { events += "buffering=$buffering" }
        })
        val player: MediaPlayer = load(engine)
        val steady: AdvA6ShadowMediaPlayer = player.shadow()
        steady.completionAll.get().last().onCompletion(player)
        steady.infoAll.get().last().onInfo(player, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
        assertEquals(listOf("completed", "buffering=true"), events.toList(), "control: the listeners reach the player while the handle is live")

        val parked: OpenGate = gate()
        AdvA6ShadowMediaPlayer.releaseHook.set(Runnable { parked.park() })
        engine.release()
        assertTrue(parked.entered.await(10, TimeUnit.SECONDS), "control: the native free is parked")
        fun fireAll(label: String) {
            steady.preparedAll.get().forEach { it.onPrepared(player) }
            steady.completionAll.get().forEach { it.onCompletion(player) }
            steady.infoAll.get().forEach {
                it.onInfo(player, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
                it.onInfo(player, MediaPlayer.MEDIA_INFO_BUFFERING_END, 0)
            }
            steady.errorAll.get().forEach { it.onError(player, MediaPlayer.MEDIA_ERROR_UNKNOWN, 1) }
            assertEquals(listOf("completed", "buffering=true"), events.toList(), "a stale callback reached the listener ($label)")
        }
        fireAll("free parked")
        parked.open()
        letQueuedFreesRun(engine)
        fireAll("free finished")
    }

    /**
     * PlaybackEngine: "The listener may be called from any thread, including from inside one of these calls", "release
     * ... idempotent". A listener that releases the engine from inside its own callback, with the free held in the view:
     * exactly one free is scheduled, the engine's lock is not left held, and the free runs once.
     */
    @Test
    fun `a listener that releases the engine from its callback schedules one free and leaves the lock free`() = runBlocking {
        val view = HeldView()
        val engine = MediaPlayerEngine(context, ioView = view)
        val opening = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the open task", bound = 10.seconds) { view.tasks.isNotEmpty() }
        view.runHeld()
        pumpLooperUntil("the load", bound = 10.seconds) { opening.isCompleted }
        assertNull(opening.await())
        val player: MediaPlayer = assertNotNull(engine.livePlayer)
        val releases = AtomicInteger()
        engine.setListener(object : PlaybackEngineListener {
            override fun onCompleted() {
                releases.incrementAndGet()
                engine.release()
                engine.release()
            }
            override fun onFailed(error: Throwable) {}
            override fun onBufferingChanged(buffering: Boolean) {}
        })
        player.shadow().completionAll.get().last().onCompletion(player)
        assertEquals(1, releases.get(), "control: the callback ran")
        assertEquals(1, view.tasks.size, "one free was scheduled by two releases")
        assertNull(engine.livePlayer)

        val pool = Executors.newSingleThreadExecutor()
        try {
            val answered = CountDownLatch(1)
            pool.execute { engine.setListener(null); engine.release(); answered.countDown() }
            assertTrue(answered.await(10, TimeUnit.SECONDS), "the engine's lock is still held after the callback returned")
        } finally {
            pool.shutdownNow()
        }
        view.runHeld()
        assertEquals(1, player.shadow().releases.get())
        assertEquals(0, engine.queuedFrees)
    }

    /**
     * Resource starvation: the view's only slot is taken by an abandoned open of another engine on the same view, so a
     * free queues behind it. `release()` still returns at once and the free runs exactly once as soon as the slot is
     * free again; the abandoned open frees its own handle once.
     */
    @Test
    fun `a free queued behind an exhausted view waits for the slot and then runs exactly once`() = runBlocking {
        val view: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
        val engineA = MediaPlayerEngine(context, ioView = view)
        val live: MediaPlayer = load(engineA)

        val parked: OpenGate = gate()
        val opener = ScriptedOpener(ContextSourceOpener(context))
        opener.parkNextAfter(parked)
        val engineB = MediaPlayerEngine(context, opener, view)
        coroutineScope {
            val loadingB = async(Dispatchers.Default) { runCatching { engineB.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            assertTrue(parked.entered.await(10, TimeUnit.SECONDS), "control: the view's only slot is taken by B's open")
            engineA.release()
            assertNull(engineA.livePlayer)
            assertEquals(1, engineA.queuedFrees, "the free is scheduled")
            assertEquals(0, live.shadow().releases.get(), "control: it cannot run while the slot is taken")
            loadingB.cancel()
            pumpLooperUntil("the cancelled load B to return", bound = 5.seconds) { loadingB.isCompleted }
            assertEquals(0, live.shadow().releases.get(), "the abandoned open still holds the slot")
            parked.open()
            letQueuedFreesRun(engineA)
        }
        assertEquals(1, live.shadow().releases.get(), "the queued free ran once")
        pumpLooperUntil("the orphan's own free", bound = 10.seconds) {
            created.size == 2 && created[1].shadow().releases.get() >= 1 && engineB.queuedFrees == 0
        }
        assertEquals(1, created[1].shadow().releases.get(), "the abandoned open freed its handle once")
        assertEquals(0, engineA.queuedFrees)
        assertEquals(0, engineB.queuedFrees)
    }

    /**
     * Concurrency: many threads release the same handle at the same instant, round after round, on the real IO view.
     * Exactly one free per handle, the count never goes negative and ends at zero (seed in the message).
     */
    @Test
    fun `eight threads releasing one handle at once free it once and never drive the count negative`() = runBlocking {
        val seed = 7_001L
        val random = Random(seed)
        val engine = MediaPlayerEngine(context)
        val pool = Executors.newFixedThreadPool(THREADS + 1)
        val minSeen = AtomicInteger(0)
        val sampling = java.util.concurrent.atomic.AtomicBoolean(true)
        try {
            pool.execute { while (sampling.get()) { val v: Int = engine.queuedFrees; minSeen.getAndUpdate { m: Int -> minOf(m, v) } } }
            repeat(ROUNDS) { round: Int ->
                val player: MediaPlayer = load(engine)
                val barrier = CyclicBarrier(THREADS)
                val done = CountDownLatch(THREADS)
                repeat(THREADS) {
                    val calls: Int = 1 + random.nextInt(3)
                    pool.execute {
                        barrier.await(10, TimeUnit.SECONDS)
                        repeat(calls) { engine.release() }
                        done.countDown()
                    }
                }
                assertTrue(done.await(20, TimeUnit.SECONDS), "seed $seed round $round: releasers did not finish")
                letQueuedFreesRun(engine)
                assertEquals(1, player.shadow().releases.get(), "seed $seed round $round: freed once")
            }
        } finally {
            sampling.set(false)
            pool.shutdownNow()
        }
        assertEquals(ROUNDS, created.size, "control: one handle per round")
        assertTrue(minSeen.get() >= 0, "seed $seed: the free count went to ${minSeen.get()}")
        assertEquals(0, engine.queuedFrees)
    }

    private companion object {
        const val URL: String = "https://example.test/parked-free-a7.mp3"
        const val THREADS: Int = 8
        const val ROUNDS: Int = 40
    }
}
