package io.github.jamal_wia.kmptoolkit.audio.recorder

import android.content.Context
import android.media.MediaRecorder
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.shadows.ShadowMediaRecorder

/**
 * Unit Q round 1 breaker, D-9 re-attack of the recorder's `ListenerBinding` (plan rows AR-1..3) from the angles no
 * earlier round used: a listener whose `equals` and `hashCode` throw, a value-equal listener class (every instance equals
 * every other), and a listener replaced or cleared from inside its own delivery. Contract (KDoc of `attachCallbacks`):
 * each callback delivers only while its attachment is still the engine's listener; the engine never compares consumer
 * functions.
 */
@RunWith(AndroidJUnit4::class)
class MediaRecorderEngineListenerQBreakerR1Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val engine = MediaRecorderEngine(context)
    private val events: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
    private lateinit var root: File

    private class HostileListener(val name: String, val sink: MutableList<String>) : (EngineEvent) -> Unit {
        override fun invoke(event: EngineEvent) {
            sink += name
        }

        override fun equals(other: Any?): Boolean = throw IllegalStateException("equals of a consumer listener")

        override fun hashCode(): Int = throw IllegalStateException("hashCode of a consumer listener")
    }

    private class EqualListener(val name: String, val sink: MutableList<String>) : (EngineEvent) -> Unit {
        override fun invoke(event: EngineEvent) {
            sink += name
        }

        override fun equals(other: Any?): Boolean = other is EqualListener

        override fun hashCode(): Int = 1
    }

    @Before
    fun setUp() {
        root = File(context.cacheDir, "q-breaker-r1").apply { mkdirs() }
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

    private fun MediaRecorder.fireError(shadow: ShadowMediaRecorder) {
        shadow.errorListener.onError(this, MediaRecorder.MEDIA_ERROR_SERVER_DIED, 0)
    }

    @Test
    fun hostileEqualsAndHashCodeListenersCanBeReplacedAndClearedAndOnlyTheLatestReports() = runTest {
        val (recorder, shadow) = prepared("hostile.m4a")
        engine.setEventListener(HostileListener("first", events))
        recorder.fireError(shadow)
        assertEquals(listOf("first"), events.toList(), "control: the first listener reports")
        events.clear()

        engine.setEventListener(HostileListener("second", events))
        recorder.fireError(shadow)
        assertEquals(listOf("second"), events.toList(), "only the replacement reports")
        events.clear()

        engine.setEventListener(null)
        assertTrue(shadow.errorListener == null, "control: clearing detached the platform callback")
        assertTrue(events.isEmpty(), "a cleared listener reports nothing")
    }

    @Test
    fun valueEqualListenersAreTwoAttachmentsAndOnlyTheSecondReports() = runTest {
        val (recorder, shadow) = prepared("equal.m4a")
        engine.setEventListener(EqualListener("first", events))
        val staleError: MediaRecorder.OnErrorListener = shadow.errorListener
        engine.setEventListener(EqualListener("second", events))

        staleError.onError(recorder, MediaRecorder.MEDIA_ERROR_SERVER_DIED, 0)
        assertTrue(events.isEmpty(), "the replaced attachment reported: ${events.toList()}")
        recorder.fireError(shadow)
        assertEquals(listOf("second"), events.toList(), "the second attachment reports once")
    }

    @Test
    fun aListenerReplacedFromInsideItsOwnDeliveryStopsAndTheReplacementTakesOver() = runTest {
        val (recorder, shadow) = prepared("inside.m4a")
        val replacement: (EngineEvent) -> Unit = { events += "replacement" }
        engine.setEventListener { _: EngineEvent ->
            events += "outer"
            engine.setEventListener(replacement)
        }
        val firstError: MediaRecorder.OnErrorListener = shadow.errorListener

        firstError.onError(recorder, MediaRecorder.MEDIA_ERROR_SERVER_DIED, 0)
        assertEquals(listOf("outer"), events.toList(), "the delivery that replaced it ran once")
        events.clear()

        firstError.onError(recorder, MediaRecorder.MEDIA_ERROR_SERVER_DIED, 0)
        assertTrue(events.isEmpty(), "the replaced attachment stays silent: ${events.toList()}")
        recorder.fireError(shadow)
        assertEquals(listOf("replacement"), events.toList(), "the replacement receives the next event")
    }

    @Test
    fun aListenerClearedFromInsideItsOwnDeliveryReportsNothingMore() = runTest {
        val (recorder, shadow) = prepared("clear.m4a")
        engine.setEventListener { _: EngineEvent ->
            events += "once"
            engine.setEventListener(null)
        }
        val staleError: MediaRecorder.OnErrorListener = shadow.errorListener
        staleError.onError(recorder, MediaRecorder.MEDIA_ERROR_SERVER_DIED, 0)
        assertEquals(listOf("once"), events.toList(), "control: it delivered once")
        staleError.onError(recorder, MediaRecorder.MEDIA_ERROR_SERVER_DIED, 0)
        assertEquals(listOf("once"), events.toList(), "nothing more after the listener cleared itself")
    }
}
