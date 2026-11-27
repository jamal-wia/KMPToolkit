package io.github.jamal_wia.kmptoolkit.video.player

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.media3.common.util.Clock
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.core.app.ApplicationProvider
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random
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
 * Unit V boss 1: the natural form of the queued-end race, with no injected event. A short source plays to its real end on a
 * looper of its own while the app seeks away from the end from another thread at seeded moments around it.
 *
 * Contract: docs/kmptoolkit-video-player/04-api-reference.md, "A completion the platform reported before a seek away from
 * the end ... is dropped as stale ... so a seek made just as the source reached its end wins". A round where the player
 * ends `Completed` although the seek was made while it was `Playing` breaks it; a round where the source ended before the
 * seek (the player was already `Completed` when the seek was made) is not counted.
 */
@RunWith(AndroidJUnit4::class)
class Media3NaturalEndSeekStormAdvVBoss1Test {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Ignore("pre-existing in the Media3 engine, not yet fixed: an end of media already queued on the main thread wins over a seek or stop made from another thread")
    @Test
    fun `a seek made around the real end from another thread is never swallowed by the end`() {
        val thread = HandlerThread("exo-advvb1-natural").also { it.start() }
        val handler = Handler(thread.looper)
        val ticking = MutableStateFlow(true)
        val ticker: Thread = thread(isDaemon = true, name = "advvb1-natural-clock") {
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
        fun drain() {
            val latch = CountDownLatch(1)
            handler.post { latch.countDown() }
            if (!latch.await(WAIT_S, TimeUnit.SECONDS)) fail("the looper did not drain")
        }
        val engine = Media3VideoEngine(
            context = context,
            looper = thread.looper,
            playerFactory = { playerContext: Context, looper: Looper ->
                TestExoPlayerBuilder(playerContext).setClock(Clock.DEFAULT).setLooper(looper).build()
            },
            mediaSourceFactory = { _, _ -> Media3TestSupport.fakeSource(durationMs = DURATION_MS) },
        )
        val player: VideoPlayer = createVideoPlayer(engine = engine, coroutineContext = Dispatchers.Default)
        val random = Random(SEED)
        var swallowed = 0
        var sampled = 0
        var example = ""
        try {
            repeat(ROUNDS) { round: Int ->
                runBlocking(Dispatchers.Default) { withTimeout(WAIT_S * 1_000L) { player.prepare(VideoSource.Asset("clips/$round.mp4")) } }
                player.play()
                val lead: Long = random.nextLong(0L, LEAD_MS)
                // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
                val deadline: Long = System.nanoTime() + WAIT_S * 1_000_000_000L
                // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
                while (engine.positionMs() < DURATION_MS - lead && player.stateFlow.value is VideoPlayerState.Playing && System.nanoTime() < deadline) {
                    Thread.onSpinWait()
                }
                val before: VideoPlayerState = player.stateFlow.value
                player.seekTo(TARGET_MS)
                drain()
                drain()
                val after: VideoPlayerState = player.stateFlow.value
                if (before is VideoPlayerState.Playing) {
                    sampled++
                    if (after is VideoPlayerState.Completed) {
                        swallowed++
                        example = "round $round, lead $lead ms: Playing before the seek, $after after it (engine at ${engine.positionMs()})"
                    }
                }
            }
        } finally {
            player.release()
            ticking.value = false
            ticker.interrupt()
            thread.quitSafely()
        }
        assertTrue(sampled >= ROUNDS / 2, "control: only $sampled of $ROUNDS seeks were made while Playing (seed $SEED)")
        assertEquals(0, swallowed, "$swallowed of $sampled seeks made while Playing ended Completed (seed $SEED); e.g. $example")
    }

    /**
     * The natural form of the release case: `VideoPlaybackEngine` KDoc, "[durationMs] ... return `0` when unknown". The
     * engine is released from another thread at seeded moments around the real end; from the moment `release()` returns
     * until a marker posted after it has run on the looper, the getters are read in a loop and must read 0 every time.
     */
    @Test
    fun `the timing getters read zero after a release made around the real end`() {
        val thread = HandlerThread("exo-advvb1-natural-release").also { it.start() }
        val handler = Handler(thread.looper)
        val ticking = MutableStateFlow(true)
        val ticker: Thread = thread(isDaemon = true, name = "advvb1-natural-release-clock") {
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
        val engine = Media3VideoEngine(
            context = context,
            looper = thread.looper,
            playerFactory = { playerContext: Context, looper: Looper ->
                TestExoPlayerBuilder(playerContext).setClock(Clock.DEFAULT).setLooper(looper).build()
            },
            mediaSourceFactory = { _, _ -> Media3TestSupport.fakeSource(durationMs = DURATION_MS) },
        )
        val random = Random(SEED + 1)
        var stale = 0
        var example = ""
        try {
            repeat(ROUNDS) { round: Int ->
                runBlocking(Dispatchers.Default) { withTimeout(WAIT_S * 1_000L) { engine.load(VideoSource.Asset("clips/$round.mp4")) } }
                engine.start()
                val lead: Long = random.nextLong(0L, LEAD_MS)
                // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
                val deadline: Long = System.nanoTime() + WAIT_S * 1_000_000_000L
                // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
                while (engine.positionMs() < DURATION_MS - lead && System.nanoTime() < deadline) Thread.onSpinWait()
                engine.release()
                val marker = CountDownLatch(1)
                handler.post { marker.countDown() }
                var seen = ""
                while (marker.count != 0L) {
                    val duration: Long = engine.durationMs()
                    if (duration != 0L && seen.isEmpty()) seen = "duration=$duration position=${engine.positionMs()}"
                    // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
                    if (System.nanoTime() > deadline) fail("the looper did not run the marker")
                }
                if (seen.isNotEmpty()) {
                    stale++
                    example = "round $round, lead $lead ms: $seen"
                }
            }
        } finally {
            engine.dispose()
            ticking.value = false
            ticker.interrupt()
            thread.quitSafely()
        }
        assertEquals(0, stale, "$stale of $ROUNDS releases were followed by the released source's timing (seed ${SEED + 1}); e.g. $example")
    }

    private companion object {
        const val WAIT_S: Long = 20L
        const val DURATION_MS: Long = 400L
        const val TARGET_MS: Long = 100L
        const val LEAD_MS: Long = 25L
        const val ROUNDS: Int = 150
        const val SEED: Long = 20261127L
    }
}
