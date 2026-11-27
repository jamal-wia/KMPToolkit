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
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowSystemClock

/**
 * Unit V boss 3: a timing read on the Media3 looper (where the engine reads ExoPlayer itself, nothing being queued) while
 * another thread makes a seek at that exact moment, between the engine's "nothing queued" check and its read of the player.
 *
 * Contract: docs/kmptoolkit-video-player/05-platform-notes.md, Android Threading: a seek's target is the playhead from the
 * moment `seekTo` is called, and the snapshot is never put back over a seek or pause the caller has already seen; the
 * `currentSnapshot` comment in the engine: "a seek or pause from another thread can be counted and published between the
 * check above and the read of the player".
 *
 * The seam: ExoPlayer is wrapped by delegation, and its `getCurrentPosition()` on the looper runs the other thread's seek
 * once, so the seek lands inside the engine's read of the player, deterministically.
 */
@RunWith(AndroidJUnit4::class)
class Media3PollReadRaceAdvVBoss3Test {

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** ExoPlayer, with a hook run once inside the next `getCurrentPosition()` while [armed]. */
    private class Hooked(private val real: ExoPlayer) : ExoPlayer by real {
        val armed: MutableStateFlow<(() -> Unit)?> = MutableStateFlow(null)

        override fun getCurrentPosition(): Long {
            val hook: (() -> Unit)? = armed.value
            if (hook != null) {
                armed.value = null
                hook()
            }
            return real.currentPosition
        }
    }

    private fun <T> onLooper(handler: Handler, block: () -> T): T {
        val latch = CountDownLatch(1)
        val out: AtomicReference<Result<T>?> = AtomicReference(null)
        handler.post {
            out.set(runCatching(block))
            latch.countDown()
        }
        if (!latch.await(WAIT_S, TimeUnit.SECONDS)) fail("the looper did not drain in $WAIT_S s")
        return requireNotNull(out.get()).getOrThrow()
    }

    private fun fromAnotherThread(block: () -> Unit) {
        val caller: Thread = thread(name = "advvb3-seeker") { block() }
        caller.join(WAIT_S * 1_000L)
        if (caller.isAlive) fail("the call from another thread did not return")
    }

    /**
     * A seek made from another thread while the looper reads the player for a timing read is the playhead that read answers
     * and the playhead every read answers until the seek has run, never the playhead from before the seek.
     */
    @Test
    fun `a seek made while the looper reads the player for a timing read is not overwritten by that read`() {
        val looperThread = HandlerThread("exo-advvb3-poll").also { it.start() }
        val handler = Handler(looperThread.looper)
        val ticking: MutableStateFlow<Boolean> = MutableStateFlow(true)
        val ticker: Thread = thread(isDaemon = true, name = "advvb3-poll-clock") {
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
        try {
            val hooked: AtomicReference<Hooked?> = AtomicReference(null)
            val engine = Media3VideoEngine(
                context = context,
                looper = looperThread.looper,
                playerFactory = { playerContext: Context, looper: Looper ->
                    Hooked(TestExoPlayerBuilder(playerContext).setClock(Clock.DEFAULT).setLooper(looper).build()).also { hooked.set(it) }
                },
                mediaSourceFactory = { _, _ -> Media3TestSupport.fakeSource() },
            )
            engine.setListener(RecordingEngineListener())
            runBlocking(Dispatchers.Default) { withTimeout(WAIT_S * 1_000L) { engine.load(VideoSource.Asset("clips/clip.mp4")) } }
            val before: Long = onLooper(handler) { engine.positionMs() }
            assertEquals(0L, before, "control: a loaded source that never played stands at 0")
            val reads: Pair<Long, Long> = onLooper(handler) {
                requireNotNull(hooked.get()).armed.value = { fromAnotherThread { engine.seekTo(TARGET_MS) } }
                // On the looper with nothing queued: the engine reads ExoPlayer, and the seek lands inside that read.
                val during: Long = engine.positionMs()
                check(requireNotNull(hooked.get()).armed.value == null) { "control: the hook never ran" }
                // The seek is queued behind this block: it has not reached ExoPlayer yet.
                during to engine.positionMs()
            }
            assertEquals(
                TARGET_MS to TARGET_MS,
                reads,
                "a seek to $TARGET_MS made during the looper's read of the player must be the playhead that read and the next one answer",
            )
            assertEquals(TARGET_MS, onLooper(handler) { engine.positionMs() }, "control: once the seek ran ExoPlayer stands at the target")
            engine.dispose()
        } finally {
            ticking.value = false
            ticker.interrupt()
            looperThread.quitSafely()
        }
    }

    private companion object {
        const val WAIT_S: Long = 20L
        const val TARGET_MS: Long = 200L
    }
}
