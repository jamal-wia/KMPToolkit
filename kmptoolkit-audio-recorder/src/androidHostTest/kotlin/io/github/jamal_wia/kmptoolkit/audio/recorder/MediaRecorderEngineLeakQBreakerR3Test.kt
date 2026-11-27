package io.github.jamal_wia.kmptoolkit.audio.recorder

import android.content.Context
import android.media.MediaRecorder
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaRecorder

/**
 * Unit Q round 3 breaker (resource-starvation + lifecycle-chaos) of `MediaRecorderEngine`'s listener cell. Contracts
 * (KDoc of `attachCallbacks` and `setEventListener`): "Whatever an earlier listener installed goes first" (no second silence
 * monitor), a callback delivers "only while its attachment is still the engine's listener", `release()` drops the listener.
 * The replaced or released listener must also become unreachable (the holder of round 1 must not retain it), and a late
 * callback of a previous instance must never reach the next one after a re-initialisation.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [29])
class MediaRecorderEngineLeakQBreakerR3Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val registrations: AtomicInteger = AtomicInteger()
    private val unregistrations: AtomicInteger = AtomicInteger()
    private val liveMonitors: AtomicInteger = AtomicInteger()
    private val silenceSinks: MutableList<(Boolean) -> Unit> = java.util.Collections.synchronizedList(ArrayList())

    /** Holds counters only, never the sink: the test must not be what keeps a listener alive. */
    private class CountingMonitor(val owner: MediaRecorderEngineLeakQBreakerR3Test) : InputSilenceMonitor {
        private var registered: Boolean = false
        override fun register() {
            registered = true
            owner.registrations.incrementAndGet()
            owner.liveMonitors.incrementAndGet()
        }

        override fun unregister() {
            if (registered) {
                registered = false
                owner.unregistrations.incrementAndGet()
                owner.liveMonitors.decrementAndGet()
            }
        }

        override fun checkNow() = Unit
    }

    private val engine = MediaRecorderEngine(context, InputSilenceMonitor.Factory { _: MediaRecorder, onSilenced: (Boolean) -> Unit ->
        lastSilenceSink = onSilenced
        CountingMonitor(this)
    })

    private val lastSilenceCell: MutableStateFlow<((Boolean) -> Unit)?> = MutableStateFlow(null)
    private var lastSilenceSink: ((Boolean) -> Unit)?
        get() = lastSilenceCell.value
        set(value) {
            lastSilenceCell.value = value
        }
    private lateinit var root: File

    @Before
    fun setUp() {
        root = File(context.cacheDir, "q-breaker-r3").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        engine.release()
        root.deleteRecursively()
    }

    private class Listener(val sink: AtomicInteger) : (EngineEvent) -> Unit {
        val ballast: ByteArray = ByteArray(4096)
        override fun invoke(event: EngineEvent) {
            sink.incrementAndGet()
        }
    }

    private fun gcUntil(condition: () -> Boolean): Boolean {
        val pressure: MutableList<ByteArray> = ArrayList()
        repeat(600) {
            System.gc()
            if (condition()) return true
            runCatching { pressure += ByteArray(4 * 1024 * 1024) }
            if (pressure.size > 8) pressure.clear()
            Thread.yield()
        }
        return condition()
    }

    private suspend fun prepared(name: String): Pair<MediaRecorder, ShadowMediaRecorder> {
        engine.prepare(File(root, name).path, AudioRecorderConfig(), null)
        val recorder: MediaRecorder = assertNotNull(engine.activeRecorder)
        return recorder to Shadows.shadowOf(recorder)
    }

    private fun attachMany(count: Int, delivered: AtomicInteger, refs: MutableList<WeakReference<Listener>>) {
        repeat(count) { i: Int ->
            val listener = Listener(delivered)
            refs += WeakReference(listener)
            engine.setEventListener(listener)
            if (i % 7 == 0 && count > 1) engine.setEventListener(null)
        }
    }

    @Test
    fun fiveHundredReplacedListenersAreCollectedKeepOneMonitorAndTheReleasedOneIsCollectedToo() = runTest {
        val (recorder, shadow) = prepared("cycles.m4a")
        val delivered: AtomicInteger = AtomicInteger()
        val refs: MutableList<WeakReference<Listener>> = ArrayList()
        attachMany(500, delivered, refs)
        attachMany(1, delivered, refs)

        assertEquals(1, liveMonitors.get(), "exactly one silence monitor is registered after 500 replacements")
        assertEquals(registrations.get() - 1, unregistrations.get(), "every replaced attachment unregistered its monitor")
        shadow.errorListener.onError(recorder, MediaRecorder.MEDIA_ERROR_SERVER_DIED, 0)
        assertEquals(1, delivered.get(), "control: only the final listener reports, once")

        assertTrue(gcUntil { refs.dropLast(1).all { it.get() == null } }, "replaced listeners retained: ${refs.dropLast(1).count { it.get() != null }} of ${refs.size - 1}")
        assertNotNull(refs.last().get(), "control: the attached listener stays reachable through the engine")

        engine.release()
        assertEquals(0, liveMonitors.get(), "release unregistered the monitor")
        // The test still holds the platform recorder and its shadow, but no listener.
        assertNull(shadow.errorListener, "control: release detached the platform callback")
        lastSilenceSink = null // the factory capture of this test is not the engine's
        assertTrue(gcUntil { refs.all { it.get() == null } }, "the released listener is still reachable: ${refs.count { it.get() != null }}")
        assertNotNull(recorder)
    }

    @Test
    fun aReleasedEngineDoesNotKeepItsListenerAndALateCallbackOfAPreviousInstanceNeverReachesTheNextOne() = runTest {
        val refs: MutableList<WeakReference<Listener>> = ArrayList()
        val staleErrors: MutableList<MediaRecorder.OnErrorListener> = ArrayList()
        val staleInfos: MutableList<MediaRecorder.OnInfoListener> = ArrayList()
        val staleSilence: MutableList<(Boolean) -> Unit> = ArrayList()
        val staleRecorders: MutableList<MediaRecorder> = ArrayList()
        val seen: AtomicInteger = AtomicInteger()
        repeat(60) { cycle: Int ->
            val (recorder, shadow) = prepared("re-init-$cycle.m4a")
            val listener = Listener(seen)
            refs += WeakReference(listener)
            engine.setEventListener(listener)
            staleErrors += shadow.errorListener
            staleInfos += shadow.infoListener
            staleSilence += assertNotNull(lastSilenceSink)
            staleRecorders += recorder
            // every previous instance's late callbacks fire now, while this instance's listener is attached
            val before: Int = seen.get()
            staleErrors.dropLast(1).forEach { it.onError(recorder, MediaRecorder.MEDIA_ERROR_SERVER_DIED, 0) }
            staleInfos.dropLast(1).forEach { it.onInfo(recorder, MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED, 0) }
            staleSilence.dropLast(1).forEach { it(true) }
            assertEquals(before, seen.get(), "cycle $cycle: a late callback of an earlier instance reached the current listener")
            shadow.errorListener.onError(recorder, MediaRecorder.MEDIA_ERROR_SERVER_DIED, 0)
            assertEquals(before + 1, seen.get(), "cycle $cycle: control, the current instance's own callback delivers")
            if (cycle % 2 == 0) engine.release() else engine.prepare(File(root, "again-$cycle.m4a").path, AudioRecorderConfig(), null)
            if (cycle % 2 == 1) engine.release()
            engine.release() // twice: harmless
            assertEquals(0, liveMonitors.get(), "cycle $cycle: a monitor outlived its release")
        }
        val after: Int = seen.get()
        staleErrors.forEach { it.onError(staleRecorders.first(), MediaRecorder.MEDIA_ERROR_SERVER_DIED, 0) }
        staleSilence.forEach { it(false) }
        assertEquals(after, seen.get(), "late callbacks after the final release reached a listener")
        assertEquals(registrations.get(), unregistrations.get(), "monitor registrations and unregistrations balance after 60 re-initialisations")
        assertTrue(registrations.get() >= 60, "control: monitors were really registered (${registrations.get()})")
        // The stale callbacks held here retain their own old attachments by design; what must not happen is the ENGINE retaining them.
        staleErrors.clear(); staleInfos.clear(); staleSilence.clear(); staleRecorders.clear()
        lastSilenceSink = null
        assertTrue(gcUntil { refs.all { it.get() == null } }, "released listeners still reachable from the engine: ${refs.count { it.get() != null }} of 60")
    }
}
