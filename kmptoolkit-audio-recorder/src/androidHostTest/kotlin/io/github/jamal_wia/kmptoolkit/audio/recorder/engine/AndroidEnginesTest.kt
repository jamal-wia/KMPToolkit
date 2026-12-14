@file:OptIn(ToolkitInternalApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import android.Manifest
import android.app.Application
import android.media.AudioAttributes
import io.github.jamal_wia.kmptoolkit.audio.recorder.Codec
import io.github.jamal_wia.kmptoolkit.audio.recorder.SampleFormat
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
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
