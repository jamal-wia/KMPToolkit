package io.github.jamal_wia.kmptoolkit.audio.recorder

import android.content.Context
import android.media.MediaRecorder
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaRecorder

/**
 * Breaker round 1 of group sync-1 (ticket 7.0.0, the `@Volatile` replacement, plan rows AR-1..AR-3 and ruling 5 of
 * plans/volatile-replacement-rulings.md): attacks on [MediaRecorderEngine]'s `recorder`, `listener` and
 * `silenceMonitor`, now state cells.
 *
 * The listener-equality trap: a cell keeps the instance it holds when an equal one is written, and callable
 * references compare by value. The engine's contract ([RecorderEngine.setEventListener] and the KDoc of
 * `attachCallbacks`): events go to the listener set last, each callback once, and "a callback that was in flight when
 * the listener was replaced or removed finds nobody to tell". Both halves are attacked with an equal but distinct
 * callable reference. `DefaultAudioRecorder` passes a fresh lambda today, so the trap is reachable only through the
 * engine seam; the tests pin the engine's own contract so a later caller cannot fall into it.
 */
@RunWith(AndroidJUnit4::class)
class MediaRecorderEngineSyncBreakerR1Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val monitors: MutableList<LatchedMonitor> = mutableListOf()
    private val parkNextUnregister: MutableStateFlow<CountDownLatch?> = MutableStateFlow(null)
    private val unregisterEntered: CountDownLatch = CountDownLatch(1)
    private val factory = InputSilenceMonitor.Factory { _: MediaRecorder, onSilenced: (Boolean) -> Unit ->
        LatchedMonitor(onSilenced, parkNextUnregister, unregisterEntered).also { monitors += it }
    }
    private val engine = MediaRecorderEngine(context, factory)
    private lateinit var root: File

    @Before
    fun setUp() {
        StrictRecorderWorld.reset()
        root = File(context.cacheDir, "sync1-breaker-r1").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        parkNextUnregister.value?.countDown()
        engine.release()
        root.deleteRecursively()
    }

    /** A silence monitor whose `unregister` can be parked, to hold `release()` inside its teardown. */
    private class LatchedMonitor(
        val onSilenced: (Boolean) -> Unit,
        private val park: MutableStateFlow<CountDownLatch?>,
        private val entered: CountDownLatch,
    ) : InputSilenceMonitor {
        val registrations: MutableStateFlow<Int> = MutableStateFlow(0)
        val unregistrations: MutableStateFlow<Int> = MutableStateFlow(0)

        override fun register() {
            registrations.update { it + 1 }
        }

        override fun unregister() {
            unregistrations.update { it + 1 }
            val gate: CountDownLatch? = park.getAndUpdate { null }
            if (gate != null) {
                entered.countDown()
                gate.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)
            }
        }

        override fun checkNow() = Unit
    }

    /** Events land here; `sink::onEvent` taken twice gives two equal, distinct callable references. */
    private class Sink {
        val events: MutableList<EngineEvent> = java.util.Collections.synchronizedList(mutableListOf())
        fun onEvent(event: EngineEvent) {
            events += event
        }
    }

    private suspend fun prepared(): Pair<MediaRecorder, ShadowMediaRecorder> {
        engine.prepare(File(root, "events.m4a").path, AudioRecorderConfig(), null)
        val recorder: MediaRecorder = assertNotNull(engine.activeRecorder)
        return recorder to Shadows.shadowOf(recorder)
    }

    /** Control for every equality test: the two references really are equal and really are distinct objects. */
    private fun equalPair(sink: Sink): Pair<(EngineEvent) -> Unit, (EngineEvent) -> Unit> {
        val first: (EngineEvent) -> Unit = sink::onEvent
        val second: (EngineEvent) -> Unit = sink::onEvent
        assertEquals(first, second, "control: bound callable references of one receiver compare equal")
        assertNotSame(first, second, "control: each reference expression is a new object")
        return first to second
    }

    /**
     * Defect class: equal-value write dropping events (ruling 5). An equal reference written over the first leaves
     * the first in the cell; the callbacks must be bound to what the cell holds, or every event is dropped. Each
     * callback reaches the sink exactly once (a second attachment would report twice).
     */
    @Test
    fun `an equal callable reference set again still receives each platform event once`() = runTest {
        val (recorder, shadow) = prepared()
        val sink = Sink()
        val (first, second) = equalPair(sink)
        engine.setEventListener(first)
        engine.setEventListener(second)

        shadow.errorListener.onError(recorder, MediaRecorder.MEDIA_ERROR_SERVER_DIED, 0)
        shadow.infoListener.onInfo(recorder, MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED, 0)

        assertContentEquals(
            listOf(
                EngineEvent.Interrupted(InterruptionReason.EngineDied(MediaRecorder.MEDIA_ERROR_SERVER_DIED)),
                EngineEvent.Interrupted(InterruptionReason.StorageLow),
            ),
            sink.events.toList(),
        )
    }

    /**
     * Defect class: equal-value write on the silence path. The second attachment unregisters the first monitor and
     * registers one new one, and a silence from the new monitor reaches the sink once.
     */
    @Test
    @Config(sdk = [29])
    fun `an equal callable reference set again keeps one live silence monitor that reports once`() = runTest {
        prepared()
        val sink = Sink()
        val (first, second) = equalPair(sink)
        engine.setEventListener(first)
        engine.setEventListener(second)

        assertEquals(2, monitors.size, "one monitor per attachment")
        assertEquals(1, monitors[0].unregistrations.value, "the first attachment's monitor is gone")
        assertEquals(0, monitors[1].unregistrations.value, "the live monitor stays registered")
        monitors[1].onSilenced(true)

        assertContentEquals(listOf<EngineEvent>(EngineEvent.InputSilenced(true)), sink.events.toList())
    }

    /**
     * Defect class: stale callback reaching a listener after a replacement (the KDoc of `attachCallbacks`, and the
     * existing `MediaRecorderEngineEventsTest` case "a callback of a replaced listener does not reach the one that
     * replaced it", here with an equal replacement). Before the cells, `listener === attached` compared the new
     * reference with the old one and dropped the stale callback; with the cell holding the OLD equal instance the
     * comparison succeeds and the stale callback is delivered, so one platform error can be reported by two
     * attachments. Red on the current translation.
     */
    @Test
    fun `a callback in flight from the first attachment reaches nobody after an equal reference is set again`() = runTest {
        val (recorder, shadow) = prepared()
        val sink = Sink()
        val (first, second) = equalPair(sink)
        engine.setEventListener(first)
        val staleError: MediaRecorder.OnErrorListener = shadow.errorListener
        engine.setEventListener(second)
        assertNotSame(staleError, shadow.errorListener, "control: the second attachment installed its own callback")

        staleError.onError(recorder, MediaRecorder.MEDIA_ERROR_SERVER_DIED, 0)

        assertTrue(sink.events.isEmpty(), "an in-flight callback belongs to the attachment it was installed for: ${sink.events}")
    }

    /**
     * Defect class: visibility of a cleared listener. The listener is set and cleared from another thread; a callback
     * after the clear reaches nobody, a callback after a set reaches the sink.
     */
    @Test
    fun `a listener cleared on another thread silences the next callback`() = runTest {
        val (recorder, shadow) = prepared()
        val sink = Sink()
        onThread("sync1-set") { engine.setEventListener(sink::onEvent) }
        val error: MediaRecorder.OnErrorListener = shadow.errorListener
        onThread("sync1-deliver") { error.onError(recorder, MediaRecorder.MEDIA_ERROR_SERVER_DIED, 0) }
        assertEquals(1, sink.events.size, "control: the set listener heard the callback")

        onThread("sync1-clear") { engine.setEventListener(null) }
        onThread("sync1-late") { error.onError(recorder, MediaRecorder.MEDIA_ERROR_SERVER_DIED, 0) }

        assertEquals(1, sink.events.size, "a cleared listener heard a late callback")
        assertNull(shadow.errorListener)
    }

    /**
     * Defect class: double release (rows AR-1/AR-3, ruling 12: release once). The first `release()` is parked inside
     * its teardown (the monitor's `unregister`), after it took the handle; a second `release()` on another thread must
     * return without touching the platform recorder, and once the first finishes the platform saw exactly one
     * release and the monitor exactly one unregister. Red if the handle were read before and cleared after the
     * teardown (a check-then-null), which let both releases free it.
     */
    @Test
    @Config(sdk = [29], shadows = [StrictShadowMediaRecorder::class])
    fun `two releases on two threads free the platform recorder once`() = runTest {
        engine.prepare(File(root, "release.m4a").path, AudioRecorderConfig(), null)
        engine.setEventListener(Sink()::onEvent)
        assertEquals(1, StrictRecorderWorld.live.get(), "control: one platform recorder exists")
        val gate = CountDownLatch(1)
        parkNextUnregister.value = gate

        val firstRelease: Thread = thread(name = "sync1-release-1") { engine.release() }
        assertTrue(unregisterEntered.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "the first release reached its teardown")
        onThread("sync1-release-2") { engine.release() }
        assertTrue(
            StrictRecorderWorld.calls.none { it.endsWith(":release") },
            "the second release touched the platform recorder: ${StrictRecorderWorld.calls}",
        )
        gate.countDown()
        firstRelease.join(HANG_BOUND_MS)
        assertEquals(Thread.State.TERMINATED, firstRelease.state, "the first release hung")

        assertEquals(1, StrictRecorderWorld.calls.count { it.endsWith(":release") }, "platform releases: ${StrictRecorderWorld.calls}")
        assertEquals(0, StrictRecorderWorld.live.get(), "the platform recorder is released")
        assertEquals(1, monitors.single().unregistrations.value, "the monitor is unregistered once")
        assertNull(engine.activeRecorder)
    }

    private fun onThread(name: String, block: () -> Unit) {
        val worker: Thread = thread(name = name) { block() }
        worker.join(HANG_BOUND_MS)
        assertEquals(Thread.State.TERMINATED, worker.state, "$name hung")
    }

    private companion object {
        const val HANG_BOUND_MS: Long = 10_000L
    }
}
