package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * Competition unit A, round 9: a platform error that arrives after the load was cancelled but before the load coroutine
 * ran its clean-up. Contract sources: PlaybackEngine "[load] ... Cancelled, it leaves nothing loaded" and
 * PlaybackEngineListener.onFailed "Playback failed after loading succeeded" (a cancelled load never succeeded).
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [AdvA9ShadowMediaPlayer::class])
class MediaPlayerEngineCancelledErrorAdvA9Test {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private class Recorder : PlaybackEngineListener {
        val failures: CopyOnWriteArrayList<Throwable> = CopyOnWriteArrayList()
        override fun onCompleted() = Unit
        override fun onFailed(cause: Throwable) { failures += cause }
        override fun onBufferingChanged(isBuffering: Boolean) = Unit
    }

    @Before
    fun setUp() {
        AdvA9ShadowMediaPlayer.reset()
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        AdvA9ShadowMediaPlayer.reset()
    }

    @Test
    fun `an error between a cancellation and the load clean-up is not reported`() = runBlocking {
        val caller = ManualDispatcher()
        val engine = MediaPlayerEngine(context)
        val recorder = Recorder()
        engine.setListener(recorder)
        var prepareCalled = false
        AdvA9ShadowMediaPlayer.trace.set { name: String -> if (name == "prepareAsync") prepareCalled = true }
        val loading = CoroutineScope(caller).async { engine.load(AudioSource.Remote(URL)) }
        // The main looper is never idled after prepareAsync is seen, so the prepared callback stays queued.
        pumpCallerUntil(caller) { prepareCalled }
        val player: MediaPlayer = assertNotNull(engine.livePlayer, "control: the handle is published and waiting")
        val error: MediaPlayer.OnErrorListener = Shadow.extract<AdvA9ShadowMediaPlayer>(player).errors.last()
        loading.cancel()
        error.onError(player, 1, 2)
        assertEquals(0, recorder.failures.size, "a failure was reported for a cancelled load: ${recorder.failures}")
        caller.runQueued()
        assertNull(engine.livePlayer)
        letQueuedFreesRun(engine)
    }

    private fun pumpCallerUntil(caller: ManualDispatcher, condition: () -> Boolean) {
        // timing-hygiene-ignore: TH2 bound hang deadline of a wait for the engine's IO thread, never asserted as a time
        val deadline = kotlin.time.TimeSource.Monotonic.markNow() + 10.seconds
        while (!condition()) {
            caller.runQueued()
            check(!deadline.hasPassedNow()) { "the load never reached prepareAsync" }
            Thread.onSpinWait()
        }
    }

    private companion object {
        const val URL: String = "https://example.test/cancelled-error-a9.mp3"
    }
}
