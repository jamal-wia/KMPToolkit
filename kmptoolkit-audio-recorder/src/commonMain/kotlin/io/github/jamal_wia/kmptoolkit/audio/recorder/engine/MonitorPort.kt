package io.github.jamal_wia.kmptoolkit.audio.recorder.engine

import io.github.jamal_wia.kmptoolkit.audio.recorder.Monitoring
import io.github.jamal_wia.kmptoolkit.audio.recorder.Support
import io.github.jamal_wia.kmptoolkit.audio.recorder.wav.PcmFormat
import io.github.jamal_wia.kmptoolkit.core.ToolkitInternalApi

/**
 * Hearing yourself while recording.
 *
 * @since 8.0.0
 */
@ToolkitInternalApi
public interface MonitorPort {
    public fun support(): Support

    /** Starts monitoring; anything but [Support.Supported] means it did not start. */
    public fun start(monitoring: Monitoring, format: PcmFormat): Support

    public fun stop()
}
