package io.github.jamal_wia.kmptoolkit.audio.recorder

import io.github.jamal_wia.kmptoolkit.audio.recorder.engine.AudioInputEngine
import io.github.jamal_wia.kmptoolkit.core.ToolkitInheritanceApi
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi
import kotlinx.coroutines.flow.StateFlow

/**
 * [AudioInputs] over an engine.
 *
 * @param picker shows the system microphone-mode picker where the platform has one.
 */
@OptIn(ToolkitInternalApi::class, ToolkitInheritanceApi::class)
internal class DefaultAudioInputs(
    private val engine: AudioInputEngine,
    private val picker: () -> Support = { Support.No(Unsupported(UnsupportedCode.PLATFORM_CANNOT)) },
) : AudioInputs {
    override val devices: StateFlow<List<AudioDeviceInfo>> get() = engine.devices

    override suspend fun support(request: RecordingRequest): SupportReport = engine.support(request)

    override fun showSystemMicrophoneModePicker(): Support = picker()

    override fun release() {
        engine.close()
    }
}
