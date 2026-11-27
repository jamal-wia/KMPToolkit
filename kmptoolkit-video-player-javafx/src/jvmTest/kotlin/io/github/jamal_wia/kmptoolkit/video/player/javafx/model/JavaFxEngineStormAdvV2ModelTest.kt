package io.github.jamal_wia.kmptoolkit.video.player.javafx.model

import io.github.jamal_wia.kmptoolkit.video.player.VideoPlaybackEngineListener
import io.github.jamal_wia.kmptoolkit.video.player.VideoSize
import io.github.jamal_wia.kmptoolkit.video.player.VideoSource
import io.github.jamal_wia.kmptoolkit.video.player.javafx.JavaFxVideoEngine
import io.github.jamal_wia.kmptoolkit.video.player.javafx.NativeEvents
import io.github.jamal_wia.kmptoolkit.video.player.javafx.NativeStatus
import io.github.jamal_wia.kmptoolkit.video.player.javafx.TestClip
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Unit V round 2, attack character concurrency-storm, on the JavaFX engine over the model's FX host: the thread that
 * runs the scripted FX blocks (`onFx`) is a thread of its own, the engine's callers are others, so the real monitors
 * of `JavaFxVideoEngine` are exercised against a real second thread. No toolkit, no real media.
 *
 * Contract sentences: `VideoPlaybackEngine` KDoc "a call already running on another thread has returned before
 * release returns"; `setListener` "Installs the event sink, replacing any previous one".
 */
class JavaFxEngineStormAdvV2ModelTest {

    private class Parking(val entered: CountDownLatch, val gate: CountDownLatch) : VideoPlaybackEngineListener {
        val left: CountDownLatch = CountDownLatch(1)
        val events: MutableList<String> = CopyOnWriteArrayList()
        override fun onCompleted() { events += "completed" }
        override fun onFailed(cause: Throwable) { events += "failed" }
        override fun onVideoSizeChanged(size: VideoSize?) { events += "size=$size" }
        override fun onBufferingChanged(isBuffering: Boolean) {
            events += "buffering=$isBuffering"
            if (left.count == 0L) return
            entered.countDown()
            gate.await(WAIT_S, TimeUnit.SECONDS)
            left.countDown()
        }
    }

    /** Equal to every other instance, a different object each time (D-9). */
    private class Tagged(val index: Int, val heard: MutableList<Int>) : VideoPlaybackEngineListener {
        override fun onCompleted() = Unit
        override fun onFailed(cause: Throwable) = Unit
        override fun onVideoSizeChanged(size: VideoSize?) = Unit
        override fun onBufferingChanged(isBuffering: Boolean) { heard += index }
        override fun equals(other: Any?): Boolean = other is Tagged
        override fun hashCode(): Int = 0
    }

    private fun FxModelScope.rig(body: (JavaFxVideoEngine, ScriptedNativePlayer) -> Unit) {
        val backend: ComposedBackend = composeAll(ScriptedBackend(host, clip = ClipModel(durationMs = 60_000.0), script = StatusScript()), timeScript = TimeScript())
        val engine = JavaFxVideoEngine(runtime = {}, backend = { backend })
        load(engine, VideoSource.Asset(TestClip.ASSET))
        try {
            body(engine, backend.last.player)
        } finally {
            engine.release()
            advanceBy(50)
        }
    }

