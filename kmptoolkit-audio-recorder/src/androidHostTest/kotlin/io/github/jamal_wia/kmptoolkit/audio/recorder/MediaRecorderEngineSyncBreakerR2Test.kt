package io.github.jamal_wia.kmptoolkit.audio.recorder

import android.content.Context
import android.media.MediaRecorder
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaRecorder

/**
 * Breaker round 2 of group sync-1 (ticket 7.0.0, decision D-9): attacks on the fix of S1-1, the per-attachment
 * `ListenerBinding` that [MediaRecorderEngine] now stores in its listener cell. The contract (KDoc of
 * `attachCallbacks`): each callback is bound to its attachment, and a callback in flight from an attachment that was
 * replaced or removed finds nobody to tell. Round 1 attacked an equal replacement; this round attacks the very same
 * instance set again (the binding must still be new), the silence path of a stale attachment, and the binding across
 * a stop and a new preparation.
 */
@RunWith(AndroidJUnit4::class)
class MediaRecorderEngineSyncBreakerR2Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val monitors: MutableList<(Boolean) -> Unit> = mutableListOf()
    private val factory = InputSilenceMonitor.Factory { _: MediaRecorder, onSilenced: (Boolean) -> Unit ->
        monitors += onSilenced
        object : InputSilenceMonitor {
            override fun register() = Unit
            override fun unregister() = Unit
            override fun checkNow() = Unit
        }
    }
    private val engine = MediaRecorderEngine(context, factory)
    private val events: MutableList<EngineEvent> = java.util.Collections.synchronizedList(mutableListOf())
    private val listener: (EngineEvent) -> Unit = { event: EngineEvent -> events += event }
    private lateinit var root: File

    @Before
    fun setUp() {
        root = File(context.cacheDir, "sync1-breaker-r2").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        engine.release()
        root.deleteRecursively()
    }

    private suspend fun prepared(name: String): Pair<MediaRecorder, ShadowMediaRecorder> {
        engine.prepare(File(root, name).path, AudioRecorderConfig(), null)
        val recorder: MediaRecorder = assertNotNull(engine.activeRecorder)
        return recorder to Shadows.shadowOf(recorder)
    }

    /**
     * Defect class: stale callback after a replacement by the same instance. A binding reused for an identical
     * listener (for example `if (listener === current.sink) return`) would let the stale callback through and the
     * new one report too; this was also open before the cells. Red if the binding is not fresh per call.
     */
    @Test
    fun `the same listener set again drops the first attachment's callback and reports the new one once`() = runTest {
        val (recorder, shadow) = prepared("same.m4a")
        engine.setEventListener(listener)
        val staleError: MediaRecorder.OnErrorListener = shadow.errorListener
        engine.setEventListener(listener)
        assertNotSame(staleError, shadow.errorListener, "control: the second attachment installed its own callback")

        staleError.onError(recorder, MediaRecorder.MEDIA_ERROR_SERVER_DIED, 0)
        assertTrue(events.isEmpty(), "the stale attachment reported: $events")

        shadow.errorListener.onError(recorder, MediaRecorder.MEDIA_ERROR_SERVER_DIED, 0)
        assertContentEquals(
            listOf<EngineEvent>(EngineEvent.Interrupted(InterruptionReason.EngineDied(MediaRecorder.MEDIA_ERROR_SERVER_DIED))),
            events.toList(),
        )
    }

    /** Defect class: stale silence callback. The first attachment's monitor reports nothing once replaced. */
    @Test
    @Config(sdk = [29])
    fun `a silence from the first attachment's monitor reaches nobody after the same listener is set again`() = runTest {
        prepared("silence.m4a")
        engine.setEventListener(listener)
        engine.setEventListener(listener)
        assertEquals(2, monitors.size, "control: one monitor per attachment")

        monitors[0](true)
        assertTrue(events.isEmpty(), "the replaced monitor reported: $events")
        monitors[1](true)
        assertContentEquals(listOf<EngineEvent>(EngineEvent.InputSilenced(true)), events.toList())
    }

    /**
     * Defect class: binding surviving a terminal step. After `stop()` cleared the cell, a callback of that attachment
     * reports nothing; the same listener attached to a newly prepared recorder reports again, and the old recorder's
     * callback still reports nothing.
     */
    @Test
    fun `after stop and a new preparation only the new attachment reports`() = runTest {
        val (first, firstShadow) = prepared("first.m4a")
        engine.setEventListener(listener)
        val oldError: MediaRecorder.OnErrorListener = firstShadow.errorListener
        engine.start()
        engine.stop()
        oldError.onError(first, MediaRecorder.MEDIA_ERROR_SERVER_DIED, 0)
        assertTrue(events.isEmpty(), "a callback after stop reported: $events")

        val (second, secondShadow) = prepared("second.m4a")
        engine.setEventListener(listener)
        oldError.onError(first, MediaRecorder.MEDIA_ERROR_SERVER_DIED, 0)
        assertTrue(events.isEmpty(), "the stopped recorder's callback reached the new attachment: $events")
        secondShadow.errorListener.onError(second, MediaRecorder.MEDIA_ERROR_SERVER_DIED, 0)
        assertEquals(1, events.size, "the new attachment reports once")
    }
}
