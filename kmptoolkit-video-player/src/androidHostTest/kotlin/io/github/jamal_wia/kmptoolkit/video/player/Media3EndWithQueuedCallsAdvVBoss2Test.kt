package io.github.jamal_wia.kmptoolkit.video.player

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.Clock
import androidx.media3.exoplayer.drm.DrmSessionManager
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.test.utils.FakeMediaPeriod
import androidx.media3.test.utils.FakeMediaSource
import androidx.media3.test.utils.FakeTimeline
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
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
 * Unit V boss 2: the edge of the D-37 change (the end-of-media handler refreshes the timing snapshot only when no call is
 * queued), the cases that hold: a call made from another thread is queued when ExoPlayer's natural end is handled.
 * A queued `pause()` publishes a frozen playhead of its own, so the snapshot the end leaves in place does not move on;
 * and through the player a relative seek from `Completed` steps inside the length the end gave the source.
 *
 * The source is of unknown length (a window without duration, samples for 400 ms), so the extrapolation is not clamped:
 * the case `Completed` itself treats specially ("A source of unknown length that played to its end has a length now:
 * where it ended").
 *
 * Contract sentences:
 * - `VideoPlaybackEngine` KDoc: "[positionMs] ... return `0` when unknown"; the engine class KDoc: "a poll is exact to
 *   within one refresh, not one poll interval, late"; docs/kmptoolkit-video-player/05-platform-notes.md (Threading): the
 *   snapshot skips refreshes only "while calls made from another thread are still queued".
 * - The core (`EngineVideoPlayer.seekBackward`) steps from `engine.positionMs()`; a relative skip of an unknown-length
 *   source is not clamped by a duration, so the stale playhead becomes the target.
 *
 * The call is made from another thread while ExoPlayer's end is being dispatched on the looper, before the engine's own
 * listener has handled it (a `Player.Listener` registered ahead of the engine's): the call is then counted and queued
 * exactly as one made while the end waits on the looper.
 */
@RunWith(AndroidJUnit4::class)
class Media3EndWithQueuedCallsAdvVBoss2Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val source: VideoSource = VideoSource.Asset("clips/unknown-length.mp4")

    private class Rig {
        val thread: HandlerThread = HandlerThread("exo-advvb2").also { it.start() }
        val handler: Handler = Handler(thread.looper)
        private val ticking: MutableStateFlow<Boolean> = MutableStateFlow(true)
        private val ticker: Thread = thread(isDaemon = true, name = "advvb2-clock") {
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

    private fun unknownLength(): MediaSource = FakeMediaSource(
        FakeTimeline(
            FakeTimeline.TimelineWindowDefinition(
                /* isSeekable = */ true,
                /* isDynamic = */ false,
                /* durationUs = */ C.TIME_UNSET,
            ),
        ),
        DrmSessionManager.DRM_UNSUPPORTED,
        FakeMediaPeriod.TrackDataFactory.samplesWithRateDurationAndKeyframeInterval(
            /* initialSampleTimeUs = */ 0L,
            /* sampleRate = */ 30f,
            /* durationUs = */ CONTENT_MS * 1_000L,
            /* keyFrameInterval = */ 1,
        ),
        Media3TestSupport.anamorphicVideo,
    )

    /**
     * Runs [call] on a thread of its own the moment ExoPlayer dispatches its end on the looper, ahead of the engine's
     * listener, and opens [ended] once that thread has returned.
     */
    private class AtTheEnd(val call: () -> Unit) : Player.Listener {
        val ended: CountDownLatch = CountDownLatch(1)
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState != Player.STATE_ENDED || ended.count == 0L) return
            val caller: Thread = thread(name = "advvb2-caller") { call() }
            caller.join(WAIT_S * 1_000L)
            if (caller.isAlive) fail("the call from another thread did not return")
            ended.countDown()
        }
    }

    private fun newEngine(rig: Rig, trigger: AtomicReference<AtTheEnd?>): Media3VideoEngine = Media3VideoEngine(
        context = context,
        looper = rig.thread.looper,
        playerFactory = { playerContext: Context, looper: Looper ->
            TestExoPlayerBuilder(playerContext).setClock(Clock.DEFAULT).setLooper(looper).build().also { exo ->
                // Registered before the engine adds its own listener, so it hears the end first.
                exo.addListener(
                    object : Player.Listener {
                        override fun onPlaybackStateChanged(playbackState: Int) {
                            trigger.get()?.onPlaybackStateChanged(playbackState)
                        }
                    },
                )
            }
        },
        mediaSourceFactory = { _, _ -> unknownLength() },
    )

    /**
     * Sentence: the snapshot skips refreshes only while calls are queued, and a poll is exact to within one refresh. A
     * `pause()` from another thread queued at the end publishes a frozen playhead itself, so after the end and the pause
     * the playhead read from another thread stays where ExoPlayer stands, however long after. Control: the exact playhead
     * read on the looper right after.
     */
    @Test
    fun `after an end with a pause queued the playhead read from another thread stays at the end`() {
        val rig = Rig()
        val trigger: AtomicReference<AtTheEnd?> = AtomicReference(null)
        try {
            val engine: Media3VideoEngine = newEngine(rig, trigger)
            val listener = RecordingEngineListener()
            engine.setListener(listener)
            runBlocking(Dispatchers.Default) { withTimeout(WAIT_S * 1_000L) { engine.load(source) } }
            assertEquals(0L, engine.durationMs(), "control: the source's length is unknown")
            val atTheEnd = AtTheEnd { engine.pause() }
            trigger.set(atTheEnd)
            engine.start()
            assertTrue(atTheEnd.ended.await(WAIT_S, TimeUnit.SECONDS), "control: the source never reached its end")
            rig.onLooper { }
            rig.onLooper { }
            val completions: Int = rig.onLooper { listener.completions.size }
            assertEquals(1, completions, "control: the end was reported once")
            ShadowSystemClock.advanceBy(Duration.ofSeconds(STAY_S))
            val read: Long = engine.positionMs() // from the test thread: answered from the snapshot
            rig.onLooper { }
            val exact: Long = rig.onLooper { engine.positionMs() }
            assertTrue(
                read <= exact + TOLERANCE_MS,
                "$STAY_S s after the end the playhead read from another thread is $read ms, but ExoPlayer stands at $exact ms",
            )
            engine.dispose()
        } finally {
            rig.close()
        }
    }

    /**
     * The same through the player: Completed on an unknown-length source, a while later `seekBackward(1000)` from another
     * thread. The core steps from the engine's playhead, which must be where the source ended, so the target cannot lie
     * beyond the end. Control: the player reached `Completed`.
     */
    @Test
    fun `a seek backward from Completed on an unknown-length source does not land beyond its end`() {
        val rig = Rig()
        val trigger: AtomicReference<AtTheEnd?> = AtomicReference(null)
        try {
            val engine: Media3VideoEngine = newEngine(rig, trigger)
            val player: VideoPlayer = createVideoPlayer(engine = engine, coroutineContext = Dispatchers.Default)
            try {
                runBlocking(Dispatchers.Default) { withTimeout(WAIT_S * 1_000L) { player.prepare(source) } }
                val atTheEnd = AtTheEnd { player.setVolume(1f) } // the volume it already has
                trigger.set(atTheEnd)
                player.play()
                assertTrue(atTheEnd.ended.await(WAIT_S, TimeUnit.SECONDS), "control: the source never reached its end")
                rig.onLooper { }
                rig.onLooper { }
                val completed: VideoPlayerState = player.stateFlow.value
                assertTrue(completed is VideoPlayerState.Completed, "control: the player reads $completed")
                ShadowSystemClock.advanceBy(Duration.ofSeconds(STAY_S))
                player.seekBackward(1_000L)
                val target: Long = player.playbackPositionFlow.value
                rig.onLooper { }
                val end: Long = rig.onLooper { engine.positionMs() }
                assertTrue(
                    target <= end,
                    "seekBackward(1000) $STAY_S s after Completed(${(completed as VideoPlayerState.Completed).duration}) " +
                        "went to $target ms, beyond the source's end at $end ms",
                )
            } finally {
                player.release()
            }
        } finally {
            rig.close()
        }
    }

    private companion object {
        const val WAIT_S: Long = 20L
        const val CONTENT_MS: Long = 400L
        const val STAY_S: Long = 10L
        const val TOLERANCE_MS: Long = 500L
    }
}