    /**
     * Sentence: "a call already running on another thread has returned before release returns". The scripted FX thread is
     * held inside the listener; `release()` from another thread must wait (observed BLOCKED or WAITING), not return while
     * the call runs. Controls: the listener is observed inside the call; letting go lets it leave and release return.
     */
    @Test
    fun releaseWaitsForAListenerCallThatIsAlreadyRunningOnTheFxThread() = fxModel {
        rig { engine, native ->
            val entered = CountDownLatch(1)
            val gate = CountDownLatch(1)
            val listener = Parking(entered, gate)
            engine.setListener(listener)
            engine.start()
            advanceBy(500)
            val events: NativeEvents = checkNotNull(native.events)
            val fx = thread(name = "advv2-fx", isDaemon = true) { onFx { events.onStatus(NativeStatus.STALLED) } }
            assertTrue(entered.await(WAIT_S, TimeUnit.SECONDS), "control: the listener call did not start")
            val returned = CountDownLatch(1)
            val closer = thread(name = "advv2-closer", isDaemon = true) { engine.release(); returned.countDown() }
            // timing-hygiene-ignore: TH2 bound the real-time bound of an observation of a thread state
            val deadline: Long = System.nanoTime() + WAIT_S * 1_000_000_000L
            // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
            while (closer.state == Thread.State.RUNNABLE && System.nanoTime() < deadline) Thread.onSpinWait()
            val returnedEarly: Boolean = returned.count == 0L && listener.left.count != 0L
            gate.countDown()
            assertTrue(listener.left.await(WAIT_S, TimeUnit.SECONDS), "control: the call must leave once the gate opens")
            assertTrue(returned.await(WAIT_S, TimeUnit.SECONDS), "release never returned")
            fx.join(WAIT_S * 1_000L)
            assertTrue(!returnedEarly, "release returned on another thread while a listener call was still running")
            val heard: Int = listener.events.size
            onFx { events.onStatus(NativeStatus.PLAYING) }
            assertEquals(heard, listener.events.size, "an event reached the listener after release returned")
        }
    }

    /**
     * Sentence: setListener "Installs the event sink, replacing any previous one". Equal but distinct listeners are
     * installed one after another from the test thread while another thread runs scripted FX blocks that toggle buffering:
     * an event that starts after `setListener(Li)` returned reaches Li or a later one. Control: more than one listener
     * heard something.
     */
    @Test
    fun equalButDistinctListenersInstalledWhileTheFxThreadReportsNeverLetAnOlderOneHearALaterEvent() = fxModel {
        rig { engine, native ->
            engine.start()
            advanceBy(500)
            val events: NativeEvents = checkNotNull(native.events)
            val installed = AtomicInteger(0)
            val reported = AtomicInteger(0)
            val heardBy: MutableList<Int> = CopyOnWriteArrayList()
            val violations: MutableList<String> = CopyOnWriteArrayList()
            val stop = CountDownLatch(1)
            val reporter = thread(name = "advv2-fx", isDaemon = true) {
                var stalled = false
                while (stop.count != 0L) {
                    val floor: Int = installed.get()
                    val before: Int = heardBy.size
                    stalled = !stalled
                    val status: NativeStatus = if (stalled) NativeStatus.STALLED else NativeStatus.PLAYING
                    onFx { events.onStatus(status) }
                    reported.incrementAndGet()
                    if (heardBy.size > before && heardBy[before] < floor) {
                        violations += "an event reported after setListener #$floor returned was heard by #${heardBy[before]}"
                    }
                }
            }
            repeat(INSTALLS) { i: Int ->
                engine.setListener(Tagged(i + 1, heardBy))
                installed.set(i + 1)
                val target: Int = reported.get() + 1
                // timing-hygiene-ignore: TH2 bound the real-time bound of waiting for one more reported event
                val until: Long = System.nanoTime() + WAIT_S * 1_000_000_000L
                // timing-hygiene-ignore: TH2 bound hang bound of a spin observation, never a wait for the code under test
                while (reported.get() < target && System.nanoTime() < until) Thread.onSpinWait()
            }
            stop.countDown()
            reporter.join(WAIT_S * 1_000L)
            assertTrue(reported.get() > 0 && heardBy.isNotEmpty(), "control: nothing was reported or heard")
            assertTrue(heardBy.toSet().size > 1, "control: only one listener ever heard anything")
            assertEquals(emptyList(), violations.take(5), "a replaced listener heard an event that began after its replacement")
        }
    }

    private companion object {
        const val WAIT_S: Long = 20L
        const val INSTALLS: Int = 150
    }
}
