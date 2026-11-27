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
 * Unit V boss 2 fix: the end of media with a call without a player event queued on each side of the engine's end
 * handling. The engine freezes the playhead at the end and posts one refresh; a second such call counted after that
 * refresh was posted suppresses it, so the freeze alone must keep the playhead from running on.
 *
 * Contract sentence: the engine class KDoc, "a poll is exact to within one refresh, not one poll interval, late", and
 * `VideoPlaybackEngine.positionMs`, which stands where playback stopped once it has ended.
 *
 * The first call is made from another thread ahead of the engine's listener, the second from another thread by a
 * listener added on the looper after the engine's own, so the second is counted after the engine posted its refresh.
 */
@RunWith(AndroidJUnit4::class)
class Media3EndFreezeAdvVBoss2FixTest {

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

    /**
     * Sentence: a poll is exact to within one refresh. With a no-event call queued before the end is handled and another
     * counted after the engine posted its refresh, the playhead read from another thread must not run on with the clock.
     * Controls: the length is unknown, the end is reported once, and the looper is held so no refresh can run between the
     * two reads.
     */
    @Test
    fun `after an end with a no-event call queued on each side of it the playhead does not run on`() {
        val rig = Rig()
        val first: AtomicReference<AtTheEnd?> = AtomicReference(null)
        val player: AtomicReference<Player?> = AtomicReference(null)
        try {
            val engine: Media3VideoEngine = Media3VideoEngine(
                context = context,
                looper = rig.thread.looper,
                playerFactory = { playerContext: Context, looper: Looper ->
                    TestExoPlayerBuilder(playerContext).setClock(Clock.DEFAULT).setLooper(looper).build().also { exo ->
                        player.set(exo)
                        // Registered before the engine adds its own listener, so it hears the end first.
                        exo.addListener(
                            object : Player.Listener {
                                override fun onPlaybackStateChanged(playbackState: Int) {
                                    first.get()?.onPlaybackStateChanged(playbackState)
                                }
                            },
                        )
                    }
                },
                mediaSourceFactory = { _, _ -> unknownLength() },
            )
            val listener = RecordingEngineListener()
            engine.setListener(listener)
            runBlocking(Dispatchers.Default) { withTimeout(WAIT_S * 1_000L) { engine.load(source) } }
            assertEquals(0L, engine.durationMs(), "control: the source's length is unknown")
            val before = AtTheEnd { engine.setVolume(1f) } // the volume it already has: ExoPlayer reports nothing
            val after = AtTheEnd { engine.setVolume(1f) }
            first.set(before)
            // Added on the looper after load, so it is behind the engine's own listener.
            rig.onLooper { requireNotNull(player.get()).addListener(after) }
            engine.start()
            assertTrue(before.ended.await(WAIT_S, TimeUnit.SECONDS), "control: the source never reached its end")
            assertTrue(after.ended.await(WAIT_S, TimeUnit.SECONDS), "control: the second call was never made")
            rig.onLooper { }
            rig.onLooper { }
            assertEquals(1, rig.onLooper { listener.completions.size }, "control: the end was reported once")
            val hold = CountDownLatch(1)
            val held = CountDownLatch(1)
            rig.handler.post {
                held.countDown()
                hold.await(WAIT_S, TimeUnit.SECONDS)
            }
            try {
                assertTrue(held.await(WAIT_S, TimeUnit.SECONDS), "control: the looper was not held")
                val firstRead: Long = engine.positionMs()
                ShadowSystemClock.advanceBy(Duration.ofSeconds(STAY_S))
                val secondRead: Long = engine.positionMs()
                assertTrue(
                    secondRead <= firstRead + TOLERANCE_MS,
                    "the playhead read from another thread ran on by ${secondRead - firstRead} ms after the end",
                )
            } finally {
                hold.countDown()
            }
            engine.dispose()
        } finally {
            rig.close()
        }
    }

    private companion object {
        const val WAIT_S: Long = 20L
        const val CONTENT_MS: Long = 400L
        const val STAY_S: Long = 10L
        const val TOLERANCE_MS: Long = 50L
    }
}
