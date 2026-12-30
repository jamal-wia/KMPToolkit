package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.core.audio.Unsupported
import io.github.jamal_wia.kmptoolkit.core.audio.UnsupportedCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.test.runTest

/** What the platform factory answers without opening anything. */
class IosFactoryTest {

    private val cannot = Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT))

    private fun request(sources: AudioSources): RecordingRequest = RecordingRequest(
        outputs = RecordingOutputs(files = listOf(EncodedOutput(OutputId("flac"), Codec.Flac()))),
        sources = sources,
    )

    @Test
    fun eachDeviceSourceIsAnsweredByItsOwnEngine() = runTest {
        val inputs: AudioInputs = createAudioInputs(managesAudioSession = false)
        val channel = BroadcastAudioChannel("group.test")

        val broadcast = AudioSources.broadcastExtension(channel, BroadcastTrack.APP_AUDIO)
        assertEquals(Support.Supported, inputs.support(request(broadcast)).sources)
        assertEquals(Support.Supported, inputs.support(request(AudioSources.deviceAudio(DeviceAudioScope.ThisApp))).sources)
        assertEquals(cannot, inputs.support(request(AudioSources.deviceAudio(DeviceAudioScope.System))).sources)
        inputs.release()
    }

    @Test
    fun theReportCarriesTheCodecsOfTheRecorderAndRefusesMonitoringWithoutAMicrophone() = runTest {
        val inputs: AudioInputs = createAudioInputs(managesAudioSession = false)

        val report: SupportReport =
            inputs.support(request(AudioSources.deviceAudio(DeviceAudioScope.ThisApp)))

        assertEquals(Support.Supported, report.codecs[OutputId("flac")])
        assertIs<Support.No>(report.monitoring)
        inputs.release()
    }
}
