package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/** Counts every task handed to it and runs it on the IO pool. */
private class CountingView : CoroutineDispatcher() {
    val dispatches: AtomicInteger = AtomicInteger()
    override fun dispatch(context: CoroutineContext, block: Runnable) {
        dispatches.incrementAndGet()
        Dispatchers.IO.dispatch(context, block)
    }
}

/**
 * Competition unit A, round 8: edges of the release path after rounds 6c and 7. Contract sources: PlaybackEngine
 * "[release] ... keeps the engine reusable", "[load] honors cancellation ... Cancelled, it leaves nothing loaded"; PLAN 5.4 /
 * 6.2 (an orphaned open frees its handle once, a load cancelled or released in any phase leaves nothing reachable).
 */
@OptIn(DelicateCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA8SweepShadowMediaPlayer::class])
class MediaPlayerEngineEdgesAdvA8Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()

    @Before
    fun setUp() {
        AdvA8SweepShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        AdvA8SweepShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA8SweepShadowMediaPlayer = Shadow.extract(this)

    private suspend fun runLoad(engine: MediaPlayerEngine, job: AtomicReference<Job?> = AtomicReference(null)): Throwable? =
        coroutineScope {
            val result: AtomicReference<Throwable?> = AtomicReference(null)
            val done = AtomicBoolean(false)
            val loading: Job = launch(Dispatchers.Default) {
                result.set(runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull())
                done.set(true)
            }
            job.set(loading)
            pumpLooperUntil("the load to end", bound = 15.seconds) { done.get() }
            result.get()
        }

    /**
     * PLAN 5.4: an open that lost its cell to a `release()` made by the opener itself (from the open's own thread) frees
     * its handle once and the load ends with a cancellation; the engine stays reusable.
     */
    @Test
    fun `a release from inside the opener ends the load frees the orphan once and keeps the engine usable`() = runBlocking {
        val holder: AtomicReference<MediaPlayerEngine?> = AtomicReference(null)
        val releaseInside = AtomicBoolean(true)
        val real: SourceOpener = ContextSourceOpener(context)
        val engine = MediaPlayerEngine(
            context,
            opener = SourceOpener { player: MediaPlayer, source: AudioSource ->
                if (releaseInside.getAndSet(false)) holder.get()!!.release()
                real.open(player, source)
            },
        )
        holder.set(engine)
        val ended: Throwable? = runLoad(engine)
        assertTrue(ended is CancellationException, "the load ended with $ended")
        val first: MediaPlayer = assertNotNull(created.singleOrNull(), "control: the open created one handle")
        pumpLooperUntil("the orphan to free its handle") { first.shadow().releases.get() >= 1 }
        letQueuedFreesRun(engine)
        assertEquals(1, first.shadow().releases.get(), "the orphan is freed once")
        assertNull(engine.livePlayer, "nothing is loaded")
        assertNull(runLoad(engine), "the engine loads again")
        assertEquals(2, created.size, "control: the second load made its own handle")
        assertEquals(0, created[1].shadow().releases.get(), "control: the live handle is not freed")
        assertEquals(1, first.shadow().releases.get(), "the first handle is not freed again")
        engine.release()
        letQueuedFreesRun(engine)
        assertEquals(1, created[1].shadow().releases.get())
    }

    /** The caller cancels the load from inside the platform call that installs the info listener: freed once, nothing live, reusable. */
    @Test
    fun `a cancel landing inside a platform call of the load frees once and keeps the engine usable`() = runBlocking {
        val engine = MediaPlayerEngine(context)
        val job: AtomicReference<Job?> = AtomicReference(null)
        val fired = AtomicBoolean(false)
        AdvA8SweepShadowMediaPlayer.trace.set { name: String ->
            if (name == "info+" && fired.compareAndSet(false, true)) job.get()!!.cancel()
        }
        val ended: Throwable? = runLoad(engine, job)
        AdvA8SweepShadowMediaPlayer.reset()
        assertTrue(fired.get(), "control: the cancel fired")
        assertTrue(ended is CancellationException, "the load ended with $ended")
        letQueuedFreesRun(engine)
        val first: MediaPlayer = assertNotNull(created.singleOrNull(), "control: one handle")
        assertEquals(1, first.shadow().releases.get())
        assertNull(engine.livePlayer)
        assertNull(runLoad(engine), "the engine loads again")
        assertEquals(1, first.shadow().releases.get())
        assertEquals(0, created[1].shadow().releases.get(), "control: the live handle is not freed")
    }

    /** After a release landed in the window before `prepareAsync`, the engine holds no stale state: the next load works and frees once. */
    @Test
    fun `the engine is usable after a release landed before prepareAsync`() = runBlocking {
        val engine = MediaPlayerEngine(context)
        val freed = CountDownLatch(1)
        val fired = AtomicBoolean(false)
        AdvA8SweepShadowMediaPlayer.releasedLatch.set(freed)
        AdvA8SweepShadowMediaPlayer.trace.set { name: String ->
            if (name == "prepared+" && fired.compareAndSet(false, true)) {
                engine.release()
                check(freed.await(10, TimeUnit.SECONDS)) { "the native free never ran" }
            }
        }
        val ended: Throwable? = runLoad(engine)
        AdvA8SweepShadowMediaPlayer.reset()
        assertTrue(fired.get(), "control: the release fired")
        assertNotNull(ended, "control: the interrupted load ended with a failure")
        letQueuedFreesRun(engine)
        assertNull(engine.livePlayer)
        assertNull(runLoad(engine), "the engine loads again")
        assertEquals(2, created.size)
        assertEquals(1, created[0].shadow().releases.get())
        assertEquals(0, created[1].shadow().releases.get(), "control: the live handle is not freed")
        engine.release()
        letQueuedFreesRun(engine)
        assertEquals(1, created[1].shadow().releases.get())
    }

    /**
     * Seeded sweep: at a random platform call of the load a random disturbance (release, release with the free awaited, cancel,
     * volume, looping, speed, seek, transport, listener swap) lands from the load's own thread. Whatever it was, the load ends,
     * and once the engine is released and its frees have run every handle it created was freed exactly once and nothing is
     * loaded (PLAN 6.2; PlaybackEngine "release() ... idempotent", "Cancelled, it leaves nothing loaded").
     */
    @Test
    fun `a seeded disturbance at a random platform call of a load never leaks or double frees a handle`() = runBlocking {
        val names: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        AdvA8SweepShadowMediaPlayer.trace.set { name: String -> names += name }
        val probe = MediaPlayerEngine(context)
        assertNull(runLoad(probe), "control: the undisturbed load succeeds")
        AdvA8SweepShadowMediaPlayer.reset()
        probe.release()
        letQueuedFreesRun(probe)
        val calls: Int = names.size
        assertTrue(calls >= 8, "control: the load makes many platform calls ($names)")
        var succeeded = 0
        var failed = 0
        for (seed: Int in 1..SEEDS) {
            created.clear()
            val random = kotlin.random.Random(seed)
            val at: Int = random.nextInt(calls)
            val action: Int = random.nextInt(ACTIONS)
            val engine = MediaPlayerEngine(context)
            val job: AtomicReference<Job?> = AtomicReference(null)
            val seen = java.util.concurrent.atomic.AtomicInteger()
            val fired = AtomicBoolean(false)
            val freed = CountDownLatch(1)
            AdvA8SweepShadowMediaPlayer.releasedLatch.set(freed)
            AdvA8SweepShadowMediaPlayer.trace.set { _: String ->
                if (seen.getAndIncrement() == at && fired.compareAndSet(false, true)) {
                    when (action) {
                        0 -> engine.release()
                        1 -> {
                            engine.release()
                            check(freed.await(10, TimeUnit.SECONDS)) { "the native free never ran (seed $seed)" }
                        }
                        2 -> job.get()!!.cancel()
                        3 -> { engine.setVolume(random.nextFloat()); engine.setLooping(random.nextBoolean()) }
                        4 -> { engine.setSpeed(1.5f); engine.seekTo(random.nextLong(0, 20_000)); engine.start(); engine.pause() }
                        5 -> { engine.setListener(null); engine.setListener(object : PlaybackEngineListener {
                            override fun onCompleted() = Unit
                            override fun onFailed(cause: Throwable) = Unit
                            override fun onBufferingChanged(isBuffering: Boolean) = Unit
                        }) }
                        else -> { engine.positionMs(); engine.durationMs() }
                    }
                }
            }
            val ended: Throwable? = runLoad(engine, job)
            AdvA8SweepShadowMediaPlayer.reset()
            assertTrue(fired.get(), "control: the disturbance fired (seed $seed, call $at, action $action)")
            if (ended == null) succeeded++ else failed++
            engine.release()
            letQueuedFreesRun(engine)
            val message = "seed $seed, call $at (${names[at]}), action $action, ended $ended"
            assertEquals(1, created.size, "one handle ($message)")
            assertEquals(1, created[0].shadow().releases.get(), "freed exactly once ($message)")
            assertNull(engine.livePlayer, "nothing loaded ($message)")
            assertEquals(0, engine.queuedFrees, "no free left ($message)")
        }
        assertTrue(succeeded > 0 && failed > 0, "control: both outcomes occurred (ok $succeeded, failed $failed)")
    }

    /**
     * The engine's comment on `load`: "A caller that has already left starts no platform work". A load that starts in an
     * already cancelled coroutine hands nothing to the IO view and creates no handle (control: a normal load does).
     */
    @Test
    fun `a load that starts in a cancelled coroutine hands nothing to the view`() = runBlocking {
        val view = CountingView()
        val engine = MediaPlayerEngine(context, ioView = view)
        val outcome: AtomicReference<Throwable?> = AtomicReference(null)
        val gone: Job = Job().also { it.cancel() }
        val body: Job = CoroutineScope(gone + Dispatchers.Default).launch(start = CoroutineStart.ATOMIC) {
            outcome.set(runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull())
        }
        body.join()
        assertTrue(outcome.get() is CancellationException, "the load ended with ${outcome.get()}")
        assertEquals(0, view.dispatches.get(), "a cancelled load handed work to the view")
        assertTrue(created.isEmpty(), "a cancelled load created a handle")
        assertNull(engine.livePlayer)
        assertNull(runLoad(engine), "control: a normal load works")
        assertTrue(view.dispatches.get() >= 1, "control: a normal load does hand its open to the view")
    }

    private companion object {
        const val SEEDS: Int = 60
        const val ACTIONS: Int = 7
        const val URL: String = "https://example.test/edges-a8.mp3"
    }
}
