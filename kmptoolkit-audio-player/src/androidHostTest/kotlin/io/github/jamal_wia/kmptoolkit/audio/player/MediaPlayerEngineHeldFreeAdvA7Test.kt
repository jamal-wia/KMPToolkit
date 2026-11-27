package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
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
 * Competition unit A, round 7: a native free that the engine's view holds until after the next load has published its
 * own handle. Contract sources: PlaybackEngine "release() takes the loaded source out of service ... teardown ...
 * exactly once" and "[load] after [release] must work"; `MediaPlayerEngine.release` KDoc ("the listeners are detached,
 * so nothing is reported for the handle from here on").
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA7ShadowMediaPlayer::class])
class MediaPlayerEngineHeldFreeAdvA7Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()

    @Before
    fun setUp() {
        AdvA7ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        AdvA7ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA7ShadowMediaPlayer = Shadow.extract(this)

    private suspend fun load(engine: MediaPlayerEngine): MediaPlayer = coroutineScope {
        val loading = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load", bound = 10.seconds) { loading.isCompleted }
        assertNull(loading.await())
        assertNotNull(engine.livePlayer)
    }

    /** Runs tasks on the IO pool, except while [holding]: then it keeps them for the test. */
    private class SwitchView : CoroutineDispatcher() {
        val holding: AtomicBoolean = AtomicBoolean(false)
        val held: ConcurrentLinkedQueue<Runnable> = ConcurrentLinkedQueue()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (holding.get()) held += block else Dispatchers.IO.dispatch(context, block)
        }
        fun runHeld() { while (true) (held.poll() ?: return).run() }
    }

    /**
     * "Exactly once", and a free frees its own handle: the free of the first handle is still queued when the second
     * load has published and is live. Running it must free the first handle and leave the live one alone (a free that
     * looked the handle up when it ran would free the second one, silencing a playing source).
     */
    @Test
    fun `a free held until the next load is live frees its own handle and leaves the live one alone`() = runBlocking {
        val view = SwitchView()
        val engine = MediaPlayerEngine(context, ioView = view)
        val first: MediaPlayer = load(engine)
        view.holding.set(true)
        engine.release()
        assertEquals(1, view.held.size, "control: the free of the first handle is held")
        view.holding.set(false)

        val second: MediaPlayer = load(engine)
        assertTrue(first !== second)
        view.runHeld()
        letQueuedFreesRun(engine)
        assertEquals(1, first.shadow().releases.get(), "the held free freed its own handle")
        assertEquals(0, second.shadow().releases.get(), "the live handle was freed by another handle's free")
        assertTrue(engine.livePlayer === second, "the live handle is still the engine's")

        engine.release()
        letQueuedFreesRun(engine)
        assertEquals(1, second.shadow().releases.get())
        assertEquals(1, first.shadow().releases.get())
    }

    /**
     * `release()` KDoc: "the listeners are detached, so nothing is reported for the handle from here on". All four
     * listeners of the handle are set to `null` by the time `release()` returns (before its free runs), none earlier
     * (control).
     */
    @Test
    fun `release detaches all four listeners of the handle before it returns`() = runBlocking {
        val view = SwitchView()
        val engine = MediaPlayerEngine(context, ioView = view)
        val player: MediaPlayer = load(engine)
        val shadow: AdvA7ShadowMediaPlayer = player.shadow()
        // the load itself clears the one-shot prepared listener once; the others are only ever set
        val preparedBefore: Int = shadow.preparedDetaches.get()
        assertEquals(listOf(0, 0, 0), listOf(shadow.completionDetaches.get(), shadow.infoDetaches.get(), shadow.errorDetaches.get()), "control: nothing detached while live")
        view.holding.set(true)
        engine.release()
        assertEquals(1, view.held.size, "control: the free has not run, so the detach was done by release() itself")
        assertEquals(preparedBefore + 1, shadow.preparedDetaches.get(), "prepared listener detached")
        assertEquals(1, shadow.completionDetaches.get(), "completion listener detached")
        assertEquals(1, shadow.infoDetaches.get(), "info listener detached")
        assertEquals(1, shadow.errorDetaches.get(), "error listener detached")
        view.runHeld()
        letQueuedFreesRun(engine)
    }

    /**
     * Resource starvation, "[load] honors cancellation and returns promptly after it, whatever the native side does": the
     * view's only slot is held by a native free that does not return (the platform's release blocks). The next load's open
     * waits for the slot; cancelled, that load returns at once and creates no player; when the free returns, the queued
     * open does no platform work, and the engine loads again. (The release hook parks the free inside the platform.)
     */
    @Test
    fun `a cancelled load behind a free that holds the view's only slot returns at once`() = runBlocking {
        val view: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
        val engine = MediaPlayerEngine(context, ioView = view)
        val first: MediaPlayer = load(engine)
        val parked = OpenGate()
        try {
            AdvA7ShadowMediaPlayer.releaseHook.set(Runnable { parked.park() })
            engine.release()
            assertTrue(parked.entered.await(10, TimeUnit.SECONDS), "control: the native free holds the slot")
            coroutineScope {
                val second = async(Dispatchers.Default) { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
                pumpLooperUntil("the second load to be waiting for the slot", bound = 10.seconds) { engine.livePlayer == null && !second.isCompleted }
                second.cancel()
                pumpLooperUntil("the cancelled load to return although the slot is held", bound = 5.seconds) { second.isCompleted }
            }
            assertEquals(1, created.size, "control: no player was created for the cancelled load")
        } finally {
            parked.open()
        }
        letQueuedFreesRun(engine)
        assertEquals(1, first.shadow().releases.get())
        val third: MediaPlayer = load(engine)
        assertEquals(2, created.size, "the abandoned queued open made no player; only the new load did")
        engine.release()
        letQueuedFreesRun(engine)
        assertEquals(1, third.shadow().releases.get())
    }

    /**
     * PlaybackEngine: "[load] after [release] must work. AudioPlayer.unload releases the engine and a later prepare loads
     * into the same one again" and "setListener ... replacing any previous one" (only `setListener` changes the sink):
     * the listener installed before a release is still the sink of the next source, whose events it receives.
     */
    @Test
    fun `the listener installed before a release still receives the events of the next source`() = runBlocking {
        val view = SwitchView()
        val engine = MediaPlayerEngine(context, ioView = view)
        val events: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
        engine.setListener(object : PlaybackEngineListener {
            override fun onCompleted() { events += "completed" }
            override fun onFailed(error: Throwable) { events += "failed" }
            override fun onBufferingChanged(buffering: Boolean) { events += "buffering=$buffering" }
        })
        val first: MediaPlayer = load(engine)
        first.shadow().infoListener.get()!!.onInfo(first, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
        assertEquals(listOf("buffering=true"), events.toList(), "control: the listener is live for the first source")
        engine.release()
        letQueuedFreesRun(engine)
        val second: MediaPlayer = load(engine)
        second.shadow().infoListener.get()!!.onInfo(second, MediaPlayer.MEDIA_INFO_BUFFERING_END, 0)
        second.shadow().completionListener.get()!!.onCompletion(second)
        assertEquals(listOf("buffering=true", "buffering=false", "completed"), events.toList(), "the second source's events did not reach the listener")
        engine.release()
        letQueuedFreesRun(engine)
    }

    /**
     * PlaybackEngine / docs 05-platform-notes "A platform that throws any RuntimeException while release() ... frees the
     * handle still has its handle freed": a native free that throws a `RuntimeException` is swallowed, the count returns to
     * zero, and the engine loads again.
     */
    @Test
    fun `a native free that throws a runtime exception is swallowed and uncounted`() = runBlocking {
        val engine = MediaPlayerEngine(context)
        val first: MediaPlayer = load(engine)
        AdvA7ShadowMediaPlayer.releaseHook.set(Runnable { throw IllegalArgumentException("the platform refuses to release") })
        engine.release()
        letQueuedFreesRun(engine)
        assertEquals(1, first.shadow().releases.get(), "control: the native release was reached once")
        assertEquals(0, engine.queuedFrees)
        val second: MediaPlayer = load(engine)
        assertTrue(first !== second)
        engine.release()
        letQueuedFreesRun(engine)
        assertEquals(1, second.shadow().releases.get())
    }

    /**
     * A native free that dies with an `Error` (nothing the engine can handle) still uncounts itself, so the engine's
     * barrier does not wait for it for ever; the error goes to the thread's uncaught-exception handler, not to the caller.
     */
    @Test
    fun `a native free that dies with an error still uncounts itself`() = runBlocking {
        val engine = MediaPlayerEngine(context)
        val first: MediaPlayer = load(engine)
        val seen: CopyOnWriteArrayList<Throwable> = CopyOnWriteArrayList()
        val previous: Thread.UncaughtExceptionHandler? = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _: Thread, error: Throwable -> seen += error }
        try {
            AdvA7ShadowMediaPlayer.releaseHook.set(Runnable { throw AssertionError("the platform died") })
            engine.release()
            letQueuedFreesRun(engine)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
        assertEquals(1, first.shadow().releases.get(), "control: the native release was reached once")
        assertEquals(0, engine.queuedFrees)
        assertNull(engine.livePlayer)
        assertTrue(seen.all { it is AssertionError }, "only the platform's own error may reach the handler: $seen")
    }

    private companion object {
        const val URL: String = "https://example.test/held-free-a7.mp3"
    }
}
