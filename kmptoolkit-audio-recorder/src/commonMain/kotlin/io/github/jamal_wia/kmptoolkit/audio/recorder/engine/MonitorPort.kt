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

    /**
     * Starts monitoring; anything but [Support.Supported] means it did not start.
     *
     * @param onLost called once, from any thread, when a started monitoring ends by itself because what it played
     *   through is gone (the headphones were removed, the output broke). The recorder then calls [stop].
     */
    public fun start(monitoring: Monitoring, format: PcmFormat, onLost: () -> Unit = {}): Support

    /**
     * The audio to be heard: [frames] interleaved frames from [offset], an index into [samples].
     *
     * The recorder calls it from [EngineSink.onAudio], on the engine's delivery thread, for track 0 (the
     * microphone) only, with a copy already quantised to the capture format, before the block enters the pipeline.
     * With [io.github.jamal_wia.kmptoolkit.audio.recorder.TrackLayout.Mixed] the monitor therefore hears the
     * microphone, not the device audio. It never blocks and copies before it returns. An implementation that is
     * wired to the input by the platform itself ignores it.
     */
    public fun write(samples: FloatArray, offset: Int, frames: Int)

    public fun stop()
}
