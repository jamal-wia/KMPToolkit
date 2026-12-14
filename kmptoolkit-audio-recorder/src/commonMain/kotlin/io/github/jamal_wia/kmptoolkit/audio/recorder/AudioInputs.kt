package io.github.jamal_wia.kmptoolkit.audio.recorder

import kotlinx.coroutines.flow.StateFlow

/**
 * Device discovery and questions that can be answered before recording.
 *
 * @since 8.0.0
 */
public interface AudioInputs {
    /** Inputs, and outputs where relevant, kept current. */
    public val devices: StateFlow<List<AudioDeviceInfo>>

    /** What of [request] the platform can do. */
    public suspend fun support(request: RecordingRequest): SupportReport

    /** iOS: shows the system microphone-mode picker. Elsewhere the answer is that the platform cannot. */
    public fun showSystemMicrophoneModePicker(): Support

    /** Releases what discovery holds. */
    public fun release()
}
