@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.Manifest
import android.app.Application
import android.media.AudioAttributes
import io.github.jamal_wia.kmptoolkit.audio.recorder.createAudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.WavOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingOutputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecorderResult
import io.github.jamal_wia.kmptoolkit.audio.recorder.PreparedRecording
import io.github.jamal_wia.kmptoolkit.audio.recorder.OutputId
import io.github.jamal_wia.kmptoolkit.audio.recorder.EncodedOutput
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioRecorder
import io.github.jamal_wia.kmptoolkit.audio.recorder.Codec
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The builders over the real ports, as far as Robolectric's platform goes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidEnginesTest {

    private val application: Application = RuntimeEnvironment.getApplication()

    // API 28: from 29 the record asks the audio service for its configuration, which Robolectric does not implement.
    @Test
    @Config(sdk = [28])
    fun `the engine over the real ports opens and closes`() = runTest {
        shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val engine: AudioInputEngine = androidAudioInputEngine(application)

        val opened = engine.open(EngineOpenSpec(request(), 1), RecordingSink())
        engine.close()

        assertEquals(PermissionState.Granted, engine.permission())
        assertIs<EngineOpenResult.Opened>(opened)
    }

    @Test
    @Config(sdk = [28])
    fun `the platform recorder opens its input and files and leaves nothing after a cancel`() = runTest {
        shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val recorder: AudioRecorder = createAudioRecorder(application, StandardTestDispatcher(testScheduler))
        val outputs = listOf(WavOutput(), EncodedOutput(OutputId("flac"), Codec.Flac()))

        val prepared = recorder.prepare(RecordingRequest(RecordingOutputs(files = outputs)))
        val paths: List<String> = assertIs<RecorderResult.Success<PreparedRecording>>(prepared).value.files
            .map { it.path }
        assertEquals(2, paths.count { File(it).isFile })
        recorder.cancel()
        recorder.release()

        assertEquals(0, paths.count { File(it).exists() })
    }

    @Test
    fun `the encoder and monitor builders answer`() {
        val encoders: EncoderPort = androidEncoderPort(opus = null)
        val format = PcmFormat(48_000, 1, SampleFormat.INT16)

        assertIs<Support.No>(encoders.support(Codec.Flac(), format))
        androidMonitorPort(application).stop()
    }

    @Test
    fun `no capture may take what the monitor plays`() {
        assertEquals(AudioAttributes.ALLOW_CAPTURE_BY_NONE, monitorAttributes().allowedCapturePolicy)
    }
}
