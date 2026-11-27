package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Adjacent coverage of the round 2 fixes (A2-1 to A2-3), on the same invariants rather than the breaker's one
 * interleaving:
 * - 05-platform-notes.md (Android): "`load` never returns normally for a source `release()` already freed", and the
 *   engine reports nothing for a load that ended that way;
 * - PlaybackEngine: release "must be idempotent and safe after a failed load", and the engine stays reusable;
 * - 05-platform-notes.md (Android): an abandoned open costs a thread, not the app's other IO.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA2ShadowMediaPlayer::class])
class MediaPlayerEngineFixAdvA2Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: MutableStateFlow<List<MediaPlayer>> = MutableStateFlow(emptyList())
    private val opener: ScriptedOpener = ScriptedOpener(ContextSourceOpener(context))
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context, opener)
    private val gates: MutableStateFlow<List<OpenGate>> = MutableStateFlow(emptyList())
    private val failures: MutableStateFlow<List<Throwable>> = MutableStateFlow(emptyList())

    @Before
    fun setUp() {
        AdvA2ShadowMediaPlayer.reset()
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created.update { it + player } }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
        engine.setListener(object : PlaybackEngineListener {
            override fun onCompleted() = Unit
            override fun onFailed(cause: Throwable) { failures.update { it + cause } }
            override fun onBufferingChanged(isBuffering: Boolean) = Unit
        })
    }

    @After
    fun tearDown() {
        gates.value.forEach { it.open() }
        AdvA2ShadowMediaPlayer.reset()
        engine.release()
        ShadowMediaPlayer.setCreateListener(null)
    }

    private fun MediaPlayer.shadow(): AdvA2ShadowMediaPlayer = Shadow.extract(this)

    private suspend fun loadOnce(): Throwable? = coroutineScope {
        val loading: Deferred<Throwable?> = async { runCatching { engine.load(AudioSource.Remote(URL)) }.exceptionOrNull() }
        pumpLooperUntil("the load") { loading.isCompleted }
        loading.await()
    }

    @Test
    fun `a load ended by a late release reports nothing and the engine loads the next source`() =
        runTest(timeout = 120.seconds) {
            AdvA2ShadowMediaPlayer.afterPreparedDetach.value = Runnable {
                val releaser: Thread = thread(name = "adv-a2-fix-release") { engine.release() }
                releaser.join(20_000L)
                check(releaser.state == Thread.State.TERMINATED) { "the releasing thread hung" }
            }
            val ended: Throwable? = loadOnce()
            assertNotNull(ended, "the load that a release freed must not return normally")
            assertTrue(ended is kotlinx.coroutines.CancellationException, "ended with $ended")
            assertNull(engine.livePlayer, "nothing is reachable after the release")
            pumpLooperUntil("the engine's IO thread to free the handle") { created.value.single().shadow().releases.value >= 1 }
            letQueuedFreesRun(engine)
            assertEquals(1, created.value.single().shadow().releases.value, "the freed handle is released once")
            assertTrue(failures.value.isEmpty(), "a load that ended by release reports no failure: ${failures.value}")

            // control: the hook was one-shot, so the next load of the same source works and leaves a live source
            assertNull(loadOnce(), "the engine must stay reusable")
            assertNotNull(engine.livePlayer)
            assertEquals(2, created.value.size)
            assertEquals(0, created.value[1].shadow().releases.value)
        }

    @Test
    fun `a platform that refuses to detach leaves the engine reusable and release idempotent`() =
        runTest(timeout = 120.seconds) {
            assertNull(loadOnce())
            AdvA2ShadowMediaPlayer.infoDetachFailure.value = IllegalStateException("MediaPlayer is in an invalid state")
            engine.release()
            assertNull(engine.livePlayer)
            pumpLooperUntil("the engine's IO thread to free the handle") { created.value.single().shadow().releases.value >= 1 }
            letQueuedFreesRun(engine)
            assertEquals(1, created.value.single().shadow().releases.value, "the handle is freed although detaching threw")
            engine.release()
            letQueuedFreesRun(engine)
            assertEquals(1, created.value.single().shadow().releases.value, "a second release frees nothing again (control)")
            AdvA2ShadowMediaPlayer.infoDetachFailure.value = null

            assertNull(loadOnce(), "the engine loads again after the failed detach")
            assertNotNull(engine.livePlayer)
            engine.release()
            pumpLooperUntil("the engine's IO thread to free the handle") { created.value[1].shadow().releases.value >= 1 }
            letQueuedFreesRun(engine)
            assertEquals(1, created.value[1].shadow().releases.value)
        }

    @Test
    fun `abandoned opens leave the apps own IO work and the next load running`() = runTest(timeout = 240.seconds) {
        coroutineScope {
            val abandoned: Int = maxOf(64, Runtime.getRuntime().availableProcessors()) + 2
            repeat(abandoned) {
                val gate = OpenGate()
                gates.update { it + gate }
                opener.parkNextBefore(gate)
                val loading: Job = launch(start = CoroutineStart.UNDISPATCHED) { engine.load(AudioSource.Remote(URL)) }
                // the open must have entered the platform before its load leaves: an open still queued is skipped (A4-1)
                pumpLooperUntil("the open entered the platform") { gate.entered.count == 0L }
                loading.cancelAndJoin()
            }
            // control: the opens really are parked in the platform at the same time
            pumpLooperUntil("the opens to park") { gates.value.count { it.entered.count == 0L } >= abandoned }
            val appWork: Deferred<Int> = async(Dispatchers.IO) { 42 }
            pumpLooperUntil("the app's own IO job", bound = 8.seconds) { appWork.isCompleted }
            assertEquals(42, appWork.await())
            assertNull(loadOnce())
            assertNotNull(engine.livePlayer)
        }
    }

    private companion object {
        const val URL: String = "https://example.test/adv-a2-fix.mp3"
    }
}
