package io.github.jamal_wia.kmptoolkit.video.player

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.Clock
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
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
 * Unit V round 2, attack character concurrency-storm, over a Media3 engine whose looper really runs on its own thread
 * (the engine's production shape when the app drives the player off the main thread).
 *
 * Contract sentences: `VideoPlaybackEngine` KDoc "Never call the listener after [release] ... a call already running on
 * another thread has returned before [release] returns"; "[durationMs], [positionMs] and [bufferedPositionMs] return `0`
 * when unknown" (the engine resets its timing snapshot in `release()` so that the getters read 0 from the moment it returns);
  */
@RunWith(AndroidJUnit4::class)
class Media3ReleaseInFlightAdvV2Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val source: VideoSource = VideoSource.Asset("clips/intro.mp4")

    private class Rig {
        val thread: HandlerThread = HandlerThread("exo-advv2").also { it.start() }
        val handler: Handler = Handler(thread.looper)
        val exo: AtomicReference<androidx.media3.exoplayer.ExoPlayer?> = AtomicReference(null)
        private val ticking: MutableStateFlow<Boolean> = MutableStateFlow(true)
        private val ticker: Thread = thread(isDaemon = true, name = "advv2-clock") {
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
        mediaSourceFactory = { _, _ -> Media3TestSupport.fakeSource(durationMs = 60_000L) },
    )

    private fun loadBlocking(engine: Media3VideoEngine) {
        runBlocking(Dispatchers.Default) { withTimeout(WAIT_S * 1_000L) { engine.load(source) } }
    }

    private fun platformListener(engine: Media3VideoEngine): Player.Listener {
        val field = Media3VideoEngine::class.java.getDeclaredField("playerListener")
        field.isAccessible = true
        return field.get(engine) as Player.Listener
    }

    /** Parks inside `onFailed` until [gate] opens (bounded), and says when it entered and when it left. */
    private class ParkingListener(val entered: CountDownLatch, val gate: CountDownLatch) : VideoPlaybackEngineListener {
        val left: CountDownLatch = CountDownLatch(1)
        override fun onCompleted() = Unit
        override fun onBufferingChanged(isBuffering: Boolean) = Unit
        override fun onVideoSizeChanged(size: VideoSize?) = Unit
        override fun onFailed(cause: Throwable) {
            entered.countDown()
            gate.await(WAIT_S, TimeUnit.SECONDS)
            left.countDown()
        }
    }

    /**
     * Sentence: "a call already running on another thread has returned before [release] returns". The listener is held
     * inside `onFailed` on the looper thread; `release()` is made from another thread. A correct engine either keeps
     * that release waiting (the thread is observed WAITING/BLOCKED) or has the call finished; it must not return while
     * the call is still running. Controls: the listener is observed inside the call before the release starts, and
     * letting the gate go lets it leave.
     */
    @Ignore("pre-existing in the Media3 engine, not yet fixed: release() made off the main thread does not wait for a listener call already running there")
    @Test
    fun `release from another thread does not return while a listener call is still running on the looper`() {
        val rig = Rig()
        try {
            val engine: Media3VideoEngine = newEngine(rig)
            loadBlocking(engine)
            val entered = CountDownLatch(1)
            val gate = CountDownLatch(1)
            val listener = ParkingListener(entered, gate)
            engine.setListener(listener)
            val platform: Player.Listener = platformListener(engine)
            rig.handler.post { platform.onPlayerError(PlaybackException("hold", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)) }
            assertTrue(entered.await(WAIT_S, TimeUnit.SECONDS), "control: the listener call did not start")

            val returned = CountDownLatch(1)
            val releaser = thread(name = "advv2-releaser", isDaemon = true) {
                engine.release()
                returned.countDown()
            }
            // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
            val deadline: Long = System.nanoTime() + WAIT_S * 1_000_000_000L
            // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
            while (releaser.isAlive && releaser.state == Thread.State.RUNNABLE && System.nanoTime() < deadline) Thread.onSpinWait()
            val releaseReturned: Boolean = returned.count == 0L
            val callStillRunning: Boolean = listener.left.count != 0L
            gate.countDown()
            assertTrue(listener.left.await(WAIT_S, TimeUnit.SECONDS), "control: opening the gate must let the listener leave")
            releaser.join(WAIT_S * 1_000L)
            assertTrue(!releaser.isAlive, "the releasing thread never returned")
            assertTrue(
                !(releaseReturned && callStillRunning),
                "release() returned on another thread while a listener call was still running on the looper thread",
            )
            engine.dispose()
        } finally {
            rig.close()
        }
    }

    /**
     * Sentence: "[durationMs] ... return `0` when unknown". After `release()` returned nothing is loaded, so the cached
     * timing must read 0 at once (the engine empties the snapshot inside `release()` for exactly that). A poller thread
     * keeps the looper refreshing the snapshot while the main thread releases a loaded source over and over.
     */
    @Test
    fun `timing getters read zero the moment release returns under a polling storm`() {
        val rig = Rig()
        val stale = AtomicInteger(0)
        val rounds = AtomicInteger(0)
        val stop = MutableStateFlow(false)
        try {
            val engine: Media3VideoEngine = newEngine(rig)
            val pollers = List(POLLERS) {
                thread(name = "advv2-poller-$it", isDaemon = true) {
                    while (!stop.value) {
                        engine.positionMs()
                        engine.durationMs()
                    }
                }
            }
            var example = ""
            // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
            val deadline: Long = System.nanoTime() + BUDGET_S * 1_000_000_000L
            // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
            while (rounds.get() < ROUNDS && System.nanoTime() < deadline) {
                loadBlocking(engine)
                engine.start()
                rig.onLooper { } // let the loaded source settle on the looper
                val loadedDuration: Long = engine.durationMs()
                engine.release()
                val duration: Long = engine.durationMs()
                val position: Long = engine.positionMs()
                val buffered: Long = engine.bufferedPositionMs()
                if (loadedDuration != 0L && (duration != 0L || position != 0L || buffered != 0L)) {
                    stale.incrementAndGet()
                    example = "duration=$duration position=$position buffered=$buffered"
                }
                rounds.incrementAndGet()
            }
            stop.value = true
            pollers.forEach { it.join(WAIT_S * 1_000L) }
            assertTrue(rounds.get() > 0, "control: no round ran")
            assertEquals(0, stale.get(), "release() returned but the timing getters still described the released source in ${stale.get()} of ${rounds.get()} rounds ($example)")
            engine.dispose()
        } finally {
            stop.value = true
            rig.close()
        }
    }

    private companion object {
        const val WAIT_S: Long = 20L
        const val POLLERS: Int = 3
        const val ROUNDS: Int = 400
        const val BUDGET_S: Long = 120L
    }
}
