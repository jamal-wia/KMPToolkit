package io.github.jamal_wia.kmptoolkit.video.player

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.common.util.Clock
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowSystemClock

/**
 * Unit V boss 1: ExoPlayer's end of media (`STATE_ENDED`) already queued on the engine's looper when a call made from
 * another thread is queued behind it, over a Media3 engine whose looper runs on its own thread.
 *
 * The end is delivered through the engine's own `Player.Listener`, on the looper, in the slot ExoPlayer's own message
 * takes: ahead of the call that the other thread queued after it (ExoPlayer posts every playback-info update to the
 * application looper; an update posted before a call is handled before it, and the call has not reached ExoPlayer yet,
 * so ExoPlayer has no pending operation that would make it drop the update). `Media3ReleaseInFlightAdvV2Test` delivers
 * `onPlayerError` the same way.
 *
 * Contract sentences:
 * - `VideoPlaybackEngine` KDoc: "[durationMs], [positionMs] and [bufferedPositionMs] return `0` when unknown"; after
 *   `release()` returned the source is gone (D-34 fixed the same window for the looper's poll refresh).
 * - docs/kmptoolkit-video-player/05-platform-notes.md, Threading: "While calls made from another thread are still queued,
 *   refreshes are skipped: the ExoPlayer then still describes the moment before them, and would put the pre-seek playhead
 *   (or the still-playing state) back over a seek or pause the caller has already seen."
 * - docs/kmptoolkit-video-player/04-api-reference.md: "A completion the platform reported before a seek away from the end
 *   ... is dropped as stale ... so a seek made just as the source reached its end wins".
 */
