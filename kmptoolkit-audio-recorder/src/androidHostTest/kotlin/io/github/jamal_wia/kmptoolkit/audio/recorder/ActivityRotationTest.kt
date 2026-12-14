@file:OptIn(ToolkitInternalApi::class, ExperimentalCoroutinesApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder

import android.Manifest
import android.app.Activity
import android.app.Application
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.CallLog
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.FakeRecord
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.FakeRecordFactory
import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.ManualLoops
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.WavCodec
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import java.io.File
import java.lang.ref.WeakReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

internal class RotationProbeActivity : Activity()

private const val BLOCK_FRAMES: Int = 480

/**
 * A recorder made from a screen and owned by something that outlives it, over the production assembly with only the
 * record and its reading thread scripted: the recording goes on through recreations of the screen.
 */
@RunWith(RobolectricTestRunner::class)
// API 28: from 29 the record asks the audio service for its configuration, which Robolectric does not implement.
@Config(sdk = [28])
class ActivityRotationTest {

    private val application: Application = RuntimeEnvironment.getApplication()
    private val log = CallLog()
    private val records = FakeRecordFactory(log).apply { sdk = 28 }
    private val loops = ManualLoops(log)

    private fun TestScope.recorderOf(
        activity: Activity,
        recordsOfIt: FakeRecordFactory = records,
        loopsOfIt: ManualLoops = loops,
    ): AudioRecorder {
        shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        return assembleAndroidRecorder(activity, StandardTestDispatcher(testScheduler), recordsOfIt, loopsOfIt)
    }

    private fun FakeRecord.block(value: Float) {
        floatReads.add { destination ->
            destination.fill(value, 0, BLOCK_FRAMES)
            BLOCK_FRAMES
        }
    }

    private fun TestScope.play(value: Float) {
        records.built.single().block(value)
        loops.run()
        testScheduler.runCurrent()
    }

    @Test
    fun `a recording goes on, streams and writes through recreations of the screen it was started from`() = runTest {
        val controller = Robolectric.buildActivity(RotationProbeActivity::class.java).setup()
        val recorder: AudioRecorder = recorderOf(controller.get())
        val chunks: MutableList<AudioChunk> = mutableListOf()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recorder.audio.toList(chunks) }
        val request = RecordingRequest(
            RecordingOutputs(stream = StreamOutput(), files = listOf(WavOutput())),
            monitoring = null,
        )
        val prepared = assertIs<RecorderResult.Success<PreparedRecording>>(recorder.prepare(request)).value
        assertIs<RecorderResult.Success<Unit>>(recorder.start())
        play(0.25f)

        repeat(3) {
            val before: Activity = controller.get()
            controller.recreate()
            assertTrue(controller.get() !== before, "the screen was not recreated")
            assertIs<RecorderState.Recording>(recorder.state.value)
            play(0.5f)
        }
        val stopped = assertIs<RecorderResult.Success<RecordingResult>>(recorder.stop()).value

        assertEquals(4L * BLOCK_FRAMES, stopped.frames)
        assertEquals(4 * BLOCK_FRAMES, chunks.sumOf { it.frameCount })
        val format = PcmFormat(request.format.sampleRate, request.format.channelCount, request.format.sampleFormat)
        val bytesPerFrame: Int = if (request.format.sampleFormat == SampleFormat.INT16) 2 else 4
        assertEquals(
            WavCodec.headerBytes(format) + 4L * BLOCK_FRAMES * bytesPerFrame,
            File(prepared.files.single().path).length(),
        )
        assertIs<RecorderState.Completed>(recorder.state.value)
        recorder.release()
        controller.pause().stop().destroy()
    }

    @Test
    fun `released recorders become collectable while one still held does not`() {
        val controller = Robolectric.buildActivity(RotationProbeActivity::class.java).setup()
        val released: MutableList<WeakReference<AudioRecorder>> = mutableListOf()
        val kept: MutableList<AudioRecorder> = mutableListOf()
        // Its own test scope, gone before the collection: its scheduler may keep the last thing it ran.
        runTest {
            kept += recorderOf(controller.get())
            repeat(3) { ending -> released += releasedRecorder(controller.get(), ending) }
        }
        val control: WeakReference<AudioRecorder> = WeakReference(kept.single())

        // A full collection clears every weak reference to what nothing holds, before it returns.
        System.gc()

        assertEquals(listOf(null, null, null), released.map { it.get() })
        assertTrue(control.get() === kept.single(), "the control was collected, so the verdict above proves nothing")
        kept.single().release()
        controller.pause().stop().destroy()
    }

    /** A recorder that was released while prepared, recording or stopped; only the weak reference survives. */
    private suspend fun TestScope.releasedRecorder(activity: Activity, ending: Int): WeakReference<AudioRecorder> {
        // Fakes of its own: theirs keep what the recorder hands them, the reading step included.
        val recorder: AudioRecorder = recorderOf(activity, FakeRecordFactory(log).apply { sdk = 28 }, ManualLoops(log))
        val request = RecordingRequest(RecordingOutputs(stream = StreamOutput()), monitoring = null)
        assertIs<RecorderResult.Success<PreparedRecording>>(recorder.prepare(request))
        if (ending > 0) assertIs<RecorderResult.Success<Unit>>(recorder.start())
        if (ending > 1) assertIs<RecorderResult.Success<RecordingResult>>(recorder.stop())
        recorder.release()
        testScheduler.runCurrent()
        return WeakReference(recorder)
    }
}
