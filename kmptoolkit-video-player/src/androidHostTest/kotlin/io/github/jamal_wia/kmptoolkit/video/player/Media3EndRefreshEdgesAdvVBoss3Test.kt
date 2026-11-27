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
 * Unit V boss 3: calls that land between the Media3 engine's end handling (the playhead frozen, one refresh posted behind
 * the queued calls, D-38) and that posted refresh, and two such ends in a row.
 *
 * Contract sentences: `VideoPlaybackEngine` timing getters "return `0` when unknown" after `release()` (the D-34 sentence the
 * V2-2 fix keeps); docs/kmptoolkit-video-player/05-platform-notes.md, Android Threading, "a seek's target is the playhead from
 * the moment `seekTo` is called" and "The end of the source is the exception: it stops the playhead at once, and the snapshot
 * is refreshed as soon as those calls have run"; the engine class KDoc, "a poll is exact to within one refresh".
 *
 * Every end is reached with a call that ExoPlayer answers with no event (`setVolume(1f)` at volume 1) queued from another
 * thread ahead of the engine's listener, so the engine skips its own refresh and takes the D-38 branch. The call under test
 * is made from another thread by a listener added behind the engine's own, so it is counted after the engine posted its
 * refresh: it lands between the freeze and that refresh.
 */
@RunWith(AndroidJUnit4::class)
class Media3EndRefreshEdgesAdvVBoss3Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val source: VideoSource = VideoSource.Asset("clips/unknown-length.mp4")

    private class Rig {
        val thread: HandlerThread = HandlerThread("exo-advvb3").also { it.start() }
        val handler: Handler = Handler(thread.looper)
        private val ticking: MutableStateFlow<Boolean> = MutableStateFlow(true)
        private val ticker: Thread = thread(isDaemon = true, name = "advvb3-clock") {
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

        /** Holds the looper while [reads] runs on the test thread, so no refresh runs in between. */
        fun <T> withLooperHeld(reads: () -> T): T {
            val hold = CountDownLatch(1)
            val held = CountDownLatch(1)
            handler.post {
                held.countDown()
                hold.await(WAIT_S, TimeUnit.SECONDS)
            }
            try {
                assertTrue(held.await(WAIT_S, TimeUnit.SECONDS), "control: the looper was not held")
                return reads()
            } finally {
                hold.countDown()
            }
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

    /** Runs [call] on a thread of its own at every end ExoPlayer dispatches, and counts the ends it has seen. */
    private class AtEveryEnd(val call: (endIndex: Int) -> Unit) : Player.Listener {
        val ends: MutableStateFlow<Int> = MutableStateFlow(0)
        val firstEnd: CountDownLatch = CountDownLatch(1)
        val secondEnd: CountDownLatch = CountDownLatch(1)

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState != Player.STATE_ENDED) return
            val index: Int = ends.value
            val caller: Thread = thread(name = "advvb3-caller") { call(index) }
            caller.join(WAIT_S * 1_000L)
            if (caller.isAlive) fail("the call from another thread did not return")
            ends.value = index + 1
            if (index == 0) firstEnd.countDown() else secondEnd.countDown()
        }
    }

    private class Setup(val engine: Media3VideoEngine, val listener: RecordingEngineListener, val ahead: AtEveryEnd, val behind: AtEveryEnd)

    /**
     * An engine over a test ExoPlayer on [rig]'s looper, loaded with a 400 ms source of unknown length. [ahead] hears every end
     * before the engine (registered in the factory), [behind] after it (added on the looper after the load).
     */
    private fun setUp(rig: Rig, aheadCall: (Media3VideoEngine) -> Unit, behindCall: (Media3VideoEngine, Int) -> Unit): Setup {
        val engineRef: AtomicReference<Media3VideoEngine?> = AtomicReference(null)
        val player: AtomicReference<Player?> = AtomicReference(null)
        val ahead = AtEveryEnd { aheadCall(requireNotNull(engineRef.get())) }
        val behind = AtEveryEnd { index: Int -> behindCall(requireNotNull(engineRef.get()), index) }
        val engine = Media3VideoEngine(
            context = context,
            looper = rig.thread.looper,
            playerFactory = { playerContext: Context, looper: Looper ->
                TestExoPlayerBuilder(playerContext).setClock(Clock.DEFAULT).setLooper(looper).build().also { exo ->
                    player.set(exo)
                    exo.addListener(ahead)
                }
            },
            mediaSourceFactory = { _, _ -> unknownLength() },
        )
        engineRef.set(engine)
        val listener = RecordingEngineListener()
        engine.setListener(listener)
        runBlocking(Dispatchers.Default) { withTimeout(WAIT_S * 1_000L) { engine.load(source) } }
        assertEquals(0L, engine.durationMs(), "control: the source's length is unknown")
        rig.onLooper { requireNotNull(player.get()).addListener(behind) }
        return Setup(engine, listener, ahead, behind)
    }

    /**
     * Sentence: after `release()` the timing getters return 0. A release counted between the freeze and the posted refresh must
     * not be undone by that refresh or by the freeze: every getter reads 0, now and 10 s later.
     */
    @Test
    fun `a release made between the end's freeze and its posted refresh leaves every timing getter at zero`() {
        val rig = Rig()
        try {
            val setup: Setup = setUp(
                rig,
                aheadCall = { it.setVolume(1f) },
                behindCall = { engine: Media3VideoEngine, index: Int -> if (index == 0) engine.release() },
            )
            setup.engine.start()
            assertTrue(setup.behind.firstEnd.await(WAIT_S, TimeUnit.SECONDS), "control: the source never reached its end")
            rig.onLooper { }
            rig.onLooper { }
            assertEquals(1, rig.onLooper { setup.listener.completions.size }, "control: the end was reported once")
            val reads: List<Long> = rig.withLooperHeld {
                val early: List<Long> = listOf(setup.engine.positionMs(), setup.engine.durationMs(), setup.engine.bufferedPositionMs())
                ShadowSystemClock.advanceBy(Duration.ofSeconds(STAY_S))
                early + listOf(setup.engine.positionMs(), setup.engine.durationMs(), setup.engine.bufferedPositionMs())
            }
            assertEquals(List(6) { 0L }, reads, "after release() the timing getters must read 0 (position, duration, buffered; twice)")
            // And once the looper has run everything (the posted refreshes included).
            rig.onLooper { }
            rig.onLooper { }
            assertEquals(0L, setup.engine.positionMs(), "after release() and a drained looper the position must read 0")
            assertEquals(0L, setup.engine.positionMs(), "after release() and a drained looper the position must read 0 (again)")
            setup.engine.dispose()
        } finally {
            rig.close()
        }
    }

    /**
     * Sentence: a seek's target is the playhead from the moment it is called; the end is a stop. A seek counted between the
     * freeze and the posted refresh is the playhead the engine reports, while queued and once it has run, and it does not run
     * on with the clock (the end left ExoPlayer paused).
     */
    @Test
    fun `a seek made between the end's freeze and its posted refresh is the playhead and stays still`() {
        val rig = Rig()
        try {
            val setup: Setup = setUp(
                rig,
                aheadCall = { it.setVolume(1f) },
                behindCall = { engine: Media3VideoEngine, index: Int -> if (index == 0) engine.seekTo(TARGET_MS) },
            )
            val log: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
            rig.onLooper {
                requireNotNull(setup.engine.playerForSurface()).addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) { log += "state=$state" }
                    override fun onPlayWhenReadyChanged(pwr: Boolean, reason: Int) { log += "pwr=$pwr/$reason" }
                    override fun onPositionDiscontinuity(o: Player.PositionInfo, n: Player.PositionInfo, reason: Int) { log += "disc ${o.positionMs}->${n.positionMs} r=$reason" }
                    override fun onIsPlayingChanged(p: Boolean) { log += "playing=$p" }
                })
            }
            setup.engine.start()
            assertTrue(setup.behind.firstEnd.await(WAIT_S, TimeUnit.SECONDS), "control: the source never reached its end")
            // Let the seek settle in ExoPlayer (its discontinuity and READY reach the looper) before the clock is moved.
            var turns = 0
            while (!log.contains("state=${Player.STATE_READY}") || log.indexOfFirst { it.startsWith("disc") } < 0) {
                check(turns++ < MAX_TURNS) { "control: the seek never settled in ExoPlayer: $log" }
                rig.onLooper { }
            }
            rig.onLooper { }
            // Controls taken before the clock moves (the test ExoPlayer's fake renderers report a paused source ended once
            // its clock has jumped, which no real renderer does).
            val exact: Long = rig.onLooper { setup.engine.positionMs() }
            assertEquals(1, rig.onLooper { setup.listener.completions.size }, "control: the end was reported once; $log")
            val afterRun: Pair<Long, Long> = rig.withLooperHeld {
                val early: Long = setup.engine.positionMs()
                ShadowSystemClock.advanceBy(Duration.ofSeconds(STAY_S))
                early to setup.engine.positionMs()
            }
            assertTrue(exact in TARGET_MS..TARGET_MS + TOLERANCE_MS, "control: ExoPlayer stands at $exact after a seek to $TARGET_MS")
            for ((what: String, pair: Pair<Long, Long>) in listOf("once the seek had settled" to afterRun)) {
                assertTrue(
                    pair.first in TARGET_MS..TARGET_MS + TOLERANCE_MS && pair.second in TARGET_MS..TARGET_MS + TOLERANCE_MS,
                    "$what the playhead read from another thread was ${pair.first}, then ${pair.second} 10 s later, " +
                        "after a seek to $TARGET_MS made at the end",
                )
            }
            setup.engine.dispose()
        } finally {
            rig.close()
        }
    }

    /**
     * Sentence: the end stops the playhead at once and the snapshot is refreshed once the queued calls have run. Two ends in a
     * row, each with a no-event call queued ahead of the engine and another counted behind it (which suppresses the posted
     * refresh), each reported once, and after each the playhead does not run on.
     */
    @Test
    fun `two ends in a row each freeze the playhead and are each reported once`() {
        val rig = Rig()
        try {
            val setup: Setup = setUp(
                rig,
                aheadCall = { it.setVolume(1f) },
                behindCall = { engine: Media3VideoEngine, _: Int -> engine.setVolume(1f) },
            )
            setup.engine.start()
            assertTrue(setup.behind.firstEnd.await(WAIT_S, TimeUnit.SECONDS), "control: the source never reached its first end")
            rig.onLooper { }
            rig.onLooper { }
            val firstDrift: Long = rig.withLooperHeld {
                val early: Long = setup.engine.positionMs()
                ShadowSystemClock.advanceBy(Duration.ofSeconds(STAY_S))
                setup.engine.positionMs() - early
            }
            assertTrue(firstDrift <= TOLERANCE_MS, "after the first end the playhead ran on by $firstDrift ms")
            // Replay from the start, as the player's play() from Completed does, from another thread.
            setup.engine.seekTo(0L)
            setup.engine.start()
            assertTrue(setup.behind.secondEnd.await(WAIT_S, TimeUnit.SECONDS), "control: the source never reached its second end")
            rig.onLooper { }
            rig.onLooper { }
            val secondDrift: Long = rig.withLooperHeld {
                val early: Long = setup.engine.positionMs()
                ShadowSystemClock.advanceBy(Duration.ofSeconds(STAY_S))
                setup.engine.positionMs() - early
            }
            assertEquals(2, rig.onLooper { setup.listener.completions.size }, "each end must be reported once")
            assertEquals(2, setup.ahead.ends.value, "control: ExoPlayer ended twice")
            assertTrue(secondDrift <= TOLERANCE_MS, "after the second end the playhead ran on by $secondDrift ms")
            setup.engine.dispose()
        } finally {
            rig.close()
        }
    }

    /**
     * Sentence: "the snapshot is refreshed as soon as those calls have run" (05 Android Threading, the end of the source). With
     * one no-event call queued at the end, the first read from another thread once the looper has run it (and nothing else
     * has refreshed the snapshot since) is ExoPlayer's own playhead, not the extrapolation the end froze.
     */
    @Test
    fun `once the calls queued at the end have run the playhead read from another thread is ExoPlayer's own`() {
        val rig = Rig()
        try {
            val setup: Setup = setUp(rig, aheadCall = { it.setVolume(1f) }, behindCall = { _, _ -> })
            setup.engine.start()
            assertTrue(setup.behind.firstEnd.await(WAIT_S, TimeUnit.SECONDS), "control: the source never reached its end")
            rig.onLooper { }
            rig.onLooper { }
            val offThread: Long = rig.withLooperHeld { setup.engine.positionMs() }
            val exact: Long = rig.onLooper { setup.engine.positionMs() }
            assertEquals(1, rig.onLooper { setup.listener.completions.size }, "control: the end was reported once")
            assertTrue(
                kotlin.math.abs(offThread - exact) <= TOLERANCE_MS,
                "after the queued call ran the playhead read from another thread was $offThread, but ExoPlayer stands at $exact",
            )
            setup.engine.dispose()
        } finally {
            rig.close()
        }
    }

    /**
     * Sentence: after `release()` the timing getters return 0, from the moment it returns. A release counted between the
     * freeze and the posted refresh is read as 0 while its own reset is still queued behind that refresh (the looper is held
     * between the two), so the refresh must not put the released source's timing back.
     */
    @Test
    fun `a release made between the end's freeze and its posted refresh reads zero before its reset has run`() {
        val rig = Rig()
        val hold = CountDownLatch(1)
        val held = CountDownLatch(1)
        try {
            val setup: Setup = setUp(
                rig,
                aheadCall = { it.setVolume(1f) },
                behindCall = { engine: Media3VideoEngine, index: Int ->
                    if (index == 0) {
                        // Behind the engine's posted refresh, ahead of the release's reset.
                        rig.handler.post {
                            held.countDown()
                            hold.await(WAIT_S, TimeUnit.SECONDS)
                        }
                        engine.release()
                    }
                },
            )
            setup.engine.start()
            assertTrue(setup.behind.firstEnd.await(WAIT_S, TimeUnit.SECONDS), "control: the source never reached its end")
            val reads: List<Long>
            try {
                assertTrue(held.await(WAIT_S, TimeUnit.SECONDS), "control: the looper was not held between the refresh and the reset")
                reads = listOf(setup.engine.positionMs(), setup.engine.durationMs(), setup.engine.bufferedPositionMs())
            } finally {
                hold.countDown()
            }
            assertEquals(List(3) { 0L }, reads, "after release() returned the timing getters must read 0 (position, duration, buffered)")
            setup.engine.dispose()
        } finally {
            hold.countDown()
            rig.close()
        }
    }

    private companion object {
        const val WAIT_S: Long = 20L
        const val CONTENT_MS: Long = 400L
        const val STAY_S: Long = 10L
        const val TOLERANCE_MS: Long = 50L
        const val TARGET_MS: Long = 50L
        const val MAX_TURNS: Int = 2_000
    }
}