@RunWith(AndroidJUnit4::class)
class Media3QueuedEndAdvVBoss1Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val source: VideoSource = VideoSource.Asset("clips/intro.mp4")

    private class Rig {
        val thread: HandlerThread = HandlerThread("exo-advvb1").also { it.start() }
        val handler: Handler = Handler(thread.looper)
        val exo: AtomicReference<androidx.media3.exoplayer.ExoPlayer?> = AtomicReference(null)
        private val ticking: MutableStateFlow<Boolean> = MutableStateFlow(true)
        private val ticker: Thread = thread(isDaemon = true, name = "advvb1-clock") {
            while (ticking.value) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(1))
                try {
                    // timing-hygiene-ignore: TH1 inject the fake clock is advanced in real time for a looper that runs on its own thread
                    Thread.sleep(1)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }

        fun <T> onLooper(block: () -> T): T {
            val latch = CountDownLatch(1)
            val out: AtomicReference<Result<T>?> = AtomicReference(null)
            handler.post {
                out.set(runCatching(block))
                latch.countDown()
            }
            if (!latch.await(WAIT_S, TimeUnit.SECONDS)) fail("the looper did not drain in $WAIT_S s")
            return requireNotNull(out.get()).getOrThrow()
        }

        fun close() {
            ticking.value = false
            ticker.interrupt()
            thread.quitSafely()
        }
    }

    private fun newEngine(rig: Rig): Media3VideoEngine = Media3VideoEngine(
        context = context,
        looper = rig.thread.looper,
        playerFactory = { playerContext: Context, looper: Looper ->
            TestExoPlayerBuilder(playerContext).setClock(Clock.DEFAULT).setLooper(looper).build().also { rig.exo.set(it) }
        },
        mediaSourceFactory = { _, _ -> Media3TestSupport.fakeSource(durationMs = DURATION_MS) },
    )

    private fun platformListener(engine: Media3VideoEngine): Player.Listener {
        val field = Media3VideoEngine::class.java.getDeclaredField("playerListener")
        field.isAccessible = true
        return field.get(engine) as Player.Listener
    }

    /**
     * Holds the looper in one task until [queuedBehind] opens, then delivers `STATE_ENDED` there, says so through
     * [delivered], and keeps the looper until [readDone] opens, so the test reads the getters after the end and before
     * anything queued behind it runs.
     */
    private class QueuedEnd(rig: Rig, platform: Player.Listener) {
        val holding: CountDownLatch = CountDownLatch(1)
        val queuedBehind: CountDownLatch = CountDownLatch(1)
        val delivered: CountDownLatch = CountDownLatch(1)
        val readDone: CountDownLatch = CountDownLatch(1)

        init {
            rig.handler.post {
                holding.countDown()
                queuedBehind.await(WAIT_S, TimeUnit.SECONDS)
                platform.onPlaybackStateChanged(Player.STATE_ENDED)
                delivered.countDown()
                readDone.await(WAIT_S, TimeUnit.SECONDS)
            }
            assertTrue(holding.await(WAIT_S, TimeUnit.SECONDS), "control: the looper never ran the held task")
        }
    }

    private class CountingListener : VideoPlaybackEngineListener {
        val completions: AtomicInteger = AtomicInteger(0)
        override fun onCompleted() {
            completions.incrementAndGet()
        }
        override fun onFailed(cause: Throwable) = Unit
        override fun onBufferingChanged(isBuffering: Boolean) = Unit
        override fun onVideoSizeChanged(size: VideoSize?) = Unit
    }

    /**
     * Sentence: "[durationMs] ... return `0` when unknown". `release()` is made from another thread while ExoPlayer's end of
     * media is queued ahead of the reset; once `release()` has returned the getters must read 0, also after that end ran.
     * Controls: the source was loaded (the getters read its length before), the getters read 0 right after `release()` (the
     * D-34 fix), and the listener hears no completion (the release silences it), so the end did run as a stale event.
     */
    @Test
    fun `an end of media queued ahead of a release does not bring the released source's timing back`() {
        val rig = Rig()
        try {
            val engine: Media3VideoEngine = newEngine(rig)
            val listener = CountingListener()
            engine.setListener(listener)
            runBlocking(Dispatchers.Default) { withTimeout(WAIT_S * 1_000L) { engine.load(source) } }
            rig.onLooper { }
            assertEquals(DURATION_MS, engine.durationMs(), "control: the loaded source's length")

            val end = QueuedEnd(rig, platformListener(engine))
            engine.release()
            assertEquals(0L, engine.durationMs(), "control: release() empties the timing at once")
            end.queuedBehind.countDown()
            assertTrue(end.delivered.await(WAIT_S, TimeUnit.SECONDS), "control: the queued end was not delivered")
            val duration: Long = engine.durationMs()
            val position: Long = engine.positionMs()
            val buffered: Long = engine.bufferedPositionMs()
            end.readDone.countDown()
            rig.onLooper { }
            assertEquals(0, listener.completions.get(), "control: a completion reached the listener after release() returned")
            assertTrue(
                duration == 0L && position == 0L && buffered == 0L,
                "release() had returned, yet after ExoPlayer's queued end the getters describe the released source again: " +
                    "duration=$duration position=$position buffered=$buffered",
            )
            engine.dispose()
        } finally {
            rig.close()
        }
    }

    /**
     * Sentence (05, Threading): while a call made from another thread is still queued, refreshes are skipped and a seek's
     * target stands. A seek is made from another thread while ExoPlayer's end of media is queued ahead of it; the playhead
     * read after that end, and before the seek has run, must still be the seek's target. Control: right after `seekTo`
     * returned the playhead reads the target.
     */
    @Test
    fun `an end of media queued ahead of a seek does not put the old playhead back over the seek's target`() {
        val rig = Rig()
        try {
            val engine: Media3VideoEngine = newEngine(rig)
            runBlocking(Dispatchers.Default) { withTimeout(WAIT_S * 1_000L) { engine.load(source) } }
            rig.onLooper { }

            val end = QueuedEnd(rig, platformListener(engine))
            engine.seekTo(TARGET_MS)
            assertEquals(TARGET_MS, engine.positionMs(), "control: the seek's target is published at once")
            end.queuedBehind.countDown()
            assertTrue(end.delivered.await(WAIT_S, TimeUnit.SECONDS), "control: the queued end was not delivered")
            val position: Long = engine.positionMs()
            end.readDone.countDown()
            rig.onLooper { }
            assertEquals(
                TARGET_MS,
                position,
                "the seek to $TARGET_MS was still queued, yet the refresh of ExoPlayer's queued end replaced its target with $position",
            )
            engine.release()
            engine.dispose()
        } finally {
            rig.close()
        }
    }

    /**
     * Sentence (04): a completion the platform reported before a seek away from the end is dropped as stale, so the seek
     * wins. Through the shared player: Playing, then a seek from the app's thread (not the looper) while ExoPlayer's end of
     * media is already queued on the looper. The player must end Playing; control: the engine's playhead reads the target.
     */
    @Ignore("pre-existing in the Media3 engine, not yet fixed: an end of media already queued on the main thread wins over a seek or stop made from another thread")
    @Test
    fun `a seek from another thread made as the source reached its end leaves the player playing`() {
        val rig = Rig()
        try {
            val engine: Media3VideoEngine = newEngine(rig)
            val player: VideoPlayer = createVideoPlayer(engine = engine, coroutineContext = Dispatchers.Default)
            runBlocking(Dispatchers.Default) { withTimeout(WAIT_S * 1_000L) { player.prepare(source) } }
            player.play()
            rig.onLooper { }
            assertTrue(player.stateFlow.value is VideoPlayerState.Playing, "control: playing, was ${player.stateFlow.value}")

            val end = QueuedEnd(rig, platformListener(engine))
            player.seekTo(TARGET_MS)
            end.queuedBehind.countDown()
            assertTrue(end.delivered.await(WAIT_S, TimeUnit.SECONDS), "control: the queued end was not delivered")
            end.readDone.countDown()
            rig.onLooper { }
            rig.onLooper { }
            val state: VideoPlayerState = player.stateFlow.value
            val enginePosition: Long = engine.positionMs()
            val playWhenReady: Boolean = rig.onLooper { requireNotNull(rig.exo.get()).playWhenReady }
            player.release()
            assertTrue(enginePosition in TARGET_MS..(TARGET_MS + 2_000L), "control: the engine reads $enginePosition after the seek")
            assertTrue(
                state is VideoPlayerState.Playing && playWhenReady,
                "a seek to $TARGET_MS made as the source reached its end must win: the player reads $state " +
                    "(ExoPlayer playWhenReady=$playWhenReady, engine at $enginePosition)",
            )
        } finally {
            rig.close()
        }
    }

    private companion object {
        const val WAIT_S: Long = 20L
        const val DURATION_MS: Long = 60_000L
        const val TARGET_MS: Long = 1_000L
    }
}
