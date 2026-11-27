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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
 * Unit V round 2, attack character concurrency-storm, over a Media3 engine whose looper really runs on its own thread
 * (the engine's production shape when the app drives the player off the main thread).
 *
 * Contract sentence: `setListener` "Installs the event sink, replacing any previous one".
 */
@RunWith(AndroidJUnit4::class)
class Media3ListenerSwapStormAdvV2Test {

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

    /** Equal to every other instance, a different object each time (D-9). */
    private class Tagged(val index: Int, val heard: MutableList<Int>) : VideoPlaybackEngineListener {
        override fun onCompleted() = Unit
        override fun onFailed(cause: Throwable) = Unit
        override fun onBufferingChanged(isBuffering: Boolean) = Unit
        override fun onVideoSizeChanged(size: VideoSize?) {
            heard += index
        }
        override fun equals(other: Any?): Boolean = other is Tagged
        override fun hashCode(): Int = 0
    }

    /**
     * Sentence: setListener "Installs the event sink, replacing any previous one". Equal-but-distinct listeners are
     * installed one after another from one thread while the looper reports sizes: an event whose report starts after
     * `setListener(Li)` returned must reach Li or a later one, never an earlier one (D-9 under load). Control: the
     * events are heard at all and by more than one listener.
     */
    @Test
    fun `equal but distinct listeners installed under load never let an older one hear a later event`() {
        val rig = Rig()
        try {
            val engine: Media3VideoEngine = newEngine(rig)
            loadBlocking(engine)
            val platform: Player.Listener = platformListener(engine)
            val installed = AtomicInteger(0)
            val violations: MutableList<String> = CopyOnWriteArrayList()
            val heardBy: MutableList<Int> = CopyOnWriteArrayList()
            val events = AtomicInteger(0)
            val stop = MutableStateFlow(false)
            val reporter = thread(name = "advv2-reporter", isDaemon = true) {
                var width = 1
                while (!stop.value) {
                    val floor: Int = installed.get()
                    val before: Int = heardBy.size
                    val w = width++
                    rig.onLooper { platform.onVideoSizeChanged(androidx.media3.common.VideoSize(w, 24)) }
                    events.incrementAndGet()
                    if (heardBy.size > before) {
                        val index: Int = heardBy[before]
                        if (index < floor) violations += "an event reported after setListener #$floor returned was heard by #$index"
                    }
                }
            }
            repeat(INSTALLS) { i: Int ->
                engine.setListener(Tagged(i + 1, heardBy))
                installed.set(i + 1)
                // Let the reporter finish at least one whole event before the next installation, bounded.
                val target: Int = events.get() + 1
                // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
                val until: Long = System.nanoTime() + WAIT_S * 1_000_000_000L
                // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
                while (events.get() < target && System.nanoTime() < until) Thread.onSpinWait()
            }
            stop.value = true
            reporter.join(WAIT_S * 1_000L)
            assertTrue(events.get() > 0 && heardBy.isNotEmpty(), "control: no event was reported or heard (${events.get()}, ${heardBy.size})")
            assertTrue(heardBy.toSet().size > 1, "control: only one listener ever heard anything")
            assertEquals(emptyList(), violations.take(5), "a replaced listener heard an event that began after its replacement was installed")
            engine.release()
            engine.dispose()
        } finally {
            rig.close()
        }
    }

    private companion object {
        const val WAIT_S: Long = 20L
        const val INSTALLS: Int = 150
    }
}
