// r6-Q11: copy to kmptoolkit-audio-recorder/src/androidHostTest/kotlin/io/github/jamal_wia/kmptoolkit/audio/recorder/SilenceMonitorLinkageErrorQBreakerR6Test.kt (package ...audio.recorder) then:
// cd <worktree> && ANDROID_HOME=$HOME/Library/Android/sdk timeout 300 ./gradlew --console=plain :kmptoolkit-audio-recorder:testAndroidHostTest --tests 'io.github.jamal_wia.kmptoolkit.audio.recorder.SilenceMonitorLinkageErrorQBreakerR6Test' --rerun   (3 tests x 2 SDKs, all 6 red 3 of 3 runs; the controls inside them pass)
package io.github.jamal_wia.kmptoolkit.audio.recorder

import android.Manifest
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * `RecordingSilenceMonitor` KDoc: "Registration is best effort: a platform that refuses it leaves a recorder that works and
 * merely cannot tell it was silenced"; `AudioRecorder.release()` KDoc and docs/kmptoolkit-audio-recorder/04-api-reference.md:
 * "Idempotent, never throws, never fails". `RecorderEngine.release` KDoc: called "on the failure path of every other method".
 *
 * A device whose framework lacks the Android 10 `AudioRecordingMonitor` methods raises a [LinkageError]
 * (`NoSuchMethodError`) from them, the platform failure the library treats as an expected one elsewhere (the desktop key
 * store maps a [LinkageError] from a native call to `Unsupported`). The silence monitor catches only `RuntimeException`.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [29, 34], shadows = [StrictShadowMediaRecorder::class])
class SilenceMonitorLinkageErrorQBreakerR6Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val recorders: MutableList<AudioRecorder> = mutableListOf()
    private lateinit var root: File

    @Before
    fun setUp() {
        StrictRecorderWorld.reset()
        Shadows.shadowOf(ApplicationProvider.getApplicationContext<Application>())
            .grantPermissions(Manifest.permission.RECORD_AUDIO)
        root = File(context.cacheDir, "qr6-linkage")
    }

    @After
    fun tearDown() {
        StrictRecorderWorld.failures.clear()
        runCatching { recorders.forEach { it.release() } }
        root.deleteRecursively()
    }

    private fun newRecorder(name: String): AudioRecorder =
        createAudioRecorder(
            context,
            AudioRecorderConfig(storage = RecordingStorage(directoryPath = File(root, name).path)),
        ).also { recorders += it }

    private fun <T> blocking(block: suspend () -> T): T = runBlocking { withTimeout(30_000) { block() } }

    @Test
    fun `release never throws and frees the platform recorder when unregistering the silence callback raises a linkage error`() {
        val recorder: AudioRecorder = newRecorder("rel")
        assertTrue(blocking { recorder.prepare() } is RecorderResult.Success)
        assertTrue(recorder.start().isSuccess)
        assertEquals(1, StrictRecorderWorld.live.get(), "control: the platform recorder is held while recording")
        assertEquals(1, StrictRecorderWorld.instances.last().audioCallbacks.size, "control: the silence callback is registered")

        StrictRecorderWorld.failures["unregisterAudioRecordingCallback"] = NoSuchMethodError("AudioRecordingMonitor.unregisterAudioRecordingCallback")
        val outcome: Result<Unit> = runCatching { recorder.release() }

        assertTrue(outcome.isSuccess, "release() threw: ${outcome.exceptionOrNull()}")
        assertEquals(RecorderState.Released, recorder.state.value, "state after a release that raised")
        assertEquals(0, StrictRecorderWorld.live.get(), "the platform recorder (the microphone) is still held after release()")
    }

    @Test
    fun `prepare still succeeds when registering the silence callback raises a linkage error`() {
        // Control: the RuntimeException form of the same refusal is the documented best-effort case and prepares fine.
        StrictRecorderWorld.failures["registerAudioRecordingCallback"] = UnsupportedOperationException("refused")
        val control: AudioRecorder = newRecorder("ctl")
        assertTrue(blocking { control.prepare() } is RecorderResult.Success, "control: a RuntimeException refusal is best effort")
        control.release()
        StrictRecorderWorld.reset()

        StrictRecorderWorld.failures["registerAudioRecordingCallback"] = NoSuchMethodError("AudioRecordingMonitor.registerAudioRecordingCallback")
        val recorder: AudioRecorder = newRecorder("reg")
        val outcome: Result<RecorderResult<String>> = runCatching { blocking { recorder.prepare() } }

        assertTrue(outcome.isSuccess, "prepare() threw out of a function that returns a RecorderResult: ${outcome.exceptionOrNull()}")
        assertTrue(outcome.getOrThrow() is RecorderResult.Success, "a refused silence registration is best effort, got ${outcome.getOrThrow()}")
        assertTrue(recorder.state.value is RecorderState.Ready, "state ${recorder.state.value}")
    }

    @Test
    fun `the level meter survives a linkage error from the amplitude read and nothing reaches the uncaught handler`() {
        // RecorderEngine.peakDbfs KDoc: "must never throw: it runs under the recorder's lock as a submitted action".
        val uncaught: CompletableDeferred<Throwable> = CompletableDeferred()
        val previous: Thread.UncaughtExceptionHandler? = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _: Thread, error: Throwable -> uncaught.complete(error) }
        try {
            val recorder: AudioRecorder = createAudioRecorder(
                context,
                AudioRecorderConfig(
                    storage = RecordingStorage(directoryPath = File(root, "meter").path),
                    levelUpdateInterval = 5.milliseconds,
                ),
            ).also { recorders += it }
            assertTrue(blocking { recorder.prepare() } is RecorderResult.Success)
            StrictRecorderWorld.failures["getMaxAmplitude"] = NoSuchMethodError("MediaRecorder.getMaxAmplitude")
            runBlocking {
                withTimeout(30_000) {
                    val watcher = launch(Dispatchers.Default) { recorder.levelSamples.collect { } }
                    assertTrue(recorder.start().isSuccess)
                    // Survival shows as the meter asking again (at least five reads); death shows as the Error arriving.
                    while (!uncaught.isCompleted && StrictRecorderWorld.calls.count { it.endsWith(":getMaxAmplitude") } < 5) yield()
                    watcher.cancel()
                }
            }
            assertTrue(!uncaught.isCompleted, "the meter's coroutine died with an uncaught ${uncaught.takeIf { it.isCompleted }?.getCompleted()}")
            assertTrue(StrictRecorderWorld.calls.count { it.endsWith(":getMaxAmplitude") } >= 5, "control: the meter really asked the platform")
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }
}
