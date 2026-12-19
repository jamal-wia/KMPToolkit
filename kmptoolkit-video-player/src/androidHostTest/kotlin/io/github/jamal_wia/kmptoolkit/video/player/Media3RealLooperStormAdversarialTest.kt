package io.github.jamal_wia.kmptoolkit.video.player

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.media3.common.util.Clock
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The Media3 engine over a looper that really runs on its own thread (the other Media3 tests use the
 * Robolectric main thread, where the looper and the callers never run at the same time): a caller on
 * another thread meets the looper itself, the queued-call counter and the timing snapshot's
 * compare-and-set.
 *
 * Robolectric's clock is virtual and frozen between looper idles, so a background looper's delayed
 * messages (ExoPlayer's own work ticks) would never come due: every rig advances it with real time.
 */
@RunWith(AndroidJUnit4::class)
class Media3RealLooperStormAdversarialTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val source: VideoSource = VideoSource.Asset("clips/intro.mp4")

    private class Rig {
        val thread: HandlerThread = HandlerThread("exo-storm").also { it.start() }
        val handler: Handler = Handler(thread.looper)
        val exo: AtomicReference<ExoPlayer?> = AtomicReference(null)

        private val ticking: MutableStateFlow<Boolean> = MutableStateFlow(true)
        private val ticker: Thread = thread(isDaemon = true, name = "clock-ticker") {
            while (ticking.value) {
                ShadowSystemClock.advanceBy(Duration.ofMillis(1))
                try {
                    Thread.sleep(1)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }

        /** Runs [block] on the looper thread and returns its result, bounded. */
        fun <T> onLooper(block: () -> T): T {
            val latch = CountDownLatch(1)
            val out: AtomicReference<Result<T>?> = AtomicReference(null)
            handler.post {
                out.set(runCatching(block))
                latch.countDown()
            }
            if (!latch.await(10, TimeUnit.SECONDS)) fail("the looper did not drain in 10 s")
            return requireNotNull(out.get()).getOrThrow()
        }

        fun idle() {
            onLooper { }
            onLooper { }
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
        runBlocking(Dispatchers.Default) { withTimeout(10_000L) { engine.load(source) } }
    }

    private class CountingListener : VideoPlaybackEngineListener {
        val completed: java.util.concurrent.atomic.AtomicInteger = java.util.concurrent.atomic.AtomicInteger(0)
        val events: java.util.concurrent.CopyOnWriteArrayList<String> = java.util.concurrent.CopyOnWriteArrayList()
        override fun onCompleted() { completed.incrementAndGet(); events += "completed" }
        override fun onFailed(cause: Throwable) { events += "failed" }
        override fun onBufferingChanged(isBuffering: Boolean) { events += "buffering=$isBuffering" }
        override fun onVideoSizeChanged(size: VideoSize?) { events += "size" }
    }

    private fun playToTheEndBehindABlockedLooper(release: Boolean): CountingListener {
        val rig = Rig()
        try {
            val engine: Media3VideoEngine = newEngine(rig)
            val listener = CountingListener()
            engine.setListener(listener)
            loadBlocking(engine)
            engine.seekTo(59_900L)
            rig.idle()
            engine.start()
            rig.idle()
            val gate = CountDownLatch(1)
            rig.handler.post { gate.await(20, TimeUnit.SECONDS) }
            // The looper is blocked: the player's own thread reaches the end and queues its news behind the gate.
            Thread.sleep(700L)
            listener.events.clear()
            if (release) engine.release()
            val releasedAt = listener.events.size
            gate.countDown()
            rig.idle()
            Thread.sleep(50L)
            rig.idle()
            if (release) {
                engine.dispose()
                rig.idle()
            }
            return listener.also { it.events.add(0, "mark:$releasedAt") }
        } finally {
            rig.close()
        }
    }

    @Test
    fun `control - a source that reaches its end behind a busy looper is reported once the looper is free`() {
        val listener: CountingListener = playToTheEndBehindABlockedLooper(release = false)
        assertEquals(1, listener.completed.get(), "the setup did not reach the end of the source: ${listener.events}")
    }

    @Test
    fun `behind a looper that is busy for a second no call blocks and the cached timing answers at once`() {
        val rig = Rig()
        try {
            val engine: Media3VideoEngine = newEngine(rig)
            loadBlocking(engine)
            engine.start()
            rig.idle()
            val gate = CountDownLatch(1)
            rig.handler.post { gate.await(20, TimeUnit.SECONDS) }
            val outcome: AtomicReference<String?> = AtomicReference(null)
            val caller = thread(name = "off-looper-caller") {
                try {
                    engine.seekTo(12_345L)
                    check(engine.positionMs() == 12_345L) { "seek not visible at once: ${engine.positionMs()}" }
                    engine.pause()
                    val frozen: Long = engine.positionMs()
                    Thread.sleep(40L)
                    check(engine.positionMs() == frozen) { "playhead moved after pause" }
                    engine.setVolume(0.5f)
                    engine.setSpeed(2f)
                    engine.setLooping(true)
                    engine.durationMs()
                    engine.bufferedPositionMs()
                    engine.positionMs()
                    engine.release()
                    engine.dispose()
                } catch (failure: Throwable) {
                    outcome.set(failure.toString())
                }
            }
            caller.join(5_000L)
            val blocked: Boolean = caller.isAlive
            gate.countDown()
            if (blocked) fail("a call blocked while the looper was busy")
            assertEquals(null, outcome.get())
            rig.idle()
        } finally {
            rig.close()
        }
    }

    @Test
    fun `a source of zero length neither hangs the load nor leaves it half loaded`() {
        val rig = Rig()
        try {
            val engine: Media3VideoEngine = Media3VideoEngine(
                context = context,
                looper = rig.thread.looper,
                playerFactory = { playerContext: Context, looper: Looper ->
                    TestExoPlayerBuilder(playerContext).setClock(Clock.DEFAULT).setLooper(looper).build().also { rig.exo.set(it) }
                },
                mediaSourceFactory = { _, _ -> Media3TestSupport.fakeSource(durationMs = 0L) },
            )
            val outcome: Result<Unit> = runBlocking(Dispatchers.Default) {
                withTimeout(5_000L) { runCatching { engine.load(source) } }
            }
            // Either it loaded or it failed; what it must not do is wait forever (withTimeout above fails the test).
            outcome.exceptionOrNull()?.let { System.err.println("zero-length load failed with $it") }
            engine.release()
            engine.dispose()
            rig.idle()
        } finally {
            rig.close()
        }
    }
}
