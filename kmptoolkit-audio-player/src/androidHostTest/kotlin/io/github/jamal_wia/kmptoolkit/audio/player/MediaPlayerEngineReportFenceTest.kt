package io.github.jamal_wia.kmptoolkit.audio.player

import android.content.Context
import android.media.MediaPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource

/**
 * The reporting-side fence of [MediaPlayerEngine] (PLAN 3.2.2: no listener call after `release()` returns, a running one
 * has returned before): platform callbacks the platform had already dequeued are delivered from real threads while the
 * engine is released, and no listener call may begin after the release returned. Uses the callback-capturing shadow of
 * the breaker round; the deterministic parked-listener form lives in `MediaPlayerEngineBreakerR1Test`.
 */
@RunWith(AndroidJUnit4::class)
@Config(shadows = [BreakerR1ShadowMediaPlayer::class])
class MediaPlayerEngineReportFenceTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val created: MutableList<MediaPlayer> = java.util.Collections.synchronizedList(mutableListOf())

    @Before
    fun setUp() {
        ShadowMediaPlayer.setCreateListener { player: MediaPlayer, _: ShadowMediaPlayer -> created += player }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(URL), ShadowMediaPlayer.MediaInfo(10_000, 0))
    }

    @After
    fun tearDown() {
        ShadowMediaPlayer.setCreateListener(null)
    }

    private class LateCallListener(private val releaseReturned: AtomicBoolean) : PlaybackEngineListener {
        val total: AtomicInteger = AtomicInteger()
        val afterRelease: AtomicInteger = AtomicInteger()
        private fun note() {
            total.incrementAndGet()
            if (releaseReturned.get()) afterRelease.incrementAndGet()
        }
        override fun onCompleted() = note()
        override fun onFailed(cause: Throwable) = note()
        override fun onBufferingChanged(isBuffering: Boolean) = note()
    }

    @Test
    fun `no listener call begins after release returned however callbacks race it`() = runTest(timeout = 120.seconds) {
        var totalCalls = 0
        repeat(ROUNDS) { round: Int ->
            created.clear()
            val engine = MediaPlayerEngine(context)
            val releaseReturned = AtomicBoolean(false)
            val listener = LateCallListener(releaseReturned)
            engine.setListener(listener)
            val loading: Job = launch { engine.load(AudioSource.Remote(URL)) }
            pumpLooperUntil("round $round load") { loading.isCompleted }
            val shadow: BreakerR1ShadowMediaPlayer = Shadow.extract(created.single())
            val info = assertNotNull(shadow.lastInfo)
            val completion = assertNotNull(shadow.lastCompletion)
            val error = assertNotNull(shadow.lastError)
            val player: MediaPlayer = created.single()

            val stop = AtomicBoolean(false)
            val started = AtomicInteger()
            val deliverers = List(3) { index: Int ->
                thread(name = "fence-deliverer-$index") {
                    started.incrementAndGet()
                    while (!stop.get()) {
                        info.onInfo(player, MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
                        completion.onCompletion(player)
                        error.onError(player, 1, 0)
                    }
                }
            }
            pumpLooperUntil("round $round deliverers started") { started.get() == deliverers.size }
            pumpLooperUntil("round $round a callback reached the listener") { listener.total.get() > 0 }
            engine.release()
            releaseReturned.set(true)
            // Keep delivering for a while after the release so late calls have the chance to show.
            repeat(LATE_WINDOW_YIELDS) { Thread.yield() }
            stop.set(true)
            deliverers.forEach { it.join(10_000L) }
            totalCalls += listener.total.get()

            assertEquals(0, listener.afterRelease.get(), "round $round: a listener call began after release() returned")
            pumpLooperUntil("the engine's IO thread to free the handle") { shadow.releases.get() >= 1 }
            letQueuedFreesRun(engine)
            assertEquals(1, shadow.releases.get(), "round $round: the handle must be released exactly once")
        }
        // The attack is only meaningful if callbacks did reach the listener while the engine was live.
        assertTrue(totalCalls > 0, "no callback ever reached the listener")
    }

    @Test
    fun `release from inside a callback does not deadlock and a later callback is dropped`() = runTest(timeout = 120.seconds) {
        val engine = MediaPlayerEngine(context)
        val calls = AtomicInteger()
        engine.setListener(object : PlaybackEngineListener {
            override fun onCompleted() { calls.incrementAndGet(); engine.release() }
            override fun onFailed(cause: Throwable) { calls.incrementAndGet() }
            override fun onBufferingChanged(isBuffering: Boolean) { calls.incrementAndGet() }
        })
        val loading: Job = launch { engine.load(AudioSource.Remote(URL)) }
        pumpLooperUntil("the load") { loading.isCompleted }
        val shadow: BreakerR1ShadowMediaPlayer = Shadow.extract(created.single())
        val completion = assertNotNull(shadow.lastCompletion)
        val info = assertNotNull(shadow.lastInfo)

        completion.onCompletion(created.single())
        info.onInfo(created.single(), MediaPlayer.MEDIA_INFO_BUFFERING_START, 0)
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertEquals(1, calls.get(), "the report after the in-callback release was not dropped")
        pumpLooperUntil("the engine's IO thread to free the handle") { shadow.releases.get() >= 1 }
        letQueuedFreesRun(engine)
        assertEquals(1, shadow.releases.get())
    }

    private companion object {
        const val URL: String = "https://example.test/fence.mp3"
        const val ROUNDS: Int = 1
        const val LATE_WINDOW_YIELDS: Int = 5_000
    }
}
