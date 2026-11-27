package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
 * PLAN 5.4 / decision D-4 (a release during `prepareAsync` resumes the waiting load with a `CancellationException`) and
 * PlaybackEngine: "[load] honors cancellation"; 05-platform-notes.md (Android): "`load` never returns normally for a
 * source `release()` already freed". A `release()` that has cleared the engine's cell but not yet freed the handle,
 * landing before the load has registered its wait for `prepareAsync`, finds nobody to wake: the load then registers
 * itself, calls `prepareAsync` on a handle that is about to be freed, and waits for a callback that never comes.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA3ShadowMediaPlayer::class])
class MediaPlayerEngineLostWakeupSuspectAdvA3Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: CopyOnWriteArrayList<MediaPlayer> = CopyOnWriteArrayList()
    private val opener: ScriptedOpener = ScriptedOpener(ContextSourceOpener(context))
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context, opener)
    private val gates: CopyOnWriteArrayList<OpenGate> = CopyOnWriteArrayList()

    @Before
    fun setUp() {
        AdvA3ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.add(player) }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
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
    fun `a release that cleared the cell before the load registered its wait still ends the load`() = runBlocking {
        AdvA3ShadowMediaPlayer.manualPrepare.set(true)
        val dispatcher = ManualDispatcher()
        val scope = CoroutineScope(dispatcher + SupervisorJob())
        val gate = OpenGate()
        gates.add(gate)
        opener.parkNextAfter(gate)
        val ended = CompletableDeferred<Throwable?>()
        scope.launch { ended.complete(runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull()) }
        try {
            dispatcher.runQueued() // the load runs up to the open
            assertTrue(gate.entered.await(10, TimeUnit.SECONDS), "the open never started")

            val parked = CountDownLatch(1)
            val letGo = CountDownLatch(1)
            // release() runs this inside its first detach, after it cleared the cell and before it frees the handle.
            AdvA3ShadowMediaPlayer.detachHook.set(Runnable {
                parked.countDown()
                check(letGo.await(30, TimeUnit.SECONDS)) { "the parked release was never let go" }
            })
            gate.open()
            pumpLooperUntil("the open to publish its handle") { engine.livePlayer != null }

            // The load coroutine was resumed on the manual dispatcher but has not run since: it has not registered its wait.
            val releaser: Thread = thread(name = "adv-a3-release") { engine.release() }
            assertTrue(parked.await(10, TimeUnit.SECONDS), "release() never reached its detach")
            assertNull(engine.livePlayer, "control: release() has cleared the cell")
            assertEquals(0, created.single().shadow().releases.get(), "control: the handle is not freed yet")

            dispatcher.runQueued() // now the load registers its wait and calls prepareAsync
            letGo.countDown()
            releaser.join(20_000L)
            check(releaser.state == Thread.State.TERMINATED) { "the releasing thread hung" }
            dispatcher.runQueued()

            pumpLooperUntil("the engine's IO thread to free the handle") { created.single().shadow().releases.get() >= 1 }
            letQueuedFreesRun(engine)
            assertEquals(1, created.single().shadow().releases.get(), "control: release() freed the handle once")
            assertTrue(
                ended.isCompleted,
                "the load is still waiting for a prepared callback of a handle that release() already freed",
            )
            val failure: Throwable? = ended.await()
            assertTrue(failure is kotlinx.coroutines.CancellationException, "ended with $failure")
        } finally {
            scope.cancel()
            dispatcher.runQueued()
        }
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a3-wakeup.mp3"
    }
}
