package io.github.jamal_wia.kmptoolkit.audio.recorder

import android.content.Context
import android.media.MediaRecorder
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * `RecorderEngine.peakDbfs` "this one must never throw"; `release` never throws and frees the recorder; after the listener
 * is removed no callback reaches it. Meter threads and platform callback threads run against a driver thread that cycles
 * the engine while the best-effort platform calls are refused at random (`RuntimeException` or `LinkageError`).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [29, 34], shadows = [StrictShadowMediaRecorder::class])
class MediaRecorderEngineMeterStormQBreakerR7Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val output: File = File.createTempFile("meter-storm-q-r7", ".m4a")

    @BeforeTest
    fun setUp() = StrictRecorderWorld.reset()

    @AfterTest
    fun tearDown() {
        StrictRecorderWorld.failures.clear()
        output.delete()
    }

    @Test
    fun `meter and callback threads survive refused platform calls and every recorder is freed`() = runBlocking {
        val seed = 7007
        val engine = MediaRecorderEngine(context)
        val done: MutableStateFlow<Boolean> = MutableStateFlow(false)
        val stale: MutableStateFlow<Int> = MutableStateFlow(0)
        val delivered: MutableStateFlow<Int> = MutableStateFlow(0)
        val measured: MutableStateFlow<Int> = MutableStateFlow(0)
        val refusable: List<String> =
            listOf("registerAudioRecordingCallback", "unregisterAudioRecordingCallback", "getActiveRecordingConfiguration", "getMaxAmplitude")
        withTimeout(60.seconds) {
            val meters = List(3) {
                async(Dispatchers.IO) {
                    while (!done.value) if (engine.peakDbfs() != null) measured.update { it + 1 }
                }
            }
            val platform = async(Dispatchers.IO) {
                while (!done.value) {
                    val last: StrictShadowMediaRecorder = StrictRecorderWorld.instances.lastOrNull() ?: continue
                    val real: MediaRecorder = engine.activeRecorder ?: continue
                    last.errorListener?.onError(real, MediaRecorder.MEDIA_RECORDER_ERROR_UNKNOWN, 0)
                }
            }
            val driver = async(Dispatchers.IO) {
                try {
                    val random = Random(seed)
                    repeat(300) { cycle ->
                        StrictRecorderWorld.failures.clear()
                        for (call in refusable) {
                            when (random.nextInt(4)) {
                                0 -> StrictRecorderWorld.failures[call] = IllegalStateException("refused")
                                1 -> StrictRecorderWorld.failures[call] = NoSuchMethodError(call)
                            }
                        }
                        engine.prepare(output.absolutePath, AudioRecorderConfig(), null)
                        // Set to this thread once the listener is gone: a delivery made on it from then on is stale.
                        // Deliveries of other threads that passed the identity check earlier may still be running.
                        val removedOn: MutableStateFlow<Thread?> = MutableStateFlow(null)
                        engine.setEventListener {
                            delivered.update { it + 1 }
                            if (removedOn.value === Thread.currentThread()) stale.update { it + 1 }
                        }
                        engine.start()
                        // The meters run on other threads: hold the first recorder they can read until one has read it.
                        if (measured.value == 0 && !StrictRecorderWorld.failures.containsKey("getMaxAmplitude")) {
                            withTimeout(10_000L) { measured.first { it > 0 } }
                        }
                        val shadow: StrictShadowMediaRecorder = StrictRecorderWorld.instances.last()
                        val captured: MediaRecorder.OnErrorListener = checkNotNull(shadow.errorListener)
                        val real: MediaRecorder = checkNotNull(engine.activeRecorder)
                        captured.onError(real, MediaRecorder.MEDIA_RECORDER_ERROR_UNKNOWN, 0)
                        if (random.nextBoolean()) {
                            engine.pause()
                            engine.resume()
                        }
                        if (random.nextBoolean()) engine.stop() else engine.setEventListener(null)
                        removedOn.value = Thread.currentThread()
                        captured.onError(real, MediaRecorder.MEDIA_RECORDER_ERROR_UNKNOWN, 0)
                        assertEquals(0, stale.value, "seed $seed cycle $cycle: a removed listener was told")
                        engine.release()
                        engine.release()
                        assertEquals(0, StrictRecorderWorld.live.get(), "seed $seed cycle $cycle: a recorder was not freed")
                    }
                } finally {
                    done.value = true
                }
            }
            (meters + platform + driver).awaitAll()
        }
        assertTrue(delivered.value >= 300, "control: callbacks were delivered (${delivered.value})")
        assertTrue(measured.value > 0, "control: the meters read live recorders")
        assertEquals(300, StrictRecorderWorld.created.get())
    }
}
