package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * The fixer's neighbours of the round 3 fixes. Decision D-4 and PlaybackEngine "[load] honors cancellation": a load
 * ended by a `release()` that landed before it registered its wait never touches the freed handle; a load that is
 * cancelled before it starts leaves the engine unloaded and starts no platform open.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA3ShadowMediaPlayer::class])
class MediaPlayerEngineWakeupFixAdvA3Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()
    private val opener: ScriptedOpener = ScriptedOpener(ContextSourceOpener(context))
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context, opener)
    private val gates: CopyOnWriteArrayList<OpenGate> = CopyOnWriteArrayList()

    @Before
    fun setUp() {
        AdvA3ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL_A), ShadowMediaPlayer.MediaInfo(10_000, 0))
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL_B), ShadowMediaPlayer.MediaInfo(4_000, 0))
    }

    @After
    fun tearDown() {
        gates.forEach { it.open() }
        AdvA3ShadowMediaPlayer.reset()
        engine.release()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA3ShadowMediaPlayer = Shadow.extract(this)

    @Test
    fun `a load ended before it began waiting never calls prepareAsync on the freed handle`() = runBlocking {
        AdvA3ShadowMediaPlayer.manualPrepare.set(true)
        val prepares = AtomicInteger()
        AdvA3ShadowMediaPlayer.prepareHook.set(Runnable { prepares.incrementAndGet() })
        val dispatcher = ManualDispatcher()
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val gate = OpenGate()
        gates.add(gate)
        opener.parkNextAfter(gate)
        val ended = CompletableDeferred<Throwable?>()
        scope.launch { ended.complete(runCatching { engine.load(AudioSource.Remote(URL_A)) }.exceptionOrNull()) }
        try {
            dispatcher.runQueued()
            assertTrue(gate.entered.await(10, TimeUnit.SECONDS), "the open never started")
            val parked = CountDownLatch(1)
            val letGo = CountDownLatch(1)
            AdvA3ShadowMediaPlayer.detachHook.set(Runnable {
                parked.countDown()
                check(letGo.await(30, TimeUnit.SECONDS)) { "the parked release was never let go" }
            })
            gate.open()
            pumpLooperUntil("the open to publish its handle") { engine.livePlayer != null }
            val releaser: Thread = thread(name = "adv-a3-fix-release") { engine.release() }
            assertTrue(parked.await(10, TimeUnit.SECONDS), "release() never reached its detach")

            dispatcher.runQueued()
            letGo.countDown()
            releaser.join(20_000L)
            check(releaser.state == Thread.State.TERMINATED) { "the releasing thread hung" }
            dispatcher.runQueued()

            assertTrue(ended.isCompleted, "the load is still parked")
            assertTrue(ended.await() is CancellationException, "ended with ${ended.await()}")
            assertEquals(0, prepares.get(), "the load must not prepare a handle release() already took")
            pumpLooperUntil("the engine's IO thread to free the handle") { created.single().shadow().releases.get() >= 1 }
            letQueuedFreesRun(engine)
            assertEquals(1, created.single().shadow().releases.get(), "the handle is freed exactly once")
            assertNull(engine.livePlayer)
        } finally {
            scope.cancel()
            dispatcher.runQueued()
        }
    }

    @Test
    fun `a load cancelled before it starts leaves the engine unloaded and starts no open`() = runBlocking {
        loadOnDefault(URL_A)
        val first: MediaPlayer = created.single()
        // If the cancelled load wrongly started an open, it would take this scripted failure instead of the wanted load.
        opener.failNext(IllegalStateException("scripted"))
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val ended = CompletableDeferred<Throwable?>()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            currentCoroutineContext().job.cancel()
            ended.complete(runCatching { engine.load(AudioSource.Remote(URL_B)) }.exceptionOrNull())
        }
        assertTrue(ended.await() is CancellationException, "the load must end cancelled")
        pumpLooperUntil("the engine's IO thread to free the handle") { first.shadow().releases.get() >= 1 }
        letQueuedFreesRun(engine)
        assertEquals(1, first.shadow().releases.get(), "the previous source is freed once")
        assertNull(engine.livePlayer)
        val wanted = scope.async { runCatching { engine.load(AudioSource.Remote(URL_B)) }.exceptionOrNull() }
        pumpLooperUntil("the wanted load") { wanted.isCompleted }
        val failure: Throwable? = wanted.await()
        assertTrue(failure is IllegalStateException && failure.message == "scripted", "the wanted load meets the scripted failure, got $failure")
        assertEquals(2, opener.opens.get(), "one open for the first load, one for the wanted one, none for the cancelled one")
        scope.cancel()
    }

    private suspend fun loadOnDefault(url: String) {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val loading = scope.async { runCatching { engine.load(AudioSource.Remote(url)) }.exceptionOrNull() }
            pumpLooperUntil("the load of $url") { loading.isCompleted }
            assertNull(loading.await())
        } finally {
            scope.cancel()
        }
    }

    private companion object {
        const val URL_A: String = "https://example.test/adv-a3-fix-a.mp3"
        const val URL_B: String = "https://example.test/adv-a3-fix-b.mp3"
    }
}
