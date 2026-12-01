package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/** A state cell that tells [onRead] about every value read through `value`; every other member is the inner cell's. */
private class SpyCell<T>(private val inner: MutableStateFlow<T>, private val onRead: (T) -> Unit) : MutableStateFlow<T> by inner {
    override var value: T
        get() {
            val read: T = inner.value
            onRead(read)
            return read
        }
        set(newValue) {
            inner.value = newValue
        }
}

/**
 * Deterministic seams for two interleavings of plain statements that earlier rounds could only stress (round 5 mutants
 * P04 and P11 survived): the engine's published-handle cell is replaced, by reflection, with a cell that parks one chosen
 * thread right after a chosen read. The test owns every thread and bounds every wait.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA6ShadowMediaPlayer::class])
class MediaPlayerEngineWindowsAdvA6Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)
    private val go: CountDownLatch = CountDownLatch(1)

    @Before
    fun setUp() {
        AdvA6ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        go.countDown()
        AdvA6ShadowMediaPlayer.reset()
        engine.release()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA6ShadowMediaPlayer = Shadow.extract(this)

    /** The `player` of the engine's private `Open` cell value, or `null`. */
    private fun playerOf(open: Any?): MediaPlayer? {
        if (open == null) return null
        val field = open.javaClass.getDeclaredField("player")
        field.isAccessible = true
        return field.get(open) as MediaPlayer?
    }

    private fun spyOnSlot(onRead: (Any?) -> Unit) {
        val field = MediaPlayerEngine::class.java.getDeclaredField("slot")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val inner: MutableStateFlow<Any?> = field.get(engine) as MutableStateFlow<Any?>
        field.set(engine, SpyCell(inner, onRead))
    }

    private fun callbackLock(): ReentrantLock {
        val field = MediaPlayerEngine::class.java.getDeclaredField("callbackLock")
        field.isAccessible = true
        return field.get(engine) as ReentrantLock
    }

    private fun parkHere(entered: CountDownLatch) {
        entered.countDown()
        check(go.await(30, TimeUnit.SECONDS)) { "the test never let the parked thread go" }
    }

    /**
     * 05-platform-notes: "A `release()` that lands before the load has registered its wait ... is found by the load itself:
     * it registers its wait and checks the cell in one step under the callback lock". The load thread is parked right after
     * its check of the cell (the first read of a published handle on that thread), a `release()` starts on another thread,
     * and the test waits until that release has either finished or queued on the callback lock. Then the load goes on.
     * Whatever the order, the load must END (a prepared callback never comes here), with a throwable, and the handle is
     * freed once. A check outside the lock lets the release finish inside the window: the wake-up is lost and the load waits
     * for ever (round 5 mutant P04).
     */
    @Test
    fun `a release landing between the load's check and its registration still ends the load`() = runBlocking {
        AdvA6ShadowMediaPlayer.manualPrepare.set(true)
        val loadPool = Executors.newSingleThreadExecutor()
        val loadThread: AtomicReference<Thread?> = AtomicReference(null)
        val parked = CountDownLatch(1)
        val once = AtomicBoolean(false)
        try {
            spyOnSlot { read: Any? ->
                if (Thread.currentThread() === loadThread.get() && playerOf(read) != null && once.compareAndSet(false, true)) parkHere(parked)
            }
            val loading = async(loadPool.asCoroutineDispatcher()) {
                loadThread.set(Thread.currentThread())
                runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull()
            }
            pumpLooperUntil("the load thread to park after its check") { parked.count == 0L }
            val relDone = CountDownLatch(1)
            val releaser: Thread = thread(start = true) { engine.release(); relDone.countDown() }
            pumpLooperUntil("the release to finish or to queue on the callback lock") {
                relDone.count == 0L || callbackLock().hasQueuedThreads()
            }
            go.countDown()
            pumpLooperUntil("the load to end, whatever the order", bound = 15.seconds) { loading.isCompleted }
            releaser.join(10_000L)
            assertEquals(0L, relDone.count, "the release never returned")
            assertNotNull(loading.await(), "a released load must not succeed")
            pumpLooperUntil("the engine's IO thread to free the handle") { created.single().shadow().releases.get() >= 1 }
            letQueuedFreesRun(engine)
            assertEquals(1, created.single().shadow().releases.get(), "the handle is freed exactly once")
            assertNull(engine.livePlayer)
        } finally {
            go.countDown()
            loadPool.shutdownNow()
        }
    }

    /**
     * PlaybackEngine: "[setVolume] ... applies to the loaded source and to every later one until changed" and the cell
     * comment "setVolume()/setLooping() write their cell and then apply to the published player". The calling thread of
     * `setVolume` is parked right after it looked for a published handle and found none; the whole load runs; the call
     * then goes on. The request must be on the platform: the cell was written before the look, so the load applied it. A
     * `setVolume` that writes its cell after the look loses the request (round 5 mutant P11).
     */
    @Test
    fun `a setVolume that looked for a handle before the load published it is not lost`() = runBlocking {
        val caller = AtomicReference<Thread?>(null)
        val parked = CountDownLatch(1)
        val once = AtomicBoolean(false)
        spyOnSlot { read: Any? ->
            if (Thread.currentThread() === caller.get() && playerOf(read) == null && once.compareAndSet(false, true)) parkHere(parked)
        }
        val setter: Thread = thread(start = true) {
            caller.set(Thread.currentThread())
            engine.setVolume(0.25f)
        }
        pumpLooperUntil("setVolume to park after its look") { parked.count == 0L }
        coroutineScope {
            val loading = async(kotlinx.coroutines.Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
            pumpLooperUntil("the load") { loading.isCompleted }
            assertNull(loading.await())
        }
        go.countDown()
        setter.join(10_000L)
        assertTrue(!setter.isAlive, "setVolume never returned")
        val handle: MediaPlayer = assertNotNull(engine.livePlayer)
        assertEquals(0.25f, handle.shadow().lastVolume.get(), "the volume request was lost by the load that raced it")
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a6-windows.mp3"
    }
}
