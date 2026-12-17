@file:OptIn(ToolkitInheritanceApi::class)

package io.github.jamal_wia.kmptoolkit.audio.recorder.testing

import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioDeviceInfo
import io.github.jamal_wia.kmptoolkit.audio.recorder.AudioInputs
import io.github.jamal_wia.kmptoolkit.audio.recorder.InputSignal
import io.github.jamal_wia.kmptoolkit.audio.recorder.RecordingRequest
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.SupportReport
import io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * [AudioInputs] with a device list and answers the test sets.
 *
 * @since 8.0.0
 */
public class FakeAudioInputs(initialDevices: List<AudioDeviceInfo> = emptyList()) : AudioInputs {
    private val mutableDevices: MutableStateFlow<List<AudioDeviceInfo>> = MutableStateFlow(initialDevices)
    override val devices: StateFlow<List<AudioDeviceInfo>> = mutableDevices

    /**
 * The answer of [support]; by default everything is supported. Set [SupportReport.inputSignals] to script the answer
 * about [InputSignal.RAW] and [InputSignal.SPEECH].
 */
    public var supportReport: SupportReport = everythingSupported()

    /** The answer of [showSystemMicrophoneModePicker]. */
    public var microphoneModePicker: Support = Support.Supported

    public var microphoneModePickerCount: Int = 0
        private set
    public var releaseCount: Int = 0
        private set

    /** Replaces the device list, as plugging in a headset would. */
    public fun setDevices(devices: List<AudioDeviceInfo>) {
        mutableDevices.value = devices
    }

    override suspend fun support(request: RecordingRequest): SupportReport = supportReport

    override fun showSystemMicrophoneModePicker(): Support {
        microphoneModePickerCount++
        return microphoneModePicker
    }

    override fun release() {
        releaseCount++
    }
}

/** A report of a platform that can do everything that was asked. */
internal fun everythingSupported(): SupportReport = SupportReport(
    format = Support.Supported,
    sources = Support.Supported,
    processing = emptyMap(),
    codecs = emptyMap(),
    input = Support.Supported,
    monitoring = Support.Supported,
    pauseKeepInput = Support.Supported,
    silenceReporting = Support.Supported,
    captureTimestamps = Support.Supported,
    inputSignals = InputSignal.entries.associateWith { Support.Supported },
)
