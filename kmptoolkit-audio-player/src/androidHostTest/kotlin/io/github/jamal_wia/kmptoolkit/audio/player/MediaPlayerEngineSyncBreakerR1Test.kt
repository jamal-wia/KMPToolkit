package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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
 * Breaker round 1 of group sync-1 (ticket 7.0.0, the `@Volatile` replacement, plan row AP-2): attacks on the listener
 * of [MediaPlayerEngine], now a state cell written without a lock by `setListener` and read under the D-4 callback
 * lock by the platform callbacks. The contract ([PlaybackEngine.setListener]): the sink installed last receives the
 * asynchronous events, `null` detaches. The callback fence of `release()` is covered by `MediaPlayerEngineReportFenceTest`
 * and `MediaPlayerEngineBreakerR1Test`; these tests attack what the translation changed: a write from one thread must be
 * what a callback on another thread reads next (lost visibility), and a write of the value the cell already holds is
 * a no-op of the cell that must still leave delivery working (equal-value write).
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [BreakerR1ShadowMediaPlayer::class])
class MediaPlayerEngineSyncBreakerR1Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: MutableList<MediaPlayer> = Collections.synchronizedList(mutableListOf())
    private val engine: MediaPlayerEngine = MediaPlayerEngine(context)

    @Before
    fun setUp() {
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created += player }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        engine.release()
        ShadowMediaPlayer.setCreateListener(null)
    }

    /** Counts completions; a class without `equals`, so two instances are never equal. */
    private class CountingListener : PlaybackEngineListener {
        val completions: MutableStateFlow<Int> = MutableStateFlow(0)
        override fun onCompleted() {
            completions.update { it + 1 }
        }
        override fun onFailed(cause: Throwable) = Unit
        override fun onBufferingChanged(isBuffering: Boolean) = Unit
    }

    private suspend fun CoroutineScope.loadAndCaptureCompletion(): Pair<MediaPlayer, MediaPlayer.OnCompletionListener> {
        val loading: Job = launch { engine.load(AudioSource.Remote(URL)) }
        pumpLooperUntil("the load") { loading.isCompleted }
        val player: MediaPlayer = created.last()
        val shadow: BreakerR1ShadowMediaPlayer = Shadow.extract(player)
        return player to assertNotNull(shadow.lastCompletion, "the steady completion callback was installed")
    }

    private fun onThread(name: String, block: () -> Unit) {
        val worker: Thread = thread(name = name) { block() }
        worker.join(HANG_BOUND_MS)
        assertEquals(Thread.State.TERMINATED, worker.state, "$name hung")
    }

    /**
     * Defect class: lost visibility. Each round installs a fresh listener from one thread and delivers a completion
     * from another: only the listener installed last may hear it. Then `null` is written from the first thread and a
     * completion from the second must reach nobody. Red if a callback read a stale cell value.
     */
    @Test
    fun `the listener written on one thread is the one a callback on another thread reaches`() = runTest(timeout = 120.seconds) {
        val (player, completion) = loadAndCaptureCompletion()
        val listeners: MutableList<CountingListener> = mutableListOf()
        repeat(ROUNDS) { round: Int ->
            val current = CountingListener()
            listeners += current
            onThread("sync1-setter-$round") { engine.setListener(current) }
            onThread("sync1-deliverer-$round") { completion.onCompletion(player) }
            onThread("sync1-clearer-$round") { engine.setListener(null) }
            onThread("sync1-late-$round") { completion.onCompletion(player) }

            assertEquals(1, current.completions.value, "round $round: the installed listener heard ${current.completions.value}")
            listeners.dropLast(1).forEachIndexed { index: Int, earlier: CountingListener ->
                assertEquals(1, earlier.completions.value, "round $round: listener $index heard a later completion")
            }
        }
    }

    /**
     * Defect class: equal-value write. Writing the listener the cell already holds stores nothing; delivery must
     * still reach it exactly once per callback, and after `null` and the same instance again it must resume. Red if
     * the engine compared the setter's argument with the cell by identity or kept a second copy that went stale.
     */
    @Test
    fun `writing the same listener again keeps one delivery per callback and survives a detach in between`() =
        runTest(timeout = 120.seconds) {
            val (player, completion) = loadAndCaptureCompletion()
            val listener = CountingListener()

            engine.setListener(listener)
            engine.setListener(listener)
            completion.onCompletion(player)
            assertEquals(1, listener.completions.value, "one callback, one delivery")

            engine.setListener(null)
            completion.onCompletion(player)
            assertEquals(1, listener.completions.value, "detached: nothing delivered")

            onThread("sync1-reinstall") { engine.setListener(listener) }
            onThread("sync1-redeliver") { completion.onCompletion(player) }
            assertEquals(2, listener.completions.value, "the same instance installed again hears the next callback")

            engine.release()
            completion.onCompletion(player)
            assertEquals(2, listener.completions.value, "the release fence still holds with the listener installed")
            assertNull(engine.livePlayer)
        }

    private companion object {
        const val URL: String = "https://example.test/sync-1-breaker.mp3"
        const val ROUNDS: Int = 200
        const val HANG_BOUND_MS: Long = 10_000L
    }
}
