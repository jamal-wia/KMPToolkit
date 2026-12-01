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
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Unit Q round 4 breaker (translation-equivalence, plan rows AR-1..AR-3): the order in which `release()` and `stop()`
 * publish their cells, observed while the teardown is parked inside the silence monitor's `unregister`. Written to run
 * unchanged against the pre-7.0.0 `@Volatile` fields (57be4132) and the 7.0.0 cells.
 *
 * Contract (KDoc of `stop` and `release` bodies, "Before stopping ... the listener itself goes too, so a callback
 * already in flight finds nobody to tell"; `attachCallbacks`: a callback that fires after the platform detach "finds
 * nobody to tell"): the listener is cleared BEFORE the teardown starts, and `release()` takes the platform handle out
 * before it tears anything down, so a second observer sees no recorder.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [29], shadows = [StrictShadowMediaRecorder::class])
class MediaRecorderEngineOrderQBreakerR4Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val park: MutableStateFlow<CountDownLatch?> = MutableStateFlow(null)
    private val entered: CountDownLatch = CountDownLatch(1)
    private val silenceCallbacks: MutableList<(Boolean) -> Unit> = java.util.Collections.synchronizedList(mutableListOf())
    private val factory = InputSilenceMonitor.Factory { _: MediaRecorder, onSilenced: (Boolean) -> Unit ->
        silenceCallbacks += onSilenced
        object : InputSilenceMonitor {
            override fun register() = Unit

            override fun unregister() {
                val gate: CountDownLatch? = park.getAndUpdate { null }
                if (gate != null) {
                    entered.countDown()
                    gate.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS)
                }
            }

            override fun checkNow() = Unit
        }
    }
    private val engine = MediaRecorderEngine(context, factory)
    private val events: MutableList<EngineEvent> = java.util.Collections.synchronizedList(mutableListOf())
    private lateinit var root: File

    @Before
    fun setUp() {
        StrictRecorderWorld.reset()
        root = File(context.cacheDir, "q-breaker-r4").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        park.value?.countDown()
        engine.release()
        root.deleteRecursively()
    }

    private suspend fun preparedAndListening(name: String): Pair<MediaRecorder, StrictShadowMediaRecorder> {
        engine.prepare(File(root, name).path, AudioRecorderConfig(), null)
        val recorder: MediaRecorder = assertNotNull(engine.activeRecorder)
        engine.setEventListener { event: EngineEvent -> events += event }
        return recorder to StrictRecorderWorld.instances.last()
    }

    /**
     * While `release()` is parked in its teardown the handle is already gone and the listener is already cleared: a
     * platform error, an info and a silence report that arrive now reach nobody. Control: the same three events reach
     * the listener before the release started.
     */
    @Test
    fun aReleaseParkedInItsTeardownHasNoRecorderAndNoListenerLeft() = runTest {
        val (recorder, shadow) = preparedAndListening("release.m4a")
        val error: MediaRecorder.OnErrorListener = assertNotNull(shadow.errorListener)
        val silence: (Boolean) -> Unit = silenceCallbacks.single()
        error.onError(recorder, MediaRecorder.MEDIA_ERROR_SERVER_DIED, 0)
        silence(true)
        assertEquals(2, events.size, "control: the listener hears an error and a silence before the release: ${events.toList()}")
        events.clear()

        val gate = CountDownLatch(1)
        park.value = gate
        val release: Thread = thread(name = "q4-release") { engine.release() }
        assertTrue(entered.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "the release reached its teardown")

        assertNull(engine.activeRecorder, "the handle was taken out before the teardown")
        error.onError(recorder, MediaRecorder.MEDIA_ERROR_SERVER_DIED, 0)
        silence(false)
        assertTrue(events.isEmpty(), "a callback during the teardown reached the listener: ${events.toList()}")

        gate.countDown()
        release.join(HANG_BOUND_MS)
        assertEquals(Thread.State.TERMINATED, release.state, "the release hung")
        assertEquals(0, StrictRecorderWorld.live.get(), "the platform recorder is released")
    }

    /**
     * While `stop()` is parked in its teardown (before the platform stop) the listener is already cleared, so what
     * the platform does in reaction to stop is never taken for an event; the recorder itself is still held.
     */
    @Test
    fun aStopParkedInItsTeardownHasNoListenerButStillTheRecorder() = runTest {
        val (recorder, shadow) = preparedAndListening("stop.m4a")
        val error: MediaRecorder.OnErrorListener = assertNotNull(shadow.errorListener)
        val silence: (Boolean) -> Unit = silenceCallbacks.single()
        engine.start()
        silence(true)
        assertEquals(1, events.size, "control: the listener hears a silence before the stop: ${events.toList()}")
        events.clear()

        val gate = CountDownLatch(1)
        park.value = gate
        val stop: Thread = thread(name = "q4-stop") { engine.stop() }
        assertTrue(entered.await(HANG_BOUND_MS, TimeUnit.MILLISECONDS), "the stop reached its teardown")

        assertNotNull(engine.activeRecorder, "stop keeps the recorder for the release that follows")
        error.onError(recorder, MediaRecorder.MEDIA_ERROR_SERVER_DIED, 0)
        silence(true)
        assertTrue(events.isEmpty(), "a callback during the stop reached the listener: ${events.toList()}")

        gate.countDown()
        stop.join(HANG_BOUND_MS)
        assertEquals(Thread.State.TERMINATED, stop.state, "the stop hung")
    }

    private companion object {
        const val HANG_BOUND_MS: Long = 10_000L
    }
}
