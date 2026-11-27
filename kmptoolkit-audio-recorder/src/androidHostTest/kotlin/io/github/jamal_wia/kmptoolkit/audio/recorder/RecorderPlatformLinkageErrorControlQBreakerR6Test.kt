package io.github.jamal_wia.kmptoolkit.audio.recorder

import android.Manifest
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * AudioRecorder KDoc / docs 04-api-reference: a platform failure of `prepare`, `start`, `pause` and `stop` is a typed
 * `RecorderError.EngineFailure`, never a throw, and a failed `pause` leaves the recording running. A platform call that is
 * missing on the device (a [LinkageError]) is the same kind of platform failure. Control for the suspect of this round:
 * these four paths already hold, so the open holes are only the ones outside the recorder's own try blocks.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [29], shadows = [StrictShadowMediaRecorder::class])
class RecorderPlatformLinkageErrorControlQBreakerR6Test {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val recorders: MutableList<AudioRecorder> = mutableListOf()
    private lateinit var root: File

    @Before
    fun setUp() {
        StrictRecorderWorld.reset()
        Shadows.shadowOf(ApplicationProvider.getApplicationContext<Application>())
            .grantPermissions(Manifest.permission.RECORD_AUDIO)
        root = File(context.cacheDir, "qr6c")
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

    private fun linkage(call: String): Throwable = NoSuchMethodError("MediaRecorder.$call")

    @Test
    fun `a missing platform call in prepare is an engine failure and holds no platform recorder`() {
        val recorder: AudioRecorder = newRecorder("prep")
        StrictRecorderWorld.failures["prepare"] = linkage("prepare")
        val result: Result<RecorderResult<String>> = runCatching { blocking { recorder.prepare() } }
        assertTrue(result.isSuccess, "prepare() threw ${result.exceptionOrNull()}")
        val failure = assertIs<RecorderResult.Failure>(result.getOrThrow())
        assertEquals(RecorderOperation.PREPARE, assertIs<RecorderError.EngineFailure>(failure.error).operation)
        assertEquals(0, StrictRecorderWorld.live.get())
        assertTrue(StrictRecorderWorld.created.get() > 0, "control: the platform recorder was really built")
    }

    @Test
    fun `a missing platform call in start is an engine failure and holds no platform recorder`() {
        val recorder: AudioRecorder = newRecorder("start")
        assertTrue(blocking { recorder.prepare() } is RecorderResult.Success)
        StrictRecorderWorld.failures["start"] = linkage("start")
        val result: Result<RecorderResult<Unit>> = runCatching { recorder.start() }
        assertTrue(result.isSuccess, "start() threw ${result.exceptionOrNull()}")
        val failure = assertIs<RecorderResult.Failure>(result.getOrThrow())
        assertEquals(RecorderOperation.START, assertIs<RecorderError.EngineFailure>(failure.error).operation)
        assertEquals(0, StrictRecorderWorld.live.get())
    }

    @Test
    fun `a missing platform call in pause is an engine failure and the recording keeps running`() {
        val recorder: AudioRecorder = newRecorder("pause")
        assertTrue(blocking { recorder.prepare() } is RecorderResult.Success)
        assertTrue(recorder.start().isSuccess)
        StrictRecorderWorld.failures["pause"] = linkage("pause")
        val result: Result<RecorderResult<Unit>> = runCatching { recorder.pause() }
        assertTrue(result.isSuccess, "pause() threw ${result.exceptionOrNull()}")
        assertIs<RecorderResult.Failure>(result.getOrThrow())
        assertIs<RecorderState.Recording>(recorder.state.value, "a failed pause keeps recording")
        assertEquals(1, StrictRecorderWorld.live.get(), "control: the recording still holds its platform recorder")
    }

    @Test
    fun `a missing platform call in stop is a failed recording and releases the platform recorder`() {
        val recorder: AudioRecorder = newRecorder("stop")
        assertTrue(blocking { recorder.prepare() } is RecorderResult.Success)
        assertTrue(recorder.start().isSuccess)
        StrictRecorderWorld.failures["stop"] = linkage("stop")
        val result: Result<RecorderResult<RecordedFile>> = runCatching { blocking { recorder.stop() } }
        assertTrue(result.isSuccess, "stop() threw ${result.exceptionOrNull()}")
        assertIs<RecorderResult.Failure>(result.getOrThrow())
        assertIs<RecorderState.Failed>(recorder.state.value)
        assertEquals(0, StrictRecorderWorld.live.get())
    }

    @Test
    fun `a missing platform call in the platform recorder release cannot break release or cancel`() {
        // AudioRecorder.release(): "Idempotent, never throws, never fails"; RecorderEngine.release must not throw either.
        StrictRecorderWorld.failures["release"] = linkage("release")
        val ready: AudioRecorder = newRecorder("rel-ready")
        assertTrue(blocking { ready.prepare() } is RecorderResult.Success)
        val readyOutcome: Result<Unit> = runCatching { ready.release() }
        assertTrue(readyOutcome.isSuccess, "release() of a prepared recorder threw ${readyOutcome.exceptionOrNull()}")
        assertEquals(RecorderState.Released, ready.state.value)

        val recording: AudioRecorder = newRecorder("rel-rec")
        assertTrue(blocking { recording.prepare() } is RecorderResult.Success)
        assertTrue(recording.start().isSuccess)
        val recordingOutcome: Result<Unit> = runCatching { recording.release() }
        assertTrue(recordingOutcome.isSuccess, "release() of a recording recorder threw ${recordingOutcome.exceptionOrNull()}")
        assertEquals(RecorderState.Released, recording.state.value)

        val cancelled: AudioRecorder = newRecorder("rel-cancel")
        assertTrue(blocking { cancelled.prepare() } is RecorderResult.Success)
        assertTrue(cancelled.start().isSuccess)
        val cancelOutcome: Result<RecorderResult<Unit>> = runCatching { blocking { cancelled.cancel() } }
        assertTrue(cancelOutcome.isSuccess, "cancel() threw ${cancelOutcome.exceptionOrNull()}")
        assertEquals(0, StrictRecorderWorld.live.get(), "control: every platform recorder was released before its release raised")
        assertEquals(3, StrictRecorderWorld.created.get(), "control: three platform recorders were really built")
    }
}
