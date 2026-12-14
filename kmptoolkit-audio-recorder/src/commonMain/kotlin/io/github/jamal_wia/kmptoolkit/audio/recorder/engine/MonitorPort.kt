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
    /** Whether [monitoring] can be done now; the answer may depend on the current route. */
    public fun support(monitoring: Monitoring, format: PcmFormat): Support

    /** Starts monitoring; anything but [Support.Supported] means it did not start. */
    public fun start(monitoring: Monitoring, format: PcmFormat): Support

    /**
     * The recorded audio to be heard: [frames] interleaved frames from [offset], an index into [samples], already
     * quantised. The recorder calls it from the thread that delivers audio; it never blocks and copies before it
     * returns. An implementation that is wired to the input by the platform itself ignores it.
     */
    public fun write(samples: FloatArray, offset: Int, frames: Int)

    public fun stop()
}
